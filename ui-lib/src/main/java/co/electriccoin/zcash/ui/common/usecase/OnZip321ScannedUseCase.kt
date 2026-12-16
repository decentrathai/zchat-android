package co.electriccoin.zcash.ui.common.usecase

import PaymentRequest
import cash.z.ecc.android.sdk.ext.convertZecToZatoshi
import co.electriccoin.zcash.ui.NavigationRouter
import co.electriccoin.zcash.ui.common.datasource.AccountDataSource
import co.electriccoin.zcash.ui.common.datasource.InsufficientFundsException
import co.electriccoin.zcash.ui.common.datasource.TransactionProposalNotCreatedException
import co.electriccoin.zcash.ui.common.datasource.Zip321Payment
import co.electriccoin.zcash.ui.common.model.KeystoneAccount
import co.electriccoin.zcash.ui.common.model.ScannedMultiPaymentException
import co.electriccoin.zcash.ui.common.model.ZashiAccount
import co.electriccoin.zcash.ui.common.repository.KeystoneProposalRepository
import co.electriccoin.zcash.ui.common.repository.ZashiProposalRepository
import co.electriccoin.zcash.ui.common.usecase.Zip321ParseUriValidationUseCase.Zip321ParseUriValidation
import co.electriccoin.zcash.ui.screen.contact.AddZashiABContactArgs
import co.electriccoin.zcash.ui.screen.error.ErrorArgs
import co.electriccoin.zcash.ui.screen.error.NavigateToErrorUseCase
import co.electriccoin.zcash.ui.screen.reviewtransaction.ReviewTransactionArgs
import co.electriccoin.zcash.ui.screen.scan.ScanArgs
import co.electriccoin.zcash.ui.screen.scan.ScanFlow.ADDRESS_BOOK
import co.electriccoin.zcash.ui.screen.scan.ScanFlow.HOMEPAGE
import co.electriccoin.zcash.ui.screen.scan.ScanFlow.RESTORE_SEED
import co.electriccoin.zcash.ui.screen.scan.ScanFlow.SEND
import co.electriccoin.zcash.ui.screen.scan.ScanFlow.ZCHAT
import co.electriccoin.zcash.ui.screen.send.Send

