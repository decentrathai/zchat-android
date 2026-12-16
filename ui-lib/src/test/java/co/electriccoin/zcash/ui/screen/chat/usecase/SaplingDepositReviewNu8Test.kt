package co.electriccoin.zcash.ui.screen.chat.usecase

import cash.z.ecc.android.sdk.fixture.AccountFixture
import cash.z.ecc.android.sdk.model.Memo
import cash.z.ecc.android.sdk.model.Proposal
import cash.z.ecc.android.sdk.model.WalletAddress
import cash.z.ecc.android.sdk.model.WalletBalance
import cash.z.ecc.android.sdk.model.Zatoshi
import cash.z.ecc.android.sdk.model.ZecSend
import co.electriccoin.zcash.ui.common.datasource.NothingBroadcastException
import co.electriccoin.zcash.ui.common.datasource.ProposalDataSourceImpl
import co.electriccoin.zcash.ui.common.datasource.ProposingSynchronizerProvider
import co.electriccoin.zcash.ui.common.datasource.RequestProposalBytes
import co.electriccoin.zcash.ui.common.datasource.Zip321Payment
import co.electriccoin.zcash.ui.common.datasource.settleSubmitFlow
import co.electriccoin.zcash.ui.common.model.ProposalChange
import co.electriccoin.zcash.ui.common.model.SaplingInfo
import co.electriccoin.zcash.ui.common.model.SubmitResult
import co.electriccoin.zcash.ui.common.model.SweepShape
import co.electriccoin.zcash.ui.common.model.TransparentInfo
import co.electriccoin.zcash.ui.common.model.UnifiedInfo
import co.electriccoin.zcash.ui.common.model.WalletAccount
import co.electriccoin.zcash.ui.common.model.ZashiAccount
import co.electriccoin.zcash.ui.common.model.moneyRefusalMessage
import co.electriccoin.zcash.ui.common.model.saplingDepositRefusal
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeSwapQuote
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.util.toZchatUserMessage
import co.electriccoin.zcash.ui.screen.chat.viewmodel.groupSendRefusal
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * ZC-4069 (NU8 hotfix on 2.13.1, work/nu8-hotfix), review round 2 on 4232c69cf5 (GPT 6.3 items 1, 4 and 5; Fable F2,
 * F3 and N1). Must hold:
 *
 * - GPT 1: on a readable proposal the ZIP 219 deposit refusal is decided first, so a proposal that is also a public
 *   crossing (Orchard inputs) or a Sapling crossing (mixed inputs) is refused as the lasting Sapling deposit, which the
 *   automatic handshakes stop on.
 * - GPT 5: two sentences, neither implying the upgrade has already happened ("from the December 2026 Zcash upgrade"):
 *   a payment INTO Sapling tells the user to ask for a current address; a proposal whose only Sapling output is change
 *   says ZChat can't build this payment from the user's funds (no address advice). The builder's own refusal, which
 *   cannot tell the two apart, carries the change-case sentence. Both in English and Spanish (Spanish for review).
 * - GPT 4 / F2: moneyRefusalMessage (and the group send's refusal, which falls back to it) renders the refusal, direct
 *   or wrapped.
 * - F3: the sentence survives the submit's failure shape (SubmitResult.Failure description, then a cause-less
 *   SubmitRejectedException) and is still recognised as the refusal, not a "network hiccup".
 * - GPT r2 item 1: a recognised builder refusal is "not sent" before the wallet list is read (round 2's N1 reverted).
 */
class SaplingDepositReviewNu8Test {
    private fun balance(available: Long) = WalletBalance(Zatoshi(available), Zatoshi(0), Zatoshi(0))

    private suspend fun account() =
        ZashiAccount(
            sdkAccount = AccountFixture.new(),
            unified =
                UnifiedInfo(
                    WalletAddress.Unified.new("usynthetic-self"),
                    balance(0),
                    balance(900_000),
                ),
            sapling = SaplingInfo(WalletAddress.Sapling.new("zsynthetic-self"), balance(900_000)),
            transparent = TransparentInfo(WalletAddress.Transparent.new("tsynthetic-self"), Zatoshi(0)),
            isSelected = true,
        )

    private suspend fun send() =
        ZecSend(destination = WalletAddress.Sapling.new(PEER), amount = Zatoshi(100_000), memo = Memo(""), proposal = null)

    private fun funnel(proposal: Proposal) =
        ProposalDataSourceImpl(ProposingSynchronizerProvider(proposal))
            .apply { readZip321 = { listOf(Zip321Payment(PEER, Zatoshi(100_000), "")) } }

    private fun step(
        inputPool: Int,
        paymentPool: Int,
    ) = RequestProposalBytes.Step("zcash:$PEER?amount=0.001", payments = 1, inputPool = inputPool, paymentPool = paymentPool)

    private fun funnels(account: WalletAccount): Map<String, suspend (ProposalDataSourceImpl) -> Any> =
        mapOf(
            "createProposal" to { it.createProposal(account, send()) },
            "createZip321Proposal" to { it.createZip321Proposal(account, "zcash:$PEER?amount=0.001", true) },
            "createExactInputProposal" to { it.createExactInputProposal(account, send(), Zc101FakeSwapQuote(Clock.System.now())) },
            "createExactOutputProposal" to { it.createExactOutputProposal(account, send(), Zc101FakeSwapQuote(Clock.System.now())) },
        )

    private fun shape(
        inputs: List<Int>,
        payments: List<Int>,
        change: List<Int>,
    ) = SweepShape(
        steps = 1,
        inputPools = inputs,
        inputTotal = 1_000_000,
        paymentPools = payments,
        change = change.map { ProposalChange(value = 10_000, pool = it) },
        fee = 10_000,
    )

    @Test
    fun gpt1_an_orchard_funded_payment_into_sapling_is_refused_as_the_deposit_by_every_funnel() =
        runTest {
            val other =
                funnels(account()).mapNotNull { (name, call) ->
                    val refused = runCatching { call(funnel(RequestProposalBytes.proposal(step(ORCHARD, SAPLING)))) }.exceptionOrNull()
                    if (refused?.javaClass?.simpleName == REFUSAL) null else "$name -> ${refused ?: "a proposal"}"
                }
            assertEquals(emptyList(), other, "the public-crossing refusal won over the lasting Sapling deposit refusal")
        }

    @Test
    fun gpt1_a_mixed_input_proposal_paying_sapling_is_refused_as_the_deposit_not_the_sapling_crossing() =
        runTest {
            // Sapling notes pay Ironwood (a Sapling crossing) while Ironwood notes pay Sapling (a deposit).
            val proposal = RequestProposalBytes.proposal(step(SAPLING, IRONWOOD), step(IRONWOOD, SAPLING))
            val refused = runCatching { funnel(proposal).createProposal(account(), send()) }.exceptionOrNull()
            assertEquals(REFUSAL, refused?.javaClass?.simpleName, "refused with $refused")
        }

    @Test
    fun gpt5_the_recipient_case_and_the_change_case_say_different_things() {
        val recipient = assertNotNull(saplingDepositRefusal(shape(listOf(IRONWOOD), listOf(SAPLING), emptyList()))).message
        val change = assertNotNull(saplingDepositRefusal(shape(listOf(IRONWOOD), listOf(IRONWOOD), listOf(SAPLING)))).message
        assertEquals(RECIPIENT_TEXT, recipient)
        assertEquals(CHANGE_TEXT, change)
        // A payment into Sapling with Sapling change too is the recipient case.
        assertEquals(
            RECIPIENT_TEXT,
            saplingDepositRefusal(shape(listOf(IRONWOOD), listOf(SAPLING), listOf(SAPLING)))?.message,
        )
        // The builder's own refusal cannot tell them apart: the change-case sentence (true in both).
        for (text in BUILDER_TEXTS) assertEquals(CHANGE_TEXT, RuntimeException(text).toZchatUserMessage("fallback"), text)
        for (text in listOf(RECIPIENT_TEXT, CHANGE_TEXT)) {
            assertTrue("already" !in text && "since" !in text, "the sentence implies the upgrade already happened: $text")
            assertNotNull(ChatSendCopy.localizedResource(text), "no Spanish chat notice for: $text")
        }
        val en = sendString("values", "send_dialog_error_reason_sapling_deposit_change")
        val es = sendString("values-es", "send_dialog_error_reason_sapling_deposit_change")
        assertEquals(CHANGE_TEXT, en.replace("\\'", "'"))
        assertNotEquals(en, es)
        assertEquals(RECIPIENT_TEXT, sendString("values", "send_dialog_error_reason_sapling_deposit").replace("\\'", "'"))
    }

    @Test
    fun gpt4_money_refusal_message_renders_the_refusal_direct_and_wrapped() {
        val direct = assertNotNull(saplingDepositRefusal(shape(listOf(IRONWOOD), listOf(SAPLING), emptyList())))
        val changeCase = assertNotNull(saplingDepositRefusal(shape(listOf(IRONWOOD), listOf(IRONWOOD), listOf(SAPLING))))
        assertEquals(RECIPIENT_TEXT, moneyRefusalMessage(direct))
        assertEquals(RECIPIENT_TEXT, moneyRefusalMessage(RuntimeException("wrapped", direct)))
        assertEquals(CHANGE_TEXT, moneyRefusalMessage(IllegalStateException("outer", RuntimeException("inner", changeCase))))
        assertEquals(RECIPIENT_TEXT, groupSendRefusal(RuntimeException("group send", direct)))
    }

    @Test
    fun f3_the_sentence_survives_the_submit_failure_shape() {
        for (text in listOf(RECIPIENT_TEXT, CHANGE_TEXT)) {
            val failure = SubmitResult.Failure(txIds = emptyList(), code = 0, description = text)
            val rejected =
                SubmitRejectedException(
                    "Transaction submit failed (code=${failure.code}${failure.description?.let { " $it" } ?: ""})",
                    nothingStored = failure.txIds.isEmpty(),
                    txIds = failure.txIds,
                )
            assertEquals(text, rejected.toZchatUserMessage("Network hiccup"), "the chat lost the refusal")
            assertEquals(text, moneyRefusalMessage(rejected), "the money funnels lost the refusal")
        }
    }

    /**
     * GPT r2 item 1 (replaces round 2's N1): SDK build 30 builds every step before it stores any (zcash_client_backend
     * 0.25.0 wallet.rs), so a recognised builder refusal proves this attempt stored nothing. A new spend in the wallet's
     * list belongs to another send and must not turn this attempt into "maybe sent", as the shortfall branch already
     * decides before the list.
     */
    @Test
    fun r2_a_recognised_builder_refusal_stays_not_sent_beside_an_unrelated_new_spend() =
        runTest {
            var reads = 0
            val ownSpends: suspend () -> List<String> = {
                reads++
                if (reads == 1) emptyList() else listOf("synthetic-zc4069-unrelated-spend")
            }
            val outcome =
                runCatching {
                    settleSubmitFlow(ownSpends = ownSpends) {
                        throw RuntimeException("Error while creating transactions: ${BUILDER_TEXTS[0]}")
                    }
                }
            val thrown = outcome.exceptionOrNull()
            assertIs<NothingBroadcastException>(thrown, "an unrelated new spend made the refusal ${outcome.getOrNull()}")
            assertEquals(CHANGE_TEXT, thrown.message)
        }

    /**
     * Fable F3 on 8c0c069bd0: only the SDK builder's own refusal text proves nothing was stored. ZChat's two sentences
     * are ZChat's (a typed refusal raised before anything is built); in a create-step failure they prove nothing, so
     * such a failure stays "maybe sent" while the wallet list cannot settle it.
     */
    @Test
    fun f3r3_zchats_own_sentence_in_a_create_failure_is_not_the_builders_proof() =
        runTest {
            for (text in listOf(RECIPIENT_TEXT, CHANGE_TEXT)) {
                val outcome = settleSubmitFlow(ownSpends = null) { throw RuntimeException("Error while creating transactions: $text") }
                assertIs<SubmitResult.SentUnconfirmed>(outcome, text)
            }
        }

    /** Fable F2 on 8c0c069bd0: the chat list and group screens show the deposit sentences and the named step notice. */
    @Test
    fun f2r3_the_list_screens_show_the_deposit_notices() {
        val shown = ChatSendCopy::class.java.getMethod("isListScreenNotice", String::class.java)
        val step =
            ChatSendCopy::class.java
                .getMethod("saplingStepRefused", String::class.java, String::class.java)
                .invoke(ChatSendCopy, "Ana", RECIPIENT_TEXT) as String
        for (text in listOf(RECIPIENT_TEXT, CHANGE_TEXT, step)) {
            assertEquals(true, shown.invoke(ChatSendCopy, text), "not shown on the list screens: $text")
        }
        assertEquals(false, shown.invoke(ChatSendCopy, "some other error"))
    }

    private fun sendString(
        locale: String,
        name: String,
    ): String {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "ui-lib/src/main/res").isDirectory) dir = dir.parentFile
        val f = File(assertNotNull(dir), "ui-lib/src/main/res/ui/send/$locale/strings.xml")
        val nodes =
            DocumentBuilderFactory
                .newInstance()
                .newDocumentBuilder()
                .parse(f)
                .getElementsByTagName("string")
        return assertNotNull(
            (0 until nodes.length).map { nodes.item(it) as Element }.firstOrNull { it.getAttribute("name") == name }?.textContent,
            "$locale: $name missing",
        )
    }

    private companion object {
        const val PEER = "zsynthetic-peer"
        const val SAPLING = 2
        const val ORCHARD = 3
        const val IRONWOOD = 4
        const val REFUSAL = "SaplingDepositException"
        const val RECIPIENT_TEXT =
            "Not sent. Nothing was paid: from the December 2026 Zcash upgrade, ZChat can't pay into the old Sapling pool " +
                "from your other funds. Ask for a current address."
        const val CHANGE_TEXT =
            "Not sent. Nothing was paid: from the December 2026 Zcash upgrade, ZChat can't build this payment from your funds. " +
                "Try a smaller amount or ask for a current address."
        val BUILDER_TEXTS =
            listOf(
                "Sapling outputs exceed Sapling spends by 105000 zatoshis; ZIP 219 forbids adding value to the Sapling pool from NU8",
                "SaplingPoolDeposit { value_balance: ZatBalance(-105000) }",
            )
    }
}
