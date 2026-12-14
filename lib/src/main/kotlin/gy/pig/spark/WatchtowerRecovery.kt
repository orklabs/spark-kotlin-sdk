package gy.pig.spark

import com.google.protobuf.ByteString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject
import spark.Spark
import spark.SparkServiceGrpcKt
import uniffi.spark_frost.KeyPackage
import uniffi.spark_frost.SigningCommitment
import uniffi.spark_frost.aggregateFrost
import uniffi.spark_frost.computeMultiInputSighashUniffi
import uniffi.spark_frost.frostNonce
import uniffi.spark_frost.getTaprootPubkey
import uniffi.spark_frost.signFrost
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * A leaf a watchtower exit cut off from its exit path, as [getWatchtowerExitedLeaves] lists it.
 *
 * An exit on chain, such as another owner's in a shared tree, spent an output the leaf's own
 * transactions build on, so none of its pre-signed transactions can confirm. Its sats are not
 * lost: they sit in an on-chain output that the wallet's key and the operators' can spend only
 * together. [recoverWatchtowerExitedLeaf] co-signs a transaction sweeping it.
 *
 * @property valueSats The leaf's recorded value.
 * @property recovery The output to spend, `null` when none could be resolved.
 */
public data class WatchtowerExitedLeaf(val leafId: String, val status: Status, val valueSats: Long, val recovery: Recovery?,) {
    public enum class Status {
        /** An ancestor's transaction confirmed on chain, and the leaf's sats wait in one of its outputs. */
        WATCHTOWER_EXITED,

        /**
         * The operators co-signed a recovery. They never see its broadcast, so the leaf stays
         * listed: check the chain to know whether the recovery confirmed. Recovering it again at a
         * higher fee replaces one that confirms too slowly.
         */
        WATCHTOWER_EXIT_RECOVERED,

        /**
         * The leaf went on chain through a fee-ladder rung of its own node hop, a transaction that
         * no pre-signed refund spends.
         */
        ON_CHAIN,
    }

    /**
     * The on-chain output a recovery spends.
     *
     * @property valueSats What a recovery pays out from, before its fee. The output predates the
     *   leaf's last renewals, so it can differ from the leaf's value.
     */
    public data class Recovery(val txid: String, val outputIndex: UInt, val valueSats: Long)
}

/** The confirmed on-chain output a watchtower-exited leaf can still spend. */
internal data class RecoverableOutput(
    /** Display-order hex. */
    val txid: String,
    val outputIndex: UInt,
    val output: RawTransaction.Output,
) {
    val valueSats: ULong get() = output.value
}

/**
 * The one chain fact a recovery needs that the operators do not return: which transaction spent an
 * output. A node hop's fee-ladder rungs are signed and held by the operators, so the wallet learns
 * which one confirmed only from the chain.
 */
internal interface RecoveryChainSource {
    /**
     * Display-order txid of the confirmed transaction spending `txid:vout`, or `null` when none
     * has confirmed.
     */
    suspend fun confirmedSpender(txid: String, vout: UInt): String?

    suspend fun transactionHex(txid: String): String
}

/**
 * A block explorer that failed, or answered something unusable. A recovery then falls back to the
 * operators' record, except for an ON_CHAIN leaf, which only the chain can resolve.
 */
internal class ExplorerError(message: String) : Exception(message)

/** The reference SDK's `esploraRecoveryChainSource`, on the explorer the wallet already uses. */
internal class EsploraRecoveryChainSource(private val baseURL: String, private val client: OkHttpClient = DEFAULT_CLIENT,) : RecoveryChainSource {
    override suspend fun confirmedSpender(txid: String, vout: UInt): String? {
        val body = get("/tx/$txid/outspend/$vout") ?: return null
        return spender(fromOutspend = body, outpoint = "$txid:$vout")
    }

    override suspend fun transactionHex(txid: String): String =
        get("/tx/$txid/hex")?.trim() ?: throw ExplorerError("the block explorer has no transaction $txid")