class OnZip321ScannedUseCase(
    private val keystoneProposalRepository: KeystoneProposalRepository,
    private val zashiProposalRepository: ZashiProposalRepository,
    private val accountDataSource: AccountDataSource,
    private val navigationRouter: NavigationRouter,
    private val prefillSend: PrefillSendUseCase,
    private val navigateToErrorUseCase: NavigateToErrorUseCase
) {
    /**
     * How many payments a scanned request asks for. A seam for the unit tests only: org.zecdev.zip321's
     * PaymentRequest is Java 21 bytecode and cannot load on the Java 17 test JVM.
     */
    internal var paymentCountOf: (Zip321ParseUriValidation.Valid) -> Int = { it.paymentCount }

    /**
     * The payment a scanned request asks for (its first; several are refused before this is read), with the
     * exact zatoshi amount, read as ProposalDataSource reads ZIP 321 payments. A seam for the unit tests only,
     * for the same reason as [paymentCountOf].
     */
    internal var scannedPaymentOf: (Zip321ParseUriValidation.Valid) -> Zip321Payment? = { scan ->
        // A parsed scan always holds its request; it is null only in a unit-test double allocated without one,
        // and reading nothing from it then keeps the Java 21 class from loading.
        val request: PaymentRequest? = scan.payment
        request?.payments?.firstOrNull()?.let { payment ->
            Zip321Payment(
                recipient = payment.recipientAddress.value,
                amount = payment.nonNegativeAmount.value.convertZecToZatoshi(),
                memo = payment.memo?.data?.decodeToString() ?: "",
            )
        }
    }

    /**
     * Handles a scanned payment request. Returns true when the scan left the scanner on screen under a sheet (an
     * error or refusal sheet): the scan is not done, and the scanner reads again once the sheet is dismissed
     * (ZC-2266). Returns false when the scan navigated away from the scanner.
     */
    suspend operator fun invoke(
        zip321: Zip321ParseUriValidation.Valid,
        scanArgs: ScanArgs
    ): Boolean {
        // One scanned payment at a time (R2-1 b): a request for several is refused whole, with a reason,
        // instead of quietly filling in payment 0 and dropping the rest.
        if (scanArgs.flow in SCANNED_PAYMENT_FLOWS) {
            val payments = paymentCountOf(zip321)
            if (payments > 1) {
                navigateToErrorUseCase(ErrorArgs.General(ScannedMultiPaymentException(payments)))
                return true
            }
        }
        when (scanArgs.flow) {
            ADDRESS_BOOK -> addressBookFlow(zip321)
            SEND ->
                if (scanArgs.isScanZip321Enabled) {
                    return sendFlow(zip321)
                } else {
                    sendFlowWithDisabledZip321(zip321)
                }

            HOMEPAGE -> return homepageFlow(zip321)
            ZCHAT -> {
                // ZIP321 is disabled for ZCHAT flow, so this shouldn't be reached
                // Just navigate back if it somehow is
                navigationRouter.back()
            }

            RESTORE_SEED -> {
                // RESTORE_SEED is handled directly in ScanZashiAddressVM before reaching here
                // Just navigate back if it somehow is
                navigationRouter.back()
            }
        }
        return false
    }

    private fun addressBookFlow(zip321: Zip321ParseUriValidation.Valid) {
        val payment =
            zip321.payment.payments.firstOrNull()
                ?: run {
                    // Malformed ZIP321 with no payments: nothing to prefill, just navigate back
                    navigationRouter.back()
                    return
                }
        navigationRouter.replace(
            AddZashiABContactArgs(
                payment.recipientAddress.value
            )
        )
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun homepageFlow(zip321: Zip321ParseUriValidation.Valid): Boolean {
        try {
            val proposal =
                when (accountDataSource.getSelectedAccount()) {
                    is KeystoneAccount -> {
                        val result = keystoneProposalRepository.createZip321Proposal(zip321.zip321Uri)
                        keystoneProposalRepository.createPCZTFromProposal()
                        result
                    }

                    is ZashiAccount -> {
                        zashiProposalRepository.createZip321Proposal(zip321.zip321Uri)
                    }
                }

            prefillSend.request(
                PrefillSendData.All(
                    amount = proposal.amount,
                    address = proposal.destination.address,
                    // The requested amount is net; a fee here would make the Send form subtract it.
                    fee = null,
                    memos =
                        proposal.memo.value
                            .takeIf { it.isNotEmpty() }
                            ?.let { listOf(it) }
                )
            )
            navigationRouter.replace(Send(), ReviewTransactionArgs)
        } catch (_: InsufficientFundsException) {
            zashiProposalRepository.clear()
            keystoneProposalRepository.clear()
            // ZC-2266: open Send with the request; the form shows the shortfall where the user can read it.
            prefillFromScan(zip321)
            navigationRouter.replace(Send())
        } catch (_: TransactionProposalNotCreatedException) {
            prefillSend.requestFromZip321(zip321.payment)
            navigationRouter.replace(Send())
            zashiProposalRepository.clear()
            keystoneProposalRepository.clear()
        } catch (e: Exception) {
            navigateToErrorUseCase(ErrorArgs.General(e))
            zashiProposalRepository.clear()
            keystoneProposalRepository.clear()
            return true
        }
        return false
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun sendFlow(zip321: Zip321ParseUriValidation.Valid): Boolean {
        try {
            val proposal =
                when (accountDataSource.getSelectedAccount()) {
                    is KeystoneAccount -> {
                        val result = keystoneProposalRepository.createZip321Proposal(zip321.zip321Uri)
                        keystoneProposalRepository.createPCZTFromProposal()
                        result
                    }

                    is ZashiAccount -> {
                        zashiProposalRepository.createZip321Proposal(zip321.zip321Uri)
                    }
                }

            prefillSend.request(
                PrefillSendData.All(
                    amount = proposal.amount,
                    address = proposal.destination.address,
                    // The requested amount is net; a fee here would make the Send form subtract it.
                    fee = null,
                    memos =
                        proposal.memo.value
                            .takeIf { it.isNotEmpty() }
                            ?.let { listOf(it) }
                )
            )
            navigationRouter.forward(ReviewTransactionArgs)
        } catch (_: InsufficientFundsException) {
            zashiProposalRepository.clear()
            keystoneProposalRepository.clear()
            // ZC-2266: back to Send with the request instead of a sheet over the scanner; the form shows
            // the shortfall where the user can read and change the request. Nothing is proposed or sent.
            prefillFromScan(zip321)
            navigationRouter.back()
        } catch (_: TransactionProposalNotCreatedException) {
            prefillSend.requestFromZip321(zip321.payment)
            navigationRouter.back()
            zashiProposalRepository.clear()
            keystoneProposalRepository.clear()
        } catch (e: Exception) {
            navigateToErrorUseCase(ErrorArgs.General(e))
            zashiProposalRepository.clear()
            keystoneProposalRepository.clear()
            return true
        }
        return false
    }

    /** Fills the Send form with the scanned payment: recipient, the exact requested zatoshi, no fee (net). */
    private fun prefillFromScan(zip321: Zip321ParseUriValidation.Valid) {
        val payment = scannedPaymentOf(zip321) ?: return
        prefillSend.request(
            PrefillSendData.All(
                amount = payment.amount,
                address = payment.recipient,
                fee = null,
                memos = payment.memo.takeIf { it.isNotEmpty() }?.let { listOf(it) }
            )
        )
    }

    private fun sendFlowWithDisabledZip321(zip321: Zip321ParseUriValidation.Valid) {
        val payment = zip321.payment.payments.firstOrNull()
        if (payment != null) {
            prefillSend.request(
                PrefillSendData.FromAddressScan(
                    address = payment.recipientAddress.value
                )
            )
        }
        // Malformed ZIP321 with no payments: skip prefill and just navigate back
        navigationRouter.back()
    }

    private companion object {
        val SCANNED_PAYMENT_FLOWS = setOf(ADDRESS_BOOK, SEND, HOMEPAGE)
    }
}
