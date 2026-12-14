package gy.pig.spark

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Registering, listing and deleting wallet webhooks against a stub SSP. */
class WebhookTests {
    private companion object {
        const val SECRET = "a-webhook-secret-of-32-chars-xyz"
        const val URL = "https://hooks.example.com/spark"
        val REGISTERED = StubSsp.Reply.Json("""{"data":{"register_wallet_webhook":{"webhook_id":"hook-1"}}}""")
        val COOP_EXIT = listOf(SparkWalletWebhookEventType.COOP_EXIT_FINISHED)
    }

    /**
     * How a call against the stub went: how it ended, the body of every call that reached the
     * SSP, and the sign-ins.
     */
    private class Run<T>(val outcome: Result<T>, val bodies: List<String>, val signIns: Int) {
        val error: Throwable? get() = outcome.exceptionOrNull()

        /** The `input` variable of call [index]. */
        fun input(index: Int): JSONObject? = bodies.getOrNull(index)?.let { JSONObject(it).optJSONObject("variables")?.optJSONObject("input") }
    }

    /** [body] on a wallet whose SSP is a stub answering [replies]. */
    private fun <T> against(vararg replies: StubSsp.Reply, body: suspend (SparkWallet) -> T): Run<T> = runBlocking {
        val ssp = StubSsp(replies.toList())
        val outcome = withFakeOperator(FakeOperatorState { false }, ssp = ssp) { wallet -> runCatching { body(wallet) } }
        Run(outcome, ssp.bodies, ssp.signIns)
    }

    @Test(timeout = 60_000)
    fun aRegistrationSendsTheUrlTheSecretAndEachEventTypeOnceAndReturnsTheWebhooksId() {
        val run = against(REGISTERED) { wallet ->
            wallet.registerWebhook(
                URL,
                SECRET,
                listOf(
                    SparkWalletWebhookEventType.LIGHTNING_RECEIVE_FINISHED,
                    SparkWalletWebhookEventType.LIGHTNING_SEND_FINISHED,
                    SparkWalletWebhookEventType.LIGHTNING_RECEIVE_FINISHED,
                ),
            )
        }
        assertEquals("hook-1", run.outcome.getOrThrow())
        assertEquals(1, run.bodies.size)
        val input = run.input(0) ?: throw AssertionError("no input in ${run.bodies}")
        assertEquals(URL, input.getString("url"))
        assertEquals(SECRET, input.getString("secret"))
        val types = input.getJSONArray("event_types")
        assertEquals(listOf("SPARK_LIGHTNING_RECEIVE_FINISHED", "SPARK_LIGHTNING_SEND_FINISHED"), List(types.length()) { types.getString(it) })
        assertTrue(run.bodies[0].contains("register_wallet_webhook"))
    }

    @Test(timeout = 60_000)
    fun aRegistrationIsSentOnceNotAgainAfterA502OrALostConnectionOnlyAfterARefusedSession() {
        for (reply in listOf(StubSsp.Reply.HttpStatus(502), StubSsp.Reply.ConnectionLost)) {
            val run = against(reply, REGISTERED) { wallet -> wallet.registerWebhook(URL, SECRET, SparkWalletWebhookEventType.ALL) }
            assertTrue("$reply", run.outcome.isFailure)
            assertEquals("$reply", 1, run.bodies.size)
        }
        val refused = against(StubSsp.Reply.HttpStatus(401), REGISTERED) { wallet -> wallet.registerWebhook(URL, SECRET, COOP_EXIT) }
        assertEquals("hook-1", refused.outcome.getOrNull())
        assertEquals(2, refused.bodies.size)
        assertEquals(2, refused.signIns)
    }

    @Test(timeout = 60_000)
    fun aUrlSecretEventListOrIdTheSspWouldRefuseOrThatWouldLeakIsRefusedBeforeAnythingIsSent() {
        val urls = listOf(
            "http://hooks.example.com/spark",
            "https://user:pass@hooks.example.com/spark",
            "https:///spark",
            "ftp://hooks.example.com",
            // Not a URL at all.
            "https://hooks example.com/spark",
        )
        for (url in urls) {
            val run = against(REGISTERED) { wallet -> wallet.registerWebhook(url, SECRET, COOP_EXIT) }
            assertTrue("$url gave ${run.error}", run.error is SparkError.InvalidArgument)
            assertTrue(url, run.bodies.isEmpty() && run.signIns == 0)
        }
        val shortSecret = against(REGISTERED) { wallet -> wallet.registerWebhook(URL, "s".repeat(15), COOP_EXIT) }
        assertTrue("${shortSecret.error}", shortSecret.error is SparkError.InvalidArgument)
        val shortestSecret = against(REGISTERED) { wallet -> wallet.registerWebhook(URL, "s".repeat(16), COOP_EXIT) }
        assertEquals("hook-1", shortestSecret.outcome.getOrNull())
        val noEvents = against(REGISTERED) { wallet -> wallet.registerWebhook(URL, SECRET, emptyList()) }
        assertTrue("${noEvents.error}", noEvents.error is SparkError.InvalidArgument)
        val noId = against(REGISTERED) { wallet -> wallet.deleteWebhook("") }
        assertTrue("${noId.error}", noId.error is SparkError.InvalidArgument)
        assertTrue(shortSecret.bodies.isEmpty() && noEvents.bodies.isEmpty() && noId.bodies.isEmpty())
    }

