package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.nostr.NostrChatBridge
import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.model.GroupInfo
import co.electriccoin.zcash.ui.screen.chat.model.MemberStatus
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGGroupProtocol
import co.electriccoin.zcash.ui.screen.chat.viewmodel.AdminCheck.CONFIRMED
import co.electriccoin.zcash.ui.screen.chat.viewmodel.AdminCheck.Y
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.A
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.GID
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.M
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.SRC_KEY
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.UNPROVEN
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant

/**
 * ZC-691 (spec draft 4 sections 2.1, 2.2 and 4; section 7 pair 1 test 3) — the stored source belongs to its key.
 *
 * - (a) a source whose hash is another key's reads as absent: the group reads `UNPROVEN` and the admin's removal
 *   changes nothing. (a, guard) the same letter with the stored key's hash is trusted and the removal applies: it
 *   passes at `1bde12231` too and pins that the fixture's format ([Src.putSource]) is the one the fix reads.
 * - (b) the Confirm tap writes `c` with the confirmed key's hash in the same durable write as the key.
 * - (c) source scan of the main sources: outside the record reader (`ZMSGGroupProtocol.deserializeGroupInfo`) a
 *   creator key that is not null is assigned only inside the helper `withCreatorKey` (so every `copy(creatorPublicKey =`
 *   and the `GroupInfo(` construction of the join, CVM:27961, go through it); the helper is called by the join
 *   (`processGroupInviteLocked`) and by `confirmGroupAdmin`. The own-invite rebuild (CVM:28873) keeps `null`.
 * - (d) the frozen 2.13.0 round trip ([Frozen2130Record]): (d1, guard) a record 2.13.0 wrote is read and written
 *   back by this build byte for byte; (d2) a record with `creator_pub_src` is read and written back by this build with
 *   the field; (d3) a 2.13.0 rewrite of that record drops the field (that half holds at the base too), and the
 *   dropped record reads `UNPROVEN` here (fails closed).
 *
 * At `1bde12231` (a), (b), (c), (d2) and (d3) fail: the stored key is trusted by itself, nothing writes or keeps
 * `creator_pub_src`, and the join and the confirmation assign the key directly. Nothing is paid. All addresses, keys,
 * ids and times are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CreatorKeySourceIsWrittenWithItsKeyTest {
    private val sendScopes = SendHarnessScopes()
    private val scheduler = TestCoroutineScheduler()

    @Before
    fun setUp() {
        sendScopes.open()
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        AutoSpendVm.resetProcessState()
        AdminCheck.forgetConfirmedPasses()
        NostrChatBridge.unregisterPublisher()
    }

    @After
    fun tearDown() {
        NostrChatBridge.unregisterPublisher()
        sendScopes.close()
        Dispatchers.resetMain()
        AutoSpendVm.resetProcessState()
        AdminCheck.forgetConfirmedPasses()
    }

    // ------------------------------------------------------------------ (a)

    @Test
    fun `a - a source whose hash is another key's reads as absent`() =
        runBlocking {
            val sp = Src.adminAtAddress()
            Src.putSource(sp, "c", forKey = E2EEncryption.generateKeyPair().publicKey)
            val seam = HandshakeSeam(A)
            val vm = Src.chatVm(sp, seam)

            assertEquals("a source with another key's hash was trusted", UNPROVEN, Src.state(vm))
            Src.onChain(vm, Src.kick(sp, sp.p.admin, naming = A))
            assertEquals("a removal was applied under a source with another key's hash", MemberStatus.ACTIVE, sp.base.status(GID, M))
            assertEquals(0, seam.proposalRequests.get())
        }

    @Test
    fun `a - guard - the same letter with the stored key's hash is trusted`() =
        runBlocking {
            val sp = Src.adminAtAddress()
            Src.putSource(sp, "c")
            val vm = Src.chatVm(sp)

            assertEquals("a source with the stored key's hash is not trusted", Src.OK, Src.state(vm))
            Src.onChain(vm, Src.kick(sp, sp.p.admin, naming = A))
            assertEquals("the trusted admin's removal was not applied", MemberStatus.LEFT, sp.base.status(GID, M))
        }

    // ------------------------------------------------------------------ (b)

    @Test
    fun `b - Confirm writes c with the confirmed key's hash in the key's own write`() =
        runBlocking {
            val sp = SourcePhone(AdminCheck.driftedPhone())
            sp.p.creatingInvite(sp.base.sessionWith(Y), Instant.ofEpochMilli(AdminCheck.T))
            sp.p.verified += Y
            val vm = Src.chatVm(sp, HandshakeSeam(Y))

            assertEquals("fixture: the confirmation", CONFIRMED, AdminCheck.confirm(vm, Y, sp.p.admin.publicKey))

            val write = sp.p.durableWrites.lastOrNull { GID in it } ?: throw AssertionError("the confirmation wrote no record")
            val record = JSONObject(write.getValue(GID))
            assertEquals("fixture: the write holds the confirmed key", sp.p.admin.publicKey, record.optString("creator_pub"))
            assertEquals(
                "the confirmed key's write does not carry its source",
                "c:${Src.hash16(sp.p.admin.publicKey)}",
                record.optString(SRC_KEY, "<absent>"),
            )
            assertEquals("c", Src.letter(sp))
        }

    // ------------------------------------------------------------------ (c)

    private fun mainSources(): Map<String, String> =
        AdminCheckSource.mainJava
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .associate { it.name to it.readText() }

    private fun enclosing(
        text: String,
        index: Int,
    ): String =
        Regex("""\bfun\s+(?:<[^>]*>\s*)?(?:[\w.]+\.)?(\w+)\s*\(""")
            .findAll(text.substring(0, index))
            .lastOrNull()
            ?.groupValues
            ?.get(1) ?: "<top>"

    private fun inComment(
        text: String,
        index: Int,
    ): Boolean {
        val line = text.substring(text.lastIndexOf('\n', index - 1) + 1, index)
        return line.contains("//") || line.trimStart().startsWith("*")
    }

    @Test
    fun `c - source - a creator key is assigned only through withCreatorKey, and the join and Confirm call it`() {
        val sources = mainSources()
        val sites = sortedSetOf<String>()
        for ((file, text) in sources) {
            for (m in Regex("""\bcreatorPublicKey\s*=(?!=)\s*([^,\n)]+)""").findAll(text)) {
                if (inComment(text, m.range.first)) continue
                if (m.groupValues[1].substringBefore("//").trim() == "null") continue
                val function = enclosing(text, m.range.first)
                if (file == "ZMSGGroupProtocol.kt" && function == "deserializeGroupInfo") continue
                if (function == "withCreatorKey") continue
                sites += "$file:$function"
            }
        }
        assertEquals("a creator key is assigned outside GroupInfo.withCreatorKey(key, source): $sites", sortedSetOf<String>(), sites)
        val helper = sources.values.any { Regex("""\bfun\s+(?:[\w.]+\.)?GroupInfo\.withCreatorKey\s*\(""").containsMatchIn(it) }
        assertTrue("no helper GroupInfo.withCreatorKey(key, source)", helper)
        val callers = sortedSetOf<String>()
        for ((file, text) in sources) {
            for (m in Regex("""\.withCreatorKey\s*\(""").findAll(text)) {
                if (!inComment(text, m.range.first)) callers += "$file:${enclosing(text, m.range.first)}"
            }
        }
        for (writer in listOf("ChatViewModel.kt:processGroupInviteLocked", "ChatViewModel.kt:confirmGroupAdmin")) {
            assertTrue("$writer does not write its key through withCreatorKey: $callers", writer in callers)
        }
    }

    // ------------------------------------------------------------------ (d)

    private fun record2130(): GroupInfo =
        GroupInfo(
            groupId = GID,
            name = AdminCheck.GROUP_NAME,
            creatorAddress = A,
            createdAt = Instant.ofEpochMilli(AdminCheck.T),
            currentEpoch = 1,
            groupKey = "c3ludGhldGljLWdyb3VwLWtleQ==",
            isActive = true,
            creatorPublicKey = "BFsyntheticZc691CreatorKey",
        )

    @Test
    fun `d1 - guard - a record 2_13_0 wrote is read and written back byte for byte`() {
        val stored = Frozen2130Record.serializeGroupInfo(record2130())
        val back = ZMSGGroupProtocol.serializeGroupInfo(ZMSGGroupProtocol.deserializeGroupInfo(stored)!!)
        assertEquals("a 2.13.0 record does not load unchanged", stored, back)
        assertFalse("a record with no source gained one", JSONObject(back).has(SRC_KEY))
    }

    @Test
    fun `d2 - a record with its source is written back with it`() {
        val key = record2130().creatorPublicKey!!
        val stored = JSONObject(Frozen2130Record.serializeGroupInfo(record2130())).put(SRC_KEY, "p:${Src.hash16(key)}").toString()
        val back = JSONObject(ZMSGGroupProtocol.serializeGroupInfo(ZMSGGroupProtocol.deserializeGroupInfo(stored)!!))
        assertEquals(
            "this build drops the stored source when it writes the record back",
            "p:${Src.hash16(key)}",
            back.optString(SRC_KEY, "<absent>"),
        )
    }

    @Test
    fun `d3 - a 2_13_0 rewrite drops the source, and the record then asks`() =
        runBlocking {
            val sp = Src.adminAtAddress()
            Src.putSource(sp, "p")
            val rewritten = Frozen2130Record.serializeGroupInfo(Frozen2130Record.deserializeGroupInfo(sp.infos.getValue(GID))!!)
            assertFalse("2.13.0's rewrite kept a field it does not know", JSONObject(rewritten).has(SRC_KEY))
            sp.infos[GID] = rewritten
            val vm = Src.chatVm(sp)
            assertEquals("a record whose source 2.13.0 dropped is still trusted", UNPROVEN, Src.state(vm))
        }
}
