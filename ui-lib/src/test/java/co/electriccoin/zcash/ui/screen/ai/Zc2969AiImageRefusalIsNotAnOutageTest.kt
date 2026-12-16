package co.electriccoin.zcash.ui.screen.ai

import co.electriccoin.zcash.ui.screen.ai.AiApiClient.Companion.SERVICE_UNAVAILABLE_MESSAGE
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * ZC-2969: a Venice image model that refuses a prompt for its content rules read as "The AI service is temporarily
 * unavailable. Please try again later."
 *
 * WHY THIS FAILS TODAY: the backend relays Venice's 422 as 502 {"error":"Venice error (422)","detail":"<Venice body>"};
 * AiApiClient.image() hands it to readableHttpFailure, and isServiceOutage takes every error that starts with "Venice"
 * for an outage, so the user reads SERVICE_UNAVAILABLE_MESSAGE. The 429 and the 200-without-an-image sentences are
 * English literals in Kotlin with no resource, so Spanish users read English.
 *
 * THE CONTRACT:
 *  - a 502 "Venice error (422)" whose detail names the content policy (a sentence, or the CONTENT_POLICY_VIOLATION code)
 *    is ImageResult.Failure([REFUSED_EN]) — the English of ai_image_content_refused, word for word;
 *  - a 502 "Venice error (503)" and a 500 stay the outage sentence;
 *  - a 200 without an image is a refusal too, but NOT the 502 text: the backend keeps the charge on a 200 (server.ts
 *    image route: success:true, no refund when images is empty), so it must not say "You were not charged"; the 502 is
 *    refunded on every non-2xx (server.ts "Refund the reservation on Venice failure"), so that one may;
 *  - the refusal, the 429 and the no-image sentences each have a resource in values and values-es, the English one
 *    equal to what the client returns, and localizeAiMessage(text, localized) swaps each for localized[key]; the
 *    composable reads each R.string.
 *
 * All hosts and tokens are synthetic.
 */
