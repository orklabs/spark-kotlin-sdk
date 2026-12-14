package gy.pig.spark

import com.google.protobuf.ByteString
import spark.Spark

/**
 * Enable or disable privacy mode.
 * When enabled, transaction history becomes invisible from public endpoints and block explorers.
 * A viewer key granted with [setViewerIdentityPublicKey] can still read it.
 */
public suspend fun SparkWallet.setPrivacyEnabled(enabled: Boolean): WalletSettings =
    updateWalletSetting(Spark.UpdateWalletSettingRequest.newBuilder().setPrivateEnabled(enabled).build()).toWalletSettings()

/** Query current wallet settings: privacy mode, and the viewer key granted, if any. */
public suspend fun SparkWallet.getWalletSettings(): WalletSettings =
    getCoordinatorStub().queryWalletSetting(Spark.QueryWalletSettingRequest.getDefaultInstance()).walletSetting.toWalletSettings()

/**
 * Grants the wallet whose identity public key is [viewerIdentityPublicKey] read-only access to
 * this one: it can read the balance and transfers even with privacy enabled, and spend nothing.
 * One key holds the grant at a time, so a new grant replaces the last. Privacy is left as it is.
 *
 * The operators accept any key, and a viewer that does not authenticate as it reads a balance of
 * zero rather than an error. Derive the key from the viewer's mnemonic with
 * [SparkWallet.Companion.viewerIdentityPublicKey]: it is the HD identity key, not the public key
 * of the seed.
 *
 * @param viewerIdentityPublicKey The viewer's 33-byte compressed secp256k1 identity public key,
 *   as 66 hex digits.
 * @throws SparkError.InvalidArgument for any other key, before anything is sent.
 * @throws SparkError.InvalidResponse when the coordinator's settings do not then carry the key,
 *   as from an operator that ignores the setting.
 */
public suspend fun SparkWallet.setViewerIdentityPublicKey(viewerIdentityPublicKey: String): WalletSettings {
    val key = viewerKey(viewerIdentityPublicKey)
    val setting = updateWalletSetting(
        Spark.UpdateWalletSettingRequest.newBuilder().setSetMasterIdentityPublicKey(ByteString.copyFrom(key)).build(),
    )
    val carried = setting.masterIdentityPublicKey.toByteArray()
    if (!carried.contentEquals(key)) {
        throw SparkError.InvalidResponse(
            "the coordinator's settings do not carry the viewer key granted, so the grant may not have taken: " +
                if (carried.isEmpty()) "they carry none" else "they carry ${carried.toHexString()}",
        )
    }
    return setting.toWalletSettings()
}

/**
 * Revokes the read-only access [setViewerIdentityPublicKey] granted. Privacy is left as it is.
 *
 * @throws SparkError.InvalidResponse when the coordinator's settings still carry a viewer key,
 *   as from an operator that ignores the setting.
 */
public suspend fun SparkWallet.clearViewerIdentityPublicKey(): WalletSettings {
    val setting = updateWalletSetting(Spark.UpdateWalletSettingRequest.newBuilder().setClearMasterIdentityPublicKey(true).build())
    if (!setting.masterIdentityPublicKey.isEmpty) {
        throw SparkError.InvalidResponse(
            "the coordinator's settings still carry viewer key ${setting.masterIdentityPublicKey.toByteArray().toHexString()}, " +
                "so the revocation may not have taken",
        )
    }
    return setting.toWalletSettings()
}

/**
 * The identity public key the wallet of [mnemonic] authenticates as, in lower-case hex: the key
 * to grant with [setViewerIdentityPublicKey] for a viewer that holds the mnemonic.
 *
 * It is derived at `m/8797555'/account'/0'`, so it is not the public key of the seed. The account
 * defaults as for [SparkWallet.fromMnemonic] and the reference SDK's read-only client: 1 on
 * mainnet, 0 on regtest. The operators accept a key derived otherwise, and the viewer then reads
 * nothing.
 *
 * @throws SparkError.InvalidMnemonic for a phrase that fails BIP-39 validation.
 * @throws SparkError.InvalidArgument for a negative [account].
 */
public fun SparkWallet.Companion.viewerIdentityPublicKey(mnemonic: String, network: SparkNetwork, account: Int? = null): String =
    KeyDerivation.fromMnemonic(mnemonic, account ?: defaultAccount(network)).identityPublicKey.toHexString()

/**
 * The identity public key the wallet of a BIP-32 [seed] (16 to 64 bytes, as BIP-39 makes from a
 * mnemonic) authenticates as, in lower-case hex, derived as the mnemonic overload of
 * [SparkWallet.Companion.viewerIdentityPublicKey] derives it.
 *
 * @throws SparkError.InvalidArgument for a seed of another size, or a negative [account].
 */
public fun SparkWallet.Companion.viewerIdentityPublicKey(seed: ByteArray, network: SparkNetwork, account: Int? = null): String =
    KeyDerivation.fromSeed(seed, account ?: defaultAccount(network)).identityPublicKey.toHexString()

/** A viewer identity public key: 66 hex digits of a compressed secp256k1 point. */
private fun viewerKey(hex: String): ByteArray {
    // The strict decoder refuses a sign, a space or a non-ASCII digit; a "0x" in 66 characters
    // leaves 32 bytes, which no compressed point fits.
    val key = if (hex.length == 66) hex.hexToBytesOrNull() else null
    if (key == null || !SparkAddress.isCompressedPoint(key)) {
        throw SparkError.InvalidArgument("viewerIdentityPublicKey must be a compressed secp256k1 public key as 66 hex digits")
    }
    return key
}

private suspend fun SparkWallet.updateWalletSetting(request: Spark.UpdateWalletSettingRequest): Spark.WalletSetting =
    getCoordinatorStub().updateWalletSetting(request).walletSetting

private fun Spark.WalletSetting.toWalletSettings(): WalletSettings = WalletSettings(
    privateEnabled = privateEnabled,
    ownerIdentityPublicKey = ownerIdentityPublicKey.toByteArray().toHexString(),
    viewerIdentityPublicKey = if (masterIdentityPublicKey.isEmpty) null else masterIdentityPublicKey.toByteArray().toHexString(),
)
