package co.electriccoin.zcash.ui.screen.balances.spendable

import cash.z.ecc.android.sdk.model.TransactionId
import cash.z.ecc.android.sdk.model.Zatoshi
import co.electriccoin.zcash.ui.R
import co.electriccoin.zcash.ui.common.datasource.MessageAvailabilityDataSourceImpl
import co.electriccoin.zcash.ui.common.model.ShieldTransparentFixture.zashi
import co.electriccoin.zcash.ui.common.model.ShieldTransparentFixture.zip317ShieldFee
import co.electriccoin.zcash.ui.common.model.ZashiAccount
import co.electriccoin.zcash.ui.common.repository.Transaction
import co.electriccoin.zcash.ui.common.repository.TransactionRepository
import co.electriccoin.zcash.ui.common.repository.ZashiProposalRepositoryImpl
import co.electriccoin.zcash.ui.common.usecase.GetTransactionsUseCase
import co.electriccoin.zcash.ui.common.usecase.ShieldFundsUseCase
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeAccountDataSource
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeApplicationStateProvider
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeExchangeRateRepository
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeKeystoneProposalRepository
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeMetadataRepository
import co.electriccoin.zcash.ui.common.usecase.Zc101FakeZashiSpendingKeyDataSource
import co.electriccoin.zcash.ui.common.usecase.Zc101RecordingNavigationRouter
import co.electriccoin.zcash.ui.common.usecase.Zc101RecordingProposalDataSource
import co.electriccoin.zcash.ui.design.util.StringResource
import co.electriccoin.zcash.ui.screen.balances.BalanceWidgetArgs
import co.electriccoin.zcash.ui.screen.balances.BalanceWidgetVM
import co.electriccoin.zcash.ui.screen.chat.view.ChatResourceText
import co.electriccoin.zcash.ui.screen.error.NavigateToErrorUseCase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ZC-2985 (high) and ZC-2986 (medium), owner decision W-276: offer Shield whenever the transparent amount is above the shield
 * fee, show the fee and what you get; below the fee say it is too small to shield.
 *
 * At HEAD a wallet whose only ZEC is 100,000 transparent zat or less counts it as dust (WalletAccount.isAllShielded,
 * BalanceWidgetVM.isAllSpendable): the wallet headline shows no Spendable button, and the Spendable sheet says "All your
 * funds are shielded and spendable." with no Shield action. Above 100,000 the sheet offers Shield at "Typical fee:
 * 0.001 ZEC" (Zatoshi.typicalFee = 100,000), while ZIP 317 shielding of one UTXO costs 15,000 (5,000 x (UTXOs + 2)).
 *
 * Wanted:
 * - the headline's Spendable button shows for a transparent-only wallet (100,000 and 10,000 zat);
 * - at 100,000 (one UTXO) the sheet offers Shield and never says all funds are shielded;
 * - at 10,000 (below the 15,000 fee) no Shield, no "all shielded", and the text `balance_action_transparent_too_small`
 *   (new, EN + ES under app-texts; its wording is the implementer's);
 * - the fee the sheet quotes is the ZIP 317 fee of the wallet's UTXOs (15,000 for one), never 100,000, and the sheet shows
 *   what the user gets (transparent minus fee) somewhere: its message, a row, or the Shield button's amount;
 * - the Shield-funds info screen (ShieldFundsInfoView) no longer quotes Zatoshi.typicalFee.
 *
 * Texts are resolved to their English resource text; amounts render as "N zat". All addresses are synthetic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransparentOnlyWalletSpendableSheetTest {
    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // ------------------------------------------------------------------ ZC-2985: the headline button

    @Test
    fun `ZC-2985 the headline shows the Spendable button for 100,000 transparent zat and nothing shielded`() {
        val button = widget(zashi(transparent = 100_000)).button
        assertNotNull(button, "100,000 zat is in the headline, none of it spendable, and no Spendable button leads to Shield")
        assertEquals(Zatoshi(0), button.amount ?: Zatoshi(0), "nothing of it is spendable")
    }

    @Test
    fun `ZC-2985 the headline shows the Spendable button for 10,000 transparent zat too small to shield`() {
        assertNotNull(
            widget(zashi(transparent = 10_000)).button,
            "10,000 zat is in the headline, none of it spendable, and nothing on screen says it is too small to shield",
        )
    }

    /** Control: an Ironwood-only wallet has nothing to explain. */
    @Test
    fun `control - an Ironwood-only wallet shows no Spendable button`() {
        assertNull(widget(zashi(transparent = 0, ironwood = 200_000)).button)
    }

    // ------------------------------------------------------------------ ZC-2985: the Spendable sheet

    @Test
    fun `ZC-2985 the sheet offers Shield for 100,000 transparent zat and never says all funds are shielded`() {
        val state = sheet(zashi(transparent = 100_000))

        val message = english(state.message)
        assertFalse(ALL_SHIELDED in message, "100,000 zat is transparent, yet the sheet says: \"$message\"")
        assertNotNull(state.shieldButton, "100,000 zat is above the 15,000 fee of one UTXO, yet the sheet has no Shield")
    }

    @Test
    fun `ZC-2985 below the fee the sheet says it is too small to shield, not all shielded`() {
        val state = sheet(zashi(transparent = 10_000))

        val message = english(state.message)
        assertFalse(ALL_SHIELDED in message, "10,000 zat is transparent, yet the sheet says: \"$message\"")
        assertNull(state.shieldButton, "10,000 zat cannot pay the 15,000 shield fee, yet the sheet offers Shield")
        val tooSmall = ChatResourceText.strings("values")[TOO_SMALL_KEY]
        assertNotNull(tooSmall, "values/ has no $TOO_SMALL_KEY (W-276: below the fee say it is too small to shield)")
        val tooSmallHead = tooSmall.substringBefore("%").trim()
        assertTrue(tooSmallHead.isNotEmpty() && tooSmallHead in message, "the sheet does not say $TOO_SMALL_KEY: \"$message\"")
    }

    @Test
    fun `ZC-2985 the too-small text exists in English and Spanish with the same placeholders`() {
        val en = ChatResourceText.strings("values")[TOO_SMALL_KEY]
        val es = ChatResourceText.strings("values-es")[TOO_SMALL_KEY]
        assertNotNull(en, "values/ has no $TOO_SMALL_KEY")
        assertNotNull(es, "values-es/ has no $TOO_SMALL_KEY")
        assertFalse(en == es, "$TOO_SMALL_KEY: the Spanish is a translation, not a copy")
        assertEquals(placeholders(en), placeholders(es), "$TOO_SMALL_KEY: the same placeholders in both languages")
    }

    // ------------------------------------------------------------------ ZC-2986: the fee and what you get

    @Test
    fun `ZC-2986 the sheet quotes the ZIP 317 fee of one UTXO and what the user gets`() {
        val transparent = 150_000L
        val fee = zip317ShieldFee(1)
        val state = sheet(zashi(transparent = transparent))

        val message = english(state.message)
        val shield = assertNotNull(state.shieldButton, "fixture: 150,000 zat is offered Shield at HEAD too")
        assertFalse("100000 zat" in message, "the sheet quotes Zatoshi.typicalFee (100,000) as the fee: \"$message\"")
        assertTrue("$fee zat" in message, "the sheet does not quote the ZIP 317 fee of one UTXO ($fee zat): \"$message\"")
        val net = transparent - fee
        val shown =
            listOf(message) +
                state.rows.map { english(it.value) } +
                "${shield.amount.value} zat"
        assertTrue(
            shown.any { "$net zat" in it },
            "the sheet does not show what the user gets ($transparent - $fee = $net zat): $shown",
        )
    }

    @Test
    fun `ZC-2986 the Shield-funds info screen no longer quotes the 100,000 typical fee`() {
        val view = ChatResourceText.source(SHIELD_INFO_VIEW)
        assertFalse(
            "Zatoshi.typicalFee" in view,
            "ShieldFundsInfoView quotes Zatoshi.typicalFee (100,000) while a ZIP 317 shield of one UTXO costs 15,000",
        )
        assertFalse(
            "Zatoshi.typicalFee" in ChatResourceText.source(SPENDABLE_VM),
            "SpendableBalanceVM quotes Zatoshi.typicalFee (100,000) as the shield fee",
        )
    }

    // ------------------------------------------------------------------ harness

    private fun widget(account: ZashiAccount) =
        BalanceWidgetVM(
            args = BalanceWidgetArgs(showDust = true, isBalanceButtonEnabled = true, isExchangeRateButtonEnabled = false),
            accountDataSource = Zc101FakeAccountDataSource(account),
            exchangeRateRepository = Zc101FakeExchangeRateRepository(),
            navigationRouter = Zc101RecordingNavigationRouter(),
        ).state.value

    private class NoTransactions : TransactionRepository {
        override val transactions: Flow<List<Transaction>?> = flowOf(null)

        override suspend fun getMemos(transaction: Transaction): List<String> = emptyList()

        override fun observeTransaction(txId: String): Flow<Transaction?> = flowOf(null)

        override fun observeTransactionsByMemo(memo: String): Flow<List<TransactionId>?> = flowOf(null)

        override suspend fun getTransactions(): List<Transaction> = emptyList()

        override suspend fun getAllRecipientAddresses(transaction: Transaction): List<String> = emptyList()
    }

    private fun sheet(account: ZashiAccount): SpendableBalanceState {
        val accountDataSource = Zc101FakeAccountDataSource(account)
        val router = Zc101RecordingNavigationRouter()
        val vm =
            SpendableBalanceVM(
                accountDataSource = accountDataSource,
                getTransactions = GetTransactionsUseCase(NoTransactions(), Zc101FakeMetadataRepository()),
                navigationRouter = router,
                shieldFunds =
                    ShieldFundsUseCase(
                        keystoneProposalRepository = Zc101FakeKeystoneProposalRepository(),
                        zashiProposalRepository =
                            ZashiProposalRepositoryImpl(
                                accountDataSource = accountDataSource,
                                proposalDataSource = Zc101RecordingProposalDataSource(),
                                zashiSpendingKeyDataSource = Zc101FakeZashiSpendingKeyDataSource(),
                            ),
                        navigationRouter = router,
                        accountDataSource = accountDataSource,
                        navigateToError = NavigateToErrorUseCase(router),
                        messageAvailabilityDataSource =
                            MessageAvailabilityDataSourceImpl(Zc101FakeApplicationStateProvider()),
                    ),
            )
        return checkNotNull(vm.state.value)
    }

    private fun placeholders(text: String): Set<String> = Regex("""%(\d+)\$([sd])""").findAll(text).map { it.value }.toSet()

    /** The English text of [resource], resource strings looked up by name in ui-lib's values/ files. */
    private fun english(resource: StringResource): String =
        when (resource) {
            is StringResource.ByResource -> {
                val template = englishById[resource.resource] ?: "<string ${resource.resource}>"
                resource.args.foldIndexed(template) { index, text, arg ->
                    val value = if (arg is StringResource) english(arg) else arg.toString()
                    text.replace("%${index + 1}\$s", value).replace("%${index + 1}\$d", value)
                }
            }
            is StringResource.ByString -> resource.value
            is StringResource.ByZatoshi -> "${resource.zatoshi.value} zat"
            else -> composite(resource)?.joinToString("") { english(it) } ?: resource.toString()
        }

    /** The parts of the private CompositeStringResource that `a + b` builds, or null for anything else. */
    @Suppress("UNCHECKED_CAST")
    private fun composite(resource: StringResource): List<StringResource>? =
        runCatching {
            resource.javaClass
                .getDeclaredField("resources")
                .apply { isAccessible = true }
                .get(resource) as List<StringResource>
        }.getOrNull()

    private companion object {
        const val ALL_SHIELDED = "All your funds are shielded and spendable."
        const val TOO_SMALL_KEY = "balance_action_transparent_too_small"
        const val SHIELD_INFO_VIEW = "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/home/shieldfunds/ShieldFundsInfoView.kt"
        const val SPENDABLE_VM = "ui-lib/src/main/java/co/electriccoin/zcash/ui/screen/balances/spendable/SpendableBalanceVM.kt"

        /** Every English `<string>` in ui-lib, by resource id. */
        val englishById: Map<Int, String> by lazy {
            val byName = ChatResourceText.strings("values")
            R.string::class.java.fields
                .mapNotNull { field -> byName[field.name]?.let { field.getInt(null) to it } }
                .toMap()
        }
    }
}