class Zc2969AiImageRefusalIsNotAnOutageTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun a_content_policy_refusal_relayed_as_502_reads_as_a_refusal_not_an_outage() =
        runBlocking {
            val client = clientFor(server)
            listOf(RELAY_POLICY_SENTENCE, RELAY_POLICY_CODE).forEach { body ->
                server.enqueue(json(502, body))
                val result = client.image(TOKEN, IMAGE_MODEL, "a lighthouse")
                assertEquals(ImageResult.Failure(REFUSED_EN), result, "body: $body")
            }
        }

    @Test
    fun a_real_outage_still_reads_as_an_outage() =
        runBlocking {
            val client = clientFor(server)
            listOf(
                json(502, """{"error":"Venice error (503)","detail":"Service Unavailable"}"""),
                json(500, """{"error":"Internal"}"""),
            ).forEach { response ->
                server.enqueue(response)
                assertEquals(ImageResult.Failure(SERVICE_UNAVAILABLE_MESSAGE), client.image(TOKEN, IMAGE_MODEL, "a lighthouse"))
            }
        }

    @Test
    fun a_200_without_an_image_is_a_refusal_that_does_not_claim_no_charge() =
        runBlocking {
            val client = clientFor(server)
            server.enqueue(json(200, NO_IMAGE_200))
            val error = (client.image(TOKEN, IMAGE_MODEL, "a lighthouse") as ImageResult.Failure).error

            assertNotEquals(SERVICE_UNAVAILABLE_MESSAGE, error)
            assertFalse("not charged" in error.lowercase(), "the server keeps the charge on a 200: $error")
            assertEquals(aiSignInText(NO_IMAGE_KEY), error, "the no-image text must be its resource word for word")
            assertFalse("no se te ha cobrado" in aiSignInText(NO_IMAGE_KEY, "values-es").lowercase())
        }

    @Test
    fun the_refusal_text_is_the_approved_wording_in_english_and_spanish() {
        assertEquals(REFUSED_EN, aiSignInText(REFUSED_KEY))
        assertEquals(REFUSED_ES, aiSignInText(REFUSED_KEY, "values-es"))
    }

    @Test
    fun the_429_and_no_image_sentences_are_resources_translated_to_spanish() =
        runBlocking {
            val client = clientFor(server)
            server.enqueue(json(429, """{"error":"Venice error (429)","detail":"Too many requests"}"""))
            val rateLimited = (client.image(TOKEN, IMAGE_MODEL, "a lighthouse") as ImageResult.Failure).error
            assertEquals(aiSignInText(RATE_LIMITED_KEY), rateLimited, "the 429 text must be its resource word for word")

            listOf(REFUSED_KEY, RATE_LIMITED_KEY, NO_IMAGE_KEY).forEach { key ->
                val spanish = aiSignInText(key, "values-es")
                assertTrue(spanish.isNotBlank(), "$key is empty in Spanish")
                assertNotEquals(aiSignInText(key), spanish, "$key is not translated")
            }
        }

    @Test
    fun localize_ai_message_swaps_each_image_sentence_and_the_composable_reads_each_key() {
        listOf(REFUSED_KEY, RATE_LIMITED_KEY, NO_IMAGE_KEY).forEach { key ->
            val english = aiSignInText(key)
            val spanish = aiSignInText(key, "values-es")
            assertEquals(spanish, localizeAiMessage(english, mapOf(key to spanish)), "$key is not swapped")
        }
        val source = AiSignInApi.read(AiSignInApi.mainAiFile("AiUserMessages.kt"))
        listOf(REFUSED_KEY, RATE_LIMITED_KEY, NO_IMAGE_KEY).forEach { key ->
            assertTrue("R.string.$key" in source, "localizedAiMessage does not read $key")
        }
    }

    private companion object {
        const val TOKEN = "synthetic-bearer-token"
        const val IMAGE_MODEL = "synthetic-image-model"

        const val REFUSED_KEY = "ai_image_content_refused"
        const val RATE_LIMITED_KEY = "ai_rate_limited"
        const val NO_IMAGE_KEY = "ai_image_none_returned"

        const val REFUSED_EN =
            "This model won't make that. Its content rules blocked the request. You were not charged. " +
                "Try different wording or pick another model."
        const val REFUSED_ES =
            "Este modelo no genera eso. Sus normas de contenido bloquearon la solicitud. No se te ha cobrado. " +
                "Prueba con otras palabras o elige otro modelo."

        // What the backend sends: 502 {error:"Venice error (422)", detail: first 300 chars of Venice's body}.
        const val RELAY_POLICY_SENTENCE =
            """{"error":"Venice error (422)","detail":"{\"error\":\"Your prompt violates the content policy of this """ +
                """model. Please modify your prompt and try again.\"}"}"""
        const val RELAY_POLICY_CODE =
            """{"error":"Venice error (422)","detail":"{\"code\":\"CONTENT_POLICY_VIOLATION\",\"error\":\"The """ +
                """request was blocked by the model's content filter.\"}"}"""

        // The backend's 200 when Venice returned no images: data is empty, the charge is kept.
        const val NO_IMAGE_200 =
            """{"created":1764100000,"data":[],"zchat_meta":{"chargedMicroUsd":"40000","chargedUsd":0.04,""" +
                """"balanceAfterMicroUsd":"960000","balanceAfterUsd":0.96}}"""

        fun json(
            code: Int,
            body: String
        ) = MockResponse()
            .setResponseCode(code)
            .setHeader("Content-Type", "application/json; charset=utf-8")
            .setBody(body)

        /** A real client whose https base URL is swapped for the local server after construction. */
        fun clientFor(server: MockWebServer): AiApiClient {
            val client = AiApiClient("https://ai.synthetic.invalid")
            AiApiClient::class.java
                .getDeclaredField("baseUrl")
                .apply { isAccessible = true }
                .set(client, server.url("/").toString().trimEnd('/'))
            return client
        }
    }
}
