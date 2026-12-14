package gy.pig.spark

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The watchtower listing against the live operators and the mainnet explorer. Read-only: no wallet
 * is started, and nothing is signed or broadcast. Port of the Swift SDK's
 * `WatchtowerRecoveryLiveTests`.
 */
@RunWith(AndroidJUnit4::class)
class WatchtowerRecoveryLiveTests {
    @Before
    fun setUp() {
        TestConfig.requireMnemonics()
    }

    /** The operators answer the stranded-leaf query for both test wallets. */
    @Test(timeout = 120_000)
    fun listsOnLiveOperators() = liveTest {
        for (mnemonic in listOf(TestConfig.walletAMnemonic, TestConfig.walletBMnemonic)) {
            // Neither test wallet has been through a watchtower exit.
            val listed = withWallet(mnemonic) { it.getWatchtowerExitedLeaves() }
            assertTrue("$listed", listed.isEmpty())
        }
    }

    /** The explorer names the confirmed spender of a spent output, and none for an unspent one. */
    @Test(timeout = 60_000)
    fun readsTheMainnetExplorer() = liveTest {
        val explorer = EsploraRecoveryChainSource(SparkConfig().explorerBaseURL)
        // Block 9's coinbase, spent by block 170's transaction, the first payment between people.
        val coinbase = "0437cd7f8525ceed2324359c2d0ba26006d92d856a9c20fa0241106ee5a597c9"
        val payment = "f4184fc596403b9d638783cf57adfe4c75c605f6356fbc91338530e9831e9e16"

        // The genesis coinbase's output can never be spent.
        val genesis = "4a5e1e4baab89f3a32518a88c31bc87f618f76673e2cc77ab2127b7afdeda33b"

        assertEquals(payment, explorer.confirmedSpender(coinbase, 0u))
        assertNull(explorer.confirmedSpender(genesis, 0u))
        val tx = WatchtowerRecovery.parseExplorerTransaction(explorer.transactionHex(payment), payment)
        assertEquals(1, tx.inputs.size)
        assertEquals(coinbase, tx.inputs[0].previousTxid.reversedArray().toHexString())
    }
}
