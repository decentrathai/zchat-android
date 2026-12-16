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
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.bytes
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.concat
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.latin1
import co.electriccoin.zcash.ui.screen.chat.filesharing.UploadProgressTracker
import co.electriccoin.zcash.ui.screen.chat.model.ChatListState
import co.electriccoin.zcash.ui.screen.chat.model.ChatMessage
import co.electriccoin.zcash.ui.screen.chat.model.ChatNoteCopy
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.SendMessageState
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
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2658 round 3 (GPT review fs2 of 39b9354aa, decisions 1, 2 and 4), through the real ChatViewModel file handler.
 *
 * At 39b9354aa every refusal of a file picked with File shows R.string.chat_file_picture_not_cleaned ("This picture
 * could not be cleaned ... Try sending it with Send Image."), also for a ZIP, PDF, GIF or M4A whose bytes are not that
 * format, which is no picture at all. And a camera raw or other binary labelled text/plain is uploaded raw.
 *
 * Wanted:
 * 1. A non-picture refusal (a ZIP/PDF/GIF/M4A that is not one, binary labelled text) shows its own text, the English
 *    chat_file_not_its_type, not the picture text; nothing is kept, uploaded, proposed or published, no bubble is left,
 *    the upload slot is free.
 * 2. Pin: a picture refusal keeps chat_file_picture_not_cleaned, also for a HEIC whose `ftyp` box uses the 64-bit size
 *    and is declared as a PDF or as text (decision 2: the 64-bit size is read, so it is seen as a picture).
 *
 * Same harness as PickedFileRetypeAndRefusalTest over [PaidChatFixture]; every address, key and byte is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PickedFileNotItsTypeRefusalTest {
    private val sendScopes = SendHarnessScopes()
    private val main = UnconfinedTestDispatcher()
    private val publishes: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())
    private var savedOwnHistoryRead = false

    private companion object {
        const val ACCEPTING_HOST = "nostr.download"
        const val QUESTION = "NeedsPaidActionConfirmation"
        const val MAKE = "ZC2658r3SyntheticMake"

        fun be32(v: Int): ByteArray = bytes(v ushr 24 and 0xFF, v ushr 16 and 0xFF, v ushr 8 and 0xFF, v and 0xFF)

        val NOT_A_FILE: ByteArray = latin1("ZC2658 r3 plain words, $MAKE, no format magic here.\n")

        /** A Panasonic RW2 raw: `II 55 00`, then Exif-looking camera and GPS text. */
        val RW2: ByteArray = concat(bytes(0x49, 0x49, 0x55, 0x00, 0x18, 0, 0, 0), ByteArray(16), latin1("Exif GPS $MAKE"))

        /** A HEIC whose `ftyp` box uses the 64-bit size form (size 1, then an 8-byte largesize). */
        val HEIC64: ByteArray =
            concat(
                be32(1),
                latin1("ftyp"),
                be32(0),
                be32(32),
                latin1("heic"),
                be32(0),
                latin1("mif1"),
                latin1("heic"),
                be32(8 + 4 + MAKE.length),
                latin1("meta"),
                latin1("Exif$MAKE"),
            )

        /** (name, declared MIME, bytes) of files that are not the type they say and no picture either. */
        val NOT_ITS_TYPE: List<Triple<String, String, ByteArray>> =
            listOf(
                Triple("text declared as a ZIP", "application/zip", NOT_A_FILE),
                Triple("text declared as a PDF", "application/pdf", NOT_A_FILE),
                Triple("text declared as a GIF", "image/gif", NOT_A_FILE),
                Triple("text declared as M4A audio", "audio/mp4", NOT_A_FILE),
                Triple("a camera raw (RW2) declared as text", "text/plain", RW2),
                Triple("invalid UTF-8 declared as text", "text/plain", concat(latin1("notes "), bytes(0xC3, 0x28, 0xFF), latin1(MAKE))),
            )

        /** (name, declared MIME, bytes) of pictures the strip cannot clean: these keep the picture text. */
        val PICTURES: List<Triple<String, String, ByteArray>> =
            listOf(
                Triple("a 64-bit-size HEIC declared as a PDF", "application/pdf", HEIC64),
                Triple("a 64-bit-size HEIC declared as text", "text/plain", HEIC64),
            )

        val SECOND_PDF: ByteArray = latin1("%PDF-1.4 ZC2658 r3 second synthetic file ".repeat(40))
    }

    private val notCleaned: String by lazy { ChatResourceText.english(R.string.chat_file_picture_not_cleaned) }

    /** The English chat_file_not_its_type, or null while the build has no such string. */
    private val notItsType: String? by lazy { ChatResourceText.strings("values")["chat_file_not_its_type"] }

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
            NostrChatBridge.PublishResult(1, "synthetic-zc2658r3-${publishes.size}")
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

    // ------------------------------------------------------------------ 1: non-picture refusal text (RED at 39b9354aa)

    @Test
    fun `a file that is not its declared type is refused with its own text, not the picture text, in a Shielded chat`() =
        runBlocking {
            NOT_ITS_TYPE.forEachIndexed { i, (name, mime, raw) ->
                val h = Harness(10 + i, shielded = true)
                val vm = h.viewModel()
                h.pickFile(vm, mime, raw)
                h.awaitSettled(vm)
                assertRefusedCleanly(h, vm, "Shielded $name", notItsType)
                assertSecondPickAccepted(h, vm, shielded = true, name = "Shielded $name")
            }
        }

    @Test
    fun `a file that is not its declared type is refused with its own text, not the picture text, on the free route`() =
        runBlocking {
            NOT_ITS_TYPE.forEachIndexed { i, (name, mime, raw) ->
                val h = Harness(30 + i, shielded = false)
                val vm = h.viewModel()
                h.pickFile(vm, mime, raw)
                h.awaitSettled(vm)
                assertRefusedCleanly(h, vm, "free $name", notItsType)
                assertSecondPickAccepted(h, vm, shielded = false, name = "free $name")
            }
        }

    // ------------------------------------------------------------------ 2: a picture refusal keeps the picture text

    @Test
    fun `a 64-bit-size HEIC declared as a PDF or text is refused with the picture text on both routes`() =
        runBlocking {
            PICTURES.forEachIndexed { i, (name, mime, raw) ->
                for (shielded in listOf(true, false)) {
                    val h = Harness(50 + 2 * i + (if (shielded) 0 else 1), shielded = shielded)
                    val vm = h.viewModel()
                    h.pickFile(vm, mime, raw)
                    h.awaitSettled(vm)
                    assertRefusedCleanly(h, vm, "${if (shielded) "Shielded" else "free"} $name", notCleaned)
                }
            }
        }

    private fun assertRefusedCleanly(
        h: Harness,
        vm: ChatViewModel,
        name: String,
        want: String?,
    ) {
        val state = HandshakeHarness.sendMessageState(vm)
        assertTrue(state is SendMessageState.Error, "$name: no error state, state $state")
        if (want != notCleaned) {
            assertNotEquals(notCleaned, state.message, "$name: a file that is no picture shows the picture-not-cleaned text")
        }
        assertEquals(want, state.message, "$name: not the expected refusal text")
        assertEquals(emptyList(), h.retryCopies(), "$name: a ciphertext was kept")
        assertEquals(emptyList(), h.servers.puts().map { it.host }, "$name: something was uploaded")
        assertEquals(0, h.proposals(), "$name: something was proposed on-chain")
        assertEquals(emptyList(), h.sent().map { it.first.take(12) }, "$name: something was published")
        assertEquals(emptyList(), h.pending.value.map { it.id }, "$name: a bubble was left in pendingMessages")
        assertNull(h.tracker.progress.value, "$name: the upload slot is still held")
    }

    private suspend fun assertSecondPickAccepted(
        h: Harness,
        vm: ChatViewModel,
        shielded: Boolean,
        name: String,
    ) {
        h.pickFile(vm, "application/pdf", SECOND_PDF)
        h.awaitSettled(vm)
        if (shielded) {
            val state = HandshakeHarness.sendMessageState(vm)
            assertEquals(QUESTION, state.javaClass.simpleName, "$name: a second pick was not accepted, state $state")
            assertEquals(1, h.retryCopies().size, "$name: the second pick was not kept for Retry")
        } else {
            val zatts = h.sent().filter { it.first.startsWith("ZATT|") }
            assertEquals(1, zatts.size, "$name: a second pick was not sent (state ${HandshakeHarness.sendMessageState(vm)})")
        }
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
        val peer: String = SyntheticUnifiedAddress.mainnet(26_880 + n)
        private val boundKey: String = relayKey(26_880 + n)
        private val base =
            PaidChatFixture(peer, if (shielded) ConversationMode.VAULT else ConversationMode.OPEN, haveOurKey = shielded)
        val servers = FakeServers()
        val tracker = UploadProgressTracker()
        val pending = MutableStateFlow(emptyList<ChatMessage>())

        init {
            // Each case loop builds a new harness: the relays start empty for it.
            publishes.clear()
        }

        private val cache: File = Files.createTempDirectory("zc2658r3-cache").toFile().apply { deleteOnExit() }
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
