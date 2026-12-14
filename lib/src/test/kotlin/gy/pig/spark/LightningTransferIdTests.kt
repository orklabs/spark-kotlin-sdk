package gy.pig.spark

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import spark.Spark
import java.util.UUID

/**
 * A Lightning send known by its transfer id alone: the preimage swap and the SSP request are
 * keyed by it, and a deprecated idempotency key stands for one derived from it.
 */
class LightningTransferIdTests {
    private val transferId = LightningResumeTests.TRANSFER_ID

    @Test
    fun nameBasedUuidsFollowRfc9562Version5TheDnsNamespaceAndWwwExampleCom() {
        val dns = UUID.fromString("6ba7b810-9dad-11d1-80b4-00c04fd430c8")
        val uuid = LightningValidator.uuidV5(dns, "www.example.com".toByteArray(Charsets.UTF_8))
        assertEquals("2ed6657d-e927-568b-95e1-2665a8aea6a2", uuid.toString())
    }

    @Test
    fun aDeprecatedIdempotencyKeyStandsForOneTransferIdPerKeyAndWallet() {
        val walletA = byteArrayOf(0x02) + ByteArray(32) { 0x11 }
        val walletB = byteArrayOf(0x02) + ByteArray(32) { 0x12 }
        val id = LightningValidator.transferIdForIdempotencyKey("order-42", walletA)
        // Pinned, computed apart from the SDK: a change would move every key's payment to a new id.
        assertEquals("14f0eb22-b30d-556d-8c31-95bcb10adc8e", id)
        assertEquals(id, LightningValidator.transferIdForIdempotencyKey("order-42", walletA))
        assertNotEquals(id, LightningValidator.transferIdForIdempotencyKey("order-43", walletA))
        assertNotEquals(id, LightningValidator.transferIdForIdempotencyKey("order-42", walletB))
        // Already in the form the SDK sends, and not the nil UUID.
        assertEquals(id, LightningValidator.normalizeTransferId(id))
        expectSparkError { LightningValidator.transferIdForIdempotencyKey("", walletA) }
    }

    @Test(timeout = 60_000)
    fun aPreimageSwapMustBeAnsweredWithTheTransferItWasSentUnder() = runBlocking {
        val state = FakeOperatorState { false }
        val request = Spark.InitiatePreimageSwapRequest.newBuilder()
            .setTransferRequest(Spark.StartTransferRequest.newBuilder().setTransferId(transferId))
            .build()
        withFakeOperator(state) { wallet ->
            state.preimageSwapAnswer = Spark.Transfer.newBuilder().setId(transferId).build()
            assertEquals(transferId, wallet.submitPreimageSwap(request).id)
            for (other in listOf("0199a8f0-0000-7000-8000-000000000002", "")) {
                state.preimageSwapAnswer = Spark.Transfer.newBuilder().setId(other).build()
                val error = expectSparkErrorSuspending("a swap answered with transfer '$other'") { wallet.submitPreimageSwap(request) }
                assertEquals(transferId, (error as SparkError.LightningSendIncomplete).transferId)
            }
        }
        // Every swap is keyed by its transfer id.
        assertEquals(List(3) { transferId }, state.preimageSwapIdempotencyKeys)
    }

    @Test(timeout = 60_000)
    @Suppress("DEPRECATION")
    fun aDeprecatedIdempotencyKeyResumesThePaymentMadeUnderItAndIsRefusedForAnotherInvoice() = runBlocking {
        val state = FakeOperatorState { false }
        val invoice = LightningResumeTests.regtestInvoice()
        val paymentHash = Bolt11Invoice.decode(invoice).paymentHash
        withFakeOperator(state) { wallet ->
            val identity = wallet.signer.identityPublicKey
            val ssp = wallet.config.sspIdentityPublicKey
            val thisInvoiceId = LightningValidator.transferIdForIdempotencyKey("order-1", identity)
            val otherInvoiceId = LightningValidator.transferIdForIdempotencyKey("order-2", identity)
            state.hold(LightningResumeTests.heldSend(identity, ssp, paymentHash, totalValue = 250_002, transferId = thisInvoiceId))
            state.hold(
                LightningResumeTests.heldSend(identity, ssp, ByteArray(32) { 0xAB.toByte() }, totalValue = 250_002, transferId = otherInvoiceId),
            )
            // The key's payment is resumed under its id; the SSP stand-in is unreachable.
            val incomplete = expectSparkErrorSuspending("the SSP stand-in is unreachable") {
                wallet.payLightningInvoice(paymentRequest = invoice, maxFeeSats = 5, idempotencyKey = "order-1")
            }
            assertEquals(thisInvoiceId, (incomplete as SparkError.LightningSendIncomplete).transferId)
            // A key whose payment was for another invoice is refused before anything is locked.
            val reused = expectSparkErrorSuspending("a key reused for another invoice") {
                wallet.payLightningInvoice(paymentRequest = invoice, maxFeeSats = 5, idempotencyKey = "order-2")
            }
            assertTrue("$reused", reused is SparkError.InvalidArgument && reused.message.contains("another invoice"))
            // A key and a transfer id together are refused before any call.
            val both = expectSparkErrorSuspending("a key and a transfer id together") {
                wallet.payLightningInvoice(paymentRequest = invoice, maxFeeSats = 5, idempotencyKey = "order-1", transferId = transferId)
            }
            assertTrue("$both", both is SparkError.InvalidArgument && both.message.contains("not both"))
        }
        assertEquals(listOf("query_htlc", "query_htlc"), state.methods)
    }
}