    /** The body of a GET, or `null` for a 404. */
    private suspend fun get(path: String): String? {
        val url = (baseURL + path).toHttpUrlOrNull() ?: throw ExplorerError("cannot build a block explorer URL for $path")
        return withContext(Dispatchers.IO) {
            try {
                client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                    when (response.code) {
                        HTTP_NOT_FOUND -> null
                        HTTP_OK -> response.body?.string().orEmpty()
                        else -> throw ExplorerError("block explorer request $path failed with status ${response.code}")
                    }
                }
            } catch (e: IOException) {
                throw ExplorerError("block explorer request $path failed: ${e.message}")
            }
        }
    }

    companion object {
        private const val HTTP_OK = 200
        private const val HTTP_NOT_FOUND = 404
        private const val TXID_HEX_LENGTH = 64

        /**
         * Every request ends within 10 s, as in the reference SDK: a listing must not hang on an
         * explorer that never answers.
         */
        val DEFAULT_CLIENT: OkHttpClient = OkHttpClient.Builder()
            .callTimeout(10, TimeUnit.SECONDS)
            .build()

        /**
         * The confirmed spender an Esplora `outspend` answer names, `null` when the output is
         * unspent or its spend unconfirmed.
         */
        fun spender(fromOutspend: String, outpoint: String): String? {
            val malformed = "the block explorer returned a malformed outspend for $outpoint"
            val outspend = try {
                JSONObject(fromOutspend)
            } catch (_: JSONException) {
                throw ExplorerError(malformed)
            }
            val spent = outspend.field<Boolean>("spent", malformed)
            val confirmed = outspend.field<JSONObject>("status", malformed)?.field<Boolean>("confirmed", malformed)
            val spender = outspend.field<String>("txid", malformed)
            if (spent != true || confirmed != true || spender == null) return null
            return normalizedTxid(spender) ?: throw ExplorerError("the block explorer named a malformed spender of $outpoint")
        }

        /** [txid] in lower case, or `null` unless it is 64 ASCII hex characters: it goes into a URL path. */
        fun normalizedTxid(txid: String): String? {
            val isHex = txid.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
            return if (txid.length == TXID_HEX_LENGTH && isHex) txid.lowercase() else null
        }

        /** A field of the answer: `null` when absent or JSON null, and an error when of another type. */
        private inline fun <reified T> JSONObject.field(name: String, malformed: String): T? {
            if (!has(name) || isNull(name)) return null
            return get(name) as? T ?: throw ExplorerError(malformed)
        }
    }
}

/**
 * Answers each lookup once, however many leaves ask: leaves of one subtree share their ancestors'
 * outpoints. A failed lookup is answered with its failure.
 */
internal class SharedRecoveryLookups(private val base: RecoveryChainSource) : RecoveryChainSource {
    private val spenders = HashMap<String, Memo<String?>>()
    private val transactions = HashMap<String, Memo<String>>()

    override suspend fun confirmedSpender(txid: String, vout: UInt): String? = memo(spenders, "$txid:$vout").get { base.confirmedSpender(txid, vout) }

    override suspend fun transactionHex(txid: String): String = memo(transactions, txid).get { base.transactionHex(txid) }

    private fun <T> memo(memos: HashMap<String, Memo<T>>, key: String): Memo<T> = synchronized(memos) { memos.getOrPut(key) { Memo() } }

    /** One lookup's answer, computed by the first caller and shared with the rest. */
    private class Memo<T> {
        private val mutex = Mutex()
        private var answer: Result<T>? = null

        suspend fun get(lookup: suspend () -> T): T = mutex.withLock {
            val known = answer ?: try {
                Result.success(lookup())
            } catch (e: CancellationException) {
                // Not an answer: the next caller looks it up again.
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            answer = known
            known.getOrThrow()
        }
    }
}

/**
 * Finds and spends the output a watchtower-exited leaf can still spend. A port of the reference
 * SDK's recovery (0.17.0) by way of the Swift SDK's, whose reasoning the comments keep.
 */
internal object WatchtowerRecovery {
    /** The statuses [getWatchtowerExitedLeaves] lists. */
    val LISTED_STATUSES: List<Spark.TreeNodeStatus> = listOf(
        Spark.TreeNodeStatus.TREE_NODE_STATUS_WATCHTOWER_EXITED,
        Spark.TreeNodeStatus.TREE_NODE_STATUS_WATCHTOWER_EXIT_RECOVERED,
        Spark.TreeNodeStatus.TREE_NODE_STATUS_ON_CHAIN,
    )

