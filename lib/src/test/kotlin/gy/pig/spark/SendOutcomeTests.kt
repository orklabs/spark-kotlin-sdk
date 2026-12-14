package gy.pig.spark

import io.grpc.Status
import io.grpc.StatusException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import spark.Spark
import java.math.BigInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A coordinator and two participants as the send lookup reads them: the row each stores under the
 * transfer id, and operators that do not answer.
 */
internal class ScriptedOperators {
    enum class Operator { COORDINATOR, FIRST, SECOND }

    private val rows = mutableMapOf<Operator, Spark.Transfer>()
    private val unreachable = mutableSetOf<Operator>()
    private var hangs = false
    private var afterRead: Pair<Operator, Spark.Transfer>? = null
    private var readCount = 0

    /** How many times the lookup read the operators. */
    val reads: Int @Synchronized get() = readCount

    @Synchronized
    fun store(row: Spark.Transfer, on: Operator) {
        rows[on] = row
    }

    /** Stores [row] once the next read is answered. */
    @Synchronized
    fun storeAfterNextRead(row: Spark.Transfer, on: Operator) {
        afterRead = on to row
    }

    @Synchronized
    fun setUnreachable(op: Operator) {
        unreachable.add(op)
    }

    /** Every read waits for a minute. */
    @Synchronized
    fun setHangs() {
        hangs = true
    }

    suspend fun views(): SendViews? {
        if (read()) {
            delay(60.seconds)
            return null
        }
        return answer()
    }

    /** Counts the read; true when it hangs. */
    @Synchronized
    private fun read(): Boolean {
        readCount += 1
        return hangs
    }

    @Synchronized
    private fun answer(): SendViews {
        val views = SendViews(view(Operator.COORDINATOR), listOf(view(Operator.FIRST), view(Operator.SECOND)))
        afterRead?.let { (op, row) -> rows[op] = row }
        afterRead = null
        return views
    }

    private fun view(op: Operator): OperatorView {
        if (op in unreachable) return OperatorView.Unreachable
        return rows[op]?.let { OperatorView.Present(it) } ?: OperatorView.Absent
    }
}

/**
 * The reference SDK's send-outcome tests (0.16.0), ported by way of the Swift SDK's
 * `SendOutcomeTests.swift`: what a Spark send whose start call failed left on the operators, and
 * what the caller is told.
 */
class SendOutcomeTests {
    private val sender = publicKey(0x01)
    private val someoneElse = publicKey(0x02)
    private val receiver = publicKey(0x03)
    private val attempt = AttemptedSend(TRANSFER_ID, leafReceivers = mapOf(LEAF to receiver))

    /** This send's transfer, as an operator stores it. */
    private fun ours(status: Spark.TransferStatus): Spark.Transfer = storedTransfer(TRANSFER_ID, sender, listOf(LEAF to receiver), status)

    /** Another sender's transfer under the same id. */
    private fun theirs(status: Spark.TransferStatus): Spark.Transfer = storedTransfer(TRANSFER_ID, someoneElse, listOf(OTHER_LEAF to sender), status)

    private fun outcome(of: AttemptedSend = attempt, lookup: FailedSendLookup = FAST, on: ScriptedOperators): FailedSendOutcome = runBlocking {
        SendOutcomeRules.outcomeOfFailedSend(of, sender, lookup) { on.views() }
    }

    private val refusedForLeaf: AttemptedSend get() = attempt.copy(refusedForUnavailableLeaf = true)

    private val refusedOnRequest: AttemptedSend get() = attempt.copy(refusedOnRequest = true)

    // ── The coordinator's row ───────────────────────────────────────────────

    @Test
    fun eachStatusOfTheCoordinatorsRowIsPlaced() {
        for (status in Spark.TransferStatus.entries) {
            val row = if (status == Spark.TransferStatus.UNRECOGNIZED) {
                ours(Spark.TransferStatus.TRANSFER_STATUS_COMPLETED).toBuilder().setStatusValue(99).build()
            } else {
                ours(status)
            }
            val operators = ScriptedOperators().apply { store(row, ScriptedOperators.Operator.COORDINATOR) }
            assertEquals("$status", expectedKind(status), kind(outcome(on = operators)))
        }
    }

