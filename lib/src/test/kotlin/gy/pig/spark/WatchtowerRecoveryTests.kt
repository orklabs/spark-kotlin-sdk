package gy.pig.spark

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import spark.Spark
import java.net.ConnectException
import java.util.UUID

/** Runs [block], expecting it to throw a [T]. */
private inline fun <reified T : Throwable> expectThrows(block: () -> Unit) {
    try {
        block()
    } catch (e: Throwable) {
        if (e is T) return
        throw AssertionError("expected ${T::class.simpleName}, got $e", e)
    }
    fail("expected ${T::class.simpleName}")
}

/**
 * The reference SDK's resolveRecoverableOutput tests (resolve-recoverable-output.test.ts), by way
 * of the Swift SDK's. Its malformed-index cases (-1, 1.5, NaN) have no counterpart: the index is a
 * `UInt`.
 */
class RecoverableOutputRecordTests {
    private val fixtures by lazy { RecoveryFixtures() }
    private val staleTx by lazy { fixtures.directTx(fixtures.leafScript, 900, salt = 1) }
    private val confirmedTx by lazy { fixtures.directTx(fixtures.leafScript, 800, salt = 2, leadingOutputs = 1) }
    private val leaf by lazy {
        fixtures.node(
            "leaf",
            status = Spark.TreeNodeStatus.TREE_NODE_STATUS_WATCHTOWER_EXITED,
            directTx = fixtures.directTx(fixtures.leafScript, 700, salt = 3),
        )
    }
    private val confirmed by lazy { fixtures.node("confirmed", directTx = confirmedTx) }

    /** The leaf and its renewal chain: every generation pays the same key, so status is the only thing telling the one real output from the rest. */
    private val chain by lazy {
        RecoveryFixtures.chain(leaf, fixtures.node("stale", status = Spark.TreeNodeStatus.TREE_NODE_STATUS_SPLITTED, directTx = staleTx), confirmed)
    }

    /** Two outputs under the leaf's key, so an override can name the one the search would not pick. */
    private val twoPayouts by lazy {
        fixtures.node(
            "twoPayouts",
            directTx = RecoveryFixtures.transaction(
                spending = "ab".repeat(31) + "05",
                paying = listOf(fixtures.leafScript to 600L, fixtures.leafScript to 500L),
            ),
        )
    }

    @Before
    fun setUp() {
        NativeFrost.assume()
    }

    @Test
    fun picksTheOnChainAncestorOutOfARenewalChain() {
        val result = WatchtowerRecovery.resolveFromRecord(chain[0], chain)

        assertEquals(RecoverableOutput(txid = confirmedTx.txidHex, outputIndex = 1u, output = confirmedTx.outputs[1]), result)
        assertEquals(800uL, result?.valueSats)
    }

    // The leaf's direct tx conflict-spends the very output being recovered.
    @Test
    fun doesNotPickTheLeafsOwnTransaction() {
        assertNull(WatchtowerRecovery.resolveFromRecord(leaf, listOf(leaf)))
    }

    // Each generation's output is spent by the one below it: only the nearest is still there.
    @Test
    fun picksTheNearestOnChainGenerationWhenSeveralAreConfirmed() {
        val nearerTx = fixtures.directTx(fixtures.leafScript, 850, salt = 6)
        val generations = RecoveryFixtures.chain(leaf, fixtures.node("nearer", directTx = nearerTx), confirmed)

        // Farthest first: the response is a map and carries no order of its own.
        val result = WatchtowerRecovery.resolveFromRecord(generations[0], listOf(generations[0], generations[2], generations[1]))

        assertEquals(nearerTx.txidHex, result?.txid)
        assertEquals(850uL, result?.valueSats)
    }

    @Test
    fun honoursAnExplicitlyNamedTransactionRegardlessOfStatus() {
        val result = WatchtowerRecovery.resolveFromRecord(chain[0], chain, recoveryTxid = staleTx.txidHex)

        assertEquals(staleTx.txidHex, result?.txid)
        assertEquals(900uL, result?.valueSats)
    }

    @Test
    fun findsNothingForATxidThatIsNotInTheChain() {
        assertNull(WatchtowerRecovery.resolveFromRecord(chain[0], chain, recoveryTxid = "ff".repeat(32)))
    }

