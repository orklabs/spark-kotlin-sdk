package gy.pig.spark

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import spark.Spark
import spark.Spark.UpdateWalletSettingRequest.MasterIdentityPublicKeyCase

/**
 * Granting read-only access with a viewer identity key, against a local operator stand-in, and
 * deriving the key to grant.
 */
class ViewerKeyTests {
    private companion object {
        const val MNEMONIC = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"

        /**
         * The mnemonic's identity keys at m/8797555'/0'/0' and m/8797555'/1'/0', computed apart
         * from the SDK: BIP-32 in Python over the BIP-39 seed 5eb00bbd…e38e4.
         */
        const val ACCOUNT0 = "02698b27ac308b275671b3ca25436346469d04a5bba578ae39feba1d65897a6abc"
        const val ACCOUNT1 = "0281363910b0dc0015a4a25e758da30f0e28388ea5252c0e3713936f2d4ef7d3d5"

        /**
         * The reference SDK's test seed, 32 bytes of 0x09: its identity key at m/8797555'/0'/0',
         * and the public key of the seed itself, which is not the viewer key.
         */
        const val SEED_NINE_KEY = "035fdb16a85b373020992f335cb91fb4efdbce763f9c2f5f1bc1058767424a7da9"
        const val SEED_NINE_OWN_KEY = "0256b328b30c8bf5839e24058747879408bdb36241dc9c2e7c619faa12b2920967"
    }

    private inline fun failure(block: () -> Unit): Throwable? = runCatching(block).exceptionOrNull()

    @Test(timeout = 60_000)
    fun aGrantSendsTheKeyAloneARevocationTheClearArmAloneAndPrivacyLeavesTheKeyBe() = runBlocking {
        val state = FakeOperatorState { false }
        withFakeOperator(state) { wallet ->
            val granted = wallet.setViewerIdentityPublicKey(ACCOUNT1.uppercase())
            assertEquals(ACCOUNT1, granted.viewerIdentityPublicKey)
            assertEquals(ACCOUNT1, wallet.getWalletSettings().viewerIdentityPublicKey)

            val privacy = wallet.setPrivacyEnabled(true)
            assertTrue(privacy.privateEnabled)
            assertEquals(ACCOUNT1, privacy.viewerIdentityPublicKey)

            val revoked = wallet.clearViewerIdentityPublicKey()
            assertNull(revoked.viewerIdentityPublicKey)
            assertTrue(revoked.privateEnabled)
        }
        val updates = state.walletSetting.updates
        assertEquals(3, updates.size)
        assertEquals(MasterIdentityPublicKeyCase.SET_MASTER_IDENTITY_PUBLIC_KEY, updates[0].masterIdentityPublicKeyCase)
        assertEquals(ACCOUNT1, updates[0].setMasterIdentityPublicKey.toByteArray().toHexString())
        assertFalse(updates[0].hasPrivateEnabled())
        assertEquals(MasterIdentityPublicKeyCase.MASTERIDENTITYPUBLICKEY_NOT_SET, updates[1].masterIdentityPublicKeyCase)
        assertTrue(updates[1].hasPrivateEnabled() && updates[1].privateEnabled)
        assertEquals(MasterIdentityPublicKeyCase.CLEAR_MASTER_IDENTITY_PUBLIC_KEY, updates[2].masterIdentityPublicKeyCase)
        assertTrue(updates[2].clearMasterIdentityPublicKey)
        assertFalse(updates[2].hasPrivateEnabled())
    }

    @Test(timeout = 60_000)
    fun aKeyThatIsNotACompressedPointAs66HexDigitsIsRefusedBeforeAnythingIsSent() = runBlocking {
        val offCurve = "02" + "0".repeat(62) + "05"
        val uncompressedPrefix = "04" + ACCOUNT1.drop(2)
        val keys = listOf(
            "", "deadbeef", "0x$ACCOUNT1", " $ACCOUNT1", ACCOUNT1 + "00",
            ACCOUNT1.dropLast(1) + "g", "+" + ACCOUNT1.drop(1), "０" + ACCOUNT1.drop(1),
            uncompressedPrefix, offCurve,
            // 66 characters the decoder takes as "0x" and 32 bytes.
            "0x" + ACCOUNT1.drop(2),
        )
        val state = FakeOperatorState { false }
        withFakeOperator(state) { wallet ->
            for (key in keys) {
                val error = runCatching { wallet.setViewerIdentityPublicKey(key) }.exceptionOrNull()
                assertTrue("'$key' gave $error", error is SparkError.InvalidArgument)
            }
        }
        assertTrue(state.walletSetting.updates.isEmpty())
    }