    @Test
    fun aPreparingTransferIsAskedAboutAgainAndSettlesOnceItCommits() {
        val operators = ScriptedOperators()
        operators.store(ours(Spark.TransferStatus.TRANSFER_STATUS_SENDER_KEY_TWEAK_PENDING), ScriptedOperators.Operator.COORDINATOR)
        operators.storeAfterNextRead(ours(Spark.TransferStatus.TRANSFER_STATUS_SENDER_KEY_TWEAKED), ScriptedOperators.Operator.COORDINATOR)
        val result = outcome(on = operators)
        assertEquals("committed", kind(result))
        assertEquals(TRANSFER_ID, transferId(result))
        assertEquals(2, operators.reads)
    }

    // Operators return a transfer by id to any caller, so the one holding the id can be a
    // stranger's. The id is unique on the coordinator, so this send created nothing.
    @Test
    fun anotherSendersTransferUnderTheIdIsNotSent() {
        val operators = ScriptedOperators().apply { store(theirs(Spark.TransferStatus.TRANSFER_STATUS_COMPLETED), ScriptedOperators.Operator.COORDINATOR) }
        assertEquals("notSent", kind(outcome(on = operators)))
    }

    // A caller retrying under its own id reaches the earlier committed send. Calling that "not
    // sent" invites paying a third time under a new id.
    @Test
    fun anEarlierSendOfOursUnderTheIdWithOtherLeavesHoldsTheId() {
        val operators = ScriptedOperators()
        operators.store(
            storedTransfer(TRANSFER_ID, sender, listOf(OTHER_LEAF to receiver), Spark.TransferStatus.TRANSFER_STATUS_COMPLETED),
            ScriptedOperators.Operator.COORDINATOR,
        )
        val result = outcome(on = operators)
        assertEquals("idInUse", kind(result))
        assertEquals(TRANSFER_ID, transferId(result))
    }

    @Test
    fun anEarlierSendOfOursUnderTheIdThatPaidAnotherInvoiceHoldsTheId() {
        val operators = ScriptedOperators()
        operators.store(
            storedTransfer(
                TRANSFER_ID,
                sender,
                listOf(LEAF to receiver),
                Spark.TransferStatus.TRANSFER_STATUS_COMPLETED,
                sparkInvoice = "sparkrt1-earlier-invoice",
            ),
            ScriptedOperators.Operator.COORDINATOR,
        )
        assertEquals("idInUse", kind(outcome(of = attempt.copy(sparkInvoice = "sparkrt1-this-invoice"), on = operators)))
    }

    @Test
    fun aStoredTransferWithAnExtraLeafOrTheLeafToAnotherReceiverHoldsTheId() {
        val shapes = listOf(listOf(LEAF to receiver, OTHER_LEAF to receiver), listOf(LEAF to someoneElse))
        for (leaves in shapes) {
            val operators = ScriptedOperators()
            operators.store(storedTransfer(TRANSFER_ID, sender, leaves, Spark.TransferStatus.TRANSFER_STATUS_COMPLETED), ScriptedOperators.Operator.COORDINATOR)
            assertEquals("idInUse", kind(outcome(on = operators)))
        }
    }

    // An address can carry a receiver key uncompressed, and operators return keys compressed.
    @Test
    fun aReceiverGivenAsAnUncompressedKeyStillMatches() {
        val operators = ScriptedOperators().apply { store(ours(Spark.TransferStatus.TRANSFER_STATUS_COMPLETED), ScriptedOperators.Operator.COORDINATOR) }
        val uncompressed = publicKey(0x03, compressed = false)
        assertEquals(65, uncompressed.size)
        val attempt = AttemptedSend(TRANSFER_ID, leafReceivers = mapOf(LEAF to uncompressed))
        assertEquals("committed", kind(outcome(of = attempt, on = operators)))
    }

