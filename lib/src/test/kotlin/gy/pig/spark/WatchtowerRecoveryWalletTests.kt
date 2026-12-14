package gy.pig.spark

import io.grpc.StatusException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import spark.Spark
import uniffi.spark_frost.computeMultiInputSighashUniffi

/** Watchtower recovery through the wallet, against an operator stand-in. */
class WatchtowerRecoveryWalletTests {
    private val fixtures by lazy { RecoveryFixtures() }

    @Before
    fun setUp() {
        NativeFrost.assume()
    }

    /**
     * A watchtower-exited leaf of [wallet]'s and the ancestor whose exit left 3000 sats paying the
     * leaf key, as an id query with parents returns them.
     */
    private fun strandedLeaf(wallet: SparkWallet): Pair<List<Spark.TreeNode>, RawTransaction> {
        val exitTx = fixtures.directTx(fixtures.leafScript, 3000, salt = 43)
        val leaf = fixtures.node(
            "exited-leaf",
            status = Spark.TreeNodeStatus.TREE_NODE_STATUS_WATCHTOWER_EXITED,
            directTx = fixtures.directTx(fixtures.leafScript, 900, salt = 44),
            refundTx = byteArrayOf(0x02),
            owner = wallet.signer.identityPublicKey,
        ).toBuilder().setOwnerSigningPublicKey(wallet.signer.deriveLeafSigningKeyPair("exited-leaf").second.toByteString()).build()
        return RecoveryFixtures.chain(leaf, fixtures.node("exited-ancestor", directTx = exitTx)) to exitTx
    }

    private suspend fun recover(
        wallet: SparkWallet,
        leafId: String = "exited-leaf",
        recoveryTxid: String? = null,
        destination: String? = null,
        satsPerVbyte: Long = 2,
    ): String = wallet.recoverWatchtowerExitedLeaf(
        leafId = leafId,
        recoveryTxid = recoveryTxid,
        outputIndex = null,
        destinationAddress = destination ?: BitcoinAddress.p2trAddress(fixtures.otherScript, SparkNetwork.REGTEST),
        satsPerVbyte = satsPerVbyte,
        chain = FakeChain(),
    )

    @Test
    fun listsTheWalletsStrandedLeavesFromAnOwnerQueryWithParents() = runBlocking {
        val state = FakeOperatorState { false }
        withFakeOperator(state) { wallet ->
            val (nodes, exitTx) = strandedLeaf(wallet)
            val available = fixtures.node(
                "available-leaf",
                status = Spark.TreeNodeStatus.TREE_NODE_STATUS_AVAILABLE,
                refundTx = byteArrayOf(0x02),
                owner = wallet.signer.identityPublicKey,
            )
            state.setNodes(nodes + available)

            val listed = wallet.watchtowerExitedLeaves(FakeChain())

            assertEquals(
                listOf(
                    WatchtowerExitedLeaf(
                        leafId = "exited-leaf",
                        status = WatchtowerExitedLeaf.Status.WATCHTOWER_EXITED,
                        valueSats = 1000,
                        recovery = WatchtowerExitedLeaf.Recovery(txid = exitTx.txidHex, outputIndex = 0u, valueSats = 3000),
                    ),
                ),
                listed,
            )
            val query = state.nodeQueries.last()
            assertArrayEquals(wallet.signer.identityPublicKey, query.ownerIdentityPubkey.toByteArray())
            assertTrue(query.includeParents)
            assertEquals(
                listOf(
                    Spark.TreeNodeStatus.TREE_NODE_STATUS_WATCHTOWER_EXITED,
                    Spark.TreeNodeStatus.TREE_NODE_STATUS_WATCHTOWER_EXIT_RECOVERED,
                    Spark.TreeNodeStatus.TREE_NODE_STATUS_ON_CHAIN,
                ),
                query.statusesList,
            )
            assertEquals(Spark.Network.REGTEST, query.network)
        }
    }