    @Test
    fun skipsAnAncestorWhoseOutputPaysADifferentKey() {
        val sibling = fixtures.node("sibling", directTx = fixtures.directTx(fixtures.otherScript, 5000, salt = 4))
        val generations = RecoveryFixtures.chain(leaf, sibling)

        assertNull(WatchtowerRecovery.resolveFromRecord(generations[0], generations))
    }

    @Test
    fun honoursAnOutputIndexOverride() {
        val generations = RecoveryFixtures.chain(leaf, twoPayouts)

        // Index 0 is what the unaided search returns.
        val result = WatchtowerRecovery.resolveFromRecord(generations[0], generations, outputIndex = 1u)

        assertEquals(1u, result?.outputIndex)
        assertEquals(500uL, result?.valueSats)
    }

    // The operators make the same comparison, so honouring it would only buy a refusal.
    @Test
    fun ignoresAnOutputIndexNamingAnotherKeysOutputOrOutOfRange() {
        val generations = RecoveryFixtures.chain(leaf, confirmed)

        assertNull(WatchtowerRecovery.resolveFromRecord(generations[0], generations, outputIndex = 0u))
        assertNull(WatchtowerRecovery.resolveFromRecord(generations[0], generations, outputIndex = 9u))
    }
}

/** The reference SDK's resolveRecoverableOutputFromChain tests. */
class RecoverableOutputChainTests {
    private val fixtures by lazy { RecoveryFixtures() }
    private val parent by lazy { RecoveryFixtures.transaction(spending = "cd".repeat(32), paying = listOf(fixtures.leafScript to 1000L)) }

    /** The outpoint every node-hop transaction of the leaf's generation spends. */
    private val hop by lazy { "${parent.txidHex}:0" }
    private val leafDirectTx by lazy { fixtures.hopTx(parent.txidHex, 955) }
    private val leafNodeTx by lazy { fixtures.hopTx(parent.txidHex, 1000, sequence = 2000u) }
    private val rung by lazy { fixtures.hopTx(parent.txidHex, 889) }
    private val ownLeaf by lazy { fixtures.node("leaf", directTx = leafDirectTx, nodeTx = leafNodeTx) }

    @Before
    fun setUp() {
        NativeFrost.assume()
    }

    @Test
    fun resolvesTheLeafsOwnConfirmedRungFromTheChain() = runBlocking {
        val chain = FakeChain(spenders = mapOf(hop to rung.txidHex), transactions = listOf(rung))

        val result = WatchtowerRecovery.resolveFromChain(ownLeaf, listOf(ownLeaf), chain)

        assertEquals(RecoverableOutput(txid = rung.txidHex, outputIndex = 0u, output = rung.outputs[0]), result)
        assertEquals(listOf("spender $hop", "hex ${rung.txidHex}"), chain.asked)
    }

    // Either confirming leaves the leaf's refunds spendable, and the operators refuse both.
    @Test
    fun refusesTheLeafsOwnExitThroughItsDirectOrNodeTransaction() = runBlocking {
        for (spender in listOf(leafDirectTx, leafNodeTx)) {
            val chain = FakeChain(spenders = mapOf(hop to spender.txidHex), transactions = listOf(leafDirectTx, leafNodeTx))

            assertNull(WatchtowerRecovery.resolveFromChain(ownLeaf, listOf(ownLeaf), chain))
        }
    }

    @Test
    fun findsNothingWhileNoSpendOfTheOutpointHasConfirmed() = runBlocking {
        assertNull(WatchtowerRecovery.resolveFromChain(ownLeaf, listOf(ownLeaf), FakeChain()))
    }

    @Test
    fun rejectsASpenderThatIsNotARungOfTheHop() = runBlocking {
        val otherSequence = fixtures.hopTx(RecoveryFixtures.spentTxid(rung), 700, sequence = RecoveryFixtures.HOP_SEQUENCE + 1u)
        val chain = FakeChain(spenders = mapOf(hop to otherSequence.txidHex), transactions = listOf(otherSequence))

        assertNull(WatchtowerRecovery.resolveFromChain(ownLeaf, listOf(ownLeaf), chain))
    }

