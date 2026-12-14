package gy.pig.spark

import io.grpc.Metadata
import io.grpc.stub.MetadataUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import okhttp3.OkHttpClient
import spark.SparkServiceGrpcKt
import spark_token.SparkTokenServiceGrpcKt

/**
 * Top-level entry point of the Spark Kotlin SDK.
 *
 * A `SparkWallet` owns the gRPC channels to Spark operators, the GraphQL client to the
 * SSP, and a [SparkSignerProtocol] implementation that controls the wallet's identity
 * and FROST signing material. Construct one via [fromMnemonic], [fromAccountKey], or
 * [fromSigner], and call [close] when you are done — it drains the gRPC channels.
 *
 * Typical lifecycle:
 *
 * ```kotlin
 * val wallet = SparkWallet.fromMnemonic(
 *     config = SparkConfig(network = SparkNetwork.MAINNET),
 *     mnemonic = "...",
 * )
 * try {
 *     val invoice = wallet.createLightningInvoice(amountSats = 1_000)
 *     // ... pay the invoice from an external wallet ...
 *     wallet.claimAllPendingTransfers()
 *     wallet.send(receiverSparkAddress = "spark1...", amountSats = 500)
 * } finally {
 *     wallet.close()
 * }
 * ```
 *
 * The class is **not** thread-safe for concurrent reads of mutable internal state, but
 * every public `suspend` method is safe to invoke from any coroutine context. Prefer
 * `Dispatchers.IO` and never call from `Dispatchers.Main`.
 *
 * @property config Network, operator list, and SSP endpoint.
 * @property signer Identity / FROST signer. Pluggable via [fromSigner] for hardware-backed
 *   or Android Keystore-backed implementations.
 * @see SparkConfig
 * @see SparkSignerProtocol
 * @see SparkError
 */
public class SparkWallet private constructor(public val config: SparkConfig, public val signer: SparkSignerProtocol, sspHttp: OkHttpClient,) {
    /** The operators' clock, estimated from their answers (see [ServerClock]). */
    internal val serverClock = ServerClock()

    /**
     * Runs the authentications callers share and the token refreshes of [AuthRetryInterceptor].
     * Never cancelled: [close] only drops the connections, and the wallet stays usable afterwards.
     */
    private val transportScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    internal val authenticator = SparkAuthenticator(serverClock, transportScope)

    /**
     * Serialises satoshi leaf selection and spend submission (sends, swaps, Lightning preimage
     * swaps, withdrawals, consolidation) so concurrent calls on one wallet never select the same
     * leaves. Lock ordering is always `spendLock` before `claimLock`.
     */
    internal val spendLock = Mutex()

    /**
     * Serialises transfer claims (see [claimPendingTransfers]): the reference SDK's
     * `claimTransferMutex`. kotlinx's [Mutex] is fair, so claims run in arrival order.
     */
    internal val claimLock = Mutex()

    /** Running event streams, stopped by [close]. */
    internal val eventStreams = EventStreamRegistry()

    /** Token outputs picked by sends that may still be in flight. */
    internal val tokenOutputLocks = TokenOutputLocks()

    /** Token transfers sent with an idempotency key, resent as first built on a retry. */
    internal val tokenTransferAttempts = TokenTransferAttempts(transportScope)