    @Test
    fun aStoredTransferWithoutItsReceiversCannotBeCompared() {
        val partial = ours(Spark.TransferStatus.TRANSFER_STATUS_COMPLETED).toBuilder().clearReceivers().build()
        val operators = ScriptedOperators().apply { store(partial, ScriptedOperators.Operator.COORDINATOR) }
        assertEquals("unknown", kind(outcome(on = operators)))
    }

    @Test
    fun aStoredLeafWithoutItsNodeCannotBeCompared() {
        val stored = ours(Spark.TransferStatus.TRANSFER_STATUS_COMPLETED)
        val partial = stored.toBuilder().clearLeaves().addAllLeaves(stored.leavesList.map { it.toBuilder().clearLeaf().build() }).build()
        val operators = ScriptedOperators().apply { store(partial, ScriptedOperators.Operator.COORDINATOR) }
        assertEquals("unknown", kind(outcome(on = operators)))
    }

    // `senders` names every sender. The single-sender field is deprecated, and can name only one
    // of them, or none.
    @Suppress("DEPRECATION")
    @Test
    fun theSenderIsReadFromSendersCommittedWhenOnlyItNamesThisWallet() {
        val row = ours(Spark.TransferStatus.TRANSFER_STATUS_COMPLETED).toBuilder().clearSenderIdentityPublicKey().build()
        val operators = ScriptedOperators().apply { store(row, ScriptedOperators.Operator.COORDINATOR) }
        val result = outcome(on = operators)
        assertEquals("committed", kind(result))
        assertEquals(TRANSFER_ID, transferId(result))
    }

    @Suppress("DEPRECATION")
    @Test
    fun notSentWhenSendersNamesAnotherWalletWhateverTheDeprecatedFieldSays() {
        val row = storedTransfer(TRANSFER_ID, someoneElse, listOf(LEAF to receiver), Spark.TransferStatus.TRANSFER_STATUS_COMPLETED)
            .toBuilder().setSenderIdentityPublicKey(sender.toByteString()).build()
        val operators = ScriptedOperators().apply { store(row, ScriptedOperators.Operator.COORDINATOR) }
        assertEquals("notSent", kind(outcome(on = operators)))
    }

    // NotSent invites a second payment, so a sender that cannot be read must not pass for someone
    // else.
    @Test
    fun aStoredSenderKeyThatDoesNotParseIsUnknown() {
        val operators = ScriptedOperators().apply {
            store(withUnreadableSender(ours(Spark.TransferStatus.TRANSFER_STATUS_COMPLETED)), ScriptedOperators.Operator.COORDINATOR)
        }
        assertEquals("unknown", kind(outcome(on = operators)))
    }

    // After a restart the wallet no longer knows what the send carried.
    @Test
    fun aCommittedSendOfOursReadsAsThisOneWhenTheAttemptIsNotKnown() {
        val operators = ScriptedOperators()
        operators.store(
            storedTransfer(TRANSFER_ID, sender, listOf(OTHER_LEAF to receiver), Spark.TransferStatus.TRANSFER_STATUS_COMPLETED),
            ScriptedOperators.Operator.COORDINATOR,
        )
        assertEquals("committed", kind(outcome(of = AttemptedSend(TRANSFER_ID), on = operators)))
    }

    // ── No row on the coordinator ───────────────────────────────────────────

    // The coordinator writes its row inside the request, so it shows nothing both while a send is
    // in flight and after one unwinds.
    @Test
    fun unknownWhileNoOperatorShowsTheSend() {
        assertEquals("unknown", kind(outcome(on = ScriptedOperators())))
    }

    @Test
    fun notSentOnceEveryParticipantShowsItRolledBack() {
        for (status in listOf(Spark.TransferStatus.TRANSFER_STATUS_RETURNED, Spark.TransferStatus.TRANSFER_STATUS_EXPIRED)) {
            val operators = ScriptedOperators()
            operators.store(ours(status), ScriptedOperators.Operator.FIRST)
            operators.store(ours(status), ScriptedOperators.Operator.SECOND)
            assertEquals("$status", "notSent", kind(outcome(on = operators)))
        }
    }

