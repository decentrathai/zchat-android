package co.electriccoin.zcash.ui.screen.chat.viewmodel

import android.content.Context
import android.content.ContextWrapper
import androidx.lifecycle.viewModelScope
import co.electriccoin.zcash.ui.R
import co.electriccoin.zcash.ui.common.provider.HttpClientProvider
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.SeedDerivedE2EKeyProvider
import co.electriccoin.zcash.ui.screen.chat.crypto.ratchet.E2EMessageProcessor
import co.electriccoin.zcash.ui.screen.chat.crypto.ratchet.InMemoryRatchetStateStore
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.filesharing.AttachmentRetryStore
import co.electriccoin.zcash.ui.screen.chat.filesharing.ImageMetadataStrip
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.BASELINE_BODY
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.EOI
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.IDAT
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.IEND
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.IHDR
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.JFIF_APP0
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.PNG_SIGNATURE
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.SOI
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.VP8
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.bytes
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.concat
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.exifApp1
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.latin1
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.pngChunk
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.riffChunk
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.webp
import co.electriccoin.zcash.ui.screen.chat.filesharing.UploadProgressTracker
import co.electriccoin.zcash.ui.screen.chat.model.B1cPlanned
import co.electriccoin.zcash.ui.screen.chat.model.ChatListState
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.model.ChatNoteCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
import co.electriccoin.zcash.ui.screen.chat.model.ZFILEType
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import co.electriccoin.zcash.ui.screen.chat.viewmodel.RelayKeyBinding.relayKey
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2673 / ZC-2674 (ZC-2658 round 2, Fable findings 1 to 3), through the real ChatViewModel file handler.
 *
 * At 902f5805e:
 * 1. A HEIC or TIFF picture declared as application/pdf or text/plain is encrypted and uploaded raw (Shielded: kept for
 *    Retry and put to the price question; free route: uploaded and its ZATT published), Exif GPS and camera data
 *    included. Wanted: refused like a picture that cannot be cleaned — the R.string.chat_file_picture_not_cleaned
 *    error, nothing kept, uploaded, proposed or published, no bubble, the upload slot free again.
 * 2. Pin: a JPEG declared as a PDF and a PNG declared as text go out typed as the picture (retry entry typeCode on the
 *    Shielded route, the ZATT's type on the free route), so the receiver renders them.
 * 3. Pin: a declared picture the strip refuses shows exactly R.string.chat_file_picture_not_cleaned (not the generic
 *    failure text), leaves no bubble in pendingMessages and frees the upload slot: a second pick goes through.
 *
 * Same harness as PickedFileImageLosesMetadataTest over [PaidChatFixture]; every address, key and byte is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PickedFileRetypeAndRefusalTest {
    private val sendScopes = SendHarnessScopes()
    private val main = UnconfinedTestDispatcher()
    private val publishes: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())
    private var savedOwnHistoryRead = false

    private companion object {
        const val ACCEPTING_HOST = "nostr.download"
        const val QUESTION = "NeedsPaidActionConfirmation"
        const val MAKE = "ZC2673SyntheticMake"

        fun be32(v: Int): ByteArray = bytes(v ushr 24 and 0xFF, v ushr 16 and 0xFF, v ushr 8 and 0xFF, v and 0xFF)

        val HEIC: ByteArray =
            concat(
                be32(24),
                latin1("ftyp"),
                latin1("heic"),
                be32(0),
                latin1("mif1"),
                latin1("heic"),
                be32(8 + 4 + MAKE.length),
                latin1("meta"),
                latin1("Exif$MAKE"),
            )
        val TIFF: ByteArray = concat(bytes(0x49, 0x49, 0x2A, 0x00, 8, 0, 0, 0), latin1("Exif GPS $MAKE"))

        /** (name, declared MIME, bytes) of misnamed pictures the strip cannot clean. */
        val MISNAMED: List<Triple<String, String, ByteArray>> =
            listOf(
                Triple("HEIC declared as a PDF", "application/pdf", HEIC),
                Triple("TIFF declared as text", "text/plain", TIFF),
            )

        val JPEG: ByteArray = concat(SOI, JFIF_APP0, exifApp1(orientation = 1, make = MAKE), BASELINE_BODY, EOI)
        val PNG: ByteArray =
            concat(
                PNG_SIGNATURE,
                IHDR,
                pngChunk("eXIf", concat(latin1("MM"), bytes(0, 42, 0, 0, 0, 8), latin1(MAKE))),
                IDAT,
                IEND,
            )

        /** (name, declared MIME, bytes, the type it must leave as). */
        val RETYPED: List<Pair<Triple<String, String, ByteArray>, ZFILEType>> =
            listOf(
                Triple("JPEG declared as a PDF", "application/pdf", JPEG) to ZFILEType.JPEG,
                Triple("PNG declared as text", "text/plain", PNG) to ZFILEType.PNG,
            )

        /** (name, declared MIME, bytes) of declared pictures whose strip refuses them. */
        val MALFORMED: List<Triple<String, String, ByteArray>> =
            listOf(
                Triple("JPEG cut inside the scan", "image/jpeg", JPEG.copyOf(JPEG.size - 2)),
                Triple("WebP stray bytes", "image/webp", webp(VP8, riffChunk("EXIF", latin1(MAKE)), bytes(1, 2, 3))),
                Triple("declared PNG that is no image", "image/png", latin1("$MAKE not a picture")),
            )

        val SECOND_PDF: ByteArray = latin1("%PDF-1.4 ZC2674 second synthetic file ".repeat(40))
    }

    private val notCleaned: String by lazy { ChatResourceText.english(R.string.chat_file_picture_not_cleaned) }

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(main)
        AutoSpendVm.resetProcessState()
        AutoSpendVm.setHistoryRead(true)
        FirstMessagePlanChat.resetOwedKexState()
        savedOwnHistoryRead = SeedDerivedE2EKeyProvider.processOwnHistoryRead.get()
        SeedDerivedE2EKeyProvider.processOwnHistoryRead.set(true)
        NostrChatBridge.unregisterChatNotifier()
        NostrChatBridge.registerPublisher { text, to ->
            publishes += text to to
            NostrChatBridge.PublishResult(1, "synthetic-zc2673-${publishes.size}")
        }
    }

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        SeedDerivedE2EKeyProvider.processOwnHistoryRead.set(savedOwnHistoryRead)
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        FirstMessagePlanChat.resetOwedKexState()
    }

    // ------------------------------------------------------------------ 1: misnamed HEIC/TIFF (RED at 902f5805e)

    @Test
    fun `a HEIC or TIFF picture declared as a PDF or text is not kept, uploaded or paid in a Shielded chat`() =
        runBlocking {
            MISNAMED.forEachIndexed { i, (name, mime, raw) ->
                val h = Harness(10 + i, shielded = true)
                val vm = h.viewModel()
                h.pickFile(vm, mime, raw)
                h.awaitSettled(vm)
                assertRefusedCleanly(h, vm, "Shielded $name")
            }
        }

    @Test
    fun `a HEIC or TIFF picture declared as a PDF or text is not uploaded or published over the free relay route`() =
        runBlocking {
            MISNAMED.forEachIndexed { i, (name, mime, raw) ->
                val h = Harness(20 + i, shielded = false)
                val vm = h.viewModel()
                h.pickFile(vm, mime, raw)
                h.awaitSettled(vm)
                assertRefusedCleanly(h, vm, "free $name")
            }
        }

    // ------------------------------------------------------------------ 2: the retyped type (pin)

    @Test
    fun `a JPEG declared as a PDF and a PNG declared as text are kept for Retry typed as the picture in a Shielded chat`() =
        runBlocking {
            RETYPED.forEachIndexed { i, (case, want) ->
                val (name, mime, raw) = case
                val h = Harness(30 + i, shielded = true)
                val vm = h.viewModel()
                h.pickFile(vm, mime, raw)
                h.awaitSettled(vm)
                val state = HandshakeHarness.sendMessageState(vm)
                assertEquals(QUESTION, state.javaClass.simpleName, "Shielded $name: no price question, state $state")
                val (_, entry) = h.retryCopies().singleOrNull() ?: fail("Shielded $name: not exactly one retry copy")
                assertEquals(want.code, entry.typeCode, "Shielded $name: the ZFILE type is not ${want.name}")
            }
        }

    @Test
    fun `a JPEG declared as a PDF and a PNG declared as text are sent free with a ZATT typed as the picture`() =
        runBlocking {
            RETYPED.forEachIndexed { i, (case, want) ->
                val (name, mime, raw) = case
                val h = Harness(40 + i, shielded = false)
                val vm = h.viewModel()
                h.pickFile(vm, mime, raw)
                h.awaitSettled(vm)
                val zatt = h.sent().filter { it.first.startsWith("ZATT|") }.singleOrNull() ?: fail("free $name: not one ZATT")
                val parsed = B1cPlanned.parse(zatt.first) ?: fail("free $name: the ZATT does not parse")
                assertEquals(want, B1cPlanned.prop(parsed, "type"), "free $name: the ZATT type is not ${want.name}")
            }
        }

    // ------------------------------------------------------------------ 3: the refusal (pin)

    @Test
    fun `a declared picture the strip refuses shows the not-cleaned text, leaves no bubble and frees the slot in a Shielded chat`() =
        runBlocking {
            MALFORMED.forEachIndexed { i, (name, mime, raw) ->
                assertNull(ImageMetadataStrip.strip(raw), "fixture sanity: strip must refuse $name")
                val h = Harness(50 + i, shielded = true)
                val vm = h.viewModel()
                h.pickFile(vm, mime, raw)
                h.awaitSettled(vm)
                assertRefusedCleanly(h, vm, "Shielded $name")

                h.pickFile(vm, "application/pdf", SECOND_PDF)
                h.awaitSettled(vm)
                val state = HandshakeHarness.sendMessageState(vm)
                assertEquals(QUESTION, state.javaClass.simpleName, "Shielded $name: a second pick was not accepted, state $state")
                assertEquals(1, h.retryCopies().size, "Shielded $name: the second pick was not kept for Retry")
            }
        }

    @Test
    fun `a declared picture the strip refuses shows the not-cleaned text, leaves no bubble and frees the slot on the free route`() =
        runBlocking {
            MALFORMED.forEachIndexed { i, (name, mime, raw) ->
                val h = Harness(60 + i, shielded = false)
                val vm = h.viewModel()
                h.pickFile(vm, mime, raw)
                h.awaitSettled(vm)
                assertRefusedCleanly(h, vm, "free $name")

                h.pickFile(vm, "application/pdf", SECOND_PDF)
                h.awaitSettled(vm)
                val zatts = h.sent().filter { it.first.startsWith("ZATT|") }
                assertEquals(1, zatts.size, "free $name: a second pick was not sent (state ${HandshakeHarness.sendMessageState(vm)})")
            }
        }

    private fun assertRefusedCleanly(
        h: Harness,
        vm: ChatViewModel,
        name: String,
    ) {
        val state = HandshakeHarness.sendMessageState(vm)
        assertTrue(state is SendMessageState.Error, "$name: no error state, state $state")
        assertEquals(notCleaned, state.message, "$name: not the picture-not-cleaned text")
        assertEquals(emptyList(), h.retryCopies(), "$name: a ciphertext was kept")
        assertEquals(emptyList(), h.servers.puts().map { it.host }, "$name: something was uploaded")
        assertEquals(0, h.proposals(), "$name: something was proposed on-chain")
        assertEquals(emptyList(), h.sent().map { it.first.take(12) }, "$name: something was published")
        assertEquals(emptyList(), h.pending.value.map { it.id }, "$name: a bubble was left in pendingMessages")
        assertNull(h.tracker.progress.value, "$name: the upload slot is still held")
    }

    // ------------------------------------------------------------------ harness

    private object EnglishNoteCopy : ChatNoteCopy {
        override fun get(
            id: Int,
            vararg args: Any,
        ): String {
            val text = ChatResourceText.english(id)
            return if (args.isEmpty()) text else String.format(text, *args)
        }
    }

    /** [shielded]: a VAULT chat with the keys held; otherwise an Open chat with a bound 2.13 contact and no key. */
    private inner class Harness(
        n: Int,
        private val shielded: Boolean,
    ) {
        val peer: String = SyntheticUnifiedAddress.mainnet(26_730 + n)
        private val boundKey: String = relayKey(26_730 + n)
        private val base =
            PaidChatFixture(peer, if (shielded) ConversationMode.VAULT else ConversationMode.OPEN, haveOurKey = shielded)
        val servers = FakeServers()
        val tracker = UploadProgressTracker()
        val pending = MutableStateFlow(emptyList<ChatMessage>())

        init {
            // Each case loop builds a new harness: the relays start empty for it.
            publishes.clear()
        }

        private val cache: File = Files.createTempDirectory("zc2673-cache").toFile().apply { deleteOnExit() }
        private val context: Context =
            object : ContextWrapper(null) {
                override fun getCacheDir(): File = cache
            }

        private val proxy: ZchatPreferences =
            Proxy.newProxyInstance(
                ZchatPreferences::class.java.classLoader,
                arrayOf(ZchatPreferences::class.java),
            ) { _, method, args ->
                val forPeer = args?.getOrNull(0) == peer
                when {
                    method.name == "getPeerNostrPubkey" && forPeer -> boundKey
                    method.name == "findPeerByNostrPubkey" -> if (args?.getOrNull(0) == boundKey) peer else null
                    method.name in setOf("getPeerIronwoodCap", "getPeerZattCap") && forPeer ->
                        if (shielded) null else ZchatPreferences.PeerIronwoodCap(capIronwood = true, atSec = 1_790_000_000L)
                    shielded && method.name == "needsConversationInit" -> false
                    shielded && method.name == "getOrCreateConversationIdForMessage" -> PaidChatFixture.CONV_ID to false
                    shielded && (method.name == "ownConversationId" || method.name == "ownConversationIdForStart") ->
                        PaidChatFixture.CONV_ID
                    shielded && method.name == "isKexOwed" -> false
                    shielded && method.name == "getKexOwedPeers" -> HashSet<String>()
                    shielded && method.name == "setKexOwed" -> true
                    shielded && method.name == "getKexOwedAccount" -> null
                    else ->
                        try {
                            method.invoke(base.proxy, *(args ?: emptyArray()))
                        } catch (e: InvocationTargetException) {
                            throw e.targetException
                        }
                }
            } as ZchatPreferences

        suspend fun viewModel(): ChatViewModel {
            val vm = HandshakeHarness.chatViewModelWith(proxy, base.seam).also(AutoSpendVm::wireBootstrapFields)
            val processors = ConcurrentHashMap<String, E2EMessageProcessor>()
            if (shielded) {
                processors["$peer:${PaidChatFixture.CONV_ID}"] =
                    E2EMessageProcessor(ByteArray(32) { 7 }, PaidChatFixture.CONV_ID, true, InMemoryRatchetStateStore())
            }
            AutoSpendVm.setField(vm, "messageProcessors", processors)
            AutoSpendVm.setField(vm, "decryptedTextCache", ConcurrentHashMap<String, String>())
            AutoSpendVm.setField(vm, "pendingMessages", pending)
            AutoSpendVm.setField(vm, "messageQueue", mutableListOf<Any?>())
            AutoSpendVm.setField(vm, "_chatListState", MutableStateFlow<ChatListState>(ChatListState.Loading))
            AutoSpendVm.setField(vm, "_showCostDisclaimer", MutableStateFlow(false))
            AutoSpendVm.setField(vm, "_blockHeight", MutableStateFlow<Long?>(null))
            AutoSpendVm.setField(vm, "fileHttpClientProvider", servers.provider)
            AutoSpendVm.setField(vm, "uploadProgressTracker", tracker)
            AutoSpendVm.setField(vm, "noteCopy", EnglishNoteCopy)
            AutoSpendVm.setField(vm, "hiddenMessages", MutableStateFlow(emptySet<String>()))
            AutoSpendVm.setField(vm, "addressCache", NoOpAddressCache.proxy)
            AutoSpendVm.setField(vm, "replyRefSentinel", '\u0001')
            AutoSpendVm.setField(vm, "replyRefPrefix", "\u0001RPL:")
            AutoSpendVm.setField(vm, "replyPreviewSep", '\u001f')
            AutoSpendVm.setField(vm, "_restoredTypedText", MutableStateFlow<Any?>(null))
            return vm
        }

        fun proposals(): Int = base.seam.proposalRequests.get()

        /** What went over the relays as (text, recipient key), apart from a profile photo. */
        fun sent(): List<Pair<String, String>> = synchronized(publishes) { publishes.filterNot { it.first.startsWith("ZPROF") } }

        /** Every retry copy kept in the cache (ciphertext and fields). */
        fun retryCopies(): List<Pair<ByteArray, AttachmentRetryStore.Entry>> {
            val dir = File(cache, AttachmentRetryStore.DIR_NAME)
            val store = AttachmentRetryStore(dir)
            return dir
                .listFiles()
                .orEmpty()
                .filter { it.name.endsWith(".blob") }
                .mapNotNull { store.get(it.name.removeSuffix(".blob")) }
        }

        fun pickFile(
            vm: ChatViewModel,
            mime: String,
            bytes: ByteArray,
        ) {
            val open: () -> InputStream? = { bytes.inputStream() }
            val method =
                ChatViewModel::class.java.getDeclaredMethod(
                    "handlePickedFile",
                    String::class.java,
                    Context::class.java,
                    String::class.java,
                    java.lang.Long.TYPE,
                    Function0::class.java,
                )
            method.isAccessible = true
            try {
                method.invoke(vm, peer, context, mime, bytes.size.toLong(), open)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }

        /** Runs the view model until nothing is left to run, or the price question is on screen. */
        suspend fun awaitSettled(vm: ChatViewModel) {
            val deadline = System.currentTimeMillis() + 20_000
            while (true) {
                main.scheduler.advanceTimeBy(100L)
                main.scheduler.runCurrent()
                val shown = HandshakeHarness.sendMessageState(vm).javaClass.simpleName
                if (shown == QUESTION) return
                if (vm.viewModelScope.coroutineContext.job.children
                        .none { it.isActive }
                ) {
                    break
                }
                if (System.currentTimeMillis() > deadline) fail("the view model did not settle (state $shown)")
                delay(5)
            }
            HandshakeHarness.awaitIdle(vm)
        }
    }

    /** Offline upload servers: nostr.download stores every PUT, other hosts are unreachable. */
    private class FakeServers {
        class Put(
            val host: String,
            val sha256: String,
            val body: ByteArray,
        )

        private val puts: MutableList<Put> = Collections.synchronizedList(mutableListOf())
        private val stored: MutableList<Put> = Collections.synchronizedList(mutableListOf())

        fun puts(): List<Put> = synchronized(puts) { puts.toList() }

        fun stored(): List<Put> = synchronized(stored) { stored.toList() }

        private val interceptor =
            Interceptor { chain ->
                val request = chain.request()
                val host = request.url.host
                val body = Buffer().also { request.body?.writeTo(it) }.readByteArray()
                val sha = MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
                val put = Put(host, sha, body)
                if (request.method == "PUT") puts += put
                if (host != ACCEPTING_HOST || request.method != "PUT") throw java.net.UnknownHostException(host)
                stored += put
                Response
                    .Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(201)
                    .message("Created")
                    .body(
                        """{"url":"https://$host/$sha","sha256":"$sha","size":${body.size},"type":"application/octet-stream"}"""
                            .toResponseBody("application/json".toMediaType()),
                    ).build()
            }

        val provider =
            object : HttpClientProvider {
                override suspend fun create(): HttpClient = HttpClient(OkHttp) { engine { addInterceptor(interceptor) } }
            }
    }
}
