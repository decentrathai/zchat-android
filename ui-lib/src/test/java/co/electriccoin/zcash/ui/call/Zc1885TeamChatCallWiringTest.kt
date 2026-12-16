package co.electriccoin.zcash.ui.call

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ZC-1885 / ZC-1886 (Fable and GPT reviews of ZC-1883): the chat screen, startCall and the receive gate use the same
 * alias-aware Team rule ([TeamCallBlock.isTeamPeer]). Compose and the call manager cannot run on the JVM, so this reads
 * the sources, as CallSignalsBeforeTheRingAreKeptWiringTest does.
 *
 * - ChatViewModel.withLiveStatus sets `Conversation.isTeamChat` with the shared rule (beside hasNostrCallChannel);
 * - ChatDetailView's Call buttons and "calls locked" banner both read one `isTeamChat`, which is that state, with the
 *   plain address match kept in `remember` (no SHA-256 at every recomposition) as a fallback;
 * - startCall refuses a Team chat before it waits for the call manager, kicks a key exchange or places a call;
 * - NostrChatBridge.dispatch drops a Team call with the same rule, before a call signal is delivered;
 * - the old Team is matched by one function (TeamContactMigration.isOldTeamAddress) for the migration and the calls.
 */
class Zc1885TeamChatCallWiringTest {
    private val uiDir: File by lazy {
        val start = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var dir: File? = start
        repeat(8) {
            val current = dir ?: return@repeat
            listOf(current, current.resolve("ui-lib")).forEach { module ->
                val candidate = module.resolve("src/main/java/co/electriccoin/zcash/ui")
                if (candidate.resolve("call").isDirectory) return@lazy candidate
            }
            dir = current.parentFile
        }
        fail("could not locate ui-lib's sources from ${start.path}")
    }

    private fun source(path: String): String {
        val file = uiDir.resolve(path)
        assertTrue(file.isFile, "$path does not exist")
        return file.readText()
    }

    private fun count(
        text: String,
        needle: String,
    ): Int = text.windowed(needle.length).count { it == needle }

    /** The body of the function that starts with [header], up to its closing brace at [indent]. */
    private fun body(
        text: String,
        header: String,
        indent: String = "",
    ): String {
        val start = text.indexOf(header)
        assertTrue(start >= 0, "`$header` not found")
        val end = text.indexOf("\n$indent}\n", start)
        assertTrue(end > start, "end of `$header` not found")
        return text.substring(start, end)
    }

    @Test
    fun `the conversation carries isTeamChat, set by the view model with the shared rule`() {
        assertTrue(
            "val isTeamChat: Boolean = false" in source("screen/chat/model/ChatMessage.kt"),
            "Conversation must carry `val isTeamChat: Boolean = false`",
        )
        val vm = body(source("screen/chat/viewmodel/ChatViewModel.kt"), "    private fun withLiveStatus(", indent = "    ")
        assertTrue(
            "isTeamChat = TeamCallBlock.isTeamPeer(conversation.peerAddress, zchatPreferences)" in vm,
            "withLiveStatus must set `isTeamChat = TeamCallBlock.isTeamPeer(conversation.peerAddress, zchatPreferences)`",
        )
    }

    @Test
    fun `the chat screen's Call buttons and calls-locked banner read one alias-aware isTeamChat`() {
        val view = source("screen/chat/view/ChatDetailView.kt")
        assertEquals(0, count(view, "isTeamChat = ZchatTeamConstants"), "no view site may test the Team by the bare address")
        assertEquals(
            2,
            count(view, "isTeamChat = isTeamChat,"),
            "the Call buttons and the banner must both pass `isTeamChat = isTeamChat,`",
        )
        assertTrue(
            "val isTeamChat =\n        conversation.isTeamChat ||\n            " +
                "remember(conversation.peerAddress) { ZchatTeamConstants.isTeamAddress(conversation.peerAddress) }" in view,
            "ChatDetailContent must compute `isTeamChat` once: conversation.isTeamChat or the remembered address match",
        )
    }

    @Test
    fun `startCall refuses a Team chat before it waits, kicks a key exchange or places a call`() {
        val start = body(source("screen/chat/AndroidChat.kt"), "private suspend fun startCall(")
        val refusal = start.indexOf("if (TeamCallBlock.isTeamPeer(peerAddress, prefs)) {")
        assertTrue(refusal >= 0, "startCall must refuse with `if (TeamCallBlock.isTeamPeer(peerAddress, prefs)) {`")
        listOf("CallController.current", "onNeedKeyExchange()", "placeCall(").forEach {
            val at = start.indexOf(it)
            assertTrue(at > refusal, "startCall's Team refusal must come before `$it`")
        }
    }

    @Test
    fun `the receive gate drops a Team call with the same rule before a signal is delivered`() {
        val bridge = source("nostr/NostrChatBridge.kt")
        val gate = bridge.indexOf("if (TeamCallBlock.isTeamSender(peer, dm.senderPubkeyHex, prefs)) {")
        assertTrue(gate >= 0, "dispatch must call `TeamCallBlock.isTeamSender(peer, dm.senderPubkeyHex, prefs)`")
        assertEquals(1, count(bridge, "TeamCallBlock.isTeamSender("), "one Team gate in the bridge")
        val deliver = bridge.indexOf("deliverCallSignal(dm.senderPubkeyHex, callEnv)")
        assertTrue(deliver > gate, "the Team gate must come before the call signal is delivered")
    }

    @Test
    fun `one old-Team matcher for the migration and the calls, and the alias list is read-only`() {
        val migration = source("screen/chat/datasource/TeamContactMigration.kt")
        assertTrue("fun isOldTeamAddress(" in migration, "TeamContactMigration must own `fun isOldTeamAddress(`")
        assertTrue(
            "isOldTeamAddress(it.address, targetSha256)" in migration,
            "the migration must find the old Team entry with `isOldTeamAddress(it.address, targetSha256)`",
        )
        val constants = source("screen/onboarding/ZchatTeamConstants.kt")
        assertTrue("MessageDigest" !in constants, "ZchatTeamConstants must not hash on its own; it calls the migration's matcher")
        assertTrue("TeamContactMigration.isOldTeamAddress(" in constants, "ZchatTeamConstants.isOldTeamAddress must delegate")
        val prefs = source("screen/chat/datasource/ZchatPreferences.kt")
        assertTrue(
            "fun getPeerAddressAliases(): Map<String, String> = emptyMap()" in prefs,
            "ZchatPreferences must declare `fun getPeerAddressAliases(): Map<String, String> = emptyMap()`",
        )
        val impl = body(prefs, "    override fun getPeerAddressAliases()", indent = "    ")
        assertTrue("startsWith(\"alias:\")" in impl, "getPeerAddressAliases must read only `alias:` entries")
        assertTrue(".edit()" !in impl, "getPeerAddressAliases must not write")
    }
}
