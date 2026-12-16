package co.electriccoin.zcash.ui.screen.chat.viewmodel

import org.json.JSONObject

/**
 * ZC-691 (spec draft 4 section 4; fixture migration approved by the orchestrator under W-197) — since 2.13.1 a group's
 * stored creator key is obeyed only with the source that proved it, `creator_pub_src` =
 * `<letter>:<first 16 hex of SHA-256(creator_pub)>` ([Src.hash16]): `j` joined on 2.13 through the chat at the
 * admin's address, `p` that chat was proven, `c` the Confirm tap. The fixtures that model a trusted admin write the
 * letter that fits their story through [trustedRecord]. A build before ZC-691 ignores the field.
 */
internal object TrustedAdminSource {
    const val JOINED = "j"
    const val PROVEN = "p"
    const val CONFIRMED = "c"

    /**
     * [recordJson] (a stored group record) with the source [letter] for the creator key it stores; unchanged when it
     * stores none.
     */
    fun trustedRecord(
        recordJson: String,
        letter: String,
    ): String {
        val json = JSONObject(recordJson)
        val key = json.optString("creator_pub", "").ifEmpty { return recordJson }
        return json.put(Src.SRC_KEY, "$letter:${Src.hash16(key)}").toString()
    }

    /** [recordJson] without any stored source: a record as 2.13.0 or 2.12.4 wrote it. */
    fun withoutSource(recordJson: String): String = JSONObject(recordJson).apply { remove(Src.SRC_KEY) }.toString()
}
