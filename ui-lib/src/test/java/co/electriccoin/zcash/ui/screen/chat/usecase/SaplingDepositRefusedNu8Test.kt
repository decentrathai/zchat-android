package co.electriccoin.zcash.ui.screen.chat.usecase

import cash.z.ecc.android.sdk.fixture.AccountFixture
import cash.z.ecc.android.sdk.model.Memo
import cash.z.ecc.android.sdk.model.Proposal
import cash.z.ecc.android.sdk.model.WalletAddress
import cash.z.ecc.android.sdk.model.WalletBalance
import cash.z.ecc.android.sdk.model.Zatoshi
import cash.z.ecc.android.sdk.model.ZecSend
import co.electriccoin.zcash.ui.common.datasource.NothingBroadcastException
import co.electriccoin.zcash.ui.common.datasource.ProposalDataSource
import co.electriccoin.zcash.ui.common.datasource.ProposalDataSourceImpl
import co.electriccoin.zcash.ui.common.datasource.ProposingSynchronizerProvider
import co.electriccoin.zcash.ui.common.datasource.RequestProposalBytes
import co.electriccoin.zcash.ui.common.datasource.Zip321Payment
import co.electriccoin.zcash.ui.common.datasource.settleSubmitFlow
import co.electriccoin.zcash.ui.common.model.SaplingInfo
import co.electriccoin.zcash.ui.common.model.SubmitResult
import co.electriccoin.zcash.ui.common.model.TransparentInfo
import co.electriccoin.zcash.ui.common.model.UnifiedInfo
import co.electriccoin.zcash.ui.common.model.WalletAccount
import co.electriccoin.zcash.ui.common.model.ZashiAccount
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeSwapQuote
import co.electriccoin.zcash.ui.screen.chat.model.ChatSendCopy
import co.electriccoin.zcash.ui.screen.chat.util.toZchatUserMessage
import co.electriccoin.zcash.ui.screen.send.model.SendStage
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
 * ZC-4068 / ZC-4069, NU8 hotfix on 2.13.1 (work/nu8-hotfix): ZIP 219 (NU8, mainnet 3,685,000) makes Sapling
 * withdrawal-only. A transaction whose Sapling outputs are worth more than its Sapling spends is invalid, and SDK build
 * 30 (.3 plus NU8 only) refuses to build it with "Sapling outputs exceed Sapling spends by N zatoshis; ZIP 219 forbids
 * adding value to the Sapling pool from NU8" (Debug form `SaplingPoolDeposit { value_balance: ZatBalance(-N) }`).
 *
 * At 2.13.1 (66290ec27) nothing knows this rule:
 * - an Ironwood-funded payment to a Sapling address passes every funnel and reaches the confirm screen;
 * - the builder refusal is not a shortfall, so settleCreateFailure reads the wallet's own list: when that list cannot
 *   be read (or another send shared the window) the send becomes "maybe sent" (SubmitResult.SentUnconfirmed, Retry
 *   blocked), although the builder refuses before anything is stored; when it can, the user reads the generic
 *   "There was an error attempting to send coins. Try it again" (and the chat its generic fallback), and Retry
 *   repeats the refusal.
 *
 * Wanted, the smallest safe change (the full 2.13.2-line fix is work/nu8-zip219):
 * - every funnel refuses a built proposal that pays or returns change into Sapling unless every input is Sapling,
 *   before anything is signed, with a typed refusal (SaplingDepositException) that says "Not sent" and "Nothing was
 *   paid"; a Sapling-to-Sapling payment still passes (ZIP 219 allows it) and an Ironwood payment is untouched;
 * - the builder's own refusal, matched only in its two full forms, proves nothing was stored: the send is
 *   NothingBroadcastException carrying the same sentence, never "maybe sent", even when the wallet list is unreadable;
 *   a bare mention of the name is not the refusal and stays "maybe sent";
 * - the sentence is shown in English and Spanish in the chat and on the Send screen.
 *
 * The refusal type is reached by name so this file compiles before it exists.
 */
class SaplingDepositRefusedNu8Test {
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

    private fun funnel(
        inputPool: Int,
        paymentPool: Int
    ) = funnel(
        RequestProposalBytes.proposal(
            RequestProposalBytes.Step(
                "zcash:$PEER?amount=0.001",
                payments = 1,
                inputPool = inputPool,
                paymentPool = paymentPool,
            ),
        ),
    )

    private fun funnel(proposal: Proposal) =
        ProposalDataSourceImpl(ProposingSynchronizerProvider(proposal))
            .apply { readZip321 = { listOf(Zip321Payment(PEER, Zatoshi(100_000), "")) } }