    // A participant holding another sender's transfer under the id refuses any later copy of this
    // call.
    @Test
    fun notSentWhenTheOtherParticipantHoldsAnotherSendersTransferUnderTheId() {
        val operators = ScriptedOperators()
        operators.store(ours(Spark.TransferStatus.TRANSFER_STATUS_RETURNED), ScriptedOperators.Operator.FIRST)
        operators.store(theirs(Spark.TransferStatus.TRANSFER_STATUS_SENDER_KEY_TWEAK_PENDING), ScriptedOperators.Operator.SECOND)
        assertEquals("notSent", kind(outcome(on = operators)))
    }

    // A participant with no row could still prepare a copy of the call, and a dishonest one could
    // claim a rollback for a round still in flight. No amount of waiting rules out a copy still on
    // its way.
    @Test
    fun unknownWhenOneParticipantShowsItRolledBackAndAnotherHasNoRow() {
        for (attempt in listOf(attempt, AttemptedSend(TRANSFER_ID))) {
            val operators = ScriptedOperators().apply { store(ours(Spark.TransferStatus.TRANSFER_STATUS_RETURNED), ScriptedOperators.Operator.FIRST) }
            assertEquals("unknown", kind(outcome(of = attempt, on = operators)))
        }
    }

    // ── Refused for an unavailable leaf ─────────────────────────────────────

    // No operator holds a row under the id. The call never committed, but a late copy of it still
    // could, so this is not notSent: only a resend under the same id settles it.
    @Test
    fun aRefusalForAnUnavailableLeafWithNoRowAnywhereIsRefused() {
        assertEquals("refused", kind(outcome(of = refusedForLeaf, on = ScriptedOperators())))
    }

    // That row would refuse a resend under the id, and alone proves nothing about a late copy.
    @Test
    fun aRefusalForAnUnavailableLeafWithAPartialRollbackIsUnknown() {
        val operators = ScriptedOperators().apply { store(ours(Spark.TransferStatus.TRANSFER_STATUS_RETURNED), ScriptedOperators.Operator.FIRST) }
        assertEquals("unknown", kind(outcome(of = refusedForLeaf, on = operators)))
    }

    @Test
    fun aRefusalForAnUnavailableLeafWithEveryParticipantRolledBackIsNotSent() {
        val operators = ScriptedOperators()
        operators.store(ours(Spark.TransferStatus.TRANSFER_STATUS_RETURNED), ScriptedOperators.Operator.FIRST)
        operators.store(ours(Spark.TransferStatus.TRANSFER_STATUS_RETURNED), ScriptedOperators.Operator.SECOND)
        assertEquals("notSent", kind(outcome(of = refusedForLeaf, on = operators)))
    }

    @Test
    fun aRefusalForAnUnavailableLeafWhileAParticipantIsPendingOrAnOperatorDoesNotAnswerIsUnknown() {
        val pending = ScriptedOperators().apply {
            store(ours(Spark.TransferStatus.TRANSFER_STATUS_SENDER_KEY_TWEAK_PENDING), ScriptedOperators.Operator.SECOND)
        }
        val silentParticipant = ScriptedOperators().apply { setUnreachable(ScriptedOperators.Operator.SECOND) }
        val silentCoordinator = ScriptedOperators().apply { setUnreachable(ScriptedOperators.Operator.COORDINATOR) }
        for (operators in listOf(pending, silentParticipant, silentCoordinator)) {
            assertEquals("unknown", kind(outcome(of = refusedForLeaf, on = operators)))
        }
    }

    // ── Refusal of the request ──────────────────────────────────────────────

    @Test
    fun aRefusalOfTheRequestWithNoParticipantShowingTheSendIsNotSentOnTwoReads() {
        val operators = ScriptedOperators()
        assertEquals("notSentOnRefusal", kind(outcome(of = refusedOnRequest, on = operators)))
        // A read right after the refusal is when an earlier copy is most likely still preparing.
        assertEquals(2, operators.reads)
    }