    /**
     * The size a one-input, one-output transaction is priced at, as in the reference SDK and
     * [refundStaticDeposit]. It is also the fewest sats a recovery pays: below that the transaction
     * signs, then fails at relay.
     */
    const val ESTIMATED_VBYTES: Long = 194
    const val MAX_SATS_PER_VBYTE: Long = 150

    /** How many leaves are looked up on the explorer at once. */
    const val LOOKUP_CONCURRENCY: Int = 8

    private const val COMPRESSED_KEY_LENGTH = 33

    private val STATUS_NAMES: Map<String, Spark.TreeNodeStatus> = Spark.TreeNodeStatus.entries
        .filter { it != Spark.TreeNodeStatus.UNRECOGNIZED }
        .associateBy { it.name.removePrefix("TREE_NODE_STATUS_") }

    /**
     * A node's status: `treenode_status` when set. Its zero value is also what an operator that
     * leaves it unset sends, so the older string field is read then.
     */
    fun status(node: Spark.TreeNode): Spark.TreeNodeStatus {
        if (node.treenodeStatus != Spark.TreeNodeStatus.TREE_NODE_STATUS_CREATING) return node.treenodeStatus
        return STATUS_NAMES[node.status] ?: Spark.TreeNodeStatus.TREE_NODE_STATUS_CREATING
    }

    /**
     * The script a leaf's outputs pay: P2TR of its verifying key, the wallet's and the operators'
     * combined key. Renewal copies that key forward unchanged, so an older generation's
     * transaction pays the same script, while a sibling subtree's never does.
     */
    fun leafScript(verifyingKey: ByteArray): ByteArray {
        val tweaked = getTaprootPubkey(verifyingKey)
        if (tweaked.size != COMPRESSED_KEY_LENGTH) throw SparkError.InvalidResponse("Unexpected taproot key length ${tweaked.size}")
        return byteArrayOf(0x51, 0x20) + tweaked.copyOfRange(1, COMPRESSED_KEY_LENGTH)
    }

    /**
     * The leaf and its ancestors, nearest generation first. Order is load bearing: each renewal
     * generation's direct transaction spends the one above and pays the same key, so successive
     * watchtower broadcasts leave several of them ON_CHAIN at once, with only the nearest one's
     * output still unspent. Nodes are consumed as visited, so a parent cycle cannot spin.
     */
    fun generations(leaf: Spark.TreeNode, nodes: List<Spark.TreeNode>): List<Spark.TreeNode> {
        val remaining = HashMap<String, Spark.TreeNode>()
        for (node in nodes) remaining.putIfAbsent(node.id, node)
        val generations = mutableListOf<Spark.TreeNode>()
        var current: Spark.TreeNode? = leaf
        while (current != null) {
            generations.add(current)
            remaining.remove(current.id)
            current = if (current.hasParentNodeId() && current.parentNodeId.isNotEmpty()) remaining[current.parentNodeId] else null
        }
        return generations
    }

    /**
     * The output of [tx] paying [leafScript]: [outputIndex], or else the first one paying it. An
     * explicit index is re-checked rather than trusted: the operators make the same comparison,
     * so honouring a wrong one only buys a remote refusal.
     */
    fun recoverableOutput(tx: RawTransaction, txid: String, leafScript: ByteArray, outputIndex: UInt?): RecoverableOutput? {
        val found = tx.outputs.indexOfFirst { it.scriptPubKey.contentEquals(leafScript) }.takeIf { it >= 0 }?.toUInt()
        val index = outputIndex ?: found ?: return null
        if (index >= tx.outputs.size.toUInt()) return null
        val output = tx.outputs[index.toInt()]
        if (!output.scriptPubKey.contentEquals(leafScript)) return null
        return RecoverableOutput(txid = txid, outputIndex = index, output = output)
    }