    @Test
    fun resolvesTheRungOfAnAncestorsExitInsteadOfItsDirectTransaction() = runBlocking {
        val nodes = ancestorExit()
        val chain = FakeChain(spenders = mapOf(hop to rung.txidHex), transactions = listOf(rung))

        val result = WatchtowerRecovery.resolveFromChain(nodes[0], nodes, chain)

        assertEquals(rung.txidHex, result?.txid)
        assertEquals(889uL, result?.valueSats)
    }

    @Test
    fun stillResolvesAnAncestorsConfirmedDirectTransaction() = runBlocking {
        val nodes = ancestorExit()

        val result = WatchtowerRecovery.resolveFromChain(nodes[0], nodes, FakeChain(spenders = mapOf(hop to leafDirectTx.txidHex)))

        assertEquals(leafDirectTx.txidHex, result?.txid)
        assertEquals(955uL, result?.valueSats)
    }

    @Test
    fun reResolvesARecoveredLeafsOwnRungForAFeeBump() = runBlocking {
        val recovered = ownLeaf.toBuilder()
            .setTreenodeStatus(Spark.TreeNodeStatus.TREE_NODE_STATUS_WATCHTOWER_EXIT_RECOVERED)
            .setStatus("WATCHTOWER_EXIT_RECOVERED")
            .build()
        val chain = FakeChain(spenders = mapOf(hop to rung.txidHex), transactions = listOf(rung))

        assertEquals(rung.txidHex, WatchtowerRecovery.resolveFromChain(recovered, listOf(recovered), chain)?.txid)
    }

    // The operators accept an ON_CHAIN leaf's recovery only from its own rung.
    @Test
    fun neverResolvesAnOnChainLeafToAnAncestorsOutput() = runBlocking {
        val ancestorTx = fixtures.directTx(fixtures.leafScript, 5000, salt = 7)
        val nodes = RecoveryFixtures.chain(ownLeaf, fixtures.node("ancestor", directTx = ancestorTx))
        val chain = FakeChain(spenders = mapOf("${RecoveryFixtures.spentTxid(ancestorTx)}:0" to ancestorTx.txidHex))

        assertNull(WatchtowerRecovery.resolveFromChain(nodes[0], nodes, chain))
        assertEquals(listOf("spender $hop"), chain.asked)
    }

    @Test
    fun honoursAnExplicitRecoveryTxidOnlyWhenItIsTheConfirmedRung() = runBlocking {
        val chain = FakeChain(spenders = mapOf(hop to rung.txidHex), transactions = listOf(rung))

        val named = WatchtowerRecovery.resolveFromChain(ownLeaf, listOf(ownLeaf), chain, recoveryTxid = rung.txidHex)
        val other = WatchtowerRecovery.resolveFromChain(ownLeaf, listOf(ownLeaf), chain, recoveryTxid = leafDirectTx.txidHex)

        assertEquals(rung.txidHex, named?.txid)
        assertNull(other)
    }

    /** A watchtower-exited leaf under an ancestor whose node hop is the one [hop] names. */
    private fun ancestorExit(): List<Spark.TreeNode> = RecoveryFixtures.chain(
        fixtures.node(
            "leaf",
            status = Spark.TreeNodeStatus.TREE_NODE_STATUS_WATCHTOWER_EXITED,
            directTx = fixtures.directTx(fixtures.leafScript, 700, salt = 9),
        ),
        fixtures.node("ancestor", directTx = leafDirectTx, nodeTx = leafNodeTx),
    )
}

/** The reference SDK's "wallet recovery over an explorer" fixtures. */
internal class ExplorerRecoveryFixtures {
    val fixtures = RecoveryFixtures()
    val parentTxid: String = RecoveryFixtures.transaction(spending = "ef".repeat(32), paying = listOf(fixtures.leafScript to 2000L)).txidHex
    val ownRung: RawTransaction = fixtures.hopTx(parentTxid, 1800)
    val refund: ByteArray = fixtures.directTx(fixtures.otherScript, 1, salt = 42).serialized(includeWitness = false)

    /** An ON_CHAIN leaf that went on chain through its own rung. */
    val rungLeaf: Spark.TreeNode = fixtures.node(
        "rung-leaf",
        directTx = fixtures.hopTx(parentTxid, 1955),
        nodeTx = fixtures.hopTx(parentTxid, 2000, sequence = 2000u),
        refundTx = refund,
    )
    val exitedTx: RawTransaction = fixtures.directTx(fixtures.leafScript, 3000, salt = 43)