    // Each row refuses any later copy of the call.
    @Test
    fun aRefusalOfTheRequestWithOneRowAndOneParticipantWithoutIsNotSent() {
        for (row in listOf(ours(Spark.TransferStatus.TRANSFER_STATUS_RETURNED), theirs(Spark.TransferStatus.TRANSFER_STATUS_SENDER_KEY_TWEAK_PENDING))) {
            val operators = ScriptedOperators().apply { store(row, ScriptedOperators.Operator.FIRST) }
            assertEquals("notSentOnRefusal", kind(outcome(of = refusedOnRequest, on = operators)))
        }
    }

    @Test
    fun aRefusalOfTheRequestWhileAParticipantIsPendingSilentOrUnreadableIsUnknown() {
        val pending = ScriptedOperators().apply {
            store(ours(Spark.TransferStatus.TRANSFER_STATUS_SENDER_KEY_TWEAK_PENDING), ScriptedOperators.Operator.SECOND)
        }
        val silent = ScriptedOperators().apply { setUnreachable(ScriptedOperators.Operator.SECOND) }
        val unreadable = ScriptedOperators().apply {
            store(withUnreadableSender(ours(Spark.TransferStatus.TRANSFER_STATUS_RETURNED)), ScriptedOperators.Operator.SECOND)
        }
        for (operators in listOf(pending, silent, unreadable)) {
            assertEquals("unknown", kind(outcome(of = refusedOnRequest, on = operators)))
        }
    }

    @Test
    fun aRefusalOfTheRequestWithNoLaterReadToConfirmItIsUnknown() {
        val once = FailedSendLookup(attempts = 1, delay = Duration.ZERO, overallTimeout = 5.seconds, callTimeout = 1.seconds)
        assertEquals("unknown", kind(outcome(of = refusedOnRequest, lookup = once, on = ScriptedOperators())))
    }

    // The coordinator's own row does not show during its own prepare, and its silence proves
    // nothing: with no participant there is no row to show.
    @Test
    fun withNoParticipantToShowARowItIsUnknown() {
        val views = SendViews(OperatorView.Absent, participants = emptyList())
        for (attempt in listOf(attempt, refusedOnRequest)) {
            assertEquals("unknown", kind(SendOutcomeRules.resolve(views, attempt, sender)))
        }
    }

    // ── Rollbacks that prove nothing ────────────────────────────────────────

    // One participant must not be able to turn a send still in flight into a reason to pay again.
    @Test
    fun oneRollbackBesideAPendingSilentOrUnreadableParticipantIsUnknown() {
        val pending = ScriptedOperators().apply {
            store(ours(Spark.TransferStatus.TRANSFER_STATUS_SENDER_KEY_TWEAK_PENDING), ScriptedOperators.Operator.SECOND)
        }
        val silent = ScriptedOperators().apply { setUnreachable(ScriptedOperators.Operator.SECOND) }
        val unreadable = ScriptedOperators().apply {
            store(withUnreadableSender(ours(Spark.TransferStatus.TRANSFER_STATUS_RETURNED)), ScriptedOperators.Operator.SECOND)
        }
        for (operators in listOf(pending, silent, unreadable)) {
            operators.store(ours(Spark.TransferStatus.TRANSFER_STATUS_RETURNED), ScriptedOperators.Operator.FIRST)
            assertEquals("unknown", kind(outcome(on = operators)))
        }
    }

    // Each of them refuses any copy of this call, as the coordinator would.
    @Test
    fun everyParticipantHoldingAnotherSendersTransferUnderTheIdIsNotSent() {
        val operators = ScriptedOperators()
        operators.store(theirs(Spark.TransferStatus.TRANSFER_STATUS_RETURNED), ScriptedOperators.Operator.FIRST)
        operators.store(theirs(Spark.TransferStatus.TRANSFER_STATUS_RETURNED), ScriptedOperators.Operator.SECOND)
        assertEquals("notSent", kind(outcome(on = operators)))
    }

