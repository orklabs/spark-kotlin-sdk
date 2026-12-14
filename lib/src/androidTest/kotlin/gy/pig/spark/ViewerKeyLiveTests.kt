package gy.pig.spark

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.security.SecureRandom

/**
 * Changes wallet A's settings on mainnet: grants a viewer key nobody holds, then revokes it. Moves
 * no sats. Port of the Swift SDK's `ViewerKeyLiveTests`.
 */
@RunWith(AndroidJUnit4::class)
class ViewerKeyLiveTests {
    @Before
    fun setUp() {
        TestConfig.requireMnemonics()
    }

    /** Grants and revokes a viewer key, leaving privacy as it was. */
    @Test(timeout = 120_000)
    fun grantsAndRevokesAViewerKey() = liveTest {
        withWallet(TestConfig.walletAMnemonic) { wallet ->
            val before = wallet.getWalletSettings()
            // A grant already there would be replaced, then revoked: stop first.
            assertNull("wallet A already grants a viewer key", before.viewerIdentityPublicKey)
            val viewerKey = KeyDerivation.compressedPublicKey(ByteArray(32).also { SecureRandom().nextBytes(it) }).toHexString()

            val revoked = try {
                val granted = wallet.setViewerIdentityPublicKey(viewerKey)
                assertEquals(viewerKey, granted.viewerIdentityPublicKey)
                assertEquals(before.privateEnabled, granted.privateEnabled)
                assertEquals(viewerKey, wallet.getWalletSettings().viewerIdentityPublicKey)
                wallet.clearViewerIdentityPublicKey()
            } catch (e: Throwable) {
                // The grant may have taken although its answer or a check above failed.
                runCatching { wallet.clearViewerIdentityPublicKey() }
                throw e
            }
            assertNull(revoked.viewerIdentityPublicKey)
            assertEquals(before.privateEnabled, revoked.privateEnabled)
            assertNull(wallet.getWalletSettings().viewerIdentityPublicKey)
        }
    }
}