    @Test(timeout = 60_000)
    fun theSecretIsInNoErrorEvenOneTheSspQuotesItIn() {
        val run = against(StubSsp.Reply.GraphQLError("secret $SECRET is too weak", null)) { wallet -> wallet.registerWebhook(URL, SECRET, COOP_EXIT) }
        val error = run.error ?: throw AssertionError("the SSP refused the registration")
        assertFalse(error.toString().contains(SECRET))
        assertFalse(error.message.orEmpty().contains(SECRET))
        assertTrue(error.toString(), error.toString().contains("<secret>"))
        // Nor in a cause, which a crash report would print.
        assertTrue(generateSequence(error.cause) { it.cause }.none { SECRET in it.toString() })
    }

    @Test(timeout = 60_000)
    fun aRegistrationAnsweredWithoutAnIdIsReportedTheWebhookMayExist() {
        for (answer in listOf("""{"data":{"register_wallet_webhook":{}}}""", """{"data":{"register_wallet_webhook":{"webhook_id":""}}}""")) {
            val run = against(StubSsp.Reply.Json(answer)) { wallet -> wallet.registerWebhook(URL, SECRET, COOP_EXIT) }
            assertTrue("$answer gave ${run.error}", run.error is SparkError.InvalidResponse)
        }
    }

    @Test(timeout = 60_000)
    fun theListKeepsTheSspsWebhooksEventsThisSdkDoesNotKnowIncludedAMalformedListIsRefused() {
        val listed = """
            {"data":{"wallet_webhooks":{"webhooks":[
              {"webhook_id":"hook-1","url":"https://a.example.com","event_types":["SPARK_COOP_EXIT_FINISHED"]},
              {"webhook_id":"hook-2","url":"https://b.example.com","event_types":["SPARK_LIGHTNING_SEND_FINISHED","SPARK_LATER_EVENT"]}
            ]}}}
        """
        val run = against(StubSsp.Reply.Json(listed)) { wallet -> wallet.listWebhooks() }
        assertEquals(
            listOf(
                SparkWalletWebhook("hook-1", "https://a.example.com", COOP_EXIT),
                SparkWalletWebhook(
                    "hook-2",
                    "https://b.example.com",
                    listOf(SparkWalletWebhookEventType.LIGHTNING_SEND_FINISHED, SparkWalletWebhookEventType("SPARK_LATER_EVENT")),
                ),
            ),
            run.outcome.getOrThrow(),
        )
        val none = against(StubSsp.Reply.Json("""{"data":{"wallet_webhooks":{"webhooks":[]}}}""")) { wallet -> wallet.listWebhooks() }
        assertTrue(none.outcome.getOrThrow().isEmpty())
        for (
        malformed in listOf(
            """{"data":{"wallet_webhooks":{"webhooks":[{"webhook_id":"hook-1","event_types":[]}]}}}""",
            """{"data":{"wallet_webhooks":null}}""",
            // Values org.json would coerce to strings if read leniently.
            """{"data":{"wallet_webhooks":{"webhooks":[{"webhook_id":null,"url":"https://a.example.com","event_types":[]}]}}}""",
            """{"data":{"wallet_webhooks":{"webhooks":[{"webhook_id":"hook-1","url":"https://a.example.com","event_types":[7]}]}}}""",
        )
        ) {
            val run = against(StubSsp.Reply.Json(malformed)) { wallet -> wallet.listWebhooks() }
            assertTrue("$malformed gave ${run.error}", run.error is SparkError.InvalidResponse)
        }
    }

    @Test(timeout = 60_000)
    fun aDeletionSendsTheIdAndReturnsWhetherTheSspDeletedTheWebhook() {
        val deleted = against(StubSsp.Reply.Json("""{"data":{"delete_wallet_webhook":{"success":true}}}""")) { wallet -> wallet.deleteWebhook("hook-1") }
        assertTrue(deleted.outcome.getOrThrow())
        assertEquals("hook-1", deleted.input(0)?.optString("webhook_id"))
        val kept = against(StubSsp.Reply.Json("""{"data":{"delete_wallet_webhook":{"success":false}}}""")) { wallet -> wallet.deleteWebhook("hook-1") }
        assertFalse(kept.outcome.getOrThrow())
        for (malformed in listOf("""{"data":{"delete_wallet_webhook":{}}}""", """{"data":{"delete_wallet_webhook":{"success":"true"}}}""")) {
            val run = against(StubSsp.Reply.Json(malformed)) { wallet -> wallet.deleteWebhook("hook-1") }
            assertTrue("$malformed gave ${run.error}", run.error is SparkError.InvalidResponse)
        }
    }
}
