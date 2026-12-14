package gy.pig.spark

import io.grpc.Status
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import spark.Spark

/**
 * A preimage swap the operators refused, against a local operator stand-in: an earlier send the
 * refusal leaves open is reported in place of the refusal.
 */
class LightningRefusedSwapTests {
    /** The id of the swap the tests submit, a fresh one the operators refuse. */
    private val refusedId = "0199a8f0-0000-7000-8000-0000000000c1"
    private val duplicate = Status.ALREADY_EXISTS.withDescription("preimage request already exists for paymentHash")

    /** How a refused swap ended, and the calls the operator got. */
    private class Run(val outcome: Result<Spark.Transfer>, val methods: List<String>)

    /**
     * A swap of the regtest invoice under [refusedId] that the operator refuses with [refusal],
     * against an operator that holds what [prepare] gives it.
     */
    private suspend fun refusedSwap(refusal: Status = duplicate, prepare: (SparkWallet, FakeOperatorState, ByteArray) -> Unit = { _, _, _ -> }): Run {
        val state = FakeOperatorState { false }
        val paymentHash = Bolt11Invoice.decode(LightningResumeTests.regtestInvoice()).paymentHash
        val swap = Spark.InitiatePreimageSwapRequest.newBuilder()
            .setPaymentHash(paymentHash.toByteString())
            .setTransferRequest(Spark.StartTransferRequest.newBuilder().setTransferId(refusedId))
            .build()
        val outcome = withFakeOperator(state) { wallet ->
            state.preimageSwapError = refusal
            prepare(wallet, state, paymentHash)
            runCatching { wallet.submitPreimageSwap(swap) }
        }
        return Run(outcome, state.methods)
    }

    private fun SparkWallet.heldSend(paymentHash: ByteArray, transferId: String = LightningResumeTests.TRANSFER_ID): Spark.PreimageRequestWithTransfer =
        LightningResumeTests.heldSend(signer.identityPublicKey, config.sspIdentityPublicKey, paymentHash, totalValue = 250_002, transferId = transferId)

    private fun Run.refusalCode(): Status.Code? = outcome.exceptionOrNull()?.grpcStatus?.code

    @Test(timeout = 60_000)
    fun aSwapRefusedForThisWalletsEarlierSendOfTheInvoiceReportsThatSendsTransferIdToResume() = runBlocking {
        val run = refusedSwap { wallet, state, paymentHash ->
            // A returned send of the invoice, and a held one under another id, are this wallet's.
            val returned = wallet.heldSend(paymentHash, transferId = "0199a8f0-0000-7000-8000-0000000000c2")
            state.hold(
                returned.toBuilder()
                    .setStatus(Spark.PreimageRequestStatus.PREIMAGE_REQUEST_STATUS_RETURNED)
                    .setTransfer(returned.transfer.toBuilder().setStatus(Spark.TransferStatus.TRANSFER_STATUS_RETURNED))
                    .build(),
            )
            state.hold(wallet.heldSend(paymentHash, transferId = LightningResumeTests.TRANSFER_ID.uppercase()))
        }
        val incomplete = run.outcome.exceptionOrNull() as? SparkError.LightningSendIncomplete
            ?: throw AssertionError("expected the earlier send's id, got ${run.outcome}")
        assertEquals(LightningResumeTests.TRANSFER_ID, incomplete.transferId)
        assertTrue(incomplete.reason, incomplete.reason.contains("earlier send"))
        assertEquals(listOf("initiate_preimage_swap_v3", "query_htlc"), run.methods)
    }

    @Test(timeout = 60_000)
    fun aDuplicateRefusalStandsWhenNoSendOfTheInvoiceFromThisWalletIsHeldOrTheLookupFails() = runBlocking {
        // Another wallet's send of the same invoice holds its payment hash.
        val otherWallet = refusedSwap { wallet, state, paymentHash ->
            val other = byteArrayOf(0x02) + ByteArray(32) { 0x33 }
            state.hold(LightningResumeTests.heldSend(other, wallet.config.sspIdentityPublicKey, paymentHash, totalValue = 250_002))
        }
        assertEquals(Status.Code.ALREADY_EXISTS, otherWallet.refusalCode())
        assertEquals(listOf("initiate_preimage_swap_v3", "query_htlc"), otherWallet.methods)
        // This wallet's only send of the invoice came back.
        val returned = refusedSwap { wallet, state, paymentHash ->
            val held = wallet.heldSend(paymentHash)
            state.hold(held.toBuilder().setTransfer(held.transfer.toBuilder().setStatus(Spark.TransferStatus.TRANSFER_STATUS_EXPIRED)).build())
        }
        assertEquals(Status.Code.ALREADY_EXISTS, returned.refusalCode())
        val lookupFailed = refusedSwap { wallet, state, paymentHash ->
            state.hold(wallet.heldSend(paymentHash))
            state.htlcQueryError = Status.INTERNAL.withDescription("lookup failed")
        }
        assertEquals(Status.Code.ALREADY_EXISTS, lookupFailed.refusalCode())
    }

    @Test(timeout = 60_000)
    fun anotherRefusalIsNotLookedUp() = runBlocking {
        val run = refusedSwap(Status.FAILED_PRECONDITION.withDescription("leaf is not available")) { wallet, state, paymentHash ->
            state.hold(wallet.heldSend(paymentHash))
        }
        assertEquals(Status.Code.FAILED_PRECONDITION, run.refusalCode())
        assertEquals(listOf("initiate_preimage_swap_v3"), run.methods)
    }

    @Test(timeout = 60_000)
    fun aRefusedSwapUnderAnIdWhoseSparkSendIsOpenReportsThatSendUnknownAsTheReferenceSdkDoes() = runBlocking {
        val unresolved = refusedSwap { wallet, _, _ -> wallet.sendAttempts.recordUnresolved(AttemptedSend(transferId = refusedId)) }
        val unresolvedError = unresolved.outcome.exceptionOrNull() as? SparkError.SendOutcomeUnknown
            ?: throw AssertionError("expected the unresolved send to stay unknown, got ${unresolved.outcome}")
        assertEquals(refusedId, unresolvedError.transferId)

        val underWay = refusedSwap(Status.FAILED_PRECONDITION.withDescription("leaf is not available")) { wallet, _, _ ->
            assertTrue(wallet.sendAttempts.start(refusedId))
        }
        val underWayError = underWay.outcome.exceptionOrNull() as? SparkError.SendOutcomeUnknown
            ?: throw AssertionError("expected the send under way to stay unknown, got ${underWay.outcome}")
        assertEquals(refusedId, underWayError.transferId)
    }
}
