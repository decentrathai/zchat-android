package co.electriccoin.zcash.ui.screen.ai

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ZC-2686 (owner W-163.3, DECISIONS_CURRENT): accounts of 2.12.4 and 2.13.0 get no new trial once 2.13.1 ships; the
 * 2.13.1 app claims its trial by sending "trial": "later" in the AI key sign-in body when it opens an account
 * (create true), and adds nothing to a sign-in that opens none (create false). The other fields stay as they are, so the
 * server keeps reading what 2.12.4 sends (compat-2124). Every key and account is synthetic.
 */
class AiSignInClaimsTheTrialLaterTest {
    private val signIns = mutableListOf<JSONObject>()

    private val access =
        AiAccountAccess(
            prefs = AiTabAccessFixture.bareStore(),
            seed = { ByteArray(SEED_BYTES) { it.toByte() } },
            candidates = { emptyList() },
            ownerTag = { "a".repeat(SEED_BYTES) },
            scopeCounter = { 0L },
            walletSaved = { true },
            clock = { NOW },
            send = { _, path, _, body ->
                when (path) {
                    AiTabAccessFixture.CHALLENGE_PATH -> OK to AiTabAccessFixture.CHALLENGE_ANSWER
                    AiTabAccessFixture.SIGN_IN_PATH -> {
                        signIns += JSONObject(body.orEmpty())
                        OK to """{"userId":"acct_SYNTHETIC-trial","token":"synthetic-token-${signIns.size}","created":true}"""
                    }
                    else -> OK to "{}"
                }
            },
        )

    @Test
    fun `a sign-in that opens an account claims the trial with trial later`() {
        runBlocking { access.open() }

        val body = signIns.single()
        assertTrue("this sign-in should open an account", body.getBoolean(FIELD_CREATE))
        assertTrue("the sign-in that opens an account sends no trial field", body.has(FIELD_TRIAL))
        assertEquals("the trial is claimed as", TRIAL_LATER, body.opt(FIELD_TRIAL))
        assertEquals(setOf("challengeId", "publicKey", "signature", FIELD_CREATE, FIELD_TRIAL), body.keys().asSequence().toSet())
    }

    @Test
    fun `a sign-in that opens no account sends no trial field`() {
        runBlocking {
            access.open()
            // A once-linked account that shows no key: the wallet's key signs in without opening an account.
            access.onBalance(null, false)
        }

        assertEquals("expected the opening sign-in and one without create", 2, signIns.size)
        val body = signIns.last()
        assertFalse("this sign-in should open no account", body.getBoolean(FIELD_CREATE))
        assertFalse("a sign-in that opens no account carries a trial field", body.has(FIELD_TRIAL))
        assertEquals(setOf("challengeId", "publicKey", "signature", FIELD_CREATE), body.keys().asSequence().toSet())
    }

    private companion object {
        const val OK = 200
        const val SEED_BYTES = 64
        const val NOW = 1_791_800_000_000L
        const val FIELD_CREATE = "create"
        const val FIELD_TRIAL = "trial"
        const val TRIAL_LATER = "later"
    }
}
