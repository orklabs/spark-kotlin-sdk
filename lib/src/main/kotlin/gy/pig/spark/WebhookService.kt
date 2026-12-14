package gy.pig.spark

import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URISyntaxException

/**
 * An event a wallet webhook is called for. Each is sent when its flow finishes, whichever way it
 * ended; the call says how. Values the SSP adds later are kept as they come.
 */
public data class SparkWalletWebhookEventType(val rawValue: String) {
    override fun toString(): String = rawValue

    public companion object {
        /** A Lightning payment to this wallet finished. */
        public val LIGHTNING_RECEIVE_FINISHED: SparkWalletWebhookEventType = SparkWalletWebhookEventType("SPARK_LIGHTNING_RECEIVE_FINISHED")

        /** A Lightning payment from this wallet finished. */
        public val LIGHTNING_SEND_FINISHED: SparkWalletWebhookEventType = SparkWalletWebhookEventType("SPARK_LIGHTNING_SEND_FINISHED")

        /** A withdrawal (cooperative exit) finished. */
        public val COOP_EXIT_FINISHED: SparkWalletWebhookEventType = SparkWalletWebhookEventType("SPARK_COOP_EXIT_FINISHED")

        /** A static deposit claim finished. */
        public val STATIC_DEPOSIT_FINISHED: SparkWalletWebhookEventType = SparkWalletWebhookEventType("SPARK_STATIC_DEPOSIT_FINISHED")

        /** Every event the SSP knew of when this SDK was released. */
        public val ALL: List<SparkWalletWebhookEventType> =
            listOf(LIGHTNING_RECEIVE_FINISHED, LIGHTNING_SEND_FINISHED, COOP_EXIT_FINISHED, STATIC_DEPOSIT_FINISHED)
    }
}

/** A webhook registered for this wallet, as the SSP lists it. Its secret is not listed. */
public data class SparkWalletWebhook(val id: String, val url: String, val eventTypes: List<SparkWalletWebhookEventType>)

/**
 * Has the SSP call [url] when the flows in [eventTypes] finish, signing each call with HMAC-SHA256
 * under [secret]. Returns the webhook's id.
 *
 * The SSP keeps at most 5 webhooks for a wallet, and registering a sixth silently deletes the
 * oldest. Registering again does not replace an earlier webhook for the same URL, and each copy
 * is called for each event: list the webhooks first, and register only one that is missing.
 *
 * The registration is sent once: a lost answer is not sent again, as the SSP may have made the
 * webhook, which a second copy would duplicate. After an error, list the webhooks to see whether
 * it was made. Only a session the SSP refused is sent again, under a fresh one.
 *
 * @param url An https URL, without a user name or password. It is sent as given, and listed so.
 * @param secret At least [SparkWallet.WEBHOOK_SECRET_MINIMUM_LENGTH] characters. It never appears
 *   in an error.
 * @param eventTypes At least one; repeats are sent once.
 * @throws SparkError.InvalidArgument for any other argument, before anything is sent.
 * @throws SparkError.InvalidResponse when the SSP answers without an id.
 */
public suspend fun SparkWallet.registerWebhook(url: String, secret: String, eventTypes: List<SparkWalletWebhookEventType>): String {
    val types = checkedWebhookRegistration(url, secret, eventTypes)
    val input = mapOf("url" to url, "secret" to secret, "event_types" to types.map { it.rawValue })
    val response = try {
        sspClient.executeRaw(GraphQLMutations.REGISTER_WALLET_WEBHOOK, mapOf("input" to input), retry = SspRetry.ONCE)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw e.withoutSecret(secret)
    }
    val id = response.optJSONObject("register_wallet_webhook")?.stringOrNull("webhook_id")
    if (id.isNullOrEmpty()) {
        throw SparkError.InvalidResponse("the SSP answered the webhook registration without an id; list the webhooks to find it")
    }
    return id
}

/** The webhooks registered for this wallet, at most 5. */
public suspend fun SparkWallet.listWebhooks(): List<SparkWalletWebhook> {
    val response = sspClient.executeRaw(GraphQLQueries.WALLET_WEBHOOKS)
    val entries = response.optJSONObject("wallet_webhooks")?.optJSONArray("webhooks")
        ?: throw SparkError.InvalidResponse("the SSP's list of webhooks is missing or malformed")
    return List(entries.length()) { webhook(entries.opt(it)) }
}

/**
 * Deletes the webhook with [id], and returns the SSP's `success` flag.
 *
 * The SSP answers with an error for a webhook it does not hold for this wallet, as when an earlier
 * delete went through although its answer was lost: after an error, list the webhooks to see
 * whether it is gone.
 *
 * @throws SparkError.InvalidArgument for an empty [id], before anything is sent.
 */
public suspend fun SparkWallet.deleteWebhook(id: String): Boolean {
    if (id.isEmpty()) throw SparkError.InvalidArgument("a webhook id must not be empty")
    val response = sspClient.executeRaw(GraphQLMutations.DELETE_WALLET_WEBHOOK, mapOf("input" to mapOf("webhook_id" to id)))
    return response.optJSONObject("delete_wallet_webhook")?.opt("success") as? Boolean
        ?: throw SparkError.InvalidResponse("the SSP's answer to the webhook deletion is missing or malformed")
}

/** The event types of a registration, each once, after checking every argument as the SSP would. */
private fun checkedWebhookRegistration(url: String, secret: String, eventTypes: List<SparkWalletWebhookEventType>): List<SparkWalletWebhookEventType> {
    checkWebhookURL(url)
    val length = secret.codePointCount(0, secret.length)
    if (length < SparkWallet.WEBHOOK_SECRET_MINIMUM_LENGTH) {
        throw SparkError.InvalidArgument("a webhook secret must be at least ${SparkWallet.WEBHOOK_SECRET_MINIMUM_LENGTH} characters, got $length")
    }
    val types = eventTypes.distinct()
    if (types.isEmpty()) throw SparkError.InvalidArgument("a webhook needs at least one event type")
    return types
}

/**
 * An https URL with a host and no user name or password, which would travel to the SSP and sit in
 * its list.
 */
private fun checkWebhookURL(url: String) {
    val uri = try {
        URI(url)
    } catch (_: URISyntaxException) {
        null
    }
    val valid = uri != null && uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrEmpty() && uri.rawUserInfo == null
    if (!valid) throw SparkError.InvalidArgument("a webhook URL must be https, with a host and no user name or password")
}

/** A webhook as the SSP lists it: every field present and of its type, as its schema marks them non-null. */
private fun webhook(entry: Any?): SparkWalletWebhook {
    val json = entry as? JSONObject
    val id = json?.stringOrNull("webhook_id")
    val url = json?.stringOrNull("url")
    val listed = json?.opt("event_types") as? JSONArray
    val types = listed?.let { array -> List(array.length()) { array.opt(it) }.filterIsInstance<String>().takeIf { it.size == array.length() } }
    if (id == null || url == null || types == null) throw SparkError.InvalidResponse("the SSP listed a malformed webhook")
    return SparkWalletWebhook(id, url, types.map(::SparkWalletWebhookEventType))
}

/** This error, unless it or a cause holds [secret], which an SSP message might quote. */
private fun Throwable.withoutSecret(secret: String): Throwable {
    val quoted = generateSequence(this) { it.cause }.any { secret in it.toString() || secret in it.message.orEmpty() }
    return if (quoted) SparkError.GraphqlError(toString().replace(secret, "<secret>")) else this
}