    /** A watchtower-exited leaf and the ancestor whose exit stranded it. */
    val exitedChain: List<Spark.TreeNode> = RecoveryFixtures.chain(
        fixtures.node(
            "exited-leaf",
            status = Spark.TreeNodeStatus.TREE_NODE_STATUS_WATCHTOWER_EXITED,
            directTx = fixtures.directTx(fixtures.leafScript, 900, salt = 44),
            refundTx = refund,
        ),
        fixtures.node("exited-ancestor", directTx = exitedTx),
    )

    /** The display-order txid of the outpoint the exited ancestor's transaction spends. */
    val exitedHop: String get() = RecoveryFixtures.spentTxid(exitedTx)
}

class RecoverableOutputFallbackTests {
    private val given by lazy { ExplorerRecoveryFixtures() }

    @Before
    fun setUp() {
        NativeFrost.assume()
    }

    @Test
    fun fallsBackToTheOperatorsRecordWhenTheExplorerIsDown() = runBlocking {
        val result = WatchtowerRecovery.resolve(given.exitedChain[0], given.exitedChain, FakeChain(failFor = setOf(given.exitedHop)))

        assertEquals(given.exitedTx.txidHex, result?.txid)
        assertEquals(3000uL, result?.valueSats)
    }

    @Test
    fun fallsBackWhenTheExplorerHasNotSeenTheSpend() = runBlocking {
        val result = WatchtowerRecovery.resolve(given.exitedChain[0], given.exitedChain, FakeChain())

        assertEquals(given.exitedTx.txidHex, result?.txid)
    }

    @Test
    fun doesNotMaskAnErrorThatIsNotTheExplorers() {
        expectThrows<BrokenChain.Bug> { runBlocking { WatchtowerRecovery.resolve(given.exitedChain[0], given.exitedChain, BrokenChain()) } }
    }

    @Test
    fun neverFallsBackForAnOnChainLeaf() {
        expectThrows<ExplorerError> {
            runBlocking { WatchtowerRecovery.resolve(given.rungLeaf, listOf(given.rungLeaf), FakeChain(failFor = setOf(given.parentTxid))) }
        }
    }

    @Test
    fun reSignsARecoveredLeafFromTheOperatorsRecordWhenTheExplorerIsDown() = runBlocking {
        val recovered = given.exitedChain[0].toBuilder()
            .setTreenodeStatus(Spark.TreeNodeStatus.TREE_NODE_STATUS_WATCHTOWER_EXIT_RECOVERED)
            .setStatus("WATCHTOWER_EXIT_RECOVERED")
            .build()

        val result = WatchtowerRecovery.resolve(
            recovered,
            listOf(recovered, given.exitedChain[1]),
            FakeChain(failFor = setOf(given.exitedHop, given.parentTxid)),
        )

        assertEquals(given.exitedTx.txidHex, result?.txid)
        assertEquals(3000uL, result?.valueSats)
    }

    @Test
    fun refusesATransactionThatIsNotTheOneTheExplorerSaidSpent() {
        val chain = FakeChain(spenders = mapOf("${given.parentTxid}:0" to given.ownRung.txidHex))
        chain.serve(given.fixtures.hopTx(given.parentTxid, 1700), txid = given.ownRung.txidHex)

        expectThrows<ExplorerError> { runBlocking { WatchtowerRecovery.resolveFromChain(given.rungLeaf, listOf(given.rungLeaf), chain) } }
    }
}

class WatchtowerListingTests {
    private val given by lazy { ExplorerRecoveryFixtures() }

    @Before
    fun setUp() {
        NativeFrost.assume()
    }