    @Test
    fun asksTheOperatorsToCoSignASweepOfTheRecordedOutputAuthorisedByTheIdentityKey() = runBlocking {
        val state = FakeOperatorState { false }
        withFakeOperator(state) { wallet ->
            val (nodes, exitTx) = strandedLeaf(wallet)
            state.setNodes(nodes)

            val refusal = try {
                recover(wallet)
                null
            } catch (e: StatusException) {
                e
            }
            assertEquals(FakeOperator.RECOVERY_REFUSAL.code, refusal?.status?.code)

            val query = state.nodeQueries.last()
            assertEquals(listOf("exited-leaf"), query.nodeIds.nodeIdsList)
            assertTrue(query.includeParents)
            val request = state.watchtowerRecoveries.single()
            assertEquals("exited-leaf", request.leafId)
            val job = request.recoveryTxSigningJob
            // 3000 sats less 2 sat/vB on 194 vB, to the destination, from the ancestor's output.
            assertEquals(
                RawTransaction(
                    version = 3u,
                    inputs = listOf(RawTransaction.Input(previousTxid = exitTx.txid, previousIndex = 0u)),
                    outputs = listOf(RawTransaction.Output(value = (3000 - 2 * 194).toULong(), scriptPubKey = fixtures.otherScript)),
                    locktime = 0u,
                    hasWitnessSerialization = false,
                ),
                RawTransaction.parse(job.rawTx.toByteArray()),
            )
            assertArrayEquals(wallet.signer.deriveLeafSigningKeyPair("exited-leaf").second, job.signingPublicKey.toByteArray())
            assertEquals(33, job.signingNonceCommitment.hiding.size())
            assertEquals(33, job.signingNonceCommitment.binding.size())
            val sighash = computeMultiInputSighashUniffi(
                tx = job.rawTx.toByteArray(),
                inputIndex = 0u,
                prevOutScripts = listOf(fixtures.leafScript),
                prevOutValues = listOf(3000uL),
            )
            val statement = WatchtowerRecovery.statement(network = "REGTEST", leafId = "exited-leaf", sighash = sighash)
            assertTrue(
                TransferLeafVerifier.verifyECDSA(
                    signature = request.userSignature.toByteArray(),
                    digest = sha256(statement),
                    compressedPublicKey = wallet.signer.identityPublicKey,
                ),
            )
        }
    }

    @Test
    fun refusesASignatureUnderAVerifyingKeyTheOutputDoesNotPay() = runBlocking {
        val state = FakeOperatorState { false }
        withFakeOperator(state) { wallet ->
            state.setNodes(strandedLeaf(wallet).first)
            state.watchtowerRecoveryAnswer = Spark.RecoverWatchtowerExitedLeafResponse.newBuilder()
                .setVerifyingKey(fixtures.otherKey.toByteString())
                .build()

            val error = expectSparkErrorSuspending { recover(wallet) }

            assertTrue("$error", error is SparkError.UntrustedResponse)
        }
    }

    @Test
    fun refusesALeafTheOperatorsRecordUnderAnotherSigningKeyBeforeAskingThemToSign() = runBlocking {
        val state = FakeOperatorState { false }
        withFakeOperator(state) { wallet ->
            val nodes = strandedLeaf(wallet).first
            state.setNodes(listOf(nodes[0].toBuilder().setOwnerSigningPublicKey(fixtures.otherKey.toByteString()).build()) + nodes.drop(1))

            val error = expectSparkErrorSuspending { recover(wallet) }

            assertTrue("$error", error is SparkError.UntrustedResponse)
            assertTrue(state.watchtowerRecoveries.isEmpty())
        }
    }

    @Test
    fun refusesAFeeRateOutside1To150ASilentPaymentAddressAndAMalformedTxidUnasked() = runBlocking {
        val state = FakeOperatorState { false }
        withFakeOperator(state) { wallet ->
            state.setNodes(strandedLeaf(wallet).first)

            for (rate in listOf(0L, 151L)) {
                val error = expectSparkErrorSuspending("rate $rate") { recover(wallet, satsPerVbyte = rate) }
                assertTrue("rate $rate: $error", error is SparkError.InvalidArgument)
            }
            val silent = expectSparkErrorSuspending { recover(wallet, destination = "sprt1qqw508d6qejxtdg4y5r3zarvary0c5xw7kz") }
            assertTrue("silent payment: $silent", silent is SparkError.InvalidAddress)
            val malformed = expectSparkErrorSuspending { recover(wallet, recoveryTxid = "not-a-txid") }
            assertTrue("txid: $malformed", malformed is SparkError.InvalidArgument)

            assertTrue(state.nodeQueries.isEmpty())
        }
    }

    @Test
    fun refusesAFeeThatLeavesNothingAnUnknownLeafAndATxidHoldingNoneOfTheLeafsOutput() = runBlocking {
        val state = FakeOperatorState { false }
        withFakeOperator(state) { wallet ->
            state.setNodes(strandedLeaf(wallet).first)

            // 16 sat/vB on 194 vB is 3104 sats, more than the 3000-sat output.
            val tooDear = expectSparkErrorSuspending { recover(wallet, satsPerVbyte = 16) }
            val unknown = expectSparkErrorSuspending { recover(wallet, leafId = "missing") }
            val elsewhere = expectSparkErrorSuspending { recover(wallet, recoveryTxid = "ff".repeat(32)) }

            for (error in listOf(tooDear, unknown, elsewhere)) {
                assertTrue("$error", error is SparkError.InvalidArgument)
            }
            assertTrue(state.watchtowerRecoveries.isEmpty())
        }
    }
}
