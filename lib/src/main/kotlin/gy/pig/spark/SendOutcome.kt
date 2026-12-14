package gy.pig.spark

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import spark.Spark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What became of a Spark send, as [resolveSendOutcome] reads it from the operators. */
public sealed class SendOutcome {
    /** The send committed: the receiver has the sats, or will once it claims them. */
    public data class Committed(val transfer: SparkTransfer) : SendOutcome()

    /**
     * Another committed send holds the transfer id. Check that transfer before paying again, over
     * Spark or any other rail.
     */
    public data class IdInUse(val transfer: SparkTransfer) : SendOutcome()

    /** The send can never commit, so paying again is safe. */
    public data object NotSent : SendOutcome()

    /**
     * The operators cannot show either yet. Ask again later, or send the same payment again under
     * the same transfer id: the operators commit an id at most once.
     */
    public data object Unknown : SendOutcome()
}

/**
 * One attempt at a send, checked against what an operator stores under its id. The reference
 * SDK's `AttemptedSend` (0.16.0).
 *
 * @property leafReceivers Each leaf the attempt sent, by id, to its receiver's identity key.
 *   `null` when what the attempt sent is not known, as for a resend under a refused attempt's id:
 *   either attempt's transfer would be this payment. Only the sender can then be checked.
 * @property sparkInvoice The Spark invoice the attempt paid, empty for none. A reused id can carry
 *   another one.
 * @property refusedForUnavailableLeaf The coordinator refused the attempt for an unavailable leaf,
 *   on a call sent once under a fresh id the SDK chose. See [SendOutcomeRules.refusedLeavingNoRow].
 * @property refusedOnRequest The operators refused the request itself, on a call sent once under a
 *   fresh id the SDK chose. Set only for that call's own lookup: see
 *   [SendOutcomeRules.refusalOnRequestStands].
 */
internal data class AttemptedSend(
    val transferId: String,
    val leafReceivers: Map<String, ByteArray>? = null,
    val sparkInvoice: String = "",
    val refusedForUnavailableLeaf: Boolean = false,
    val refusedOnRequest: Boolean = false,
) {
    /**
     * The attempt as a later lookup checks it: it keeps no refusal. Once the caller has the id,
     * another send under it may be on its way, which a later lookup cannot see.
     */
    val withoutRefusal: AttemptedSend get() = copy(refusedForUnavailableLeaf = false, refusedOnRequest = false)

    // The receivers' keys are arrays, compared by content.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AttemptedSend) return false
        val receivers = leafReceivers
        val otherReceivers = other.leafReceivers
        val sameReceivers = if (receivers == null || otherReceivers == null) {
            receivers == otherReceivers
        } else {
            receivers.keys == otherReceivers.keys && receivers.all { (leaf, key) -> key.contentEquals(otherReceivers[leaf]) }
        }
        return transferId == other.transferId &&
            sameReceivers &&
            sparkInvoice == other.sparkInvoice &&
            refusedForUnavailableLeaf == other.refusedForUnavailableLeaf &&
            refusedOnRequest == other.refusedOnRequest
    }

    override fun hashCode(): Int = transferId.hashCode()

    override fun toString(): String =
        "AttemptedSend(transferId=$transferId, leaves=${leafReceivers?.keys}, refusedForUnavailableLeaf=$refusedForUnavailableLeaf, " +
            "refusedOnRequest=$refusedOnRequest)"
}

/** What became of a send whose start call failed. */
internal sealed class FailedSendOutcome {
    class Committed(val transfer: Spark.Transfer) : FailedSendOutcome()

    class IdInUse(val transfer: Spark.Transfer) : FailedSendOutcome()

    /**
     * @property restsOnRefusal Nothing shows the send but the refusal of its request, which one
     *   read alone does not confirm. See [SendOutcomeRules.refusalOnRequestStands].
     */
    data class NotSent(val restsOnRefusal: Boolean) : FailedSendOutcome()

    /**
     * The operators refused the call and none holds a row under its id. The call never committed,
     * but a late copy of it still could, so only a resend under the same id settles it.
     */
    data object Refused : FailedSendOutcome()

    data object Unknown : FailedSendOutcome()
}

/** What one operator reports for a transfer id. */
internal sealed class OperatorView {
    data object Unreachable : OperatorView()

    data object Absent : OperatorView()

    class Present(val transfer: Spark.Transfer) : OperatorView()
}

/**
 * What every operator reports for one transfer id.
 *
 * @property participants Every operator but the coordinator.
 */
