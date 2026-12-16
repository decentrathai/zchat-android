package co.electriccoin.zcash.ui.screen.chat.viewmodel

import co.electriccoin.zcash.ui.screen.chat.crypto.E2EEncryption
import co.electriccoin.zcash.ui.screen.chat.model.ZBootMessage
import co.electriccoin.zcash.ui.screen.chat.model.ZMSGProtocol

/**
 * ZC-1274 (SPEC draft 3 2.2) — the KEX and ZBOOT memo builders, moved out of ChatViewModel so the classic senders and a
 * first contact in one transaction build the same memos, byte for byte. Pure: no store is read or written; the caller
 * supplies the conversation id, the keys and our relay identity.
 */
internal object FirstContactBundleBuilder {
    /** The signed v4 KEX memo carrying [ourPublicKey] (and, when known, our relay identity) under [convId]. */
    fun kexMemo(
        convId: String,
        ourAddress: String,
        ourPublicKey: String,
        ourPrivateKey: String,
        ourNostrPub: String?,
        ourRelay: String?,
    ): String {
        val kexPayload =
            E2EEncryption.createKEXPayload(
                ourAddress,
                ourPublicKey,
                ourPrivateKey,
                ourNostrPub,
                ourRelay,
            )
        return ZMSGProtocol.createV4KEXMessage(convId, ourAddress, kexPayload)
    }

    /** Our signed ZBOOT (relay identity [ourNostrPub] at [ourRelay], rotation [epoch]) under [convId]. */
    fun zbootMemo(
        convId: String,
        ourPriv: String,
        ourNostrPub: String,
        ourRelay: String,
        epoch: Long,
    ): String {
        val signedData = ZBootMessage.signedDataFor(convId, ourNostrPub, ourRelay, epoch)
        val sig = E2EEncryption.sign(ourPriv, signedData)
        return ZBootMessage(convId, ourNostrPub, ourRelay, sig, epoch = epoch).serialize()
    }
}