    @Test
    fun everyRollbackShownNamingASenderThatDoesNotParseIsUnknown() {
        val operators = ScriptedOperators()
        operators.store(withUnreadableSender(ours(Spark.TransferStatus.TRANSFER_STATUS_RETURNED)), ScriptedOperators.Operator.FIRST)
        operators.store(withUnreadableSender(ours(Spark.TransferStatus.TRANSFER_STATUS_RETURNED)), ScriptedOperators.Operator.SECOND)
        assertEquals("unknown", kind(outcome(on = operators)))
    }

    @Test
    fun aParticipantClaimingACommitTheCoordinatorLacksIsUnknown() {
        val operators = ScriptedOperators().apply { store(ours(Spark.TransferStatus.TRANSFER_STATUS_SENDER_KEY_TWEAKED), ScriptedOperators.Operator.FIRST) }
        assertEquals("unknown", kind(outcome(on = operators)))
    }

    // ── The coordinator does not answer ─────────────────────────────────────

    // A participant writes a committed status only after the coordinator decided, so they can
    // confirm a commit, but never prove a rollback.
    @Test
    fun withoutTheCoordinatorCommittedWhenEveryParticipantShowsThisSendCommitted() {
        val operators = ScriptedOperators()
        operators.setUnreachable(ScriptedOperators.Operator.COORDINATOR)
        operators.store(ours(Spark.TransferStatus.TRANSFER_STATUS_SENDER_KEY_TWEAKED), ScriptedOperators.Operator.FIRST)
        operators.store(ours(Spark.TransferStatus.TRANSFER_STATUS_SENDER_KEY_TWEAKED), ScriptedOperators.Operator.SECOND)
        val result = outcome(on = operators)
        assertEquals("committed", kind(result))
        assertEquals(TRANSFER_ID, transferId(result))
    }

    @Test
    fun withoutTheCoordinatorUnknownWhenAParticipantHasNoRowShowsARollbackOrAnotherRequest() {
        val oneRow = ScriptedOperators().apply { store(ours(Spark.TransferStatus.TRANSFER_STATUS_SENDER_KEY_TWEAKED), ScriptedOperators.Operator.FIRST) }
        val rolledBack = ScriptedOperators().apply {
            store(ours(Spark.TransferStatus.TRANSFER_STATUS_RETURNED), ScriptedOperators.Operator.FIRST)
            store(ours(Spark.TransferStatus.TRANSFER_STATUS_RETURNED), ScriptedOperators.Operator.SECOND)
        }
        val other = storedTransfer(TRANSFER_ID, sender, listOf(OTHER_LEAF to receiver), Spark.TransferStatus.TRANSFER_STATUS_COMPLETED)
        val otherRequest = ScriptedOperators().apply {
            store(other, ScriptedOperators.Operator.FIRST)
            store(other, ScriptedOperators.Operator.SECOND)
        }
        for (operators in listOf(oneRow, rolledBack, otherRequest)) {
            operators.setUnreachable(ScriptedOperators.Operator.COORDINATOR)
            assertEquals("unknown", kind(outcome(on = operators)))
        }
    }

    // ── The lookup itself ───────────────────────────────────────────────────

    @Test
    fun aLookupThatCannotReadTheOperatorsAnswersUnknown() = runBlocking {
        assertEquals("unknown", kind(SendOutcomeRules.outcomeOfFailedSend(attempt, sender, FAST) { null }))
    }

    @Test
    fun aLookupAnswersUnknownOnceItsOverallTimeIsUp() {
        val operators = ScriptedOperators().apply { setHangs() }
        val started = System.nanoTime()
        val quick = FailedSendLookup(attempts = 3, delay = Duration.ZERO, overallTimeout = 50.milliseconds, callTimeout = 1.seconds)
        assertEquals("unknown", kind(outcome(lookup = quick, on = operators)))
        assertTrue((System.nanoTime() - started) < 5_000_000_000L)
    }

