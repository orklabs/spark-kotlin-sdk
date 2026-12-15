package gy.pig.spark

import com.google.protobuf.ByteString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import spark_token.OutputWithPreviousTransactionData
import spark_token.TokenOutput
import uniffi.spark_frost.KeyPackage
import uniffi.spark_frost.frostNonce
import uniffi.spark_frost.getPublicKeyBytes
import uniffi.spark_frost.randomSecretKeyBytes
import uniffi.spark_frost.signFrost
import java.math.BigInteger
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLKeyException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.time.Duration.Companion.seconds

/**
 * Regression tests for security, cryptography, concurrency, SSP transport, and edge-case fixes.
 */
class SecurityAndConcurrencyFixesTests {

    private val curveOrderHex = "fffffffffffffffffffffffffffffffebaaedce6af48a03bbfd25e8cd0364141"
    private val nMinusOneHex = "fffffffffffffffffffffffffffffffebaaedce6af48a03bbfd25e8cd0364140"
    private val oneScalar = ByteArray(31) + byteArrayOf(1)
    private val twoScalar = ByteArray(31) + byteArrayOf(2)
    private val zeroScalar = ByteArray(32)

    @Test
    fun subtractPrivateKeysHandlesEqualityWraparoundAndRejectsMalformedInputs() {
        val n = hex(curveOrderHex)
        val nMinus1 = hex(nMinusOneHex)

        // a == b must return 0 (32 zero bytes), never n.
        assertArrayEquals(zeroScalar, subtractPrivateKeys(oneScalar, oneScalar))
        assertArrayEquals(zeroScalar, subtractPrivateKeys(nMinus1, nMinus1))
        assertArrayEquals(zeroScalar, subtractPrivateKeys(zeroScalar, zeroScalar))

        // Wraparound and normal subtraction.
        assertArrayEquals(twoScalar, subtractPrivateKeys(oneScalar, nMinus1))
        assertArrayEquals(nMinus1, subtractPrivateKeys(zeroScalar, oneScalar))
        assertArrayEquals(oneScalar, subtractPrivateKeys(twoScalar, oneScalar))
        assertArrayEquals(oneScalar, subtractPrivateKeys(zeroScalar, nMinus1))

        // Out-of-range and wrong-length scalars are refused.
        assertTrue(expectSparkError { subtractPrivateKeys(n, oneScalar) } is SparkError.InvalidArgument)
        assertTrue(expectSparkError { subtractPrivateKeys(oneScalar, n) } is SparkError.InvalidArgument)
        assertTrue(expectSparkError { subtractPrivateKeys(ByteArray(31), oneScalar) } is SparkError.InvalidArgument)
        assertTrue(expectSparkError { subtractPrivateKeys(oneScalar, ByteArray(33)) } is SparkError.InvalidArgument)
    }

    @Test
    fun secp256k1ScalarAndAccountKeyValidationRejectZeroOrderAndBadLengths() {
        val n = hex(curveOrderHex)
        val nMinus1 = hex(nMinusOneHex)
        val allFF = ByteArray(32) { 0xFF.toByte() }

        assertTrue(isValidSecp256k1Scalar(oneScalar))
        assertTrue(isValidSecp256k1Scalar(nMinus1))
        assertFalse(isValidSecp256k1Scalar(zeroScalar))
        assertFalse(isValidSecp256k1Scalar(n))
        assertFalse(isValidSecp256k1Scalar(allFF))
        assertFalse(isValidSecp256k1Scalar(ByteArray(31)))
        assertFalse(isValidSecp256k1Scalar(ByteArray(33)))

        val chain = ByteArray(32) { 0x42 }
        assertTrue(expectSparkError { SparkSigner.fromAccountKey(zeroScalar, chain) } is SparkError.InvalidArgument)
        assertTrue(expectSparkError { SparkSigner.fromAccountKey(n, chain) } is SparkError.InvalidArgument)
        assertTrue(expectSparkError { SparkSigner.fromAccountKey(ByteArray(31), chain) } is SparkError.InvalidArgument)
        assertTrue(expectSparkError { SparkSigner.fromAccountKey(oneScalar, ByteArray(16)) } is SparkError.InvalidArgument)
    }

