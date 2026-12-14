package gy.pig.spark

import io.grpc.Status
import io.grpc.StatusException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import spark.Spark
import uniffi.spark_frost.getTaprootPubkey
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A Spark send whose start call fails, through the real transport, interceptors and lookup,
 * against operator stand-ins: what goes out again, what is looked up, and what the caller is told.
 * Ported from the Swift SDK's `SendOutcomeWiringTests.swift`; a send signs with the FROST library
 * (see [NativeFrost]).
 */
class SendOutcomeWiringTests {
    private val signer = SparkSigner.fromMnemonic(MNEMONIC, account = 0)
    private val receiver = SendOutcomeTests.publicKey(0x03)

    // ── A leaf the wallet can send ──────────────────────────────────────────

    private fun p2tr(key: ByteArray): ByteArray = byteArrayOf(0x51, 0x20) + getTaprootPubkey(key).copyOfRange(1, 33)

    private fun tx(previousTxid: ByteArray, sequence: UInt, outputs: List<RawTransaction.Output>): ByteArray = RawTransaction(
        version = 3u,
        inputs = listOf(RawTransaction.Input(previousTxid = previousTxid, previousIndex = 0u, sequence = sequence)),
        outputs = outputs,
        locktime = 0u,
        hasWitnessSerialization = false,
    ).serialized(includeWitness = true)

    private fun txid(rawTx: ByteArray): ByteArray = RawTransaction.parse(rawTx).txid

    /** An AVAILABLE 5,000-sat leaf owned by the wallet, with its node, direct and refund transactions. */
    private fun leafNode(id: String = "leaf-1"): Spark.TreeNode {
        val verifyingKey = signer.identityPublicKey
        val parentTxid = bytes(0xAB, 32)
        val nodeTx = tx(parentTxid, (1u shl 30) or 2000u, listOf(RawTransaction.Output(5_000uL, p2tr(verifyingKey))))
        val directTx = tx(parentTxid, (1u shl 30) or 2050u, listOf(RawTransaction.Output(4_045uL, p2tr(verifyingKey))))
        val ownRefund = listOf(RawTransaction.Output(4_045uL, p2tr(signer.deriveLeafSigningKeyPair(id).second)))
        return Spark.TreeNode.newBuilder()
            .setId(id)
            .setTreeId("tree")
            .setValue(5_000)
            .setStatus("AVAILABLE")
            .setOwnerIdentityPublicKey(signer.identityPublicKey.toByteString())
            .setVerifyingPublicKey(verifyingKey.toByteString())
            .setNodeTx(nodeTx.toByteString())
            .setDirectTx(directTx.toByteString())
            .setRefundTx(tx(txid(nodeTx), (1u shl 30) or 2000u, ownRefund).toByteString())
            .setDirectRefundTx(tx(txid(directTx), (1u shl 30) or 2050u, ownRefund).toByteString())
            .setDirectFromCpfpRefundTx(tx(txid(nodeTx), (1u shl 30) or 2050u, ownRefund).toByteString())
            .build()
    }

    /** A coordinator stand-in holding one sendable leaf, whose start calls do what [script] says. */
    private fun operatorState(script: List<FakeOperatorState.StartTransfer>): FakeOperatorState = FakeOperatorState { false }.apply {
        setNodes(listOf(leafNode()))
        setStartTransfer(script)
    }

    /**
     * Runs [body] against a wallet whose coordinator is [coordinator], with one participant that
     * holds no transfer: a send's key tweak needs two operators.
     */
    private fun <T> withSendingWallet(
        coordinator: FakeOperatorState,
        participant: FakeOperatorState = FakeOperatorState { false },
        body: suspend (SparkWallet) -> T,
    ): T = runBlocking { withFakeOperators(listOf(coordinator, participant), body) }

    private suspend fun send(wallet: SparkWallet, transferId: String? = null): SparkTransfer =
        wallet.send(receiverIdentityPublicKey = receiver, amountSats = 5_000, transferId = transferId)

    /** The id a send reported unknown; fails the test when it ended otherwise. */
    private suspend fun unknownId(wallet: SparkWallet, transferId: String? = null): String {
        try {
            send(wallet, transferId)
        } catch (e: SparkError.SendOutcomeUnknown) {
            return e.transferId
        } catch (e: Exception) {
            throw AssertionError("the send failed with $e, not an unknown outcome", e)
        }
        throw AssertionError("the send succeeded")
    }

    // ── One operator ────────────────────────────────────────────────────────

    @Test(timeout = 60_000)
    fun aSendWhoseAnswerWasLostAfterItCommittedReturnsTheCommittedTransfer() {
        NativeFrost.assume()
        val state = operatorState(listOf(FakeOperatorState.StartTransfer.CommitThenFail(Status.INTERNAL.withDescription("stream reset"))))
        val transfer = withSendingWallet(state) { send(it) }

        val requests = state.startTransferRequests
        assertEquals(1, requests.size)
        assertEquals(requests.single().transferId, transfer.id)
        assertEquals(UUID.fromString(transfer.id).toString(), transfer.id)
        assertTrue("query_transfers_by_id" in state.methods)
    }

