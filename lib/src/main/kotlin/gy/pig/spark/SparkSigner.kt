package gy.pig.spark

/**
 * Abstraction over the cryptographic operations the SDK needs from a wallet's key
 * material.
 *
 * The default implementation, [SparkSigner], derives everything in-process via
 * BIP-32 over either a BIP-39 mnemonic or a 64-byte account key. Apps that need
 * stronger isolation (Android Keystore, StrongBox, hardware tokens) should provide
 * their own implementation and pass it to [SparkWallet.fromSigner].
 *
 * **Security contract for custom implementations:**
 * - Never return raw private-key bytes for the identity key outside [deriveIdentityPrivateKey].
 *   The SDK uses that method strictly to ECIES-decrypt incoming transfer ciphers.
 * - Custom implementations retain ownership of returned `ByteArray`s: the SDK never mutates or
 *   zeroes arrays returned by a custom [SparkSignerProtocol] (only fresh copies produced by the
 *   built-in [SparkSigner] are zeroed in place after use).
 * - Derivations must be **deterministic**: the same input must always yield the same
 *   output, otherwise FROST claim flows will fail.
 *
 * @see SparkSigner
 * @see SparkWallet.fromSigner
 */
public interface SparkSignerProtocol {
    /** 33-byte compressed secp256k1 identity public key. Used as the wallet's address. */
    public val identityPublicKey: ByteArray

    /** 33-byte compressed secp256k1 public key for the default static deposit address. */
    public val depositPublicKey: ByteArray

    /** DER-encoded ECDSA signature over [messageHash] using the identity private key. */
    public fun signWithIdentityKey(messageHash: ByteArray): ByteArray

    /** Compact 64-byte (r||s) signature over [messageHash] using the identity private key. */
    public fun signCompactWithIdentityKey(messageHash: ByteArray): ByteArray

    /**
     * Return the raw 32-byte identity private key. Only the SDK's ECIES decrypt path
     * for incoming transfer ciphers calls this; custom implementations may throw if
     * raw export is impossible.
     */
    public fun deriveIdentityPrivateKey(): ByteArray

    /** Return the deterministic FROST signing private key for the given Spark leaf id. */
    public fun deriveLeafSigningKey(leafID: String): ByteArray

    /** Return the FROST signing key pair `(private, public)` for the given Spark leaf id. */
    public fun deriveLeafSigningKeyPair(leafID: String): Pair<ByteArray, ByteArray>

    /** Return the secp256k1 private key for the [index]-th static deposit address. */
    public fun deriveStaticDepositKey(index: Int): ByteArray

    /** Return the 32-byte deterministic preimage for the given Spark transfer id. */
    public fun generatePreimage(transferID: String): ByteArray
}

/**
 * Zeroes [secret] in place only when this signer is the built-in [SparkSigner], which guarantees
 * every returned key is a fresh copy. Custom [SparkSignerProtocol] implementations may reuse
 * internal arrays and are never mutated by the SDK.
 */
internal fun SparkSignerProtocol.zeroIfOwned(secret: ByteArray) {
    if (this is SparkSigner) {
        secret.fill(0)
    }
}

/**
 * The keys of one account, derived from a mnemonic or an exported account key. It prints as its
 * identity public key only, and a serializer that walks fields by reflection (Gson, say) reaches
 * none of its keys. Every key it hands out is a fresh copy, as the reference SDK's signer hands
 * out copies since 0.17.0: a caller may zero or change it, as it should zero an
 * [exportAccountKey], without changing the signer.
 */
public class SparkSigner private constructor(@Transient private val keys: KeyDerivation,) : SparkSignerProtocol {

    public companion object {
        /**
         * @param account BIP-32 account index. Defaults to `0` on every network, since a signer
         *   knows no network. [SparkWallet.fromMnemonic] and the reference SDK default to `1` on
         *   mainnet (`0` on regtest), so pass `account = 1` for a mainnet signer that must have
         *   their identity for the same seed.
         * @param passphrase BIP-39 passphrase, if the seed has one.
         * @param validateMnemonic Reject phrases that fail BIP-39 wordlist or checksum
         *   validation ([SparkError.InvalidMnemonic]). Defaults to `true`.
         */
        public fun fromMnemonic(mnemonic: String, account: Int = 0, passphrase: String = "", validateMnemonic: Boolean = true): SparkSigner =
            SparkSigner(KeyDerivation.fromMnemonic(mnemonic, account, passphrase, validateMnemonic))

        /**
         * The signer of the account with this BIP-32 private key and chain code, 32 bytes each.
         * It keeps its own copies, so the caller may zero both arrays once it returns.
         */
        public fun fromAccountKey(accountKey: ByteArray, accountChainCode: ByteArray): SparkSigner =
            SparkSigner(KeyDerivation.fromAccountKey(accountKey, accountChainCode))
    }

    public fun exportAccountKey(): ByteArray = keys.accountKeyData + keys.accountChainCodeData

    override fun toString(): String = "SparkSigner(identityPublicKey=${keys.identityPublicKey.toHexString()})"

    /** A fresh copy on each read. */
    override val identityPublicKey: ByteArray get() = keys.identityPublicKey.copyOf()

    /** A fresh copy on each read. */
    override val depositPublicKey: ByteArray get() = keys.depositPublicKey.copyOf()

    override fun signWithIdentityKey(messageHash: ByteArray): ByteArray = keys.signECDSA(messageHash, keys.identityPrivateKey)

    override fun signCompactWithIdentityKey(messageHash: ByteArray): ByteArray = keys.signCompactECDSA(messageHash, keys.identityPrivateKey)

    /** A fresh copy on each call, which the caller may zero once done with it. */
    override fun deriveIdentityPrivateKey(): ByteArray = keys.identityPrivateKey.copyOf()

    override fun deriveLeafSigningKey(leafID: String): ByteArray = keys.deriveLeafKey(leafID).privateKeyData

    override fun deriveLeafSigningKeyPair(leafID: String): Pair<ByteArray, ByteArray> {
        val key = keys.deriveLeafKey(leafID)
        return key.privateKeyData to key.publicKeyData
    }

    /**
     * The static deposit private key at [index], between 0 and 2^31-1; a negative index throws
     * [SparkError.InvalidArgument].
     */
    override fun deriveStaticDepositKey(index: Int): ByteArray = keys.deriveStaticDepositChildKey(index).privateKeyData

    override fun generatePreimage(transferID: String): ByteArray = keys.computePreimage(transferID)
}
