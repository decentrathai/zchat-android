package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.crypto.SeedDerivedE2EKeyProvider
import co.electriccoin.zcash.ui.screen.chat.datasource.ZchatPreferences
import co.electriccoin.zcash.ui.screen.chat.model.ConversationMode
import co.electriccoin.zcash.ui.screen.chat.model.PaidActionConfirmation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/**
 * ZC-2959 (no new wire format): a Tunnel New Chat first contact always goes as the one transaction (INIT + KEX + ZBOOT, or
 * INIT + KEX). Before this process has read its own history our E2E key waits for it, so that transaction cannot be built
 * yet: New Chat asks the one-transaction question with "at most" wording (never exact, never above the wallet), and Pay
 * pays nothing and leaves one waiting row at the asked total, which the chat sends once history is read. Shared by the New
 * Chat money tests over [NewChatBundleWorld] that used to pin the classic Tunnel legs before history is read.
 */
internal object TunnelFirstContactWaitsForHistory {
    /** After the world raised them: this process has not read its own history yet. */
    fun historyNotRead() {
        SeedDerivedE2EKeyProvider.processOwnHistoryRead.set(false)
        AutoSpendVm.setHistoryRead(false)
    }

    /** The one-transaction question, "at most" its total, and that total within what the wallet holds. */
    fun requireAsked(
        vm: ZchatComposeVM,
        spendable: Long,
        withRelayIdentity: Boolean = true,
    ): PaidActionConfirmation {
        val asked = NewChatPriceQuestion.require(vm)
        assertEquals(
            "a Tunnel New Chat before its own history is read is not asked as the one transaction",
            BundleSeams.PAID_ACTION,
            asked.action.name,
        )
        assertFalse("the waiting one-transaction question is asked as exact: it can only be 'at most'", asked.exact)
        assertEquals("the one transaction's relay identity", withRelayIdentity, asked.includesRelayIdentity)
        assertTrue(
            "the one-transaction question asks ${asked.totalCost.value} zat, above the $spendable the wallet holds",
            asked.totalCost.value <= spendable,
        )
        return asked
    }

    /**
     * After Pay: nothing submitted, no covered setup, no ZBOOT allowance, and one waiting row for the contact that holds
     * the asked total, Tunnel and [shape].
     */
    fun assertWaited(
        world: NewChatBundleWorld,
        asked: PaidActionConfirmation,
        shape: String = "KZ",
    ) {
        val rows = rowsWritten(world.store).filter { it.peerAddress == NewChatBundleWorld.PEER_ADDRESS }
        val described =
            rows.map {
                "${it.status}, waits=${it.waitsForFunds()}, accepted=${it.acceptedPriceZatoshi}, bundle=${it.firstContactBundle}"
            }
        assertEquals(
            "a Tunnel New Chat paid before its own history was read (rows $described)",
            0,
            world.proposals.submitted.size,
        )
        assertTrue(
            "a covered setup (QuotedChatSetup) was written for a waiting first contact",
            world.store.called("setQuotedChatSetup").none { it.getOrNull(1) != null },
        )
        val flag = world.store.called("setZbootQuoted").any { it.getOrNull(1) == true }
        val account = world.store.called("setZbootQuotedAccount").any { it.getOrNull(1) != null }
        assertFalse("a ZBOOT allowance (setZbootQuoted=$flag, setZbootQuotedAccount=$account) was written", flag || account)
        assertEquals("the waiting first contact did not leave one row for the contact: $described", 1, rows.size)
        val row = rows.single()
        assertTrue("the row is not an honest waiting row: $described", row.waitsForFunds())
        assertEquals("the waiting row does not hold the total the user accepted", asked.totalCost.value, row.acceptedPriceZatoshi)
        assertEquals("the waiting row was not accepted in Tunnel", ConversationMode.TUNNEL.name, row.acceptedMode)
        assertEquals("the waiting row does not go as the one transaction", shape, row.firstContactBundle)
    }

    /** The rows a store holds after the pending-row calls it was sent (add, commit, remove), in call order. */
    private fun rowsWritten(store: NewChatBundleWorld.Store): List<ZchatPreferences.PendingMessageData> {
        val rows = linkedMapOf<String, ZchatPreferences.PendingMessageData>()
        synchronized(store.calls) { store.calls.toList() }.forEach { (name, args) ->
            when (name) {
                "addPendingMessage", "commitPendingMessage" ->
                    (args.firstOrNull() as? ZchatPreferences.PendingMessageData)?.let { rows[it.id] = it }
                "removePendingMessage" -> rows.remove(args.firstOrNull() as? String)
                "removePendingMessages" -> (args.firstOrNull() as? Set<*>)?.forEach { rows.remove(it) }
                "clearPendingMessages" -> rows.clear()
            }
        }
        return rows.values.toList()
    }
}