    @Test(timeout = 60_000)
    fun aRefusalForAnUnavailableLeafThatLeftNoRowResendsOnceUnderTheSameId() {
        NativeFrost.assume()
        val state = operatorState(listOf(FakeOperatorState.StartTransfer.Fail(UNAVAILABLE_LEAF), FakeOperatorState.StartTransfer.Commit))
        val transfer = withSendingWallet(state) { send(it) }

        assertEquals(listOf(transfer.id, transfer.id), state.startTransferRequests.map { it.transferId })
    }

    @Test(timeout = 60_000)
    fun aRefusalAnsweringACopyTheTransportSentAgainProvesNothingUnknownAndNoResend() {
        NativeFrost.assume()
        val state = operatorState(
            listOf(
                FakeOperatorState.StartTransfer.Fail(Status.UNAVAILABLE.withDescription("connection closed")),
                FakeOperatorState.StartTransfer.Fail(UNAVAILABLE_LEAF),
            ),
        )
        val (id, resolved) = withSendingWallet(state) { wallet ->
            val id = unknownId(wallet)
            id to wallet.resolveSendOutcome(id)
        }

        // The transport's first attempt and its retry, and nothing the SDK sent again itself.
        assertEquals(listOf(id, id), state.startTransferRequests.map { it.transferId })
        assertEquals(SendOutcome.Unknown, resolved)
    }

    @Test(timeout = 60_000)
    fun aSendWithNoAnswerIsUnknownARetryUnderItsIdSettlesItAndResolvingThenFindsIt() {
        NativeFrost.assume()
        val state = operatorState(listOf(FakeOperatorState.StartTransfer.Fail(Status.INTERNAL.withDescription("stream reset"))))
        withSendingWallet(state) { wallet ->
            val id = unknownId(wallet)
            assertEquals(SendOutcome.Unknown, wallet.resolveSendOutcome(id))

            state.setStartTransfer(listOf(FakeOperatorState.StartTransfer.Commit))
            val transfer = send(wallet, transferId = id.uppercase())
            assertEquals(id, transfer.id)
            val committed = wallet.resolveSendOutcome(id) as? SendOutcome.Committed
            assertNotNull("the committed retry did not resolve as committed", committed)
            assertEquals(id, committed!!.transfer.id)
        }
        val ids = state.startTransferRequests.map { it.transferId }
        assertEquals(2, ids.size)
        assertEquals(1, ids.toSet().size)
    }

    @Test(timeout = 60_000)
    fun aRetryUnderAnUnresolvedIdThatCannotGoOutIsReportedUnknownAgain() {
        NativeFrost.assume()
        val state = operatorState(listOf(FakeOperatorState.StartTransfer.Fail(Status.INTERNAL.withDescription("stream reset"))))
        withSendingWallet(state) { wallet ->
            val id = unknownId(wallet)
            // Nothing left to select: the retry fails before its start call.
            state.setNodes(emptyList())
            assertEquals(id, unknownId(wallet, transferId = id))
            // Under a fresh id the same failure is the selection's own.
            try {
                send(wallet)
                fail("a send with no leaves succeeded")
            } catch (e: SparkError.SendOutcomeUnknown) {
                fail("a send that never went out was reported unknown: $e")
            } catch (_: Exception) {
            }
        }
        assertEquals(1, state.startTransferRequests.size)
    }

    @Test(timeout = 60_000)
    fun aSendUnderAnIdAnEarlierCommittedSendHoldsReportsTheIdInUseWithThatTransfer() {
        NativeFrost.assume()
        val state = operatorState(listOf(FakeOperatorState.StartTransfer.Fail(Status.ALREADY_EXISTS.withDescription("transfer already exists"))))
        state.know(storedTransfer(CALLER_ID, signer.identityPublicKey, listOf("earlier-leaf" to receiver), Spark.TransferStatus.TRANSFER_STATUS_COMPLETED))
        withSendingWallet(state) { wallet ->
            try {
                send(wallet, transferId = CALLER_ID)
                fail("the send succeeded")
            } catch (e: SparkError.TransferIdInUse) {
                assertEquals(CALLER_ID, e.transferId)
                assertEquals(CALLER_ID, e.transfer.id)
            }
        }
    }