    internal companion object {
        const val TRANSFER_ID = "018f47f2-1c2d-7abc-8def-0123456789ab"
        const val LEAF = "leaf-1"
        const val OTHER_LEAF = "leaf-2"
        val FAST = FailedSendLookup(attempts = 3, delay = Duration.ZERO, overallTimeout = 5.seconds, callTimeout = 1.seconds)

        /** The public key of the private key whose 32 bytes are all [byte]. */
        fun publicKey(byte: Int, compressed: Boolean = true): ByteArray =
            KeyDerivation.ecDomainParams.g.multiply(BigInteger(1, bytes(byte, 32))).normalize().getEncoded(compressed)

        // The deprecated field is cleared as well: an operator may fill in either.
        @Suppress("DEPRECATION")
        fun withUnreadableSender(transfer: Spark.Transfer): Spark.Transfer = transfer.toBuilder()
            .clearSenderIdentityPublicKey()
            .clearSenders()
            .addAllSenders(transfer.sendersList.map { it.toBuilder().clearIdentityPublicKey().build() })
            .build()

        fun kind(outcome: FailedSendOutcome): String = when (outcome) {
            is FailedSendOutcome.Committed -> "committed"
            is FailedSendOutcome.IdInUse -> "idInUse"
            is FailedSendOutcome.NotSent -> if (outcome.restsOnRefusal) "notSentOnRefusal" else "notSent"
            FailedSendOutcome.Refused -> "refused"
            FailedSendOutcome.Unknown -> "unknown"
        }

        fun transferId(outcome: FailedSendOutcome): String? = when (outcome) {
            is FailedSendOutcome.Committed -> outcome.transfer.id
            is FailedSendOutcome.IdInUse -> outcome.transfer.id
            else -> null
        }

        /**
         * Every status placed on purpose: one read as committed by mistake reports a failed send as
         * a success, and one read as rolled back invites a second payment. The `when` has no
         * `else`, so a new status fails to compile.
         */
        fun expectedKind(status: Spark.TransferStatus): String = when (status) {
            Spark.TransferStatus.TRANSFER_STATUS_SENDER_INITIATED,
            Spark.TransferStatus.TRANSFER_STATUS_SENDER_INITIATED_COORDINATOR,
            Spark.TransferStatus.TRANSFER_STATUS_SENDER_KEY_TWEAK_PENDING,
            Spark.TransferStatus.TRANSFER_STATUS_APPLYING_SENDER_KEY_TWEAK,
            -> "unknown"
            Spark.TransferStatus.TRANSFER_STATUS_SENDER_KEY_TWEAKED,
            Spark.TransferStatus.TRANSFER_STATUS_RECEIVER_KEY_TWEAK_LOCKED,
            Spark.TransferStatus.TRANSFER_STATUS_RECEIVER_KEY_TWEAK_APPLIED,
            Spark.TransferStatus.TRANSFER_STATUS_RECEIVER_KEY_TWEAKED,
            Spark.TransferStatus.TRANSFER_STATUS_RECEIVER_REFUND_SIGNED,
            Spark.TransferStatus.TRANSFER_STATUS_COMPLETED,
            -> "committed"
            Spark.TransferStatus.TRANSFER_STATUS_RETURNED, Spark.TransferStatus.TRANSFER_STATUS_EXPIRED -> "notSent"
            Spark.TransferStatus.UNRECOGNIZED -> "unknown"
        }
    }
}

/** The pieces a send's lookup is built from. */
class SendOutcomePiecesTests {
    private val attempt = AttemptedSend(
        SendOutcomeTests.TRANSFER_ID,
        leafReceivers = mapOf(SendOutcomeTests.LEAF to SendOutcomeTests.publicKey(0x03)),
    )

    @Test
    fun aKeyComparesInItsCompressedFormAndOneThatDoesNotParseCannotBeCompared() {
        val compressed = SendOutcomeTests.publicKey(0x03)
        assertArrayEquals(compressed, SendOutcomeRules.compressedKey(compressed))
        assertArrayEquals(compressed, SendOutcomeRules.compressedKey(SendOutcomeTests.publicKey(0x03, compressed = false)))
        val other = SendOutcomeTests.publicKey(0x05)
        assertArrayEquals(other, SendOutcomeRules.compressedKey(SendOutcomeTests.publicKey(0x05, compressed = false)))
        assertNull(SendOutcomeRules.compressedKey(ByteArray(0)))
        assertNull(SendOutcomeRules.compressedKey(byteArrayOf(0x04) + compressed.copyOfRange(1, 33)))
        assertNull(SendOutcomeRules.compressedKey(byteArrayOf(0x02) + bytes(0xFF, 32)))
    }