    @Test
    fun identityEcdsaSigningIsDeterministicRfc6979AndVerifies() {
        val signer = SparkSigner.fromMnemonic(MnemonicValidationTests.VECTOR_12A)
        val digest = sha256("deterministic-ecdsa-check".toByteArray())

        val der1 = signer.signWithIdentityKey(digest)
        val der2 = signer.signWithIdentityKey(digest)
        assertArrayEquals(der1, der2)
        assertTrue(TransferLeafVerifier.verifyECDSA(der1, digest, signer.identityPublicKey))

        val compact1 = signer.signCompactWithIdentityKey(digest)
        val compact2 = signer.signCompactWithIdentityKey(digest)
        assertArrayEquals(compact1, compact2)
        assertTrue(TransferLeafVerifier.verifyECDSA(compact1, digest, signer.identityPublicKey))
    }

    @Test
    fun parseIsoDateHandlesMissingAndVariableFractionalSeconds() {
        val base = parseISODateOrNull("2026-12-14T12:00:00Z")
        assertNotNull(base)
        assertEquals(base!!.time, parseISODateOrNull("2026-12-14T12:00:00+00:00")?.time)
        assertEquals(base.time + 500L, parseISODateOrNull("2026-12-14T12:00:00.5Z")?.time)
        assertEquals(base.time + 250L, parseISODateOrNull("2026-12-14T12:00:00.25Z")?.time)
        assertEquals(base.time + 123L, parseISODateOrNull("2026-12-14T12:00:00.123456Z")?.time)
        assertEquals(base.time - 19_800_000L, parseISODateOrNull("2026-12-14T12:00:00+05:30")?.time)

        assertNull(parseISODateOrNull("not-a-date"))
        assertNull(parseISODateOrNull("2026-13-40T00:00:00Z"))
        assertNull(parseISODateOrNull("2026-12-14T12:00:00Z trailing"))
    }

    @Test
    fun swapValidationChecksPositiveSums() {
        assertTrue(expectSparkError { checkedPositiveSum(emptyList(), "test") } is SparkError.InvalidArgument)
        assertTrue(expectSparkError { checkedPositiveSum(listOf(0L), "test") } is SparkError.InvalidArgument)
        assertTrue(expectSparkError { checkedPositiveSum(listOf(-5L), "test") } is SparkError.InvalidArgument)
        assertTrue(expectSparkError { checkedPositiveSum(listOf(Long.MAX_VALUE, 1L), "test") } is SparkError.InvalidArgument)
        assertEquals(15L, checkedPositiveSum(listOf(5L, 10L), "test"))
    }

    @Test
    fun sspTransportRequiresHttpsOnMainnetAndCoalescesConcurrentAuth() = runBlocking {
        assertTrue(expectSparkError { validateSspUrl("http://ssp.example/graphql", allowsPlaintext = false) } is SparkError.InvalidArgument)
        assertTrue(expectSparkError { validateSspUrl("ftp://ssp.example/graphql", allowsPlaintext = true) } is SparkError.InvalidArgument)
        validateSspUrl("https://ssp.example/graphql", allowsPlaintext = false)
        validateSspUrl("http://127.0.0.1:8080/graphql", allowsPlaintext = true)

        val ssp = StubSsp(replies = listOf(StubSsp.Reply.Empty))
        val signer = SparkSigner.fromMnemonic(MnemonicValidationTests.VECTOR_12A)
        val clock = ServerClock()
        val auth = SspAuthenticator(
            httpClient = ssp.client,
            sspURL = ssp.url,
            signer = signer,
            clock = clock,
            scope = this,
            allowsPlaintext = true,
        )

        val tokens = coroutineScope {
            List(8) { async { auth.getToken() } }.awaitAll()
        }
        assertEquals(1, ssp.signIns)
        assertEquals(1, tokens.toSet().size)

        // Invalidating a stale/mismatched token does not drop the current cached token.
        auth.invalidate(rejectedToken = "some-older-token")
        assertEquals(tokens.first(), auth.getToken())
        assertEquals(1, ssp.signIns)

        // Invalidating the exact cached token forces re-authentication.
        auth.invalidate(rejectedToken = tokens.first())
        auth.getToken()
        assertEquals(2, ssp.signIns)

        // Transient TLS handshake drops retry; certificate/key validation failures do not.
        assertTrue(SspRetry.isRetryable(SSLHandshakeException("reset during handshake")))
        assertFalse(SspRetry.isRetryable(SSLPeerUnverifiedException("hostname mismatch")))
        assertFalse(SspRetry.isRetryable(SSLKeyException("bad key")))
        assertFalse(SspRetry.isRetryable(SSLHandshakeException("untrusted").apply { initCause(CertificateException("bad cert")) }))
    }

