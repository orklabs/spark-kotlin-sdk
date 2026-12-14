package gy.pig.spark

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import spark.Spark
import java.io.IOException

/**
 * The reference SDK's resolve-recoverable-output.test.ts fixtures, by way of the Swift SDK's
 * `WatchtowerRecoveryFixtures.swift`: two keys, and nodes and transactions built the way its tests
 * build them. Building one needs the FROST library (see [NativeFrost]).
 */
internal class RecoveryFixtures {
    val leafKey: ByteArray = "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798".hexToByteArray()
    val otherKey: ByteArray = "02c6047f9441ed7d6d3045406e95c07cd85c778e4b8cef3ca7abac09b95c709ee5".hexToByteArray()

    /** What every transaction of the leaf's chain pays. */
    val leafScript: ByteArray = WatchtowerRecovery.leafScript(leafKey)
    val otherScript: ByteArray = WatchtowerRecovery.leafScript(otherKey)

    /**
     * A node transaction paying [script]. [salt] only varies the input, so each fixture gets its
     * own txid, as a renewal chain's near-identical transactions do.
     */
    fun directTx(script: ByteArray, sats: Long, salt: Int, leadingOutputs: Int = 0): RawTransaction {
        val leading = List(leadingOutputs) { otherScript to 1000L }
        return transaction(spending = "ab".repeat(31) + "%02x".format(salt), paying = leading + (script to sats))
    }

    /**
     * A transaction of the node hop spending `parent:0`: the direct transaction, the node
     * transaction or a fee-ladder rung, told apart by sequence and amount.
     */
    fun hopTx(parent: String, sats: Long, sequence: UInt = HOP_SEQUENCE): RawTransaction =
        transaction(spending = parent, sequence = sequence, version = 3u, paying = listOf(leafScript to sats))

    /** A node as the operators return one: 1000 sats under the leaf key, owned by [otherKey] unless [owner] says otherwise. */
    fun node(
        id: String,
        status: Spark.TreeNodeStatus = Spark.TreeNodeStatus.TREE_NODE_STATUS_ON_CHAIN,
        directTx: RawTransaction? = null,
        nodeTx: RawTransaction? = null,
        refundTx: ByteArray = ByteArray(0),
        owner: ByteArray? = null,
    ): Spark.TreeNode = Spark.TreeNode.newBuilder()
        .setId(id)
        .setTreeId("tree")
        .setValue(1000)
        .setVerifyingPublicKey(leafKey.toByteString())
        .setOwnerIdentityPublicKey((owner ?: otherKey).toByteString())
        .setOwnerSigningPublicKey(otherKey.toByteString())
        .setTreenodeStatus(status)
        .setStatus(status.name.removePrefix("TREE_NODE_STATUS_"))
        .setNetwork(Spark.Network.REGTEST)
        .setDirectTx((directTx?.serialized(includeWitness = false) ?: ByteArray(0)).toByteString())
        .setNodeTx((nodeTx?.serialized(includeWitness = false) ?: ByteArray(0)).toByteString())
        .setRefundTx(refundTx.toByteString())
        .build()

    companion object {
        const val HOP_SEQUENCE: UInt = 850u

        /** A transaction spending `previous:index`, a display-order txid, and paying [paying]. */
        fun transaction(
            spending: String,
            index: UInt = 0u,
            sequence: UInt = 0xFFFF_FFFFu,
            version: UInt = 2u,
            paying: List<Pair<ByteArray, Long>>,
        ): RawTransaction = RawTransaction(
            version = version,
            inputs = listOf(RawTransaction.Input(previousTxid = txidBytesFromDisplayHex(spending), previousIndex = index, sequence = sequence)),
            outputs = paying.map { (script, sats) -> RawTransaction.Output(value = sats.toULong(), scriptPubKey = script) },
            locktime = 0u,
            hasWitnessSerialization = false,
        )

        /** [generations], nearest first, each the child of the one after it. */
        fun chain(vararg generations: Spark.TreeNode): List<Spark.TreeNode> = generations.mapIndexed { index, node ->
            if (index + 1 < generations.size) node.toBuilder().setParentNodeId(generations[index + 1].id).build() else node
        }

        /** The display-order txid [tx]'s first input spends. */
        fun spentTxid(tx: RawTransaction): String = (tx.inputs.firstOrNull()?.previousTxid ?: ByteArray(0)).reversedArray().toHexString()
    }
}

/**
 * A chain answering from fixed tables and recording each lookup. A txid in [failFor] fails like an
 * explorer that is down.
 */
internal class FakeChain(
    private val spenders: Map<String, String> = emptyMap(),
    transactions: List<RawTransaction> = emptyList(),
    private val failFor: Set<String> = emptySet(),
) : RecoveryChainSource {
    private val hexes = HashMap<String, String>().apply {
        for (tx in transactions) putIfAbsent(tx.txidHex, tx.serialized(includeWitness = false).toHexString())
    }
    private val askedList = mutableListOf<String>()

    val asked: List<String> @Synchronized get() = askedList.toList()

    /** Answers [txid] with [tx], whatever [tx] hashes to. */
    @Synchronized
    fun serve(tx: RawTransaction, txid: String) {
        hexes[txid] = tx.serialized(includeWitness = false).toHexString()
    }

    override suspend fun confirmedSpender(txid: String, vout: UInt): String? {
        record("spender $txid:$vout")
        if (txid in failFor) throw ExplorerError("explorer down")
        return spenders["$txid:$vout"]
    }

    override suspend fun transactionHex(txid: String): String {
        record("hex $txid")
        return hex(txid) ?: throw ExplorerError("no transaction $txid")
    }

    @Synchronized
    private fun record(lookup: String) {
        askedList.add(lookup)
    }

    @Synchronized
    private fun hex(txid: String): String? = hexes[txid]
}

/** A chain whose every lookup fails with a bug rather than an explorer error. */
internal class BrokenChain : RecoveryChainSource {
    class Bug : RuntimeException("not an explorer error")

    override suspend fun confirmedSpender(txid: String, vout: UInt): String? = throw Bug()

    override suspend fun transactionHex(txid: String): String = throw Bug()
}

/**
 * An explorer served in-process: an OkHttp interceptor answers each request with [reply]'s answer,
 * before any connection, and records the URLs asked for.
 */
internal class StubExplorer(private val reply: (HttpUrl) -> Reply) {
    sealed class Reply {
        class Answer(val status: Int, val body: String) : Reply()

        class Failure(val error: IOException) : Reply()
    }

    private val requestedList = mutableListOf<String>()

    /** The URLs requested, in order. */
    val requests: List<String> @Synchronized get() = requestedList.toList()

    val client: OkHttpClient = OkHttpClient.Builder().addInterceptor(Interceptor { chain -> answer(chain) }).build()

    private fun answer(chain: Interceptor.Chain): Response {
        val url = chain.request().url
        synchronized(this) { requestedList.add(url.toString()) }
        return when (val answer = reply(url)) {
            is Reply.Answer -> Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(answer.status)
                .message("stub")
                .body(answer.body.toResponseBody(null))
                .build()
            is Reply.Failure -> throw answer.error
        }
    }
}
