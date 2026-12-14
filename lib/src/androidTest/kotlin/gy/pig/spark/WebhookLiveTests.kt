package gy.pig.spark

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Wallet A's webhooks on mainnet. Moves no sats. Port of the Swift SDK's `WebhookLiveTests`. */
@RunWith(AndroidJUnit4::class)
class WebhookLiveTests {
    @Before
    fun setUp() {
        TestConfig.requireMnemonics()
    }

    /** Lists wallet A's webhooks. Read-only. */
    @Test(timeout = 60_000)
    fun listsWalletAsWebhooks() = liveTest {
        val webhooks = withWallet(TestConfig.walletAMnemonic) { it.listWebhooks() }
        println("Wallet A has ${webhooks.size} webhook(s): ${webhooks.map { it.eventTypes }}")
        assertTrue("$webhooks", webhooks.size <= 5)
    }

    /**
     * Changes wallet A's settings: registers a webhook to an address nobody answers, then deletes
     * it.
     */
    @Test(timeout = 120_000)
    fun registersListsAndDeletesAWebhook() = liveTest {
        withWallet(TestConfig.walletAMnemonic) { wallet ->
            // A sixth webhook would silently delete the oldest: stop first.
            assertTrue("wallet A already has 5 webhooks", wallet.listWebhooks().size < 5)
            val url = "https://example.com/spark-kotlin-sdk-webhook-test/${UUID.randomUUID()}"
            val id = try {
                wallet.registerWebhook(url, UUID.randomUUID().toString(), listOf(SparkWalletWebhookEventType.COOP_EXIT_FINISHED))
            } catch (e: Exception) {
                // The registration may have gone through although its answer did not.
                deleteWebhooks(wallet, url)
                throw e
            }
            try {
                val hook = wallet.listWebhooks().firstOrNull { it.id == id }
                assertEquals(url, hook?.url)
                assertEquals(listOf(SparkWalletWebhookEventType.COOP_EXIT_FINISHED), hook?.eventTypes)
                assertTrue(wallet.deleteWebhook(id))
                assertFalse(wallet.listWebhooks().any { it.id == id })
            } catch (e: Throwable) {
                // A failed check leaves the webhook: delete it all the same.
                deleteWebhooks(wallet, url)
                throw e
            }
            // The SSP answers with an error for a webhook it no longer holds (seen 2026-12-14).
            try {
                val again = wallet.deleteWebhook(id)
                println("Deleting it again: $again")
                assertFalse(again)
            } catch (e: Exception) {
                println("Deleting it again: $e")
            }
        }
    }

    /** Deletes every webhook of [wallet] for [url], as far as the SSP lets it. */
    private suspend fun deleteWebhooks(wallet: SparkWallet, url: String) {
        for (hook in runCatching { wallet.listWebhooks() }.getOrDefault(emptyList()).filter { it.url == url }) {
            runCatching { wallet.deleteWebhook(hook.id) }
        }
    }
}