    @Test
    fun onlyInvalidArgumentIsARefusalOfTheRequestAndOnlyAnUnavailableLeafsFailedPreconditionARefusalForALeaf() {
        assertTrue(refusedOnRequest(StatusException(Status.INVALID_ARGUMENT.withDescription("bad package"))))
        for (status in listOf(Status.FAILED_PRECONDITION, Status.ALREADY_EXISTS, Status.RESOURCE_EXHAUSTED, Status.UNAUTHENTICATED, Status.UNAVAILABLE)) {
            assertFalse("${status.code}", refusedOnRequest(StatusException(status)))
        }
        assertFalse(refusedOnRequest(SparkError.InvalidArgument("local")))

        val unavailable = "leaf 5e7d2f0a-0000-4000-8000-000000000001 is not available to transfer"
        assertTrue(refusedForUnavailableLeaf(StatusException(Status.FAILED_PRECONDITION.withDescription(unavailable))))
        assertFalse(refusedForUnavailableLeaf(StatusException(Status.FAILED_PRECONDITION.withDescription("transfers are disabled"))))
        assertFalse(refusedForUnavailableLeaf(StatusException(Status.INVALID_ARGUMENT.withDescription(unavailable))))
        assertFalse(refusedForUnavailableLeaf(SparkError.InvalidResponse(unavailable)))
    }

    @Test
    fun aCallsAttemptsTellWhetherACopyWentOutAndWhetherMoreThanOneMayHaveBeenHandled() {
        fun log(vararg attempts: CallAttemptLog.Attempt): CallAttemptLog = CallAttemptLog().apply { attempts.forEach(::record) }
        val notSent = CallAttemptLog.Attempt.NOT_SENT
        val refused = CallAttemptLog.Attempt.REFUSED_TOKEN
        val sent = CallAttemptLog.Attempt.SENT
        // Nothing recorded cannot tell, so it counts as resent and as dispatched.
        assertTrue(log().resent)
        assertFalse(log().failedBeforeDispatch)
        assertFalse(log(sent).resent)
        assertFalse(log(refused, sent).resent)
        assertTrue(log(sent, sent).resent)
        assertTrue(log(sent, refused).resent)
        assertTrue(log(notSent).failedBeforeDispatch)
        assertTrue(log(refused, notSent).failedBeforeDispatch)
        assertFalse(log(refused, refused).failedBeforeDispatch)
        assertFalse(log(sent, notSent).failedBeforeDispatch)
        assertTrue(log(sent, notSent).resent)
    }

    @Test
    fun sendsUnderWayAndUnresolvedSendsAreTrackedById() {
        val attempts = SendAttempts()
        assertTrue(attempts.start("a"))
        assertFalse(attempts.start("a"))
        attempts.finish("a")
        assertTrue(attempts.start("a"))

        attempts.recordUnresolved(attempt.copy(refusedForUnavailableLeaf = true, refusedOnRequest = true))
        // Kept without its refusal.
        assertEquals(attempt, attempts.unresolvedAttempt(SendOutcomeTests.TRANSFER_ID))
        attempts.settle(SendOutcomeTests.TRANSFER_ID)
        assertNull(attempts.unresolvedAttempt(SendOutcomeTests.TRANSFER_ID))

        for (index in 0..SendAttempts.CAPACITY) attempts.recordUnresolved(AttemptedSend("id-$index"))
        assertNull(attempts.unresolvedAttempt("id-0"))
        assertNotNull(attempts.unresolvedAttempt("id-1"))
        assertNotNull(attempts.unresolvedAttempt("id-${SendAttempts.CAPACITY}"))
    }
}