    /** Dedicated HTTP client for block explorer lookups/broadcasts (separate from the 60 s SSP client). */
    internal val explorerHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(EXPLORER_REQUEST_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(EXPLORER_REQUEST_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
        .writeTimeout(EXPLORER_REQUEST_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(EXPLORER_REQUEST_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    /** Spark sends under way, and those whose outcome stayed unknown (see [SendAttempts]). */
    internal val sendAttempts = SendAttempts()

    // Every operator channel re-issues a call the operator rejects as UNAUTHENTICATED with a fresh
    // token (the official SDK's auth middleware), dropping the rejected token only if it is still
    // the cached one; the innermost interceptor feeds the operators' clock from their answers.
    internal val connectionManager: GrpcConnectionManager = GrpcConnectionManager(
        addresses = config.signingOperatorAddresses,
        // Operator traffic carries session tokens and signing material: TLS on mainnet.
        allowsPlaintext = config.network != SparkNetwork.MAINNET,
    ) { address ->
        // grpc-java calls the last interceptor first: authentication outermost, the clock innermost,
        // so the clock measures only the operator's round trip.
        listOf(
            ServerTimeInterceptor(serverClock),
            AuthRetryInterceptor(transportScope) { rejectedToken ->
                if (rejectedToken != null) authenticator.invalidate(address, signer, rejectedToken)
                authenticator.getToken(this.connectionManager, address, signer)
            },
        )
    }
    internal val sspClient: SspGraphQLClient

    /**
     * The wallet's identity public key as a lowercase hex string (33-byte compressed
     * secp256k1). Share this value with anyone who wants to send you a Spark transfer.
     */
    public val identityPublicKeyHex: String
        get() = signer.identityPublicKey.toHexString()

    /**
     * The wallet's identity public key, and nothing else: never its keys. Printing never throws,
     * even when a custom signer cannot give its key (as in the reference SDK's `toJSON`).
     */
    override fun toString(): String {
        val identity = try {
            identityPublicKeyHex
        } catch (_: kotlin.Exception) {
            return "SparkWallet()"
        }
        return "SparkWallet(identityPublicKey=$identity)"
    }

    /**
     * Sign a 32-byte message hash with the wallet's identity private key.
     *
     * The signature is produced over the identity secp256k1 key — distinct from the
     * per-leaf FROST signing keys used by transfers. Use this for proof-of-identity
     * flows (e.g. SSP authentication challenges).
     *
     * @param messageHash exactly 32 bytes (typically `sha256(message)`).
     * @return DER-encoded ECDSA signature.
     */
    public fun signWithIdentityKey(messageHash: ByteArray): ByteArray = signer.signWithIdentityKey(messageHash)

    init {
        val allowsPlaintextSsp = config.network != SparkNetwork.MAINNET
        val sspAuthenticator = SspAuthenticator(
            httpClient = sspHttp,
            sspURL = config.sspURL,
            signer = signer,
            clock = serverClock,
            scope = transportScope,
            allowsPlaintext = allowsPlaintextSsp,
        )
        sspClient = SspGraphQLClient(
            httpClient = sspHttp,
            sspURL = config.sspURL,
            getToken = { sspAuthenticator.getToken() },
            invalidateToken = { rejectedToken -> sspAuthenticator.invalidate(rejectedToken) },
            allowsPlaintext = allowsPlaintextSsp,
        )
    }

    public companion object {
        private const val EXPLORER_REQUEST_TIMEOUT_SECONDS: Long = 15L

        /**
         * Create a wallet from a BIP-39 mnemonic.
         *
         * The mnemonic is converted to seed material via PBKDF2-HMAC-SHA512 and
         * deterministically derived into the wallet's identity and signing keys
         * via BIP-32.
         *
         * @param config Network and operator configuration. Defaults to mainnet.
         * @param mnemonic Space-separated BIP-39 word list (12 / 15 / 18 / 21 / 24 words).
         * @param account BIP-32 account index. When `null`, defaults to `1` on mainnet
         *   and `0` on regtest. Pass an explicit value to manage multiple accounts on
         *   the same mnemonic.
         * @param validateMnemonic Reject phrases that fail BIP-39 wordlist or checksum
         *   validation with [SparkError.InvalidMnemonic] instead of silently deriving a
         *   different, empty wallet. Defaults to `true`; pass `false` only for phrases known
         *   to be non-standard.
         * @return A ready-to-use wallet. Always pair with a `try { ... } finally { close() }`.
         * @throws SparkError.InvalidMnemonic when validation is on and the phrase is not valid BIP-39.
         * @throws SparkError.InvalidArgument for a negative [account].
         */
        public fun fromMnemonic(config: SparkConfig = SparkConfig(), mnemonic: String, account: Int? = null, validateMnemonic: Boolean = true): SparkWallet {
            val resolvedAccount = account ?: defaultAccount(config.network)
            val signer = SparkSigner.fromMnemonic(mnemonic, resolvedAccount, validateMnemonic = validateMnemonic)
            return SparkWallet(config, signer, sspHttpClient())
        }

        /**
         * Create a wallet from pre-derived account key material.
         *
         * Use this when the host application owns its own BIP-32 derivation (e.g. a
         * shared backend key store) and wants to hand the SDK only the account-level
         * key — no mnemonic crosses the SDK boundary.
         *
         * @param config Network and operator configuration.
         * @param accountKey Exactly 64 bytes: the first 32 are the BIP-32 private key,
         *   the last 32 are the chain code. The caller should zero the array after the
         *   wallet is constructed.
         * @throws IllegalArgumentException if `accountKey.size != 64`.
         */
        public fun fromAccountKey(config: SparkConfig = SparkConfig(), accountKey: ByteArray,): SparkWallet {
            require(accountKey.size == 64) { "Account key must be 64 bytes" }
            val key = accountKey.copyOfRange(0, 32)
            val chainCode = accountKey.copyOfRange(32, 64)
            val signer = try {
                SparkSigner.fromAccountKey(key, chainCode)
            } finally {
                key.fill(0)
                chainCode.fill(0)
            }
            return SparkWallet(config, signer, sspHttpClient())
        }

        /**
         * Create a wallet backed by a custom [SparkSignerProtocol] implementation —
         * for example, one that defers identity-key operations to the Android Keystore,
         * StrongBox, or a hardware token.
         *
         * @param config Network and operator configuration.
         * @param signer Implementation of [SparkSignerProtocol]. The SDK never inspects
         *   the underlying private material; it only invokes the protocol methods.
         */
        public fun fromSigner(config: SparkConfig = SparkConfig(), signer: SparkSignerProtocol,): SparkWallet = SparkWallet(config, signer, sspHttpClient())

        /** The fewest characters the SSP takes for a webhook secret ([registerWebhook]). */
        public const val WEBHOOK_SECRET_MINIMUM_LENGTH: Int = 16

        /** The account a wallet uses on [network] when none is given, as in the reference SDK. */
        internal fun defaultAccount(network: SparkNetwork): Int = if (network == SparkNetwork.MAINNET) 1 else 0

        /** A wallet whose SSP calls go through [sspHttpClient], which tests replace. */
        internal fun fromSigner(config: SparkConfig, signer: SparkSignerProtocol, sspHttpClient: OkHttpClient): SparkWallet =
            SparkWallet(config, signer, sspHttpClient)
    }

    /**
     * Export the wallet's 64-byte account key (32-byte private key + 32-byte chain
     * code). Useful for backing up the account material when the wallet was created
     * from a mnemonic and you want to migrate to [fromAccountKey].
     *
     * **Security:** the returned `ByteArray` contains highly sensitive material. Zero
     * it (`buf.fill(0)`) as soon as you have persisted it to secure storage.
     *
     * @throws SparkError.InvalidArgument if the wallet was created via [fromSigner] with a
     *   custom signer: only wallets created from a mnemonic or an account key can export it.
     */
    public fun exportAccountKey(): ByteArray {
        val keySigner = signer as? SparkSigner
            ?: throw SparkError.InvalidArgument("exportAccountKey is only available for wallets created from a mnemonic or account key")
        return keySigner.exportAccountKey()
    }

    /**
     * Accept event streams again after [close], and warm every operator's connection. Optional: a
     * wallet that is never started connects on first use. A host app that closes the wallet in the
     * background calls `start()` and then [subscribeToEvents] when it returns.
     */
    public suspend fun start() {
        eventStreams.reopen()
        for (address in config.signingOperatorAddresses) {
            try {
                // Asks an idle channel to connect now instead of on its first call.
                connectionManager.getChannel(address).getState(true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: kotlin.Exception) {
                // Best effort, as in Swift: the first call reports what is wrong with the operator.
            }
        }
    }

    /**
     * Stop the wallet's event streams and shut every operator connection down.
     *
     * The wallet stays usable: the next call after `close()` builds fresh channels, and the next
     * [start] accepts event streams again. That is how a host app cycles connections around
     * backgrounding: `close()` in the background, then `start()` and [subscribeToEvents] in the
     * foreground. Running [subscribeToEvents] collections end, and new ones are refused until
     * [start]. Safe to call more than once. Always pair construction with a `try / finally` to
     * avoid leaking gRPC connections.
     */
    public suspend fun close() {
        eventStreams.close()
        connectionManager.close()
    }

    internal suspend fun getAuthMetadata(soAddress: String): Metadata = authenticator.getAuthMetadata(connectionManager, soAddress, signer)

    internal suspend fun getCoordinatorStub(): SparkServiceGrpcKt.SparkServiceCoroutineStub {
        val channel = connectionManager.getChannel(config.coordinatorAddress)
        val metadata = getAuthMetadata(config.coordinatorAddress)
        return SparkServiceGrpcKt.SparkServiceCoroutineStub(channel)
            .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata))
    }

    internal suspend fun getTokenStub(): SparkTokenServiceGrpcKt.SparkTokenServiceCoroutineStub {
        val channel = connectionManager.getChannel(config.coordinatorAddress)
        val metadata = getAuthMetadata(config.coordinatorAddress)
        return SparkTokenServiceGrpcKt.SparkTokenServiceCoroutineStub(channel)
            .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata))
    }

    internal suspend fun getTokenStubWithIdempotency(idempotencyKey: String?,): SparkTokenServiceGrpcKt.SparkTokenServiceCoroutineStub {
        val channel = connectionManager.getChannel(config.coordinatorAddress)
        val metadata = getAuthMetadata(config.coordinatorAddress)
        if (idempotencyKey != null) {
            val key = Metadata.Key.of("x-idempotency-key", Metadata.ASCII_STRING_MARSHALLER)
            metadata.put(key, idempotencyKey)
        }
        return SparkTokenServiceGrpcKt.SparkTokenServiceCoroutineStub(channel)
            .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata))
    }

    internal suspend fun getCoordinatorStubWithIdempotency(idempotencyKey: String?,): SparkServiceGrpcKt.SparkServiceCoroutineStub {
        val channel = connectionManager.getChannel(config.coordinatorAddress)
        val metadata = getAuthMetadata(config.coordinatorAddress)
        if (idempotencyKey != null) {
            val key = Metadata.Key.of("x-idempotency-key", Metadata.ASCII_STRING_MARSHALLER)
            metadata.put(key, idempotencyKey)
        }
        return SparkServiceGrpcKt.SparkServiceCoroutineStub(channel)
            .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata))
    }
}