    private fun funnels(account: WalletAccount): Map<String, suspend (ProposalDataSource) -> Any> =
        mapOf(
            "createProposal" to { it.createProposal(account, send()) },
            "createZip321Proposal" to { it.createZip321Proposal(account, "zcash:$PEER?amount=0.001", true) },
            "createExactInputProposal" to { it.createExactInputProposal(account, send(), Zc101FakeSwapQuote(Clock.System.now())) },
            "createExactOutputProposal" to { it.createExactOutputProposal(account, send(), Zc101FakeSwapQuote(Clock.System.now())) },
        )

    private fun refusal(): Throwable =
        Class
            .forName("co.electriccoin.zcash.ui.common.model.$REFUSAL")
            .getConstructor()
            .newInstance() as Throwable

    @Test
    fun every_funnel_refuses_an_ironwood_funded_payment_into_sapling() =
        runTest {
            val letThrough =
                funnels(account()).mapNotNull { (name, call) ->
                    val refused = runCatching { call(funnel(IRONWOOD, SAPLING)) }.exceptionOrNull()
                    if (refused?.javaClass?.simpleName == REFUSAL) null else "$name -> ${refused ?: "a proposal"}"
                }
            assertEquals(emptyList(), letThrough, "an Ironwood-funded payment into Sapling must be refused by every funnel")
        }

    /** Control (passes before and after): Sapling paying Sapling adds nothing to the Sapling pool. */
    @Test
    fun a_sapling_to_sapling_payment_still_passes_every_funnel() =
        runTest {
            val refused =
                funnels(account()).mapNotNull { (name, call) ->
                    runCatching { call(funnel(SAPLING, SAPLING)) }.exceptionOrNull()?.let { "$name -> $it" }
                }
            assertEquals(emptyList(), refused)
        }

    /** Control (passes before and after): an Ironwood payment to Ironwood is untouched. */
    @Test
    fun an_ironwood_payment_still_passes_every_funnel() =
        runTest {
            val refused =
                funnels(account()).mapNotNull { (name, call) ->
                    runCatching { call(funnel(IRONWOOD, IRONWOOD)) }.exceptionOrNull()?.let { "$name -> $it" }
                }
            assertEquals(emptyList(), refused)
        }

    @Test
    fun the_builder_refusal_is_not_sent_even_when_the_wallet_list_cannot_be_read() =
        runTest {
            for (text in BUILDER_TEXTS) {
                for (ownSpends in listOf<(suspend () -> List<String>)?>(null, { error("list unreadable") }, { emptyList() })) {
                    val outcome =
                        runCatching {
                            settleSubmitFlow(ownSpends = ownSpends) {
                                throw RuntimeException("Error while creating transactions: $text")
                            }
                        }
                    val thrown = outcome.exceptionOrNull()
                    assertIs<NothingBroadcastException>(thrown, "$text -> ${outcome.getOrNull()}")
                    // ZC-4069 review round 2 (GPT 6.3 item 5): the builder cannot tell a payment into Sapling from Sapling
                    // change, so its refusal carries the change-case sentence, which is true in both.
                    assertEquals(CHANGE_TEXT, thrown.message, "the send must carry the refusal's own sentence")
                }
            }
        }

    /** Control: only the builder's whole sentence proves nothing was stored; a bare name stays "maybe sent". */
    @Test
    fun a_bare_mention_of_the_name_stays_maybe_sent() =
        runTest {
            val outcome =
                settleSubmitFlow(ownSpends = null) { throw RuntimeException("something about SaplingPoolDeposit") }
            assertIs<SubmitResult.SentUnconfirmed>(outcome)
        }

    @Test
    fun the_refusal_is_explained_in_english_and_spanish() {
        val message = assertNotNull(refusal().message)
        assertTrue("Not sent" in message && "Nothing was paid" in message && "Sapling" in message, message)
        // The chat shows it, not the generic fallback, also when only the builder's text reached it, and in Spanish.
        assertEquals(message, refusal().toZchatUserMessage("fallback"))
        for (text in BUILDER_TEXTS) {
            assertEquals(CHANGE_TEXT, RuntimeException(text).toZchatUserMessage("fallback"), text)
        }
        assertNotNull(ChatSendCopy.localizedResource(message), "no Spanish for the chat notice")
        // The Send screen maps it to its own reason, with English and Spanish text.
        assertEquals("sapling_deposit", SendStage.reasonFor(refusal()))
        val en = sendString("values", "send_dialog_error_reason_sapling_deposit")
        val es = sendString("values-es", "send_dialog_error_reason_sapling_deposit")
        assertTrue("Sapling" in en && "Sapling" in es)
        assertNotEquals(en, es)
    }

    private fun sendString(
        locale: String,
        name: String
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
        const val IRONWOOD = 4
        const val REFUSAL = "SaplingDepositException"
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
