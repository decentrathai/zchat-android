package co.electriccoin.zcash.ui.screen.chat.viewmodel

import android.content.Context
import android.content.ContextWrapper
import androidx.lifecycle.viewModelScope
import co.electriccoin.zcash.ui.common.provider.HttpClientProvider
import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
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
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.VP8X_EXIF
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.VP8X_XMP
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.bytes
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.concat
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.exifApp1
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.latin1
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.pngChunk
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.riffChunk
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.seg
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.vp8x
import co.electriccoin.zcash.ui.screen.chat.filesharing.StripFixtures.webp
import co.electriccoin.zcash.ui.screen.chat.filesharing.UploadProgressTracker
import co.electriccoin.zcash.ui.screen.chat.model.B1cPlanned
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
import java.util.Base64
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-2658 (owner decision W-240, 23 Nov 2026: "Yes, strip them").
 *
 * At 2cd4cef79 a picture sent with the chat "File" button (ChatViewModel.handlePickedFile) is read and encrypted byte for
 * byte, so its Exif GPS, camera make/model and XMP leave the phone, while a photo sent with the photo button goes through
 * ImageMetadataStrip.strip (ZC-2602/2661/2662).
 *
 * Wanted:
 * 1. Bytes that are JPEG, PNG or WebP by their magic (whatever MIME the provider declared): the plaintext that is
 *    encrypted and uploaded equals ImageMetadataStrip.strip(raw), on the Shielded route (keepAndSendAttachment: the
 *    retry copy and the uploaded blob) and on the free NOSTR_ZATT route (the uploaded blob opened with the ZATT's key).
 * 2. A declared JPEG/PNG/WebP whose strip returns null: nothing is uploaded, kept, proposed or published, an error
 *    state is shown; the original bytes never leave (fail closed).
 * 3. Guard (passes before and after): GIF, PDF, ZIP and TXT go out byte for byte.
 *
 * Real ChatViewModel file handler over [PaidChatFixture]; upload servers answered offline by an OkHttp interceptor;
 * relays by a recording publisher. Every address, key, byte and "metadata" value is synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PickedFileImageLosesMetadataTest {
    private val sendScopes = SendHarnessScopes()
    private val main = UnconfinedTestDispatcher()
    private val publishes: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())
    private var savedOwnHistoryRead = false

    private companion object {
        const val ACCEPTING_HOST = "nostr.download"
        const val QUESTION = "NeedsPaidActionConfirmation"
        const val MAKE = "ZC2658SyntheticMake"
        const val XMP = "ZC2658SyntheticXmp"
        const val MARKER = "ZC2658-synthetic-marker"

        val JPEG: ByteArray =
            concat(
                SOI,
                JFIF_APP0,
                exifApp1(orientation = 1, make = MAKE),
                seg(0xE1, latin1("http://ns.adobe.com/xap/1.0/\u0000<x:xmpmeta>$XMP</x:xmpmeta>")),
                BASELINE_BODY,
                EOI,
            )
        val PNG: ByteArray =
            concat(
                PNG_SIGNATURE,
                IHDR,
                pngChunk("eXIf", concat(latin1("MM"), bytes(0, 42, 0, 0, 0, 8), latin1(MAKE))),
                pngChunk("iTXt", latin1("XML:com.adobe.xmp\u0000\u0000\u0000\u0000\u0000$XMP")),
                IDAT,
                IEND,
            )
        val WEBP: ByteArray =
            webp(
                vp8x(VP8X_EXIF or VP8X_XMP),
                VP8,
                riffChunk("EXIF", concat(latin1("II"), bytes(42, 0, 8, 0, 0, 0), latin1(MAKE + "!"))),
                riffChunk("XMP ", latin1("<x:xmpmeta>$XMP</x:xmpmeta>")),
            )

        /** (name, declared MIME, bytes) of pictures that must leave stripped. */
        val PICTURES: List<Triple<String, String, ByteArray>> =
            listOf(
                Triple("JPEG", "image/jpeg", JPEG),
                Triple("PNG", "image/png", PNG),
                Triple("WebP", "image/webp", WEBP),
                Triple("JPEG declared as a PDF", "application/pdf", JPEG),
                Triple("PNG declared as text", "text/plain", PNG),
            )

        /** (name, declared MIME, bytes) of pictures whose strip refuses them. */
        val MALFORMED: List<Triple<String, String, ByteArray>> =
            listOf(
                Triple("JPEG cut inside the scan", "image/jpeg", JPEG.copyOf(JPEG.size - 2)),
                Triple("PNG without IEND", "image/png", concat(PNG_SIGNATURE, IHDR, pngChunk("tEXt", latin1(MAKE)), IDAT)),
                Triple("WebP stray bytes", "image/webp", webp(VP8, riffChunk("EXIF", latin1(MAKE)), bytes(1, 2, 3))),
                Triple("declared JPEG that is no image", "image/jpeg", latin1("$MAKE not a picture $MARKER")),
            )

        val GIF: ByteArray = concat(latin1("GIF89a"), bytes(16, 0, 12, 0, 0, 0, 0), latin1("Exif $MAKE $MARKER"), bytes(0x3B))

        /** (name, declared MIME, bytes) of files that go out unchanged. */
        val UNCHANGED: List<Triple<String, String, ByteArray>> =
            listOf(
                Triple("GIF", "image/gif", GIF),
                Triple("PDF", "application/pdf", latin1("%PDF-1.4 $MAKE $MARKER ".repeat(40))),
                Triple("ZIP", "application/zip", concat(bytes(0x50, 0x4B, 0x03, 0x04), latin1("Exif $MAKE $MARKER ".repeat(20)))),
                Triple("TXT", "text/plain", latin1("Exif GPS $MAKE $MARKER\n".repeat(40))),
            )
    }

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
            NostrChatBridge.PublishResult(1, "synthetic-zc2658-${publishes.size}")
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

    // ------------------------------------------------------------------ 1: pictures leave stripped (RED at 2cd4cef79)

    @Test
    fun `a picture sent with File in a Shielded chat is kept and uploaded without its GPS, camera and XMP data`() =
        runBlocking {
            PICTURES.forEachIndexed { i, (name, mime, raw) ->
                val stripped = fixtureStripped(name, raw)
                val sent = shieldedSend(10 + i, mime, raw, pay = true)
                assertNoMetadata(name, sent)
                assertContentEquals(stripped, sent, "Shielded $name ($mime): the uploaded plaintext is not strip(raw)")
            }
        }

    @Test
    fun `a picture sent with File over the free relay route is uploaded without its GPS, camera and XMP data`() =
        runBlocking {
            PICTURES.forEachIndexed { i, (name, mime, raw) ->
                val stripped = fixtureStripped(name, raw)
                val sent = freeSend(30 + i, mime, raw)
                assertNoMetadata(name, sent)
                assertContentEquals(stripped, sent, "free $name ($mime): the uploaded plaintext is not strip(raw)")
            }
        }

    // ------------------------------------------------------------------ 2: fail closed (RED at 2cd4cef79)

    @Test
    fun `a declared picture the strip refuses is neither kept nor uploaded nor paid in a Shielded chat, and an error shows`() =
        runBlocking {
            MALFORMED.forEachIndexed { i, (name, mime, raw) ->
                assertNull(ImageMetadataStrip.strip(raw), "fixture sanity: strip must refuse $name")
                val h = Harness(50 + i, shielded = true)
                val vm = h.viewModel()
                h.pickFile(vm, mime, raw)
                h.awaitSettled(vm)

                val state = HandshakeHarness.sendMessageState(vm)
                assertTrue(state is SendMessageState.Error, "Shielded $name ($mime): no error state, state $state")
                assertEquals(emptyList(), h.retryCopies(), "Shielded $name ($mime): a ciphertext of the original was kept")
                assertEquals(emptyList(), h.servers.puts().map { it.host }, "Shielded $name ($mime): something was uploaded")
                assertEquals(0, h.proposals(), "Shielded $name ($mime): something was proposed on-chain")
                assertEquals(emptyList(), h.sent().map { it.first.take(12) }, "Shielded $name ($mime): something was published")
            }
        }

    @Test
    fun `a declared picture the strip refuses is not uploaded or published over the free relay route, and an error shows`() =
        runBlocking {
            MALFORMED.forEachIndexed { i, (name, mime, raw) ->
                val h = Harness(70 + i, shielded = false)
                val vm = h.viewModel()
                h.pickFile(vm, mime, raw)
                h.awaitSettled(vm)

                val state = HandshakeHarness.sendMessageState(vm)
                assertTrue(state is SendMessageState.Error, "free $name ($mime): no error state, state $state")
                assertEquals(emptyList(), h.servers.puts().map { it.host }, "free $name ($mime): something was uploaded")
                assertEquals(emptyList(), h.sent().map { it.first.take(12) }, "free $name ($mime): something was published")
                assertEquals(0, h.proposals(), "free $name ($mime): something was proposed on-chain")
            }
        }

    // ------------------------------------------------------------------ 3: guards (pass before and after)

    @Test
    fun `guard - GIF, PDF, ZIP and TXT sent with File in a Shielded chat go out byte for byte`() =
        runBlocking {
            UNCHANGED.forEachIndexed { i, (name, mime, raw) ->
                assertContentEquals(raw, shieldedSend(90 + i, mime, raw, pay = i == 0), "Shielded $name changed")
            }
        }

    @Test
    fun `guard - GIF, PDF, ZIP and TXT sent with File over the free relay route go out byte for byte`() =
        runBlocking {
            UNCHANGED.forEachIndexed { i, (name, mime, raw) ->
                assertContentEquals(raw, freeSend(110 + i, mime, raw), "free $name changed")
            }
        }

    // ------------------------------------------------------------------ routes

    private fun fixtureStripped(
        name: String,
        raw: ByteArray,
    ): ByteArray {
        val stripped = assertNotNull(ImageMetadataStrip.strip(raw), "fixture sanity: strip refused the $name")
        assertFalse(stripped.contentEquals(raw), "fixture sanity: the $name carries nothing to strip")
        assertNoMetadata("fixture sanity: strip($name)", stripped)
        return stripped
    }

    private fun assertNoMetadata(
        name: String,
        plaintext: ByteArray,
    ) {
        val text = String(plaintext, Charsets.ISO_8859_1)
        assertFalse(text.contains(MAKE), "$name: the camera make left the phone")
        assertFalse(text.contains(XMP), "$name: the XMP left the phone")
    }

    /**
     * A Shielded chat: the file is read, encrypted and kept for Retry before the exact price question. Returns the
     * plaintext of that retry copy (opened with the shared key); with [pay], answers Pay and checks the uploaded blob is
     * that same ciphertext.
     */
    private suspend fun shieldedSend(
        n: Int,
        mime: String,
        raw: ByteArray,
        pay: Boolean,
    ): ByteArray {
        val h = Harness(n, shielded = true)
        val vm = h.viewModel()
        h.pickFile(vm, mime, raw)
        h.awaitSettled(vm)
        val state = HandshakeHarness.sendMessageState(vm)
        assertEquals(QUESTION, state.javaClass.simpleName, "Shielded $mime: no price question, state $state")
        val (blob, entry) = h.retryCopies().singleOrNull() ?: fail("Shielded $mime: not exactly one retry copy: ${h.retryCopies()}")
        val shared = vm.getE2ESharedKey(h.peer) ?: fail("fixture sanity: no shared key")
        val fileKey = E2EEncryption.unwrapFileKey(Base64.getDecoder().decode(entry.wrappedKeyB64), shared)
        val plaintext = E2EEncryption.decryptFile(blob, fileKey)
        if (pay) {
            vm.confirmPaidAction()
            h.awaitSettled(vm)
            val put = h.servers.stored().singleOrNull() ?: fail("Shielded $mime: not uploaded exactly once: ${h.servers.puts()}")
            assertContentEquals(blob, put.body, "Shielded $mime: the uploaded blob is not the kept ciphertext")
            assertEquals(1, h.proposals(), "Shielded $mime: the link was not sent on-chain once")
        }
        return plaintext
    }

    /** An Open chat with a bound 2.13 contact and no shared key: the free ZATT route. Returns the uploaded plaintext. */
    private suspend fun freeSend(
        n: Int,
        mime: String,
        raw: ByteArray,
    ): ByteArray {
        val h = Harness(n, shielded = false)
        val vm = h.viewModel()
        h.pickFile(vm, mime, raw)
        h.awaitSettled(vm)
        assertEquals(0, h.proposals(), "free $mime: the free path made a proposal")
        val zatts = h.sent().filter { it.first.startsWith("ZATT|") }
        val zatt = zatts.singleOrNull() ?: fail("free $mime: not one ZATT: ${zatts.map { it.first.take(12) }}")
        val put = h.servers.stored().lastOrNull() ?: fail("free $mime: not uploaded")
        val parsed = assertNotNull(B1cPlanned.parse(zatt.first), "free $mime: the ZATT does not parse")
        assertEquals(put.sha256.take(32), B1cPlanned.prop(parsed, "hash"), "free $mime: the ZATT names another blob")
        return E2EEncryption.decryptFile(put.body, B1cPlanned.prop(parsed, "fileKey") as ByteArray)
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
        val peer: String = SyntheticUnifiedAddress.mainnet(26_580 + n)
        private val boundKey: String = relayKey(26_580 + n)
        private val base =
            PaidChatFixture(peer, if (shielded) ConversationMode.VAULT else ConversationMode.OPEN, haveOurKey = shielded)
        val servers = FakeServers()

        init {
            // Each case loop builds a new harness: the relays start empty for it.
            publishes.clear()
        }

        private val cache: File = Files.createTempDirectory("zc2658-cache").toFile().apply { deleteOnExit() }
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
            AutoSpendVm.setField(vm, "pendingMessages", MutableStateFlow(emptyList<ChatMessage>()))
            AutoSpendVm.setField(vm, "messageQueue", mutableListOf<Any?>())
            AutoSpendVm.setField(vm, "_chatListState", MutableStateFlow<ChatListState>(ChatListState.Loading))
            AutoSpendVm.setField(vm, "_showCostDisclaimer", MutableStateFlow(false))
            AutoSpendVm.setField(vm, "_blockHeight", MutableStateFlow<Long?>(null))
            AutoSpendVm.setField(vm, "fileHttpClientProvider", servers.provider)
            AutoSpendVm.setField(vm, "uploadProgressTracker", UploadProgressTracker())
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