    @Test
    fun listsAnOwnRungExitAndAWatchtowerExitAndSkipsANormalExit() = runBlocking {
        val fixtures = given.fixtures
        // Its own node hop went on chain at a sequence no rung shares: its refunds finish it.
        val rawExitLeaf = fixtures.node(
            "raw-exit-leaf",
            directTx = fixtures.hopTx(given.parentTxid, 1955, sequence = 1949u),
            nodeTx = fixtures.hopTx(given.parentTxid, 2000, sequence = 1999u),
            refundTx = given.refund,
        )
        val foreign = fixtures.node("foreign", directTx = given.exitedTx, refundTx = given.refund, owner = fixtures.leafKey)
        val nodes = listOf(given.rungLeaf, rawExitLeaf) + given.exitedChain + foreign
        val chain = FakeChain(spenders = mapOf("${given.parentTxid}:0" to given.ownRung.txidHex), transactions = listOf(given.ownRung))

        val leaves = WatchtowerRecovery.strandedLeaves(nodes, fixtures.otherKey)
        val listed = WatchtowerRecovery.list(leaves, nodes, chain)

        assertEquals(listOf("exited-leaf", "raw-exit-leaf", "rung-leaf"), leaves.map { it.id })
        assertEquals(
            listOf(
                WatchtowerExitedLeaf(
                    leafId = "exited-leaf",
                    status = WatchtowerExitedLeaf.Status.WATCHTOWER_EXITED,
                    valueSats = 1000,
                    recovery = WatchtowerExitedLeaf.Recovery(txid = given.exitedTx.txidHex, outputIndex = 0u, valueSats = 3000),
                ),
                WatchtowerExitedLeaf(
                    leafId = "rung-leaf",
                    status = WatchtowerExitedLeaf.Status.ON_CHAIN,
                    valueSats = 1000,
                    recovery = WatchtowerExitedLeaf.Recovery(txid = given.ownRung.txidHex, outputIndex = 0u, valueSats = 1800),
                ),
            ),
            listed,
        )
    }

    @Test
    fun keepsOnlyTheWalletsLeavesInTheStatusesAskedFor() {
        val fixtures = given.fixtures
        val available = fixtures.node("available", status = Spark.TreeNodeStatus.TREE_NODE_STATUS_AVAILABLE, refundTx = given.refund)
        val splitParent = fixtures.node("split-parent", status = Spark.TreeNodeStatus.TREE_NODE_STATUS_SPLITTED, refundTx = given.refund)
        val nodes = listOf(available, splitParent) + given.exitedChain

        assertEquals(listOf("exited-leaf"), WatchtowerRecovery.strandedLeaves(nodes, fixtures.otherKey).map { it.id })
    }

    @Test
    fun looksUpAnOutpointSharedBySeveralLeavesOnlyOnce() = runBlocking {
        val sibling = given.rungLeaf.toBuilder().setId("rung-sibling").build()
        val nodes = listOf(given.rungLeaf, sibling)
        val chain = FakeChain(spenders = mapOf("${given.parentTxid}:0" to given.ownRung.txidHex), transactions = listOf(given.ownRung))

        val listed = WatchtowerRecovery.list(WatchtowerRecovery.strandedLeaves(nodes, given.fixtures.otherKey), nodes, chain)

        assertEquals(listOf("rung-leaf", "rung-sibling"), listed.map { it.leafId })
        assertEquals(listOf("spender ${given.parentTxid}:0", "hex ${given.ownRung.txidHex}"), chain.asked)
    }

    @Test
    fun keepsListingWhenTheExplorerFailsForOneOnChainLeaf() = runBlocking {
        val nodes = listOf(given.rungLeaf) + given.exitedChain

        val listed = WatchtowerRecovery.list(
            WatchtowerRecovery.strandedLeaves(nodes, given.fixtures.otherKey),
            nodes,
            FakeChain(failFor = setOf(given.parentTxid)),
        )

        assertEquals(listOf("exited-leaf"), listed.map { it.leafId })
    }
}

class WatchtowerRecoveryPiecesTests {
    @Test
    fun theStatementNamesTheActionTheUpperCaseNetworkTheLeafAndTheSighash() {
        val sighash = ByteArray(32) { 7 }

        val statement = WatchtowerRecovery.statement(network = "MAINNET", leafId = "leaf-1", sighash = sighash)

        assertEquals(("recover_watchtower_exited_leafMAINNETleaf-1".toByteArray() + sighash).toHexString(), statement.toHexString())
    }