internal class SendViews(val coordinator: OperatorView, val participants: List<OperatorView>)

/**
 * How a failed send is looked up: how often the operators are asked, and how long it may take.
 *
 * @property overallTimeout The lookup runs exactly when the coordinator may be unhealthy, so the
 *   whole of it is bounded, as well as each call.
 */
internal class FailedSendLookup(val attempts: Int, val delay: Duration, val overallTimeout: Duration, val callTimeout: Duration) {
    companion object {
        val STANDARD = FailedSendLookup(attempts = 3, delay = 400.milliseconds, overallTimeout = 15.seconds, callTimeout = 5.seconds)

        /**
         * One round, for a refused send that no resend settled. A late copy of the refused call
         * that landed meanwhile shows at once.
         */
        val LATE_COPY = FailedSendLookup(attempts = 1, delay = Duration.ZERO, overallTimeout = 5.seconds, callTimeout = 5.seconds)
    }
}

/**
 * Reads what became of a send from what each operator reports for its id. A port of the reference
 * SDK's `send-outcome.ts` (0.16.0), whose reasoning the comments keep, by way of the Swift SDK.
 */
internal object SendOutcomeRules {
    /**
     * Statuses in which the sender's funds have moved. A send that reached one of these happened,
     * whatever the caller was told. Anything not listed counts as not committed, which keeps an
     * unrecognized status from reporting a success.
     */
    val SENDER_COMMITTED_STATUSES: Set<Spark.TransferStatus> = setOf(
        Spark.TransferStatus.TRANSFER_STATUS_SENDER_KEY_TWEAKED,
        Spark.TransferStatus.TRANSFER_STATUS_RECEIVER_KEY_TWEAK_LOCKED,
        Spark.TransferStatus.TRANSFER_STATUS_RECEIVER_KEY_TWEAK_APPLIED,
        Spark.TransferStatus.TRANSFER_STATUS_RECEIVER_KEY_TWEAKED,
        Spark.TransferStatus.TRANSFER_STATUS_RECEIVER_REFUND_SIGNED,
        Spark.TransferStatus.TRANSFER_STATUS_COMPLETED,
    )

    /**
     * A transfer here will not complete. Its leaves need not come back: an operator's forced
     * cancel after the sender key tweak marks them lost.
     */
    val SENDER_UNWOUND_STATUSES: Set<Spark.TransferStatus> = setOf(
        Spark.TransferStatus.TRANSFER_STATUS_RETURNED,
        Spark.TransferStatus.TRANSFER_STATUS_EXPIRED,
    )

    enum class SenderMatch { OURS, NOT_OURS, CANT_TELL }

    enum class AttemptMatch { OURS, OTHER_REQUEST, NOT_OURS, CANT_TELL }