    /**
     * The recoverable output, from the operators' record alone: [nodes] is the leaf and its
     * ancestors, as `query_nodes` with parents returns them.
     *
     * Without [recoveryTxid] the source is chosen by ON_CHAIN status, the gate the operators
     * apply, so the SDK cannot pick a transaction they would then refuse. That also excludes the
     * leaf's own direct transaction, which conflict-spends the very output being recovered. A
     * named transaction is taken at its word: the operators check its status themselves, and
     * trusting the caller keeps a stale record from blocking a recovery.
     */
    fun resolveFromRecord(leaf: Spark.TreeNode, nodes: List<Spark.TreeNode>, recoveryTxid: String? = null, outputIndex: UInt? = null,): RecoverableOutput? {
        val script = leafScript(leaf.verifyingPublicKey.toByteArray())
        return generations(leaf, nodes).asSequence()
            .filter { !it.directTx.isEmpty && (recoveryTxid != null || status(it) == Spark.TreeNodeStatus.TREE_NODE_STATUS_ON_CHAIN) }
            .map { RawTransaction.parse(it.directTx.toByteArray(), context = "direct tx of node ${it.id}") }
            .filter { recoveryTxid == null || it.txidHex == recoveryTxid }
            .firstNotNullOfOrNull { recoverableOutput(it, it.txidHex, script, outputIndex) }
    }

    /**
     * The recoverable output, reading from the chain which node-hop transaction of each ON_CHAIN
     * generation confirmed: its direct transaction, or one of its fee-ladder rungs, which spend the
     * same outpoint with the same sequence and pay the same key at a different fee.
     *
     * The leaf's own generation is recoverable only through a rung. Its direct or node
     * transaction confirming leaves its refunds spendable, and the operators refuse both.
     */
    suspend fun resolveFromChain(
        leaf: Spark.TreeNode,
        nodes: List<Spark.TreeNode>,
        chain: RecoveryChainSource,
        recoveryTxid: String? = null,
        outputIndex: UInt? = null,
    ): RecoverableOutput? {
        val script = leafScript(leaf.verifyingPublicKey.toByteArray())
        // The operators accept an ON_CHAIN leaf's recovery only from its own rung.
        val candidates = if (status(leaf) == Spark.TreeNodeStatus.TREE_NODE_STATUS_ON_CHAIN) listOf(leaf) else generations(leaf, nodes)
        return candidates.firstNotNullOfOrNull { node ->
            outputOfGeneration(node, own = node.id == leaf.id, chain, script, recoveryTxid, outputIndex)
        }
    }

    /** The recoverable output on [node]'s hop, when that hop confirmed through a transaction a recovery can spend. */
    private suspend fun outputOfGeneration(
        node: Spark.TreeNode,
        own: Boolean,
        chain: RecoveryChainSource,
        script: ByteArray,
        recoveryTxid: String?,
        outputIndex: UInt?,
    ): RecoverableOutput? {
        if (node.directTx.isEmpty) return null
        // A recovered leaf stays its own source, so a fee bump re-resolves it.
        val nodeStatus = status(node)
        val eligible = nodeStatus == Spark.TreeNodeStatus.TREE_NODE_STATUS_ON_CHAIN ||
            (own && nodeStatus == Spark.TreeNodeStatus.TREE_NODE_STATUS_WATCHTOWER_EXIT_RECOVERED)
        if (recoveryTxid == null && !eligible) return null
        val exitTx = confirmedHop(node, own, chain) ?: return null
        val txid = exitTx.txidHex
        if (recoveryTxid != null && txid != recoveryTxid) return null
        return recoverableOutput(exitTx, txid, script, outputIndex)
    }

    /**
     * The transaction that confirmed on [node]'s hop, when it is one a recovery can spend from:
     * its direct transaction (not for the leaf's own hop), or a rung of it.
     */
    private suspend fun confirmedHop(node: Spark.TreeNode, own: Boolean, chain: RecoveryChainSource): RawTransaction? {
        val directTx = RawTransaction.parse(node.directTx.toByteArray(), context = "direct tx of node ${node.id}")
        val hop = directTx.inputs.firstOrNull() ?: return null
        val spender = chain.confirmedSpender(txid = hop.previousTxid.reversedArray().toHexString(), vout = hop.previousIndex) ?: return null
        if (spender == directTx.txidHex) return if (own) null else directTx
        if (!node.nodeTx.isEmpty && spender == RawTransaction.parse(node.nodeTx.toByteArray(), context = "node tx of node ${node.id}").txidHex) {
            return null
        }
        val candidate = parseExplorerTransaction(chain.transactionHex(spender), spender)
        return if (isNodeHopRung(candidate, directTx)) candidate else null
    }

