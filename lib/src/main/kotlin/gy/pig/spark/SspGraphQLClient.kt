package gy.pig.spark

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URI
import java.net.URISyntaxException
import java.security.cert.CertificateException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLKeyException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * The HTTP client for the SSP. A request may take [SSP_REQUEST_TIMEOUT_SECONDS] (60 s) in all, the
 * deadline each operator RPC has and the request timeout of the Swift SDK's URLSession. Connect,
 * read and write may each take that long too, so OkHttp's own 10 s defaults, which turned a slow
 * `request_lightning_send` answer into [SparkError.LightningSendIncomplete], no longer cut a request
 * short. The call runs blocking on [Dispatchers.IO], where cancelling the coroutine does not stop
 * it, so this timeout is its bound. A timeout is not retried ([SspRetry]).
 */
internal fun sspHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(SSP_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    .readTimeout(SSP_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    .writeTimeout(SSP_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    .callTimeout(SSP_REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    .build()

internal const val SSP_REQUEST_TIMEOUT_SECONDS: Long = 60

internal class SspGraphQLClient(
    internal val httpClient: OkHttpClient,
    private val sspURL: String,
    private val getToken: suspend () -> String,
    private val invalidateToken: suspend (rejectedToken: String) -> Unit = {},
    private val allowsPlaintext: Boolean = false,
) {
    /**
     * @param retry How a failed delivery is sent again. A refused session is always sent again
     *   once, under a fresh one: the SSP runs nothing for a session it refuses.
     */
    suspend fun executeRaw(query: String, variables: Map<String, Any>? = null, retry: SspRetry = SspRetry.STANDARD): JSONObject {
        validateSspUrl(sspURL, allowsPlaintext)
        val token = getToken()
        return try {
            executeGraphQL(httpClient, sspURL, token, query, variables, retry, allowsPlaintext = allowsPlaintext)
        } catch (e: SparkError) {
            if (!isAuthFailure(e)) throw e
            // The SSP no longer honours the cached session (it stays "valid" by its own
            // `valid_until` for hours): drop only that rejected token and retry ONCE with a fresh
            // one, instead of failing every SSP call until the process restarts.
            invalidateToken(token)
            val freshToken = getToken()
            executeGraphQL(httpClient, sspURL, freshToken, query, variables, retry, allowsPlaintext = allowsPlaintext)
        }
    }

    /**
     * One delivery of a mutation the SSP must get at most once a call, such as a Lightning send,
     * whose caller asks again itself: no retry on HTTP 502, 503 or 504 or a failed connection,
     * by this client or by OkHttp ([SspRetry.sendsOnce]), since the SSP may have run a copy whose
     * answer was lost. A session the SSP refuses is dropped, for the next call to sign in afresh,
     * and the call fails without a second copy. Other GraphQL errors throw [SspGraphQLError], with
     * the SSP's name for them.
     */
    suspend fun executeOnce(query: String, variables: Map<String, Any>?): JSONObject {
        validateSspUrl(sspURL, allowsPlaintext)
        val token = getToken()
        return try {
            executeGraphQL(httpClient, sspURL, token, query, variables, retry = SspRetry.ONCE, namingErrors = true, allowsPlaintext = allowsPlaintext)
        } catch (e: SparkError) {
            if (isAuthFailure(e)) invalidateToken(token)
            throw e
        } catch (e: SspGraphQLError) {
            if (!isAuthFailure(SparkError.GraphqlError(e.messages))) throw e
            // A refused session says nothing of the mutation, whatever the SSP names it.
            invalidateToken(token)
            throw SparkError.GraphqlError(e.messages)
        }
    }

    internal companion object {
        private val AUTH_FAILURE_MARKERS = listOf(
            "http 401",
            "http 403",
            "unauthenticated",
            "unauthorized",
            "not authorized",
            "authentication",
            "invalid token",
            "expired token",
            "token expired",
        )

        /**
         * An HTTP 401/403, or a GraphQL error that names authentication. A false positive only
         * costs one re-authentication and one retry.
         */
        fun isAuthFailure(error: SparkError): Boolean {
            if (error !is SparkError.GraphqlError) return false
            val m = error.msg.lowercase()
            return AUTH_FAILURE_MARKERS.any { m.contains(it) }
        }
    }
}

/**
 * How SSP requests are retried: the reference SDK's fetch wrapper — up to 5 more attempts, 1 s
 * doubling to 10 s between them, on HTTP 502, 503 and 504 and on a connection that failed, but
 * not on a timeout or a cancellation. Mutations are retried too; the ones that move funds are
 * keyed by the transfer they pay from, and the SSP answers a repeat with its first answer.
 */
internal class SspRetry(val maxRetries: Int = 5, val baseDelayMs: Long = 1_000, val maxDelayMs: Long = 10_000) {

    fun delayMs(afterAttempt: Int): Long = minOf(baseDelayMs shl minOf(afterAttempt, 20), maxDelayMs)

    /**
     * Whether a request goes out at most once: a policy that retries nothing. Below any policy,
     * OkHttp sends a request again itself when its connection is lost after the request went out,
     * or the server answers HTTP 408, unless its body is one-shot. Such a request is sent with
     * one, so OkHttp sends it again only when no copy can have reached the SSP, as after a
     * connection that could not be made.
     */
    val sendsOnce: Boolean get() = maxRetries == 0

    /**
     * [send], repeated per the policy. A retryable status on the last attempt is returned as is;
     * the body of a response that is retried is closed.
     */
    suspend fun run(send: suspend () -> Response): Response {
        var attempt = 0
        while (true) {
            val response = attemptOrNull(send, attempt)
            if (response != null && (response.code !in RETRYABLE_STATUS_CODES || attempt >= maxRetries)) return response
            response?.close()
            delay(delayMs(attempt))
            attempt++
        }
    }

    /** One attempt: its response, or `null` for a connection failure worth another attempt (anything else is thrown). */
    private suspend fun attemptOrNull(send: suspend () -> Response, attempt: Int): Response? = try {
        send()
    } catch (e: IOException) {
        if (!isRetryable(e) || attempt >= maxRetries) throw e
        null
    }

    internal companion object {
        val STANDARD: SspRetry = SspRetry()

        /** One delivery ([sendsOnce]): for calls whose caller asks again itself, or that a copy would repeat. */
        val ONCE: SspRetry = SspRetry(maxRetries = 0)
        val RETRYABLE_STATUS_CODES: Set<Int> = setOf(502, 503, 504)

        /**
         * A connection that failed or was lost: refused, unreachable, a DNS failure, a reset, a
         * failed TLS handshake. Not a timeout or an interrupted call (`InterruptedIOException`),
         * and not a certificate the SSP's host failed to prove, which a retry cannot fix.
         */
        fun isRetryable(error: IOException): Boolean {
            if (error is InterruptedIOException || error is SSLPeerUnverifiedException || error is SSLKeyException) return false
            var cause: Throwable? = error.cause
            while (cause != null) {
                if (cause is CertificateException) return false
                cause = cause.cause
            }
            return true
        }
    }
}

/**
 * GraphQL errors the SSP answered a call with, and the name it gave the first of them
 * (`extensions.error_name`), by which the reference SDK tells a refusal from a failure.
 */
internal class SspGraphQLError(val messages: String, val name: String?) : Exception(name?.let { "$it: $messages" } ?: messages)

/** Require `https://` for the SSP URL (or `http://` only when [allowsPlaintext] is true, never on mainnet). */
internal fun validateSspUrl(url: String, allowsPlaintext: Boolean) {
    val uri = try {
        URI(url)
    } catch (_: URISyntaxException) {
        throw SparkError.InvalidArgument("Invalid SSP URL: $url")
    }
    val host = uri.host
    val scheme = uri.scheme?.lowercase()
    if (host.isNullOrEmpty()) {
        throw SparkError.InvalidArgument("Invalid SSP URL: $url")
    }
    if (scheme != "https" && !(scheme == "http" && allowsPlaintext)) {
        throw SparkError.InvalidArgument("SSP URL $url must use https")
    }
}

/**
 * @param namingErrors GraphQL errors throw [SspGraphQLError], keeping the SSP's name for them,
 *   instead of [SparkError.GraphqlError].
 */
internal suspend fun executeGraphQL(
    httpClient: OkHttpClient,
    url: String,
    token: String?,
    query: String,
    variables: Map<String, Any>?,
    retry: SspRetry = SspRetry.STANDARD,
    namingErrors: Boolean = false,
    allowsPlaintext: Boolean = false,
): JSONObject = withContext(Dispatchers.IO) {
    validateSspUrl(url, allowsPlaintext)
    val body = JSONObject().apply {
        put("query", query)
        if (variables != null) {
            put("variables", JSONObject(variables))
        }
    }

    val requestBody = body.toString().toRequestBody("application/json".toMediaType())
    val requestBuilder = Request.Builder()
        .url(url)
        .post(if (retry.sendsOnce) requestBody.oneShot() else requestBody)
    if (token != null) {
        requestBuilder.addHeader("Authorization", "Bearer $token")
    }
    val request = requestBuilder.build()

    val response = retry.run { httpClient.newCall(request).execute() }
    val responseBody = response.use { it.body?.string() }
        ?: throw SparkError.GraphqlError("Empty response body")

    if (!response.isSuccessful) {
        throw SparkError.GraphqlError("HTTP ${response.code}")
    }

    val json = JSONObject(responseBody)

    val errors = json.optJSONArray("errors")
    if (errors != null && errors.length() > 0) {
        val messages = (0 until errors.length())
            .mapNotNull { errors.optJSONObject(it)?.stringOrNull("message") }
            .joinToString("; ")
            .ifEmpty { "Unknown GraphQL error" }
        if (namingErrors) {
            val name = errors.optJSONObject(0)?.optJSONObject("extensions")?.stringOrNull("error_name")
            throw SspGraphQLError(messages, name?.takeIf { it.isNotEmpty() })
        }
        throw SparkError.GraphqlError(messages)
    }

    json.optJSONObject("data") ?: throw SparkError.GraphqlError("No data in response")
}

/** This body, which OkHttp sends at most once: no copy after a lost connection, an HTTP 408 or a redirect. */
private fun RequestBody.oneShot(): RequestBody {
    val body = this
    return object : RequestBody() {
        override fun contentType(): MediaType? = body.contentType()

        override fun contentLength(): Long = body.contentLength()

        override fun writeTo(sink: BufferedSink) {
            body.writeTo(sink)
        }

        override fun isOneShot(): Boolean = true
    }
}

/** An SSP `CurrencyAmount` (`original_value` in `original_unit`) in sats. */
internal object SspCurrencyAmount {
    /**
     * SATOSHI as is, MILLISATOSHI rounded up to whole sats; any other unit, a missing field or a
     * value that is not a whole non-negative number is refused, as the reference SDK refuses a
     * fee estimate in another unit.
     */
    fun sats(amount: JSONObject?, field: String): Long {
        val value = amount?.let { wholeNonNegativeLong(it.opt("original_value")) }
        val unit = amount?.opt("original_unit") as? String
        if (value == null || unit == null) {
            throw SparkError.InvalidResponse("SSP $field is missing or malformed")
        }
        return when (unit) {
            "SATOSHI" -> value
            "MILLISATOSHI" -> value / 1000 + if (value % 1000 == 0L) 0 else 1
            else -> throw SparkError.InvalidResponse("SSP $field is in an unsupported unit: $unit")
        }
    }
}
