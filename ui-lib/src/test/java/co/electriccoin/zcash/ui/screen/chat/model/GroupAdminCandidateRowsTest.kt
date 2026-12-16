package co.electriccoin.zcash.ui.screen.chat.model

import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.viewmodel.SourcePhone
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.A
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.GID
import co.electriccoin.zcash.ui.screen.chat.viewmodel.Src.Z
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ZC-691 review follow-up (Fable review of ae96055a6, finding 5; spec draft 4 section 3, "What the card shows" and
 * "Inactive group with a waiting re-invite") — behaviour pins of the card's facts, read live by
 * [GroupAdminCheck.candidate] and [GroupAdminCheck.reinviteWaitLine], one case per table row.
 *
 * Candidate rows (the phone is [Src.adminAtAddress]: a finished chat at [A] holding the stored key, no source):
 * 1. at the admin address, finished, holds the stored key, no key change pending, not verified: it settles by the
 *    verified mark, no answer sentence; with the pre-update mark, the answer sentence; with the mark and a contact
 *    known to be older than 2.13, the old-version sentence;
 * 2. not finished (a chat request waits for Accept): `chatFinished` false;
 * 3. key change pending: `keyChangePending` true;
 * 4. another chat (from the invitation), or a chat at the admin address whose key is not the stored one: no "settles"
 *    sentence (`settlesByVerify` false, so no answer sentence either); a proven key does not settle again either;
 * 5. none: no chat holds a key at the admin address and no invitation names one: no candidate.
 *
 * Re-invite line: an inactive group with an unproven key and a kept INVITE: [ReinviteWaitLine.WAITS_FOR_VERIFY] when
 * the chat at the stored admin address could prove the stored key once verified, else [ReinviteWaitLine.NO_ROUTE]
 * (another key there, or a key change pending); no line for an active group, a group with no kept invite, or a proven
 * key.
 *
 * Expected GREEN at ae96055a6 (behaviour pins, not REDs). All addresses, keys, ids and times are synthetic.
 */
class GroupAdminCandidateRowsTest {
    private fun candidate(
        sp: SourcePhone,
        address: String = A,
        source: AdminCandidateSource = AdminCandidateSource.ADDRESS,
    ): AdminCandidate = GroupAdminCheck.candidate(sp.prefs, address, "Admin", source, Src.info(sp))

    // ------------------------------------------------------------------ candidate rows

    @Test
    fun `row 1 - the admin's finished chat holding the stored key settles by the verified mark`() {
        val sp = Src.adminAtAddress()
        val c = candidate(sp)
        assertTrue("row 1: not a finished chat", c.chatFinished)
        assertFalse("row 1: a key change reads as pending", c.keyChangePending)
        assertFalse("row 1: reads as verified", c.safetyNumberCompared)
        assertTrue("row 1: does not settle by the verified mark", c.settlesByVerify)
        assertFalse("row 1: the answer sentence shows with no pre-update mark", c.preUpdateMark)
        assertFalse("row 1: the old-version sentence shows with no pre-update mark", c.olderThan213)
    }

    @Test
    fun `row 1 - with the pre-update mark the answer sentence, and old-version when the contact is older than 2_13`() {
        val sp = Src.adminAtAddress().also { it.legacyMarks[A] = "synthetic-legacy-mark" }
        val marked = candidate(sp)
        assertTrue("row 1: the pre-update mark does not show the answer sentence", marked.preUpdateMark)
        assertFalse("row 1: old-version shows with no known version", marked.olderThan213)

        sp.p.ironwoodCaps[A] = false
        assertTrue("row 1: a contact older than 2.13 does not show the old-version sentence", candidate(sp).olderThan213)
        sp.p.ironwoodCaps[A] = true
        assertFalse("row 1: a 2.13 contact shows the old-version sentence", candidate(sp).olderThan213)
    }

    @Test
    fun `row 1 - a verified chat reads as compared`() {
        val sp = Src.adminAtAddress().also { it.p.verified += A }
        assertTrue(candidate(sp).safetyNumberCompared)
    }

    @Test
    fun `row 2 - a chat that is not finished`() {
        val sp = Src.adminAtAddress().also { it.base.awaitingAccept[A] = "synthetic-awaiting-accept" }
        assertFalse("row 2: a chat whose request waits for Accept reads as finished", candidate(sp).chatFinished)
    }