    /** A transaction the explorer returned for [txid], checked to hash to it. */
    fun parseExplorerTransaction(hex: String, txid: String): RawTransaction {
        val bytes = hex.hexToBytesOrNull()?.takeIf { it.isNotEmpty() }
        val tx = bytes?.let {
            try {
                RawTransaction.parse(it, context = "explorer transaction $txid")
            } catch (_: SparkError) {
                null
            }
        } ?: throw ExplorerError("the block explorer returned an unparseable transaction for $txid")
        if (tx.txidHex != txid) throw ExplorerError("the block explorer returned a different transaction for $txid")
        return tx
    }

    /** Whether [tx] is a fee-ladder rung of [directTx]'s hop: one input, spending the same outpoint with the same sequence. */
    fun isNodeHopRung(tx: RawTransaction, directTx: RawTransaction): Boolean {
        val rungInput = tx.inputs.singleOrNull() ?: return false
        val directInput = directTx.inputs.firstOrNull() ?: return false
        return rungInput.previousTxid.contentEquals(directInput.previousTxid) &&
            rungInput.previousIndex == directInput.previousIndex &&
            rungInput.sequence == directInput.sequence
    }

    /**
     * The recoverable output: from the chain, and else from the operators' record, except for an
     * ON_CHAIN leaf, which only its own rung on the chain can resolve.
     */
    suspend fun resolve(
        leaf: Spark.TreeNode,
        nodes: List<Spark.TreeNode>,
        chain: RecoveryChainSource,
        recoveryTxid: String? = null,
        outputIndex: UInt? = null,
    ): RecoverableOutput? {
        val ownRungOnly = status(leaf) == Spark.TreeNodeStatus.TREE_NODE_STATUS_ON_CHAIN
        val fromChain = try {
            resolveFromChain(leaf, nodes, chain, recoveryTxid, outputIndex)
        } catch (e: ExplorerError) {
            if (ownRungOnly) throw e
            null
        }
        if (fromChain != null || ownRungOnly) return fromChain
        return resolveFromRecord(leaf, nodes, recoveryTxid, outputIndex)
    }

    /**
     * The wallet's stranded leaves among [nodes], the answer to an owner query with parents, by
     * id. The answer mixes the wallet's nodes with the ancestors fetched for them. Only a leaf
     * carries a refund transaction, which excludes the renewal split nodes that keep a stale owner
     * key, and a deposit root comes back with its owner masked. An ancestor fetched alongside is
     * not stranded itself, so only the statuses asked for are kept.
     */
    fun strandedLeaves(nodes: List<Spark.TreeNode>, identity: ByteArray): List<Spark.TreeNode> {
        val listed = LISTED_STATUSES.toSet()
        return nodes
            .filter { !it.refundTx.isEmpty && it.ownerIdentityPublicKey.toByteArray().contentEquals(identity) && status(it) in listed }
            .sortedBy { it.id }
    }

    /**
     * One entry per stranded leaf, in the order given. An ON_CHAIN leaf whose own rung did not
     * confirm is a plain exit, which its pre-signed transactions finish, so it is not listed.
     */
    suspend fun list(leaves: List<Spark.TreeNode>, nodes: List<Spark.TreeNode>, chain: RecoveryChainSource): List<WatchtowerExitedLeaf> {
        val shared = SharedRecoveryLookups(chain)
        return leaves.chunked(LOOKUP_CONCURRENCY).flatMap { batch ->
            coroutineScope { batch.map { leaf -> async { listing(leaf, nodes, shared) } }.awaitAll() }.filterNotNull()
        }
    }

