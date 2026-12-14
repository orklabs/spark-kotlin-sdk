package gy.pig.spark

import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.Date

internal class SspAuthenticator(
    private val httpClient: OkHttpClient,
    private val sspURL: String,
    private val signer: SparkSignerProtocol,
    private val clock: ServerClock = ServerClock(),
    private val scope: CoroutineScope,
    private val allowsPlaintext: Boolean = false,
) {
    private data class CachedToken(val token: String, val expiresAt: Date,)

    private var cachedToken: CachedToken? = null
    private var inFlight: Deferred<CachedToken>? = null
    private val mutex = Mutex()

    companion object {
        private const val REFRESH_BUFFER_MS = 60_000L
    }

    suspend fun getToken(): String {
        val authentication = mutex.withLock {
            val cached = cachedToken
            if (cached != null && cached.expiresAt.time > clock.nowMillis() + REFRESH_BUFFER_MS) {
                return cached.token
            }
            inFlight ?: scope.async {
                val result = runCatching { authenticate() }
                withContext(NonCancellable) {
                    mutex.withLock {
                        inFlight = null
                        result.getOrNull()?.let { cachedToken = it }
                    }
                }
                result.getOrThrow()
            }.also { inFlight = it }
        }
        return authentication.await().token
    }

    /**
     * Forget the cached session if it is still [rejectedToken] (or unconditionally when `null`).
     * [SspGraphQLClient] calls this when the SSP rejects the token before its `valid_until`:
     * only the rejected token is dropped so a concurrent refresh is not clobbered.
     */
    suspend fun invalidate(rejectedToken: String? = null) {
        mutex.withLock {
            if (rejectedToken == null || cachedToken?.token == rejectedToken) {
                cachedToken = null
            }
        }
    }

    private suspend fun authenticate(): CachedToken {
        val identityPubKeyHex = signer.identityPublicKey.toHexString()

        // Step 1: Get challenge
        val challengeResult = executeGraphQL(
            httpClient = httpClient,
            url = sspURL,
            token = null,
            query = GraphQLMutations.GET_CHALLENGE,
            variables = mapOf("public_key" to identityPubKeyHex),
            allowsPlaintext = allowsPlaintext,
        )

        val getChallenge = challengeResult.optJSONObject("get_challenge")
            ?: throw SparkError.AuthenticationFailed("Invalid challenge response")
        val protectedChallenge = getChallenge.stringOrNull("protected_challenge")
        if (protectedChallenge.isNullOrEmpty()) {
            throw SparkError.AuthenticationFailed("Invalid challenge response")
        }

        // Step 2: Sign the challenge
        val challengeBytes = decodeBase64URL(protectedChallenge)
            ?: throw SparkError.AuthenticationFailed("Invalid base64url challenge")
        val challengeHash = sha256(challengeBytes)
        val signature = signer.signWithIdentityKey(challengeHash)
        val signatureBase64 = Base64.encodeToString(signature, Base64.NO_WRAP)

        // Step 3: Verify and get token
        val verifyResult = executeGraphQL(
            httpClient = httpClient,
            url = sspURL,
            token = null,
            query = GraphQLMutations.VERIFY_CHALLENGE,
            variables = mapOf(
                "protected_challenge" to protectedChallenge,
                "signature" to signatureBase64,
                "identity_public_key" to identityPubKeyHex,
            ),
            allowsPlaintext = allowsPlaintext,
        )

        val verifyChallenge = verifyResult.optJSONObject("verify_challenge")
            ?: throw SparkError.AuthenticationFailed("Invalid verify response")
        val sessionToken = verifyChallenge.stringOrNull("session_token")
        val validUntil = verifyChallenge.stringOrNull("valid_until").orEmpty()

        if (sessionToken.isNullOrEmpty()) {
            throw SparkError.AuthenticationFailed("Invalid verify response")
        }

        val expiresAt = parseISODateOrNull(validUntil) ?: Date(clock.nowMillis() + 3_600_000L)

        return CachedToken(token = sessionToken, expiresAt = expiresAt)
    }
}