    /**
     * [key] in compressed form, or `null` when it does not parse. Operators return keys
     * compressed, while an address can carry an uncompressed one; a key that does not parse cannot
     * be compared.
     */
    fun compressedKey(key: ByteArray): ByteArray? {
        val prefix = key.firstOrNull()?.toInt()
        val wellFormed = when (key.size) {
            33 -> prefix == 0x02 || prefix == 0x03
            65 -> prefix == 0x04
            else -> false
        }
        if (!wellFormed) return null
        return try {
            KeyDerivation.ecDomainParams.curve.decodePoint(key).getEncoded(true)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * `senders` is authoritative. The deprecated single-sender field is read only when an
     * operator leaves `senders` empty.
     */
    // The deprecated field is the fallback for an operator that fills in only it.
    @Suppress("DEPRECATION")
    fun matchSender(transfer: Spark.Transfer, identityPublicKey: ByteArray): SenderMatch {
        val senderKeys = if (transfer.sendersList.isEmpty()) {
            listOf(compressedKey(transfer.senderIdentityPublicKey.toByteArray()))
        } else {
            transfer.sendersList.map { compressedKey(it.identityPublicKey.toByteArray()) }
        }
        val own = compressedKey(identityPublicKey)
        val readable = senderKeys.filterNotNull()
        if (own == null || readable.size != senderKeys.size) return SenderMatch.CANT_TELL
        return if (readable.any { it.contentEquals(own) }) SenderMatch.OURS else SenderMatch.NOT_OURS
    }

    /**
     * How a transfer stored under the attempted id relates to the attempt. The id is
     * caller-supplied on some paths, and can hold an earlier request.
     */
    fun matchAttempt(transfer: Spark.Transfer, attempt: AttemptedSend, identityPublicKey: ByteArray): AttemptMatch {
        when (matchSender(transfer, identityPublicKey)) {
            SenderMatch.NOT_OURS -> return AttemptMatch.NOT_OURS
            SenderMatch.CANT_TELL -> return AttemptMatch.CANT_TELL
            SenderMatch.OURS -> Unit
        }
        val leafReceivers = attempt.leafReceivers ?: return AttemptMatch.OURS
        val stored = storedLeafReceivers(transfer) ?: return AttemptMatch.CANT_TELL

        // Same leaves to the same receivers can still be a different payment: the operator binds
        // the invoice in its digest, and a reused id can carry a new one.
        val sameRequest = transfer.sparkInvoice == attempt.sparkInvoice &&
            stored.size == leafReceivers.size &&
            leafReceivers.all { (leafId, receiver) ->
                compressedKey(receiver)?.let { expected -> stored[leafId]?.contentEquals(expected) } == true
            }
        return if (sameRequest) AttemptMatch.OURS else AttemptMatch.OTHER_REQUEST
    }

    /**
     * The receiver each stored leaf goes to, by leaf id, compressed. `null` when a leaf lacks its
     * node or its receiver: a partial response, or one from a lagging operator, cannot be compared.
     */
    private fun storedLeafReceivers(transfer: Spark.Transfer): Map<String, ByteArray>? {
        val receiverById = transfer.receiversList.associate { it.id to compressedKey(it.identityPublicKey.toByteArray()) }
        val stored = mutableMapOf<String, ByteArray>()
        for (transferLeaf in transfer.leavesList) {
            val receiver = receiverById[transferLeaf.transferReceiverId]
            if (!transferLeaf.hasLeaf() || transferLeaf.leaf.id.isEmpty() || receiver == null) return null
            stored[transferLeaf.leaf.id] = receiver
        }
        return stored
    }

    /**
     * What became of a send, from what each operator reports for its id.
     *
     * [FailedSendOutcome.NotSent] invites paying again, so it has to mean the send can never
     * commit. One exception is a refusal of the request itself: see [refusalOnRequestStands]. A
     * refusal for an unavailable leaf that left no row is [FailedSendOutcome.Refused] instead: see
     * [refusedLeavingNoRow]. The coordinator writes its row inside the request transaction. It
     * shows nothing both while a send is in flight and after one unwinds, and its absence proves
     * nothing on its own.
     */
    fun resolve(views: SendViews, attempt: AttemptedSend, identityPublicKey: ByteArray): FailedSendOutcome = when (val coordinator = views.coordinator) {
        is OperatorView.Present -> outcomeFromCoordinator(coordinator.transfer, attempt, identityPublicKey)
        OperatorView.Absent -> {
            val survey = surveyParticipants(views.participants, identityPublicKey)
            when {
                rollbackProvesNotSent(survey) -> FailedSendOutcome.NotSent(restsOnRefusal = false)
                refusalOnRequestStands(attempt, survey) -> FailedSendOutcome.NotSent(restsOnRefusal = true)
                refusedLeavingNoRow(attempt, survey) -> FailedSendOutcome.Refused
                else -> FailedSendOutcome.Unknown
            }
        }
        OperatorView.Unreachable -> outcomeFromParticipants(views.participants, attempt, identityPublicKey)
    }

    private fun outcomeFromCoordinator(transfer: Spark.Transfer, attempt: AttemptedSend, identityPublicKey: ByteArray): FailedSendOutcome =
        when (val match = matchAttempt(transfer, attempt, identityPublicKey)) {
            // Someone else's transfer holds the id. This attempt created nothing.
            AttemptMatch.NOT_OURS -> FailedSendOutcome.NotSent(restsOnRefusal = false)
            AttemptMatch.CANT_TELL -> FailedSendOutcome.Unknown
            AttemptMatch.OURS, AttemptMatch.OTHER_REQUEST -> when (transfer.status) {
                in SENDER_COMMITTED_STATUSES ->
                    if (match == AttemptMatch.OURS) FailedSendOutcome.Committed(transfer) else FailedSendOutcome.IdInUse(transfer)
                in SENDER_UNWOUND_STATUSES -> FailedSendOutcome.NotSent(restsOnRefusal = false)
                else -> FailedSendOutcome.Unknown
            }
        }

    /**
     * @property settled Every participant answered, and none shows this send pending or
     *   committed, or a row this client cannot read.
     * @property rows Participants holding a row under the id: this send unwound, or another
     *   sender's transfer.
     * @property absent Participants with no row for the id.
     */
    data class ParticipantSurvey(val settled: Boolean = true, val rows: Int = 0, val absent: Int = 0)

    fun surveyParticipants(participants: List<OperatorView>, identityPublicKey: ByteArray): ParticipantSurvey {
        var rows = 0
        var absent = 0
        for (view in participants) {
            when (view) {
                OperatorView.Unreachable -> return ParticipantSurvey(settled = false, rows = rows, absent = absent)
                OperatorView.Absent -> absent += 1
                is OperatorView.Present -> {
                    val sender = matchSender(view.transfer, identityPublicKey)
                    val open = sender == SenderMatch.OURS && view.transfer.status !in SENDER_UNWOUND_STATUSES
                    if (sender == SenderMatch.CANT_TELL || open) return ParticipantSurvey(settled = false, rows = rows, absent = absent)
                    rows += 1
                }
            }
        }
        return ParticipantSurvey(settled = true, rows = rows, absent = absent)
    }

    /**
     * A refusal of the request itself answers only the copy of the call that got it. Another
     * copy, sent before it by a layer below the SDK that the SDK cannot see, may have gone
     * further. A send commits only once it has prepared on every participant, and a participant's
     * row shows only once its whole prepare commits: after it has validated the package, stored
     * the transfer and signed. The coordinator checks little before fanning out, so a copy can be
     * on its way, unseen, for all of that. None of these refusals is caused by another copy, as a
     * locked leaf is. So once every participant answers with nothing pending or committed the
     * refusal stands, and the send is reported not sent. The lookup asks that of two reads, apart:
     * a read right after the refusal is when an earlier copy is most likely still preparing. One
     * still preparing through both reads could yet commit.
     *
     * A participant can refuse after others prepared, as when an invoice expires by its own clock,
     * leaving rows rolled back on only some of them. Those rows only add to the case: an honest
     * participant holding one refuses every later copy, and a dishonest one is no worse than no
     * row. It takes at least one participant: the coordinator's own row does not show during its
     * prepare.
     *
     * It trusts the coordinator, which every refusal comes through. A dishonest one could make a
     * refusal up, keep the signed request, and send it to the participants after the lookup, since
     * `start_transfer_v2` carries no expiry the operators enforce.
     *
     * It holds only for the lookup right after the refused call, before the caller has the id.
     * Once it has, the caller can send under the id again, and a copy of that send on its way shows
     * no row either. So an unresolved send keeps no refusal, and a later lookup reports it unknown.
     */
    fun refusalOnRequestStands(attempt: AttemptedSend, survey: ParticipantSurvey): Boolean =
        attempt.refusedOnRequest && survey.settled && survey.absent + survey.rows > 0

    /**
     * The coordinator commits a send only once every check has passed, and no error after its
     * commit is FAILED_PRECONDITION. A refusal for an unavailable leaf therefore means the call
     * this client sent never committed, and a fresh id the SDK chose holds nothing older. This
     * trusts the coordinator not to commit and then refuse.
     *
     * It cannot rule out a later run of the same request. The refusal's cause is another flow's
     * hold on the leaf, which can clear. A copy made below the SDK, or the request replayed by an
     * operator that received it, could then commit under the id after this lookup found no row: a
     * copy still being prepared shows nowhere yet. So it is not [FailedSendOutcome.NotSent], which
     * invites paying under a new id. The send resends under this one, so the two cannot both
     * commit, or reports the send unknown when no resend can go out. A row on some participants
     * would refuse the resend while proving nothing alone, so the refusal counts only with no row
     * anywhere.
     */
    fun refusedLeavingNoRow(attempt: AttemptedSend, survey: ParticipantSurvey): Boolean =
        attempt.refusedForUnavailableLeaf && survey.settled && survey.rows == 0

    /**
     * A participant keeps its row when the round rolls back, marked RETURNED, and it holds one row
     * per id, so any row under the id makes it refuse a later copy of the call. Every round needs
     * every operator. So when every participant holds a row under the id, this send unwound or
     * another sender's transfer, one honest participant among them proves the id can never
     * commit; with no participant, nothing does. A participant with no row could still prepare a
     * copy, so a rollback shown beside one stays unknown, however long ago the send failed.
     */
    fun rollbackProvesNotSent(survey: ParticipantSurvey): Boolean = survey.settled && survey.absent == 0 && survey.rows > 0

    /**
     * Without the coordinator, participants can confirm a commit but never prove a rollback. A
     * participant writes a committed status only after the coordinator decided. Every participant
     * must agree, which trusts one when it is alone.
     */
    private fun outcomeFromParticipants(participants: List<OperatorView>, attempt: AttemptedSend, identityPublicKey: ByteArray): FailedSendOutcome {
        val committed = mutableListOf<Spark.Transfer>()
        for (view in participants) {
            val transfer = (view as? OperatorView.Present)?.transfer
            if (transfer == null ||
                transfer.status !in SENDER_COMMITTED_STATUSES ||
                matchAttempt(transfer, attempt, identityPublicKey) != AttemptMatch.OURS
            ) {
                return FailedSendOutcome.Unknown
            }
            committed.add(transfer)
        }
        return committed.firstOrNull()?.let { FailedSendOutcome.Committed(it) } ?: FailedSendOutcome.Unknown
    }

    // ── Lookup ──────────────────────────────────────────────────────────────

    /**
     * What became of a send whose start call failed. It throws only when the caller is cancelled:
     * a lookup that cannot answer, or does not answer within [FailedSendLookup.overallTimeout], is
     * [FailedSendOutcome.Unknown]. [views] reads what every operator reports for the id, or
     * returns `null` when it cannot.
     */
    suspend fun outcomeOfFailedSend(
        attempt: AttemptedSend,
        identityPublicKey: ByteArray,
        lookup: FailedSendLookup,
        views: suspend () -> SendViews?,
    ): FailedSendOutcome = withTimeoutOrNull(lookup.overallTimeout) {
        lookUpOutcome(attempt, identityPublicKey, lookup, views)
    } ?: FailedSendOutcome.Unknown

    private suspend fun lookUpOutcome(
        attempt: AttemptedSend,
        identityPublicKey: ByteArray,
        lookup: FailedSendLookup,
        views: suspend () -> SendViews?,
    ): FailedSendOutcome {
        var refusalReadOnce = false
        for (round in 0 until lookup.attempts) {
            if (round > 0) delay(lookup.delay)
            // Operators that cannot be read now may answer the next time.
            val outcome = views()?.let { resolve(it, attempt, identityPublicKey) } ?: FailedSendOutcome.Unknown
            when {
                // An earlier copy of the refused call shows no row while it prepares, and is most
                // likely still preparing right after the refusal. So the refusal stands only once
                // a later read finds nothing either.
                outcome is FailedSendOutcome.NotSent && outcome.restsOnRefusal && !refusalReadOnce -> refusalReadOnce = true
                // A preparing transfer usually commits or unwinds within moments. An unknown answer
                // is worth asking again.
                outcome == FailedSendOutcome.Unknown -> Unit
                else -> return outcome
            }
        }
        return FailedSendOutcome.Unknown
    }
}

/**
 * The wallet's Spark sends under way, and those whose outcome stayed unknown, by transfer id.
 *
 * Kept in memory only, as the reference SDK keeps them: after a restart a lookup can check only a
 * stored transfer's sender, so a reused id reads as whichever request holds it.
 */
internal class SendAttempts {
    private val underWay = mutableSetOf<String>()

    /** Unresolved sends, oldest first. */
    private val unresolved = LinkedHashMap<String, AttemptedSend>()

    /**
     * Marks a send under [transferId] as under way. False when one already is: one send at a time
     * under an id keeps what the caller is told about the id clear.
     */
    @Synchronized
    fun start(transferId: String): Boolean = underWay.add(transferId)

    @Synchronized
    fun finish(transferId: String) {
        underWay.remove(transferId)
    }

    @Synchronized
    fun isUnderWay(transferId: String): Boolean = transferId in underWay

    /**
     * Remembers a send whose outcome stayed unknown, as later lookups check it: without the
     * refusal its own lookup may have counted. The oldest is forgotten once [CAPACITY] are kept.
     */
    @Synchronized
    fun recordUnresolved(attempt: AttemptedSend) {
        // Replacing an entry keeps its place in the order.
        unresolved[attempt.transferId] = attempt.withoutRefusal
        while (unresolved.size > CAPACITY) unresolved.remove(unresolved.keys.first())
    }

    @Synchronized
    fun unresolvedAttempt(transferId: String): AttemptedSend? = unresolved[transferId]

    /** Forgets a send once what became of it is settled. */
    @Synchronized
    fun settle(transferId: String) {
        unresolved.remove(transferId)
    }

    companion object {
        /** How many unresolved sends are remembered; the oldest is forgotten first. */
        const val CAPACITY: Int = 1_000
    }
}
