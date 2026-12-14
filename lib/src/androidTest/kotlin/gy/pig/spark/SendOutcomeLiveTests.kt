package gy.pig.spark

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/**
 * The send lookup against the live operators. Read-only: no wallet is started, so nothing is
 * claimed, and nothing is sent. Port of the Swift SDK's `SendOutcomeLiveTests`.
 */
@RunWith(AndroidJUnit4::class)
class SendOutcomeLiveTests {
    @Before
    fun setUp() {
        TestConfig.requireMnemonics()
    }

    /** Every operator answers the lookup: a committed send resolves as committed, an id never used as unknown. */
    @Test(timeout = 120_000)
    fun resolvesOnLiveOperators() = liveTest {
        var checked = false
        for (mnemonic in listOf(TestConfig.walletAMnemonic, TestConfig.walletBMnemonic)) {
            if (checked) break
            checked = withWallet(mnemonic) { check(it) }
        }
        assertTrue("neither test wallet has a completed outgoing Spark transfer to resolve", checked)
    }

    /** False when the wallet has no completed outgoing Spark transfer to resolve. */
    private suspend fun check(wallet: SparkWallet): Boolean {
        val sent = wallet.getTransfers(direction = TransferDirection.SENT, limit = 100)
        val transfer = sent.firstOrNull { it.type == "TRANSFER" && it.status == "TRANSFER_STATUS_COMPLETED" } ?: return false
        val unused = UUID.randomUUID().toString()
        val views = wallet.lookupSendViews(listOf(transfer.id, unused), callTimeout = 5.seconds)

        // The coordinator holds the send, so the participants are asked only about the other id.
        val stored = views[transfer.id]?.coordinator as? OperatorView.Present
            ?: throw AssertionError("the coordinator's view of ${transfer.id}: ${views[transfer.id]?.coordinator}")
        assertEquals(transfer.id, stored.transfer.id)
        assertTrue(views.getValue(transfer.id).participants.isEmpty())

        // Every operator answers for an id never used, and holds no row under it.
        val unusedViews = views.getValue(unused)
        assertEquals(OperatorView.Absent, unusedViews.coordinator)
        assertEquals(wallet.config.signingOperators.size - 1, unusedViews.participants.size)
        unusedViews.participants.forEachIndexed { index, view -> assertEquals("participant $index", OperatorView.Absent, view) }

        val committed = wallet.resolveSendOutcome(transfer.id) as? SendOutcome.Committed
            ?: throw AssertionError("a completed send did not resolve as committed")
        assertEquals(transfer.id, committed.transfer.id)
        // No row anywhere proves nothing: a copy of the call could still be on its way.
        assertEquals(SendOutcome.Unknown, wallet.resolveSendOutcome(unused))
        return true
    }
}