    @Test
    fun aParentCycleEndsTheWalkUpTheGenerations() {
        NativeFrost.assume()
        val fixtures = RecoveryFixtures()
        val leaf = fixtures.node("leaf").toBuilder().setParentNodeId("parent").build()
        val parent = fixtures.node("parent").toBuilder().setParentNodeId("leaf").build()

        assertEquals(listOf("leaf", "parent"), WatchtowerRecovery.generations(leaf, listOf(leaf, parent)).map { it.id })
    }

    @Test
    fun aNodesStatusIsReadFromTheStringFieldWhenTheEnumIsUnset() {
        val node = Spark.TreeNode.newBuilder()
            .setId("leaf")
            .setTreenodeStatus(Spark.TreeNodeStatus.TREE_NODE_STATUS_CREATING)
            .setStatus("WATCHTOWER_EXIT_RECOVERED")
            .build()

        assertEquals(Spark.TreeNodeStatus.TREE_NODE_STATUS_WATCHTOWER_EXIT_RECOVERED, WatchtowerRecovery.status(node))
    }
}

/** The reference SDK's esploraRecoveryChainSource tests, against an in-process explorer. */
class EsploraRecoveryChainSourceTests {
    private val spender = "aa".repeat(32)
    private val output = "bb".repeat(32)
    private val host = "explorer-${UUID.randomUUID()}.test"

    /** A source on this test's host, answering with [reply]. */
    private fun source(reply: (okhttp3.HttpUrl) -> StubExplorer.Reply): Pair<EsploraRecoveryChainSource, StubExplorer> {
        val explorer = StubExplorer(reply)
        return EsploraRecoveryChainSource("https://$host/api", explorer.client) to explorer
    }

    @Test
    fun returnsTheConfirmedSpenderInLowerCase() = runBlocking {
        val (source, explorer) = source {
            StubExplorer.Reply.Answer(200, """{"spent":true,"txid":"${spender.uppercase()}","status":{"confirmed":true}}""")
        }

        assertEquals(spender, source.confirmedSpender(output, 1u))
        assertEquals(listOf("https://$host/api/tx/$output/outspend/1"), explorer.requests)
    }

    @Test
    fun returnsNothingForAnUnconfirmedSpendAnUnspentOutputOrAnUnknownOutput() = runBlocking {
        val answers = listOf(
            200 to """{"spent":true,"txid":"$spender","status":{"confirmed":false}}""",
            200 to """{"spent":false}""",
            404 to "{}",
        )
        for ((status, body) in answers) {
            val (source, _) = source { StubExplorer.Reply.Answer(status, body) }

            assertNull("$status $body", source.confirmedSpender(output, 0u))
        }
    }

    @Test
    fun reportsAnExplorerErrorForAFailedOrUnusableAnswer() {
        val answers = listOf(
            500 to "",
            200 to "not json",
            200 to "null",
            200 to "42",
            // A spender that is not a txid would otherwise go into the next request's path.
            200 to """{"spent":true,"txid":"aa","status":{"confirmed":true}}""",
            200 to """{"spent":true,"txid":"../../${"a".repeat(58)}","status":{"confirmed":true}}""",
        )
        for ((status, body) in answers) {
            val (source, _) = source { StubExplorer.Reply.Answer(status, body) }

            expectThrows<ExplorerError> { runBlocking { source.confirmedSpender(output, 0u) } }
        }
    }

    @Test
    fun reportsANetworkFailureAsAnExplorerError() {
        val (source, _) = source { StubExplorer.Reply.Failure(ConnectException("cannot connect to host")) }

        expectThrows<ExplorerError> { runBlocking { source.confirmedSpender(output, 0u) } }
    }

    @Test
    fun fetchesTransactionHexAndReportsAMissingTransaction() = runBlocking {
        val (source, _) = source { url ->
            if (url.encodedPath.endsWith("/tx/$spender/hex")) StubExplorer.Reply.Answer(200, "0200\n") else StubExplorer.Reply.Answer(404, "")
        }

        assertEquals("0200", source.transactionHex(spender))
        expectThrows<ExplorerError> { runBlocking { source.transactionHex(output) } }
    }

    @Test
    fun givesUpOnAnExplorerThatNeverAnswersWithin10Seconds() {
        assertEquals(10_000, EsploraRecoveryChainSource.DEFAULT_CLIENT.callTimeoutMillis)
    }
}