    @Test(timeout = 60_000)
    fun aGrantOrRevocationTheCoordinatorsSettingsDoNotShowIsReportedNotTakenAsDone() = runBlocking {
        val state = FakeOperatorState { false }
        state.walletSetting.ignoresViewerKey = true
        withFakeOperator(state) { wallet ->
            val ignored = runCatching { wallet.setViewerIdentityPublicKey(ACCOUNT1) }.exceptionOrNull()
            assertTrue("$ignored", ignored is SparkError.InvalidResponse)
            state.walletSetting.setting = Spark.WalletSetting.newBuilder().setMasterIdentityPublicKey(ACCOUNT0.hexToByteArray().toByteString()).build()
            val earlierKept = runCatching { wallet.setViewerIdentityPublicKey(ACCOUNT1) }.exceptionOrNull()
            assertTrue("$earlierKept", earlierKept is SparkError.InvalidResponse)
            val notRevoked = runCatching { wallet.clearViewerIdentityPublicKey() }.exceptionOrNull()
            assertTrue("$notRevoked", notRevoked is SparkError.InvalidResponse)
        }
        assertEquals(3, state.walletSetting.updates.size)
    }

    @Test
    fun theKeyToGrantIsTheHdIdentityKeyAccount1OnMainnetAnd0OnRegtestUnlessGiven() {
        assertEquals(ACCOUNT1, SparkWallet.viewerIdentityPublicKey(mnemonic = MNEMONIC, network = SparkNetwork.MAINNET))
        assertEquals(ACCOUNT0, SparkWallet.viewerIdentityPublicKey(mnemonic = MNEMONIC, network = SparkNetwork.REGTEST))
        assertEquals(ACCOUNT0, SparkWallet.viewerIdentityPublicKey(mnemonic = MNEMONIC, network = SparkNetwork.MAINNET, account = 0))
        assertEquals(ACCOUNT1, SparkWallet.viewerIdentityPublicKey(mnemonic = MNEMONIC, network = SparkNetwork.REGTEST, account = 1))

        val seed = KeyDerivation.mnemonicToSeed(MNEMONIC, "")
        assertEquals(ACCOUNT1, SparkWallet.viewerIdentityPublicKey(seed = seed, network = SparkNetwork.MAINNET))
        val nine = SparkWallet.viewerIdentityPublicKey(seed = ByteArray(32) { 9 }, network = SparkNetwork.REGTEST)
        assertEquals(SEED_NINE_KEY, nine)
        assertNotEquals(SEED_NINE_OWN_KEY, nine)
        // The shortest and longest seeds BIP-32 allows.
        for (size in listOf(16, 64)) {
            assertEquals(66, SparkWallet.viewerIdentityPublicKey(seed = ByteArray(size) { 1 }, network = SparkNetwork.MAINNET).length)
        }

        // A wallet opened from the mnemonic with the same defaults authenticates as the key.
        val wallet = SparkWallet.fromMnemonic(SparkConfig(network = SparkNetwork.MAINNET), MNEMONIC)
        try {
            assertEquals(ACCOUNT1, wallet.identityPublicKeyHex)
        } finally {
            runBlocking { wallet.close() }
        }
    }

    @Test
    fun aMnemonicThatFailsBip39ASeedOutside16To64BytesOrANegativeAccountIsRefused() {
        val badMnemonic = failure { SparkWallet.viewerIdentityPublicKey(mnemonic = "abandon abandon abandon", network = SparkNetwork.MAINNET) }
        assertTrue("$badMnemonic", badMnemonic is SparkError.InvalidMnemonic)
        for (seed in listOf(ByteArray(15) { 1 }, ByteArray(65) { 1 })) {
            val error = failure { SparkWallet.viewerIdentityPublicKey(seed = seed, network = SparkNetwork.MAINNET) }
            assertTrue("${seed.size} bytes gave $error", error is SparkError.InvalidArgument)
        }
        for (account in listOf(-1, Int.MIN_VALUE)) {
            val fromMnemonic = failure { SparkWallet.viewerIdentityPublicKey(mnemonic = MNEMONIC, network = SparkNetwork.MAINNET, account = account) }
            assertTrue("$account gave $fromMnemonic", fromMnemonic is SparkError.InvalidArgument)
            val fromSeed = failure { SparkWallet.viewerIdentityPublicKey(seed = ByteArray(32) { 1 }, network = SparkNetwork.MAINNET, account = account) }
            assertTrue("$account gave $fromSeed", fromSeed is SparkError.InvalidArgument)
        }
    }
}