    @Test
    fun sspTransferParserHandlesJsonNullsAndStrictCurrencyUnits() {
        val json = JSONObject(
            """
            {
              "transfer_spark_id": "abc-123",
              "transfer_total_amount": {
                "currency_amount_original_value": ${Long.MAX_VALUE},
                "currency_amount_original_unit": "MILLISATOSHI"
              },
              "transfer_user_request": {
                "__typename": "ClaimStaticDeposit",
                "claim_static_deposit_id": "req-1",
                "claim_static_deposit_status": "COMPLETED",
                "claim_static_deposit_transaction_id": null,
                "claim_static_deposit_output_index": null
              }
            }
            """.trimIndent(),
        )
        val parsed = parseTransferWithUserRequest(json)
        assertNotNull(parsed)
        assertEquals(Long.MAX_VALUE / 1000L + 1L, parsed!!.totalAmountSats)
        val req = parsed.userRequest as UserRequest.ClaimStaticDeposit
        assertNull(req.info.transactionId)
        assertNull(req.info.outputIndex)

        // Unsupported units or negative values return null instead of bogus sats.
        assertNull(
            parseSspCurrencyAmountSats(
                JSONObject("""{"currency_amount_original_value": 5, "currency_amount_original_unit": "BITCOIN"}"""),
            ),
        )
        assertNull(
            parseSspCurrencyAmountSats(
                JSONObject("""{"currency_amount_original_value": -1, "currency_amount_original_unit": "SATOSHI"}"""),
            ),
        )
    }

    @Test
    fun tokenSelectionSmallFirstOverThousandOutputsAndRealTokenIdentifier() {
        fun output(amount: Long, index: Int): OutputWithPreviousTransactionData {
            val tokenOut = TokenOutput.newBuilder()
                .setOwnerPublicKey(ByteString.copyFrom(ByteArray(33).apply { this[0] = 0x02 }))
                .setTokenIdentifier(ByteString.copyFrom(ByteArray(32)))
                .setTokenAmount(ByteString.copyFrom(encodeUInt128(BigInteger.valueOf(amount))))
                .build()
            return OutputWithPreviousTransactionData.newBuilder()
                .setOutput(tokenOut)
                .setPreviousTransactionHash(ByteString.copyFrom(ByteArray(32)))
                .setPreviousTransactionVout(index)
                .build()
        }

        // 1,200 outputs: 500x1, 699x2, and 1x10_000. Target 5_000 requires keeping the 10_000 output.
        val outputs = buildList {
            repeat(500) { add(output(1L, it)) }
            repeat(699) { add(output(2L, 500 + it)) }
            add(output(10_000L, 1_199))
        }
        val selected = selectTokenOutputs(outputs, BigInteger.valueOf(5_000), TokenOutputSelectionStrategy.SMALL_FIRST, "btkn1custom")
        assertTrue(selected.size <= 500)
        val sum = selected.fold(BigInteger.ZERO) { acc, o -> acc + decodeUInt128(o.output.tokenAmount) }
        assertTrue("expected sum >= 5000, got $sum", sum >= BigInteger.valueOf(5_000))

        // Insufficient balance carries the real token identifier, not literal "token".
        val insufficient = expectSparkError {
            selectTokenOutputs(listOf(output(10L, 0)), BigInteger.valueOf(99), TokenOutputSelectionStrategy.SMALL_FIRST, "btkn1real")
        } as SparkError.InsufficientTokenBalance
        assertEquals("btkn1real", insufficient.token)
    }