    private suspend fun listing(leaf: Spark.TreeNode, nodes: List<Spark.TreeNode>, chain: RecoveryChainSource): WatchtowerExitedLeaf? {
        val leafStatus = status(leaf)
        val onChain = leafStatus == Spark.TreeNodeStatus.TREE_NODE_STATUS_ON_CHAIN
        val recoverable = try {
            resolve(leaf, nodes, chain)
        } catch (_: ExplorerError) {
            // Only an ON_CHAIN leaf's lookup reports the explorer's failure.
            null
        }
        if (onChain && recoverable == null) return null
        return WatchtowerExitedLeaf(
            leafId = leaf.id,
            status = when {
                onChain -> WatchtowerExitedLeaf.Status.ON_CHAIN
                leafStatus == Spark.TreeNodeStatus.TREE_NODE_STATUS_WATCHTOWER_EXIT_RECOVERED -> WatchtowerExitedLeaf.Status.WATCHTOWER_EXIT_RECOVERED
                else -> WatchtowerExitedLeaf.Status.WATCHTOWER_EXITED
            },
            valueSats = reportedSats(leaf.value),
            recovery = recoverable?.let { WatchtowerExitedLeaf.Recovery(txid = it.txid, outputIndex = it.outputIndex, valueSats = reportedSats(it.valueSats)) },
        )
    }