    @Test
    fun `row 3 - a key change pending`() {
        val sp = Src.adminAtAddress().also { it.base.keyChanged += A }
        assertTrue("row 3: a key change does not read as pending", candidate(sp).keyChangePending)
    }

    @Test
    fun `row 4 - another chat from the invitation has no settles sentence`() {
        val sp = Src.adminAtAddress()
        sp.base.link(Z)
        val c = candidate(sp, address = Z, source = AdminCandidateSource.INVITATION)
        assertFalse("row 4: another chat settles by the verified mark", c.settlesByVerify)
        assertFalse("row 4: another chat shows the answer sentence", c.preUpdateMark)
        assertFalse("row 4: another chat shows the old-version sentence", c.olderThan213)
    }

    @Test
    fun `row 4 - a chat at the admin address with another key has no settles sentence`() {
        val sp = Src.adminAtAddress().also { it.legacyMarks[A] = "synthetic-legacy-mark" }
        sp.base.peerKeys[A] = E2EEncryption.generateKeyPair().publicKey
        val c = candidate(sp)
        assertFalse("row 4: a chat holding another key settles by the verified mark", c.settlesByVerify)
        assertFalse("row 4: a chat holding another key shows the answer sentence", c.preUpdateMark)
    }

    @Test
    fun `row 4 - a proven key does not settle again`() {
        val sp = Src.adminAtAddress()
        Src.putSource(sp, "p")
        assertFalse("a proven key reads as settling by the verified mark", candidate(sp).settlesByVerify)
    }

    @Test
    fun `row 5 - no chat at the admin address and no invitation - no candidate`() {
        val (sp, _) = Src.planted()
        assertNull(
            "row 5: a candidate was named with no chat at the admin address and no invitation",
            GroupAdminCheck.recordedCandidate(sp.prefs, emptyList(), Src.info(sp), null),
        )
    }

    // ------------------------------------------------------------------ the re-invite line

    private fun removedWithKeptInvite(): SourcePhone =
        Src.adminAtAddress(active = false).also { sp ->
            val invite =
                KeptAdminChange(
                    id = "synthetic-zc691-kept-line",
                    kind = KeptAdminChange.INVITE,
                    epoch = 2,
                    payload = "{}",
                    from = A,
                    at = 1L,
                    kept = 1L,
                )
            sp.base.states[GID] = Src.announce(sp).copy(inactiveSince = 1L, keptAdminChanges = listOf(invite))
        }

    @Test
    fun `re-invite line - WAITS_FOR_VERIFY when the chat at the admin address can prove the stored key`() {
        val sp = removedWithKeptInvite()
        assertEquals(ReinviteWaitLine.WAITS_FOR_VERIFY, GroupAdminCheck.reinviteWaitLine(sp.prefs, GID))
    }

    @Test
    fun `re-invite line - NO_ROUTE when the chat at the admin address holds another key`() {
        val sp = removedWithKeptInvite()
        sp.base.peerKeys[A] = E2EEncryption.generateKeyPair().publicKey
        assertEquals(ReinviteWaitLine.NO_ROUTE, GroupAdminCheck.reinviteWaitLine(sp.prefs, GID))
    }

    @Test
    fun `re-invite line - NO_ROUTE when a key change is pending at the admin address`() {
        val sp = removedWithKeptInvite()
        sp.base.keyChanged += A
        assertEquals(ReinviteWaitLine.NO_ROUTE, GroupAdminCheck.reinviteWaitLine(sp.prefs, GID))
    }

    @Test
    fun `re-invite line - none for an active group, with no kept invite, or with a proven key`() {
        val active = Src.adminAtAddress()
        active.base.states[GID] = removedWithKeptInvite().let { Src.announce(it).copy(inactiveSince = null) }
        assertNull("an active group shows the re-invite line", GroupAdminCheck.reinviteWaitLine(active.prefs, GID))

        val noInvite = Src.adminAtAddress(active = false)
        assertNull("a group with no kept invite shows the re-invite line", GroupAdminCheck.reinviteWaitLine(noInvite.prefs, GID))

        val proven = removedWithKeptInvite().also { Src.putSource(it, "p") }
        assertNull("a proven key shows the re-invite line", GroupAdminCheck.reinviteWaitLine(proven.prefs, GID))
    }
}