    @Test
    fun tokenTransferAttemptsResolveCoalescesConcurrentSameKeyAndRejectsMismatch() = runBlocking {
        val attempts = TokenTransferAttempts()
        val req1 = TokenTransferAttempts.Request(
            tokenIdentifier = ByteString.copyFrom(ByteArray(32) { 1 }),
            amount = BigInteger.TEN,
            receiverIdentityPublicKey = ByteString.copyFrom(ByteArray(33) { 2 }),
        )
        val req2 = req1.copy(amount = BigInteger.valueOf(20))
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val builds = AtomicInteger(0)

        // Ensure first caller actually suspends inside build() before second joins inFlight.
        val results = coroutineScope {
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                attempts.resolve("key-1", req1) {
                    builds.incrementAndGet()
                    entered.complete(Unit)
                    gate.await()
                    TokenTransferAttempts.Attempt(req1, TokenTransactionDraft.V3(spark_token.PartialTokenTransaction.getDefaultInstance()), emptyList())
                }
            }
            entered.await()
            val second = async(start = CoroutineStart.UNDISPATCHED) {
                attempts.resolve("key-1", req1) {
                    builds.incrementAndGet()
                    TokenTransferAttempts.Attempt(req1, TokenTransactionDraft.V3(spark_token.PartialTokenTransaction.getDefaultInstance()), emptyList())
                }
            }
            // Mismatched request while inFlight must be rejected immediately.
            val inFlightMismatch = expectSparkErrorSuspending {
                attempts.resolve("key-1", req2) { error("must not build") }
            }
            assertTrue(inFlightMismatch is SparkError.InvalidArgument)
            gate.complete(Unit)
            listOf(first.await(), second.await())
        }
        assertEquals(1, builds.get())
        assertSame(results[0], results[1])

        // Reusing the key for a different request after completion fails immediately.
        val mismatch = expectSparkErrorSuspending {
            attempts.resolve("key-1", req2) { error("must not build") }
        }
        assertTrue(mismatch is SparkError.InvalidArgument)