    /**
     * What the identity key signs, hashed, to authorise one recovery transaction. The channel
     * reaching the other operators carries no session, so this is the only evidence of intent they
     * can check, and the sighash in it keeps an earlier authorisation from being replayed onto a
     * new transaction.
     */
    fun statement(network: String, leafId: String, sighash: ByteArray): ByteArray =
        "recover_watchtower_exited_leaf".toByteArray() + network.toByteArray() + leafId.toByteArray() + sighash
}

/**
 * Lists the leaves a watchtower exit cut off from their exit path.
 *
 * They are in neither the balance nor [getLeaves]: a leaf stops being AVAILABLE once an ancestor's
 * watchtower transaction confirms, so without this there is no way to learn that it needs
 * recovering. The value is not lost. It sits in an on-chain output that the wallet's key and the
 * operators' can spend only together, and [WatchtowerExitedLeaf.recovery] names that output, ready
 * for [recoverWatchtowerExitedLeaf].
 *
 * Recovered leaves stay listed: the operators never see the broadcast, so nothing retires an entry
 * once its transaction confirms. Check the chain, not this list, to know whether a recovery
 * landed. Which transaction confirmed is read from the block explorer, and from the operators'
 * record when the explorer cannot tell.
 */
public suspend fun SparkWallet.getWatchtowerExitedLeaves(): List<WatchtowerExitedLeaf> =
    watchtowerExitedLeaves(EsploraRecoveryChainSource(config.validatedExplorerBaseURL()))

internal suspend fun SparkWallet.watchtowerExitedLeaves(chain: RecoveryChainSource): List<WatchtowerExitedLeaf> {
    val request = Spark.QueryNodesRequest.newBuilder()
        .setOwnerIdentityPubkey(ByteString.copyFrom(signer.identityPublicKey))
        .setIncludeParents(true)
        .setNetwork(config.network.toProto())
        .addAllStatuses(WatchtowerRecovery.LISTED_STATUSES)
        .build()
    val nodes = queryAllNodes(request).values.toList()
    val leaves = WatchtowerRecovery.strandedLeaves(nodes, signer.identityPublicKey)
    return WatchtowerRecovery.list(leaves, nodes, chain)
}

/**
 * Co-signs a transaction sweeping the on-chain output a watchtower exit left one of the wallet's
 * leaves in. Returns the signed transaction's hex, ready to broadcast.
 *
 * No pre-signed transaction reaches that output, so the operators sign afresh, and retire the leaf
 * in the same call. To replace a recovery that confirms too slowly, recover again at a higher fee:
 * every recovery spends the same output, so at most one can confirm.
 *
 * @param leafId A leaf [getWatchtowerExitedLeaves] lists.
 * @param recoveryTxid The confirmed transaction holding the output. By default, the one the
 *   operators recorded as confirmed, which is the one they accept.
 * @param outputIndex Which output of it. By default, the one paying the leaf's key.
 * @param destinationAddress Where the recovered sats go.
 * @param satsPerVbyte Fee rate, 1 to 150. The transaction is priced at 194 vbytes.
 */
public suspend fun SparkWallet.recoverWatchtowerExitedLeaf(
    leafId: String,
    recoveryTxid: String? = null,
    outputIndex: UInt? = null,
    destinationAddress: String,
    satsPerVbyte: Long,
): String = recoverWatchtowerExitedLeaf(
    leafId,
    recoveryTxid,
    outputIndex,
    destinationAddress,
    satsPerVbyte,
    chain = EsploraRecoveryChainSource(config.validatedExplorerBaseURL()),
)

/** Recovers a watchtower-exited leaf and broadcasts the transaction. Returns its txid. */
public suspend fun SparkWallet.recoverAndBroadcastWatchtowerExitedLeaf(
    leafId: String,
    recoveryTxid: String? = null,
    outputIndex: UInt? = null,
    destinationAddress: String,
    satsPerVbyte: Long,
): String = broadcastTransaction(
    recoverWatchtowerExitedLeaf(
        leafId = leafId,
        recoveryTxid = recoveryTxid,
        outputIndex = outputIndex,
        destinationAddress = destinationAddress,
        satsPerVbyte = satsPerVbyte,
    ),
)

/** The public function's parameters, and the chain source that tests replace. */
internal suspend fun SparkWallet.recoverWatchtowerExitedLeaf(
    leafId: String,
    recoveryTxid: String?,
    outputIndex: UInt?,
    destinationAddress: String,
    satsPerVbyte: Long,
    chain: RecoveryChainSource,
): String {
    if (satsPerVbyte !in 1..WatchtowerRecovery.MAX_SATS_PER_VBYTE) {
        throw SparkError.InvalidArgument("satsPerVbyte must be between 1 and 150, got $satsPerVbyte")
    }
    val destination = BitcoinAddress.scriptPubKey(destinationAddress, config.network)
    val namedTxid = recoveryTxid?.let { DepositOutpoint.normalizedTxid(it) }
    val fee = (satsPerVbyte * WatchtowerRecovery.ESTIMATED_VBYTES).toULong()

    // The ancestor chain carries the transaction being spent, so no explorer is needed for it.
    val stub = getCoordinatorStub()
    val (leaf, recoverable) = recoverableOutputOf(leafId, namedTxid, outputIndex, chain, stub)
    if (recoverable.valueSats <= fee) {
        throw SparkError.InvalidArgument("a fee of $fee sats leaves nothing of the ${recoverable.valueSats}-sat output")
    }
    val rawTx = RawTransaction(
        version = 3u,
        inputs = listOf(RawTransaction.Input(previousTxid = txidBytesFromDisplayHex(recoverable.txid), previousIndex = recoverable.outputIndex)),
        outputs = listOf(RawTransaction.Output(value = recoverable.valueSats - fee, scriptPubKey = destination)),
        locktime = 0u,
        hasWitnessSerialization = false,
    ).serialized(includeWitness = false)
    val signature = cosignRecovery(leaf, rawTx, spending = recoverable.output, stub)
    return addWitnessToTx(rawTx, signature).toHexString()
}

/** The leaf [leafId], from an id query with parents, and the output its recovery spends. */
private suspend fun SparkWallet.recoverableOutputOf(
    leafId: String,
    namedTxid: String?,
    outputIndex: UInt?,
    chain: RecoveryChainSource,
    stub: SparkServiceGrpcKt.SparkServiceCoroutineStub,
): Pair<Spark.TreeNode, RecoverableOutput> {
    val query = Spark.QueryNodesRequest.newBuilder()
        .setNodeIds(Spark.TreeNodeIds.newBuilder().addNodeIds(leafId))
        .setIncludeParents(true)
        .setNetwork(config.network.toProto())
        .build()
    val nodes = stub.queryNodes(query).nodesMap
    val leaf = nodes[leafId] ?: throw SparkError.InvalidArgument("leaf $leafId not found")
    val recoverable = try {
        WatchtowerRecovery.resolve(leaf, nodes.values.toList(), chain, namedTxid, outputIndex)
    } catch (e: ExplorerError) {
        throw SparkError.InvalidResponse("could not read the leaf's exit from the block explorer: ${e.message}")
    }
    recoverable ?: throw SparkError.InvalidArgument(
        if (namedTxid == null) {
            "no confirmed transaction holds a recoverable output for leaf $leafId"
        } else {
            "recoveryTxid is not a confirmed transaction holding leaf $leafId's output"
        },
    )
    return leaf to recoverable
}

/**
 * The operators' and the wallet's FROST signature over the recovery transaction [rawTx], which
 * spends [spending] with the leaf's key.
 */
private suspend fun SparkWallet.cosignRecovery(
    leaf: Spark.TreeNode,
    rawTx: ByteArray,
    spending: RawTransaction.Output,
    stub: SparkServiceGrpcKt.SparkServiceCoroutineStub,
): ByteArray {
    val (leafPrivateKey, leafPublicKey) = signer.deriveLeafSigningKeyPair(leaf.id)
    return try {
        // A leaf the operators record under another signing key cannot be co-signed with this one.
        if (!leaf.ownerSigningPublicKey.isEmpty && !leaf.ownerSigningPublicKey.toByteArray().contentEquals(leafPublicKey)) {
            throw SparkError.UntrustedResponse("the operators record another signing key for leaf ${leaf.id}")
        }
        val sighash = computeMultiInputSighashUniffi(
            tx = rawTx,
            inputIndex = 0u,
            prevOutScripts = listOf(spending.scriptPubKey),
            prevOutValues = listOf(spending.value),
        )
        val statement = WatchtowerRecovery.statement(network = config.network.networkGraphQL, leafId = leaf.id, sighash = sighash)
        val verifyingKey = leaf.verifyingPublicKey.toByteArray()
        val nonce = frostNonce(KeyPackage(secretKey = leafPrivateKey, publicKey = leafPublicKey, verifyingKey = verifyingKey))
        val request = Spark.RecoverWatchtowerExitedLeafRequest.newBuilder()
            .setLeafId(leaf.id)
            .setRecoveryTxSigningJob(
                FrostSigningHelper.buildUnsignedJob(
                    signingPublicKey = leafPublicKey,
                    rawTx = rawTx,
                    hidingNonce = nonce.commitment.hiding,
                    bindingNonce = nonce.commitment.binding,
                ),
            )
            .setUserSignature(ByteString.copyFrom(signer.signWithIdentityKey(sha256(statement))))
            .build()
        val response = stub.recoverWatchtowerExitedLeaf(request)

        // The output pays the leaf's verifying key; a signature under any other key cannot spend it.
        val responseKey = response.verifyingKey.toByteArray()
        if (!responseKey.contentEquals(verifyingKey)) {
            throw SparkError.UntrustedResponse("the operators signed leaf ${leaf.id}'s recovery under another verifying key")
        }
        val result = response.recoveryTxSigningResult
        val commitments = result.signingNonceCommitmentsMap.mapValues { (_, commitment) ->
            SigningCommitment(hiding = commitment.hiding.toByteArray(), binding = commitment.binding.toByteArray())
        }
        val selfSignature = signFrost(
            msg = sighash,
            keyPackage = KeyPackage(secretKey = leafPrivateKey, publicKey = leafPublicKey, verifyingKey = responseKey),
            nonce = nonce.nonce,
            selfCommitment = nonce.commitment,
            statechainCommitments = commitments,
            adaptorPublicKey = null,
        )
        aggregateFrost(
            msg = sighash,
            statechainCommitments = commitments,
            selfCommitment = nonce.commitment,
            statechainSignatures = result.signatureSharesMap.mapValues { it.value.toByteArray() },
            selfSignature = selfSignature,
            statechainPublicKeys = result.publicKeysMap.mapValues { it.value.toByteArray() },
            selfPublicKey = leafPublicKey,
            verifyingKey = responseKey,
            adaptorPublicKey = null,
        )
    } finally {
        signer.zeroIfOwned(leafPrivateKey)
    }
}