    /**
     * Swift reports the token service's own refusal; grpc-java's [AuthRetryInterceptor] closes the
     * call UNAUTHENTICATED with that refusal as its cause.
     */
    @Test(timeout = 60_000)
    fun aStartCallNoCopyOfWhichGotPastAuthenticationIsReportedAsIsWithoutALookup() {
        NativeFrost.assume()
        val refusal = Status.PERMISSION_DENIED.withDescription("identity not allowed")
        val state = operatorState(
            listOf(FakeOperatorState.StartTransfer.RefuseToken(thenVerificationsFail = listOf(refusal)), FakeOperatorState.StartTransfer.Commit),
        )
        val participant = FakeOperatorState { false }
        val error = withSendingWallet(state, participant) { wallet ->
            try {
                send(wallet)
                null
            } catch (e: Exception) {
                e
            }
        }
        val status = (error as? StatusException)?.status
        assertEquals("$error", Status.Code.UNAUTHENTICATED, status?.code)
        assertTrue("$error", generateSequence(error as Throwable?) { it.cause }.any { "identity not allowed" in it.toString() })
        assertEquals(1, state.startTransferRequests.size)
        assertFalse("query_transfers_by_id" in state.methods)
        assertFalse("query_transfers_by_id" in participant.methods)
    }

    @Test(timeout = 60_000)
    fun aTransferIdMustBeAUuidOtherThanNilAndGoesOutLowerCased() {
        NativeFrost.assume()
        val state = operatorState(listOf(FakeOperatorState.StartTransfer.Commit))
        withSendingWallet(state) { wallet ->
            for (invalid in listOf("not-a-uuid", "00000000-0000-0000-0000-000000000000")) {
                expectSparkErrorSuspending(invalid) { send(wallet, transferId = invalid) }
            }
            assertTrue(state.methods.isEmpty())
            assertEquals(CALLER_ID, send(wallet, transferId = CALLER_ID.uppercase()).id)
        }
        assertEquals(listOf(CALLER_ID), state.startTransferRequests.map { it.transferId })
    }

    // ── A coordinator and two participants ──────────────────────────────────

    @Test(timeout = 60_000)
    fun theLookupAsksEachOperatorOnceTheParticipantsOnlyAboutIdsTheCoordinatorLacksEachWithinItsDeadline() {
        val otherId = "018f47f2-1c2d-7abc-8def-0123456789ac"
        val states = List(3) { FakeOperatorState { false } }
        states[0].know(
            storedTransfer(CALLER_ID, signer.identityPublicKey, listOf("leaf-1" to receiver), Spark.TransferStatus.TRANSFER_STATUS_SENDER_KEY_TWEAKED)
        )
        val views = runBlocking { withFakeOperators(states) { it.lookupSendViews(listOf(CALLER_ID, otherId), callTimeout = 5.seconds) } }

        assertEquals(listOf(listOf(CALLER_ID, otherId)), states[0].transferQueries.map { it.ids })
        assertEquals(listOf(listOf(otherId)), states[1].transferQueries.map { it.ids })
        assertEquals(listOf(listOf(otherId)), states[2].transferQueries.map { it.ids })
        val coordinator = views.getValue(CALLER_ID).coordinator as? OperatorView.Present
        assertEquals(CALLER_ID, coordinator?.transfer?.id)
        assertTrue(views.getValue(CALLER_ID).participants.isEmpty())
        val other = views.getValue(otherId)
        assertEquals(OperatorView.Absent, other.coordinator)
        assertEquals(listOf(OperatorView.Absent, OperatorView.Absent), other.participants)
        // Each call carries the lookup's own deadline, not the transport's 60 s default.
        for (state in states) {
            for (query in state.transferQueries) {
                val left = query.deadlineMillis
                assertNotNull(left)
                assertTrue("$left ms", left!! <= 5_000)
            }
        }
    }

    @Test(timeout = 60_000)
    fun aCoordinatorThatDoesNotAnswerInTimeStillLeavesTimeToAskTheParticipants() {
        val states = List(3) { FakeOperatorState { false } }
        states[0].transferQueryDelayMillis = 10_000
        val committed =
            storedTransfer(CALLER_ID, signer.identityPublicKey, listOf("leaf-1" to receiver), Spark.TransferStatus.TRANSFER_STATUS_SENDER_KEY_TWEAKED)
        states[1].know(committed)
        states[2].know(committed)
        val lookup = FailedSendLookup(attempts = 1, delay = Duration.ZERO, overallTimeout = 5.seconds, callTimeout = 800.milliseconds)
        val attempt = AttemptedSend(CALLER_ID, leafReceivers = mapOf("leaf-1" to receiver))
        val started = System.nanoTime()
        val outcome = runBlocking { withFakeOperators(states) { it.outcomeOfFailedSend(attempt, lookup) } }
        assertEquals(CALLER_ID, (outcome as? FailedSendOutcome.Committed)?.transfer?.id)
        assertTrue((System.nanoTime() - started) < 5_000_000_000L)
    }

    private companion object {
        const val MNEMONIC = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        const val CALLER_ID = "018f47f2-1c2d-7abc-8def-0123456789ab"
        val UNAVAILABLE_LEAF: Status = Status.FAILED_PRECONDITION.withDescription("leaf leaf-1 is not available to transfer")
    }
}