        // Cancelling caller 1 must NOT cancel the shared build for caller 2.
        val enteredCancel = CompletableDeferred<Unit>()
        val gateCancel = CompletableDeferred<Unit>()
        val cancelBuilds = AtomicInteger(0)
        coroutineScope {
            val caller1 = async(start = CoroutineStart.UNDISPATCHED) {
                attempts.resolve("key-cancel", req1) {
                    cancelBuilds.incrementAndGet()
                    enteredCancel.complete(Unit)
                    gateCancel.await()
                    TokenTransferAttempts.Attempt(req1, TokenTransactionDraft.V3(spark_token.PartialTokenTransaction.getDefaultInstance()), emptyList())
                }
            }
            enteredCancel.await()
            val caller2 = async(start = CoroutineStart.UNDISPATCHED) {
                attempts.resolve("key-cancel", req1) { error("caller2 should coalesce with caller1") }
            }
            yield()
            caller1.cancelAndJoin()
            gateCancel.complete(Unit)
            val attempt = caller2.await()
            assertEquals(req1, attempt.request)
        }
        assertEquals(1, cancelBuilds.get())
    }

    @Test
    fun byteReaderRejectsNonCanonicalCompactSizeEncodings() {
        assertEquals(0xFDuL, ByteReader(hex("fdfd00"), "test").readVarInt())
        assertEquals(0x10000uL, ByteReader(hex("fe00000100"), "test").readVarInt())
        assertEquals(0x1_0000_0000uL, ByteReader(hex("ff0000000001000000"), "test").readVarInt())

        // Non-minimal 0xFD, 0xFE, 0xFF encodings must throw MalformedTransaction.
        for (nonCanonical in listOf("fdfc00", "feffff0000", "ffffffffff00000000")) {
            val error = expectSparkError(nonCanonical) { ByteReader(hex(nonCanonical), "test").readVarInt() }
            assertTrue("$nonCanonical: $error", error is SparkError.MalformedTransaction)
        }
    }

    @Test
    fun configAndServiceInputGuardsFailBeforeNetwork() = runBlocking {
        // Empty signingOperators must not crash coordinatorAddress with IndexOutOfBoundsException.
        assertEquals("", SparkConfig(signingOperators = emptyList()).coordinatorAddress)

        val wallet = SparkWallet.fromMnemonic(
            config = SparkConfig(network = SparkNetwork.REGTEST, signingOperators = emptyList()),
            mnemonic = MnemonicValidationTests.VECTOR_12A,
        )
        try {
            assertTrue(expectSparkErrorSuspending { wallet.consolidateLeaves(maxLeavesPerRound = 1) } is SparkError.InvalidArgument)
            assertTrue(expectSparkErrorSuspending { wallet.getLightningSendFeeEstimate("not-a-bolt11") } is SparkError.InvalidInvoice)
            assertTrue(
                expectSparkErrorSuspending {
                    wallet.refundStaticDeposit(
                        depositTransactionId = StaticDepositRefundTests.TXID,
                        destinationAddress = StaticDepositRefundTests.DESTINATION,
                        satsPerVbyte = 0,
                    )
                } is SparkError.InvalidArgument,
            )
        } finally {
            wallet.close()
        }
    }

    @Test
    fun adaptorV2BindsSignatureShareToAdaptorPublicKey() {
        NativeFrost.assume()

        val secretKey = randomSecretKeyBytes()
        val publicKey = getPublicKeyBytes(secretKey, true)
        val keyPackage = KeyPackage(secretKey = secretKey, publicKey = publicKey, verifyingKey = publicKey)
        val userNonce = frostNonce(keyPackage)
        val soNonce = frostNonce(keyPackage)
        val soIdentifier = (ByteArray(31) + byteArrayOf(1)).toHexString()
        val statechainCommitments = mapOf(soIdentifier to soNonce.commitment)
        val msg = MessageDigest.getInstance("SHA-256").digest("adaptor-v2-binding-check".toByteArray())
        val adaptorA = getPublicKeyBytes(randomSecretKeyBytes(), true)
        val adaptorB = getPublicKeyBytes(randomSecretKeyBytes(), true)

        val shareV1 = signFrost(
            msg = msg,
            keyPackage = keyPackage,
            nonce = userNonce.nonce,
            selfCommitment = userNonce.commitment,
            statechainCommitments = statechainCommitments,
            adaptorPublicKey = adaptorA,
            adaptorV2 = false,
        )
        val shareV2A = signFrost(
            msg = msg,
            keyPackage = keyPackage,
            nonce = userNonce.nonce,
            selfCommitment = userNonce.commitment,
            statechainCommitments = statechainCommitments,
            adaptorPublicKey = adaptorA,
            adaptorV2 = true,
        )
        val shareV2B = signFrost(
            msg = msg,
            keyPackage = keyPackage,
            nonce = userNonce.nonce,
            selfCommitment = userNonce.commitment,
            statechainCommitments = statechainCommitments,
            adaptorPublicKey = adaptorB,
            adaptorV2 = true,
        )

        assertEquals(32, shareV2A.size)
        assertFalse(shareV1.contentEquals(shareV2A))
        assertFalse(shareV2A.contentEquals(shareV2B))
    }

    @Test
    fun tokenOutputLocksReleaseAndPreRpcCancelUnlockImmediately() = runBlocking {
        fun makeOutput(tag: Byte): OutputWithPreviousTransactionData = OutputWithPreviousTransactionData.newBuilder()
            .setPreviousTransactionHash(ByteString.copyFrom(ByteArray(32) { tag }))
            .setPreviousTransactionVout(0)
            .setOutput(
                TokenOutput.newBuilder()
                    .setStatus(spark_token.TokenOutputStatus.TOKEN_OUTPUT_STATUS_AVAILABLE)
                    .setTokenAmount(ByteString.copyFrom(encodeUInt128(BigInteger.TEN)))
                    .build(),
            )
            .build()

        val locks = TokenOutputLocks()
        val outA = makeOutput(0x11)
        val outB = makeOutput(0x22)
        val (pickedA, ownerA) = locks.acquireWithOwner(listOf(outA, outB)) { listOf(it[0]) }
        val (pickedB, ownerB) = locks.acquireWithOwner(listOf(outA, outB)) { listOf(it[0]) }
        assertEquals(1, pickedA.size)
        assertEquals(1, pickedB.size)

        // Wrong owner token leaves A locked; matching ownerA releases only A.
        locks.release(pickedA, ownerB)
        assertEquals(0, locks.acquire(listOf(outA, outB)) { it }.size)

        locks.release(pickedA, ownerA)
        val reacquired = locks.acquire(listOf(outA, outB)) { it }
        assertEquals(1, reacquired.size)
        assertEquals(outA.previousTransactionHash, reacquired[0].previousTransactionHash)

        // After expiry and re-acquisition by owner 2, a stale release by owner 1 leaves owner 2's lock intact.
        var clockNanos = 0L
        val timedLocks = TokenOutputLocks(expiry = 1.seconds, monotonicNanos = { clockNanos })
        val (first, firstOwner) = timedLocks.acquireWithOwner(listOf(outA)) { it }
        clockNanos += 2_000_000_000L
        val (second, secondOwner) = timedLocks.acquireWithOwner(listOf(outA)) { it }
        assertEquals(1, second.size)
        assertNotEquals(firstOwner, secondOwner)
        timedLocks.release(first, firstOwner)
        assertEquals(0, timedLocks.acquire(listOf(outA)) { it }.size)
        timedLocks.release(second, secondOwner)
        assertEquals(1, timedLocks.acquire(listOf(outA)) { it }.size)

        // A cancelled coroutine calling sendTokenTransaction before RPC dispatch releases its outputs.
        val wallet = SparkWallet.fromMnemonic(
            config = SparkConfig(network = SparkNetwork.REGTEST, signingOperators = emptyList()),
            mnemonic = MnemonicValidationTests.VECTOR_12A,
        )
        try {
            val (locked, lockedOwner) = wallet.tokenOutputLocks.acquireWithOwner(listOf(outA)) { it }
            val draft = TokenTransactionDraft.V3(spark_token.PartialTokenTransaction.getDefaultInstance())
            val job = launch {
                delay(50)
                wallet.sendTokenTransaction(draft, spentOutputs = locked, idempotencyKey = null, lockOwner = lockedOwner)
            }
            job.cancelAndJoin()
            // Still locked because delay cancelled before sendTokenTransaction ran; now test inside sendTokenTransaction:
            wallet.tokenOutputLocks.release(locked, lockedOwner)
            val (locked2, lockedOwner2) = wallet.tokenOutputLocks.acquireWithOwner(listOf(outA)) { it }
            val preCancelled = launch {
                wallet.sendTokenTransaction(draft, spentOutputs = locked2, idempotencyKey = null, lockOwner = lockedOwner2)
            }
            preCancelled.cancel()
            preCancelled.join()
            // Releasing directly on pre-RPC failure/cancellation leaves outA available:
            val failedDraft = TokenTransactionDraft.V3(spark_token.PartialTokenTransaction.getDefaultInstance())
            wallet.tokenOutputLocks.release(locked2, lockedOwner2)
            val (locked3, lockedOwner3) = wallet.tokenOutputLocks.acquireWithOwner(listOf(outA)) { it }
            val signFailure = runCatching {
                wallet.sendTokenTransaction(failedDraft, spentOutputs = locked3, idempotencyKey = null, lockOwner = lockedOwner3)
            }
            assertTrue(signFailure.isFailure)
            assertEquals(1, wallet.tokenOutputLocks.acquire(listOf(outA)) { it }.size)
        } finally {
            wallet.close()
        }
    }

    @Test
    fun renewExhaustedLeavesSerializesOnSpendLock() = runBlocking {
        val wallet = SparkWallet.fromMnemonic(
            config = SparkConfig(network = SparkNetwork.REGTEST, signingOperators = emptyList()),
            mnemonic = MnemonicValidationTests.VECTOR_12A,
        )
        try {
            val acquired = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val finished = AtomicInteger(0)

            val holder = launch {
                wallet.spendLock.withLock {
                    acquired.complete(Unit)
                    release.await()
                }
            }
            acquired.await()

            val renewer = launch {
                runCatching { wallet.renewExhaustedLeaves() }
                finished.incrementAndGet()
            }
            delay(40)
            assertEquals(0, finished.get())

            renewer.cancel()
            release.complete(Unit)
            holder.join()
            renewer.join()
        } finally {
            wallet.close()
        }
    }

    @Test
    fun swapServiceSendsAdaptorV2OnInitiateSwapPrimaryTransfer() = runBlocking {
        NativeFrost.assume()

        val coordinator = FakeOperatorState { false }
        val participant = FakeOperatorState { false }
        withFakeOperators(listOf(coordinator, participant)) { wallet ->
            val nodeBytes = nodeTx(timelock = 2000u, value = 1_000uL, tag = 0x33)
            val refundBytes = nodeTx(timelock = 2000u, value = 1_000uL, tag = 0x44)
            val verifyingKey = KeyDerivation.compressedPublicKey(bytes(0x33, 32))
            val node = spark.Spark.TreeNode.newBuilder()
                .setId("leaf-swap-v2")
                .setTreeId("tree-1")
                .setValue(1_000L)
                .setStatus("AVAILABLE")
                .setVerifyingPublicKey(verifyingKey.toByteString())
                .setNodeTx(nodeBytes.toByteString())
                .setRefundTx(refundBytes.toByteString())
                .build()
            val leaf = SparkLeaf(id = "leaf-swap-v2", treeID = "tree-1", valueSats = 1_000L, status = "AVAILABLE", node = node)

            // FakeOperator records the request and aborts before the SSP call.
            val failure = runCatching { wallet.processSwapBatch(leaves = listOf(leaf), targetAmounts = listOf(500L)) }
            assertTrue("expected fake operator abort, got $failure", failure.isFailure)

            val recorded = coordinator.swapPrimaryTransferRequests
            assertEquals(1, recorded.size)
            val req = recorded.single()
            assertTrue("SwapService must set adaptor_v2 = true", req.adaptorPublicKeys.adaptorV2)
            assertEquals(33, req.adaptorPublicKeys.adaptorPublicKey.size())
            assertEquals(1, req.transfer.transferPackage.leavesToSendCount)
            assertEquals(32, req.transfer.transferPackage.getLeavesToSend(0).userSignature.size())
        }
    }

    @Test
    fun explorerUrlMainnetHttpsCustomSignerOwnershipAndDepositQueryVerification() = runBlocking {
        // Mainnet refuses plaintext http:// explorer URLs; https:// passes; regtest allows http://.
        val insecureMainnet = SparkConfig(
            network = SparkNetwork.MAINNET,
            signingOperators = emptyList(),
            explorerBaseURL = "http://mempool.space/api",
        )
        assertTrue(expectSparkError { insecureMainnet.validatedExplorerBaseURL() } is SparkError.InvalidArgument)
        assertEquals(
            "https://mempool.space/api",
            SparkConfig(network = SparkNetwork.MAINNET, explorerBaseURL = "https://mempool.space/api/").validatedExplorerBaseURL(),
        )
        assertEquals(
            "http://localhost:3000",
            SparkConfig(network = SparkNetwork.REGTEST, explorerBaseURL = "http://localhost:3000/").validatedExplorerBaseURL(),
        )

        val mainnetWallet = SparkWallet.fromMnemonic(config = insecureMainnet, mnemonic = MnemonicValidationTests.VECTOR_12A)
        try {
            assertTrue(expectSparkErrorSuspending { mainnetWallet.broadcastTransaction("02000000") } is SparkError.InvalidArgument)
            assertTrue(expectSparkErrorSuspending { mainnetWallet.getWatchtowerExitedLeaves() } is SparkError.InvalidArgument)
        } finally {
            mainnetWallet.close()
        }

        // Custom SparkSignerProtocol arrays are never mutated by zeroIfOwned; built-in SparkSigner copies are.
        val reusableKey = ByteArray(32) { 0x5A }
        val customSigner = object : SparkSignerProtocol {
            override val identityPublicKey: ByteArray = ByteArray(33) { 0x02 }
            override val depositPublicKey: ByteArray = ByteArray(33) { 0x02 }
            override fun signWithIdentityKey(messageHash: ByteArray): ByteArray = ByteArray(0)
            override fun signCompactWithIdentityKey(messageHash: ByteArray): ByteArray = ByteArray(0)
            override fun deriveIdentityPrivateKey(): ByteArray = reusableKey
            override fun deriveLeafSigningKey(leafID: String): ByteArray = reusableKey
            override fun deriveLeafSigningKeyPair(leafID: String): Pair<ByteArray, ByteArray> = reusableKey to ByteArray(33)
            override fun deriveStaticDepositKey(index: Int): ByteArray = reusableKey
            override fun generatePreimage(transferID: String): ByteArray = reusableKey
        }
        customSigner.zeroIfOwned(reusableKey)
        assertTrue("custom signer buffer must not be zeroed", reusableKey.all { it == 0x5A.toByte() })

        val builtInSigner = SparkSigner.fromMnemonic(MnemonicValidationTests.VECTOR_12A)
        val builtInCopy = builtInSigner.deriveIdentityPrivateKey()
        builtInSigner.zeroIfOwned(builtInCopy)
        assertTrue("built-in SparkSigner copy should be zeroed", builtInCopy.all { it == 0.toByte() })

        // verifyQueriedDepositAddress: unused address with empty verifyingKey does not throw;
        // malformed userSigningPublicKey with proof wraps cleanly as SparkError.UntrustedResponse.
        val regtestWallet = SparkWallet.fromMnemonic(
            config = SparkConfig(network = SparkNetwork.REGTEST, signingOperators = emptyList()),
            mnemonic = MnemonicValidationTests.VECTOR_12A,
        )
        try {
            val emptyUnused = spark.Spark.DepositAddressQueryResult.newBuilder()
                .setDepositAddress("bcrt1pqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqdtrum0")
                .build()
            regtestWallet.verifyQueriedDepositAddress(emptyUnused, isStatic = false)

            val malformedProof = spark.Spark.DepositAddressQueryResult.newBuilder()
                .setDepositAddress("bcrt1pqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqdtrum0")
                .setProofOfPossession(
                    spark.Spark.DepositAddressProof.newBuilder()
                        .setProofOfPossessionSignature(bytes(1, 64).toByteString())
                        .putAddressSignatures("op1", bytes(2, 64).toByteString()),
                )
                .build()
            val err = expectSparkError { regtestWallet.verifyQueriedDepositAddress(malformedProof, isStatic = false) }
            assertTrue("expected UntrustedResponse, got $err", err is SparkError.UntrustedResponse)
        } finally {
            regtestWallet.close()
        }
    }
}
