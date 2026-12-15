<h1 align="center">spark-kotlin-sdk</h1>

<p align="center">
  A Kotlin / Android SDK for the <a href="https://spark.money">Spark</a> protocol —
  self-custodial Bitcoin wallets powered by threshold FROST signing.
</p>

<p align="center">
  <a href="https://github.com/p-i-g-g-y/spark-kotlin-sdk/actions/workflows/ci.yml"><img src="https://github.com/p-i-g-g-y/spark-kotlin-sdk/actions/workflows/ci.yml/badge.svg" alt="CI"></a>
  <a href="https://github.com/p-i-g-g-y/spark-kotlin-sdk/actions/workflows/codeql.yml"><img src="https://github.com/p-i-g-g-y/spark-kotlin-sdk/actions/workflows/codeql.yml/badge.svg" alt="CodeQL"></a>
  <a href="https://securityscorecards.dev/viewer/?uri=github.com/p-i-g-g-y/spark-kotlin-sdk"><img src="https://api.securityscorecards.dev/projects/github.com/p-i-g-g-y/spark-kotlin-sdk/badge" alt="OpenSSF Scorecard"></a>
  <a href="https://codecov.io/gh/p-i-g-g-y/spark-kotlin-sdk"><img src="https://codecov.io/gh/p-i-g-g-y/spark-kotlin-sdk/graph/badge.svg" alt="Coverage"></a>
  <a href="https://kotlinlang.org"><img src="https://img.shields.io/badge/Kotlin-2.2-blueviolet.svg?logo=kotlin" alt="Kotlin 2.2"></a>
  <a href="https://developer.android.com/about/versions/nougat"><img src="https://img.shields.io/badge/minSdk-24-3DDC84.svg?logo=android" alt="Android minSdk 24"></a>
  <img src="https://img.shields.io/badge/ABIs-arm64--v8a%20%7C%20armeabi--v7a%20%7C%20x86%20%7C%20x86__64-lightgrey.svg" alt="ABIs">
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue.svg" alt="License"></a>
  <a href="https://github.com/p-i-g-g-y/spark-kotlin-sdk/releases"><img src="https://img.shields.io/github/v/release/p-i-g-g-y/spark-kotlin-sdk?include_prereleases&sort=semver" alt="Latest release"></a>
</p>

> ⚠️ **Self-custody warning.** `spark-kotlin-sdk` manages cryptographic keys that control
> real Bitcoin. Mistakes — losing a mnemonic, leaking it, calling APIs without
> understanding the consequences — can result in permanent, irrecoverable loss of funds.
> Read [SECURITY.md](SECURITY.md) and the threat model before shipping this in production.

---

## Table of Contents

- [Features](#features)
- [Requirements](#requirements)
- [Installation](#installation)
- [Quick Start](#quick-start)
- [Usage](#usage)
  - [Creating a wallet](#creating-a-wallet)
  - [Deposits](#deposits)
  - [Lightning](#lightning)
  - [Spark transfers](#spark-transfers)
  - [Withdrawals](#withdrawals)
  - [Tokens](#tokens)
  - [Events & history](#events--history)
  - [Privacy and viewer keys](#privacy-and-viewer-keys)
  - [Webhooks](#webhooks)
- [Networks](#networks)
- [Architecture](#architecture)
- [Error handling](#error-handling)
- [Concurrency](#concurrency)
- [ProGuard / R8](#proguard--r8)
- [Security model](#security-model)
- [Testing](#testing)
- [Contributing](#contributing)
- [License](#license)

---

## Features

- **Deposits** — one-time and reusable static taproot (P2TR) deposit addresses, with UTXO
  enumeration and claim flows.
- **Lightning** — create BOLT-11 invoices, pay invoices with a fee cap, fee estimation,
  resumable sends.
- **Spark transfers** — send and receive between Spark wallets with sub-second finality.
- **Withdrawals** — verified cooperative exit to any on-chain Bitcoin address, or drain
  the whole wallet in one exit with `withdrawAll`.
- **Watchtower recovery** — find the leaves a watchtower exit stranded and sweep them back on
  chain.
- **Verification** — the SSP's and the coordinator's responses are checked on the device
  before anything is signed (see [Security model](#security-model)).
- **Tokens** — create, mint, burn, transfer, and query Spark token balances.
- **Swaps** — denominate leaves via the SSP swap service.
- **Events** — `Flow<SparkEvent>` of incoming transfers and deposit confirmations.
- **History** — paginated query of inbound and outbound transfers.
- **Privacy controls** — toggle transaction visibility, and grant one viewer key read-only
  access.
- **Webhooks** — have the SSP call your server when a Lightning payment, a withdrawal or a
  static deposit claim finishes.
- **Modern Kotlin** — coroutines (`suspend` everywhere), typed `sealed class` errors,
  `Flow`-based streams.

## Requirements

|              | Minimum |
|--------------|---------|
| Kotlin       | 2.2     |
| JVM target   | 11      |
| Android SDK  | API 24 (Android 7.0) |
| compileSdk   | 35      |
| AGP          | 9.1     |

The SDK ships precompiled `.so` libraries for `arm64-v8a`, `armeabi-v7a`, `x86`, and
`x86_64` (16 KB ELF page alignment for Android 15+ compatibility).

## Installation

> Maven Central publication is in progress. Until then, consume via JitPack or a local
> Maven repository — see [CONTRIBUTING.md](CONTRIBUTING.md) for `publishToMavenLocal`.

### Gradle (once published)

```kotlin
// build.gradle.kts
dependencies {
    implementation("gy.pig:spark-kotlin-sdk:0.4.0")
}
```

```groovy
// build.gradle
dependencies {
    implementation 'gy.pig:spark-kotlin-sdk:0.4.0'
}
```

### JitPack (interim)

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        maven("https://jitpack.io")
    }
}

// app/build.gradle.kts
dependencies {
    implementation("com.github.p-i-g-g-y:spark-kotlin-sdk:v0.4.0")
    // JNA's own guidance for Android: depend on the aar so libjnidispatch.so is packaged.
    implementation("net.java.dev.jna:jna:5.17.0@aar")
}
```

## Quick Start

```kotlin
import gy.pig.spark.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.time.Duration.Companion.seconds

runBlocking {
    // 1. Create a wallet from a BIP-39 mnemonic
    val wallet = SparkWallet.fromMnemonic(
        config = SparkConfig(network = SparkNetwork.MAINNET),
        mnemonic = "abandon abandon abandon abandon abandon abandon " +
                   "abandon abandon abandon abandon abandon about",
    )

    try {
        // 2. RECEIVE — print a BOLT-11 Lightning invoice and have someone
        //    pay it from an external Lightning wallet. (Lightning is the
        //    fast path; on-chain via `getStaticDepositAddress()` works too
        //    but requires a confirmation and a separate `claimStaticDeposit`.)
        val invoice = wallet.createLightningInvoice(amountSats = 1_000)
        println("Pay this invoice: ${invoice.encodedInvoice}")

        // 3. Wait for the invoice to settle. In a real app, subscribe to
        //    `wallet.subscribeToEvents()` instead of sleeping.
        delay(30.seconds)

        // 4. CLAIM — inbound transfers are pending until claimed. `send()`
        //    will see no balance until this step runs.
        val claimed = wallet.claimAllPendingTransfers()
        println("Claimed $claimed pending transfer(s)")

        val balance = wallet.getBalance()
        println("Available: ${balance.satsBalance.available} sats")

        // 5. SEND — to another Spark wallet, by its Spark address.
        val transfer = wallet.send(
            receiverSparkAddress = "spark1...",
            amountSats = 500,
        )
        println("Sent: ${transfer.id}")
    } finally {
        wallet.close()
    }
}
```

## Usage

### Creating a wallet

```kotlin
// From a BIP-39 mnemonic (the most common case). The phrase is validated against the
// English wordlist and its checksum; a typo throws SparkError.InvalidMnemonic instead of
// silently opening a different, empty wallet.
val wallet = SparkWallet.fromMnemonic(
    config = SparkConfig(),     // mainnet by default
    mnemonic = "...",
    account = 0,                // optional; defaults to 1 on mainnet, 0 on regtest
)

// Phrases known to be non-standard can skip validation.
val legacy = SparkWallet.fromMnemonic(mnemonic = "...", validateMnemonic = false)

// From a raw 64-byte account key (32-byte key + 32-byte chain code)
val wallet = SparkWallet.fromAccountKey(
    config = SparkConfig(network = SparkNetwork.MAINNET),
    accountKey = key64Bytes,
)

// With a custom signer (e.g. Android Keystore-backed, hardware-backed)
val wallet = SparkWallet.fromSigner(
    config = SparkConfig(),
    signer = mySigner,          // implements SparkSignerProtocol
)
```

### Deposits

```kotlin
// Static (reusable) deposit address — preferred for most apps
val staticDeposit = wallet.getStaticDepositAddress()
val utxos = wallet.getUtxosForDepositAddress(address = staticDeposit.address)

// Once a UTXO confirms on-chain, claim it into your Spark balance — only if the SSP's fee is
// at most `maxFee` (null otherwise); the checked quote is the one claimed
val transferId = wallet.claimStaticDepositWithMaxFee(
    transactionId = utxo.txid,
    maxFee = 1_000,
    outputIndex = utxo.vout,
)
// Or check the SSP's quote yourself and claim exactly that credit
val quote = wallet.getDepositFeeEstimate(transactionId = utxo.txid, outputIndex = utxo.vout)
val claimId = wallet.claimStaticDeposit(transactionId = utxo.txid, outputIndex = utxo.vout, quote = quote)

// One-time deposit addresses: the SDK locates the output that pays one of your unused
// deposit addresses (pass `vout =` to insist on a specific output).
wallet.claimDeposit(txID = txid)
```

Deposit addresses are verified before they are returned: the operators' proof of possession,
every operator's signature over the address (the coordinator's too for static addresses), and
that the address pays the verifying key — `SparkError.UntrustedResponse` otherwise. Static-deposit
calls without an `outputIndex` use the output that pays the wallet's static deposit address, and
take txids in any case.

### Lightning

```kotlin
// Receive
val invoice = wallet.createLightningInvoice(
    amountSats = 1_000,
    memo = "Coffee",
)

// Send. `maxFeeSats` is required: the SSP's fee estimate is refused (SparkError.FeeExceedsLimit)
// if it is above the cap. Invoices for another network are refused.
val fee = wallet.getLightningSendFeeEstimate(encodedInvoice = "lnbc...")
val paymentId = wallet.payLightningInvoice(paymentRequest = "lnbc...", maxFeeSats = fee)

// Amountless invoices need an amount.
val zeroAmountPaymentId = wallet.payLightningInvoice(
    paymentRequest = "lnbc1...",
    maxFeeSats = 20,
    amountSats = 1_000,
)

// The transfer id is the payment's identity: the coordinator holds the swap under it and the
// SSP its request. On SparkError.LightningSendIncomplete call again with the same invoice and
// transferId. The SDK finds the transfer the coordinator already holds and has the SSP pay from
// it — no leaves are selected or locked again, and a send that already went through returns its
// request id instead of paying twice. (idempotencyKey is deprecated: it now stands for a
// transfer id derived from it.) The SDK itself asks the SSP again for up to 30 s while it gives
// no answer. Paying an invoice this wallet is already paying throws
// SparkError.LightningSendIncomplete with the earlier send's transfer id: resume that one.
val transferId = java.util.UUID.randomUUID().toString()
val resumable = wallet.payLightningInvoice(paymentRequest = "lnbc...", maxFeeSats = fee, transferId = transferId)
```

Once the coordinator has been asked to lock the leaves, a send runs to completion even if the
calling coroutine is cancelled: it ends with the SSP request id or with
`SparkError.LightningSendIncomplete(transferId)`, never with the transfer id lost. The same
error reports a preimage swap whose outcome is unknown (a connection lost after the request went
out, a deadline, an internal error). When the SSP refuses the first ask under an id the SDK
chose, the send ends with `SparkError.LightningSendRefused(transferId)`: the invoice was almost
certainly not paid, but pay again only once `resolveSendOutcome(transferId)` reports `NotSent`,
under a new id. Invoices must carry a payment secret and are sent on trimmed
and in lower case; `maxFeeSats = fee` with the estimate always goes through (no 1-sat floor).

### Spark transfers

```kotlin
// Spark address form (bech32m, must be for the wallet's network)
val transfer = wallet.send(
    receiverSparkAddress = "spark1...",
    amountSats = 500,
)

// Pubkey form (33-byte compressed secp256k1 identity key)
val transfer2 = wallet.send(
    receiverIdentityPublicKey = recipientIdentityKey,   // ByteArray(33)
    amountSats = 500,
)

// A send can commit after its call failed. A failed send asks every operator first, and throws
// SparkError.SendOutcomeUnknown when they cannot tell yet: never pay again then, over any rail.
// Send the same payment again under the same transferId (the operators commit an id at most
// once), or resolve it.
val transferId = UUID.randomUUID().toString()
try {
    val transfer3 = wallet.send(receiverSparkAddress = "spark1...", amountSats = 500, transferId = transferId)
} catch (e: SparkError.SendOutcomeUnknown) {
    when (val outcome = wallet.resolveSendOutcome(e.transferId)) {
        is SendOutcome.Committed -> {}   // paid: outcome.transfer
        SendOutcome.NotSent -> {}        // safe to pay again
        is SendOutcome.IdInUse -> {}     // another committed send holds the id: check outcome.transfer
        SendOutcome.Unknown -> {}        // still open: ask again later, or retry under e.transferId
    }
}

// Receive side: claim every pending inbound transfer. Claims run one at a time per wallet, and
// a transfer that cannot be claimed is reported without blocking the others.
val claim: PendingTransferClaim = wallet.claimPendingTransfers()
// claim.claimedTransferIds, claim.failures (transferId + error; retried on the next pass)

// Or just the count (failures are not thrown):
val claimed: Int = wallet.claimAllPendingTransfers()
```

### Withdrawals

```kotlin
// Exactly `amountSats` leaves the wallet; the SSP's fee is deducted from it. Leaves are
// swapped to matching denominations first, so a partial withdrawal never overshoots.
val l1Txid: String = wallet.withdraw(
    onChainAddress = "bc1q...",
    amountSats = 10_000,
    maxFeeSats = 500,        // optional: refuse if the SSP quotes more (default: the quote itself)
)
```

Before anything is signed the SDK verifies the SSP's response: the exit transaction must
hash to the reported txid, pay `onChainAddress` at least `amountSats - fee`, and the connector
transaction must spend it. A response that fails throws `SparkError.UntrustedResponse` and no
leaves are handed over. The connector refunds are then FROST-signed on the device and sent with
the key tweaks in one `cooperative_exit_v2` call. Destination addresses may be P2PKH, P2SH,
P2WPKH, P2WSH or P2TR and must belong to the wallet's network.

To send everything, use `withdrawAll`. It claims pending transfers, renews what the operators
will renew, exits every spendable leaf, and tells you what stayed behind:

```kotlin
val quote: WithdrawAllQuote = wallet.quoteWithdrawAll(onChainAddress = "bc1q...")
// quote.spendableSats, quote.quotedFeeSats, quote.estimatedPayoutSats,
// quote.frozenSats, quote.unrenewedSats, quote.frozenFraction, quote.coversFee
val result: WithdrawAllResult = wallet.withdrawAll(onChainAddress = "bc1q...", maxFeeSats = quote.quotedFeeSats)
// result.txid, result.payoutSats, result.feeSats, result.frozenSats, result.unrenewedSats,
// result.lockedSats, result.unclaimedSats
```

The exited leaves stay in `satsBalance.owned` (as `locked`) until the operators apply the
sender's key tweak; `satsBalance.available` drops immediately. `satsBalance.frozen` reports sats
in leaves whose refund timelock is below 100 blocks (`SparkLeaf.isFrozen`), which the operators
will neither move nor renew and which only a unilateral exit can recover. Leaves at 100–199
blocks are renewable: they count as available, every spend path renews them first, and a drain
reports any the operators did not renew as `unrenewedSats`. `satsBalance.locked` reports sats
held by in-flight transfers, swaps and exits. `getSpendableLeaves()` (and
`SparkLeaf.isSpendable` / `isRenewable` / `isFrozen`) is the leaf set every spend path selects
from — use it or `satsBalance.available` for a "send everything" amount.

#### Leaves stranded by a watchtower exit

When a watchtower puts an ancestor's transaction on chain, the leaves under it leave the balance:
none of their pre-signed transactions can confirm any more. Their sats sit in an on-chain output
that the wallet and the operators can spend only together. List them and sweep them back:

```kotlin
for (leaf in wallet.getWatchtowerExitedLeaves()) {
    // leaf.recovery?.valueSats is what the sweep pays out from, before its fee.
    if (leaf.recovery == null) continue
    val txid = wallet.recoverAndBroadcastWatchtowerExitedLeaf(
        leafId = leaf.leafId,
        destinationAddress = "bc1q...",
        satsPerVbyte = 5,      // 1 to 150; the transaction is priced at 194 vB
    )
    println("swept ${leaf.leafId} in $txid")
}
```

Recovered leaves stay listed, as `WATCHTOWER_EXIT_RECOVERED`: the operators never see the
broadcast, so check the chain to know whether a sweep confirmed. To replace one that confirms
too slowly, recover it again at a higher fee; every sweep spends the same output.

### Tokens

```kotlin
import java.math.BigInteger

val token = wallet.createToken(
    tokenName = "Acme",
    tokenTicker = "ACME",
    decimals = 6u,
    maxSupply = BigInteger.valueOf(1_000_000),
    isFreezable = false,
)
val tokenIdentifier = requireNotNull(token.tokenIdentifier)
wallet.mintTokens(tokenIdentifier = tokenIdentifier, tokenAmount = BigInteger.valueOf(1_000))
val balances = wallet.getTokenBalances()

// Retrying with the same key resends the transaction the first call built: at most one transfer.
wallet.transferTokens(
    tokenIdentifier = tokenIdentifier,
    tokenAmount = BigInteger.valueOf(250),
    receiverSparkAddress = "spark1...",
    idempotencyKey = "order-42",
)
```

Token transactions use the operators' V3 format, as the reference SDK does: one
`broadcast_transaction` call, signed over the protohash of the partial transaction.
The operators no longer serve the older two-step flow, so
`SparkConfig(tokenTransactionVersion = TokenTransactionVersion.V2)` is refused with
`SparkError.InvalidArgument` before anything is signed or sent. Sends from one wallet never pick the same outputs: an output a send
picked stays locked for 30 s, or until the operators report it pending.

### Events & history

```kotlin
import kotlinx.coroutines.flow.collect

// Events until you stop collecting or close the wallet. The stream reconnects by itself
// (1 s doubling to 15 s, `Reconnecting` before each wait), claims pending transfers on every
// connection, and claims each incoming payment before reporting it as `TransferReceived`.
wallet.subscribeToEvents().collect { event ->
    when (event) {
        is SparkEvent.TransferReceived -> println("received ${event.transfer.valueReceivedSats} sats")
        is SparkEvent.Reconnecting -> println("retry #${event.attempt} in ${event.retryIn}: ${event.reason}")
        SparkEvent.Connected, is SparkEvent.TransferSent, is SparkEvent.DepositConfirmed -> Unit
    }
}

// History, 20 at a time: Spark transfers, Lightning payments, withdrawals and deposit claims
val transfers = wallet.getTransfers(
    direction = TransferDirection.BOTH,
    limit = 20,
    offset = 0,
)
```

### Privacy and viewer keys

```kotlin
// Hide the wallet's balance and transfers from public endpoints.
wallet.setPrivacyEnabled(true)

// Let one other key read them anyway, e.g. a backend that reads with the reference SDK's
// SparkReadonlyClient.createWithViewerKey. A new grant replaces the last; privacy stays on.
// The operators accept any key: one the viewer does not authenticate as reads a balance of 0.
// Derive it from the viewer's mnemonic (account 1 on mainnet, 0 on regtest, unless given):
val viewerKey = SparkWallet.viewerIdentityPublicKey(mnemonic = viewerMnemonic, network = SparkNetwork.MAINNET)
val settings = wallet.setViewerIdentityPublicKey(viewerKey)
println(settings.viewerIdentityPublicKey ?: "none")
wallet.clearViewerIdentityPublicKey()
```

### Webhooks

```kotlin
// The SSP calls an https URL when a flow finishes, signing each call with HMAC-SHA256 under the
// secret (16 characters at least). It keeps at most 5 webhooks a wallet and silently deletes
// the oldest for a sixth, and every copy is called for each event: register only a missing one.
val hookUrl = "https://api.example.com/spark-webhook"
if (wallet.listWebhooks().none { it.url == hookUrl }) {
    // Sent once: after an error, list again to see whether it was made.
    wallet.registerWebhook(
        url = hookUrl,
        secret = webhookSecret,
        eventTypes = listOf(
            SparkWalletWebhookEventType.LIGHTNING_RECEIVE_FINISHED,
            SparkWalletWebhookEventType.STATIC_DEPOSIT_FINISHED,
        ),
    )
}

// Stop the calls.
for (hook in wallet.listWebhooks().filter { it.url == hookUrl }) {
    wallet.deleteWebhook(hook.id)
}
```

## Networks

```kotlin
val mainnet = SparkConfig(network = SparkNetwork.MAINNET)
// Regtest on the hosted operators and SSP. One-time deposit claims and static-deposit refunds
// fetch transactions from a local explorer at http://localhost:3000.
val regtest = SparkConfig(network = SparkNetwork.REGTEST)

// Custom operators / SSP: a custom SSP needs its identity key too
val custom = SparkConfig(
    network = SparkNetwork.MAINNET,
    signingOperators = listOf(/* SigningOperatorConfig(...), https:// only on mainnet */),
    sspURL = "https://ssp.example/graphql",
    sspIdentityPublicKeyHex = "02...",
)
```

## Architecture

```
                  ┌─────────────────────────────────────┐
                  │              SparkWallet            │
                  └─────────────────────────────────────┘
                                    │
              ┌─────────────────────┼─────────────────────┐
              ▼                     ▼                     ▼
    ┌──────────────────┐  ┌──────────────────┐  ┌──────────────────┐
    │ Spark operators  │  │   SSP GraphQL    │  │ FROST signer     │
    │ (gRPC over HTTP/2)│ │  (HTTP/JSON)     │  │ (Rust, via JNI)  │
    └──────────────────┘  └──────────────────┘  └──────────────────┘
```

| File / package | Responsibility |
|---|---|
| `SparkWallet.kt`              | Public entry point, lifecycle, identity key |
| `SparkConfig.kt`              | Network / operator / SSP configuration |
| `SparkError.kt`               | Typed `sealed class` errors |
| `SparkSigner.kt`              | Identity-key signing (`SparkSignerProtocol`) |
| `KeyDerivation.kt`            | BIP-39 / BIP-32 derivation |
| `GrpcConnectionManager.kt`, `AuthRetryInterceptor.kt` | gRPC channels: deadlines, retry policy, re-authenticate-and-replay |
| `SspGraphQLClient.kt`         | SSP GraphQL transport + auth |
| `BIP39.kt`, `BIP39Wordlist.kt` | Mnemonic validation |
| `RawTransaction.kt`, `ByteReader.kt`, `BitcoinAddress.kt`, `Base58.kt`, `Bech32.kt`, `SparkAddress.kt` | Bounds-checked transaction parsing, address encoding/decoding |
| `BalanceService.kt`           | Balance queries, leaf management |
| `TransferService.kt`, `TransferQueryService.kt`, `ClaimTransferService.kt` | Spark-to-Spark send / claim / query |
| `LightningService.kt`, `Bolt11Invoice.kt` | BOLT-11 decoding, invoice + payment |
| `DepositService.kt`, `AddressService.kt` | One-time and static deposit addresses |
| `WithdrawalService.kt`, `CoopExitValidator.kt` | Verified cooperative on-chain exits, `withdrawAll` |
| `TransferLeafVerifier.kt`, `TokenTransactionValidator.kt`, `DepositMatcher.kt` | Verification of inbound transfers, token commits, deposit outputs |
| `RenewalService.kt`, `ConsolidationService.kt`, `RecoveryService.kt` | Leaf timelock renewal, consolidation, recovery snapshots |
| `TokenService.kt`, `TokenIdentifier.kt`, `TokenHashing.kt` | Token create / mint / burn / transfer / query |
| `SwapService.kt`              | SSP-mediated leaf denomination |
| `EventService.kt`             | Real-time event streaming (`Flow<SparkEvent>`) |
| `SettingsService.kt`          | Privacy mode, viewer keys, wallet settings |
| `WebhookService.kt`           | Wallet webhooks on the SSP |
| `FrostSigningHelper.kt`, `KeyTweakHelper.kt` | FROST round helpers |
| `frost/uniffi/spark_frost/`   | Generated UniFFI bindings — do not edit (`build-frost-android.sh` regenerates them, then `scripts/redact-frost-bindings.py` keeps secrets out of their `toString()`) |
| `Models.kt`                   | Public data types |
| `src/main/proto/`             | `.proto` source-of-truth |
| `src/main/jniLibs/`           | Precompiled FROST native libraries |

## Error handling

All public APIs throw `SparkError` — a `sealed class` extending `Exception`:

```kotlin
try {
    wallet.payLightningInvoice(paymentRequest = "lnbc...", maxFeeSats = 50)
} catch (e: SparkError) {
    when (e) {
        is SparkError.InsufficientBalance -> {
            // show user: need ${e.need}, have ${e.have}
        }
        is SparkError.AuthenticationFailed -> {
            // re-auth flow
        }
        is SparkError.FeeExceedsLimit -> {
            // the SSP quoted ${e.feeSats} sats, more than ${e.maxFeeSats} — nothing was signed
        }
        is SparkError.UntrustedResponse -> {
            // an SSP / coordinator response failed client-side verification — nothing was signed
        }
        is SparkError.LightningSendIncomplete -> {
            // the coordinator holds the leaves; retry with the same transferId (${e.transferId})
            // or reconcile via getTransferFromSsp
        }
        is SparkError.LightningSendRefused -> {
            // the SSP refused to pay: almost certainly unpaid, but pay again only once
            // resolveSendOutcome(e.transferId) reports NotSent, under a new transferId
        }
        is SparkError.SendOutcomeUnknown -> {
            // a Spark send may still complete: never pay again; retry under ${e.transferId}
            // or call resolveSendOutcome
        }
        is SparkError.TransferIdInUse -> {
            // a committed send already holds ${e.transferId}: check e.transfer before paying again
        }
        is SparkError.InvalidInvoice,
        is SparkError.InvalidAddress,
        is SparkError.InvalidMnemonic,
        is SparkError.InvalidArgument -> {
            // caller input problems
        }
        is SparkError.GraphqlError,
        is SparkError.FrostSigningFailed,
        is SparkError.MalformedTransaction -> {
            // protocol failures
        }
        else -> {
            // log and surface
        }
    }
} catch (e: io.grpc.StatusException) {
    // an operator failed or timed out
} catch (e: java.io.IOException) {
    // the SSP could not be reached or timed out
} catch (e: org.json.JSONException) {
    // the SSP answered something other than the JSON expected
}
```

Not every failure is a `SparkError`, and this list is not exhaustive. Notably, gRPC status
failures (for example a deadline after the default 60 s, once the retry policy is exhausted)
surface as `io.grpc.StatusException`, an SSP request that cannot connect or times out as
`java.io.IOException`, and an SSP answer that is not the JSON expected as
`org.json.JSONException`. A Lightning send already under way wraps them
(`SparkError.LightningSendIncomplete`).
`SparkError.GrpcError` means an operator address in the configuration is not a valid URL.

## Concurrency

- Every I/O method is `suspend`. Call from any coroutine scope.
- Real-time event subscription returns a `kotlinx.coroutines.flow.Flow<SparkEvent>`.
- gRPC channels are managed internally; `SparkWallet.close()` ends the wallet's event streams
  and shuts down channels — always call it (use `try`/`finally` or `use`-style scoping) to avoid
  leaking connections. The wallet stays usable afterwards: the next call reconnects, and new
  event streams are refused until `start()`, so an app that closes the wallet in the background
  calls `start()` and then `subscribeToEvents()` when it returns.
- The SDK is **not** main-thread-safe — never invoke `suspend` calls from
  `Dispatchers.Main` without offloading. Prefer `Dispatchers.IO`.

## ProGuard / R8

The SDK ships `consumer-rules.pro` (consumer ProGuard rules) so that apps minifying with
R8 do not need to manually keep gRPC, protobuf-lite, JNA, or BouncyCastle classes. If
you hit a `ClassNotFoundException` in release builds, please
[file an issue](https://github.com/p-i-g-g-y/spark-kotlin-sdk/issues) with the missing
class name.

## Security model

This is a self-custody wallet SDK. **Read [SECURITY.md](SECURITY.md) before shipping.**

Highlights:

- The host process is trusted — the SDK does not defend against a compromised app.
- The SSP and the coordinator are **not** trusted blindly: withdrawals verify the exit
  transaction before signing, inbound transfers verify the sender's signature before
  claiming, token commits verify the coordinator's final transaction, created invoices are
  checked against the requested hash and amount, and fees are capped by the caller.
- Mnemonic and account-key storage is the **app's responsibility**. Use the
  [Android Keystore](https://developer.android.com/training/articles/keystore) with
  `setUserAuthenticationRequired(true)` for production wallets.
- The bundled `.so` native libraries are documented with SHA-256 hashes and
  reviewer verification steps in [NATIVE_BINARIES.md](NATIVE_BINARIES.md); the
  rebuild pipeline lives in [CONTRIBUTING.md](CONTRIBUTING.md).
- The SDK has **not** yet undergone a third-party audit.

To report a vulnerability, do **not** open a public issue. Use private vulnerability
reporting on this repo or email `gm@orklabs.com`.

## Testing

### Unit tests (no network, no funds)

```bash
./gradlew :lib:testDebugUnitTest
```

These cover key derivation, BIP-39 vectors, raw-transaction parsing, address and BOLT-11
decoding, the cooperative-exit, token, claim and operator checks, transport policy, and
deterministic helpers — ported from the Swift SDK's offline suites with the same vectors.
They require no configuration.

A few of them exercise the FROST library (connector-refund sighashes, secret-share mapping,
ECIES). The bundled `.so` files are Android-only, so those are skipped unless
`SPARK_FROST_HOST_LIBRARY` points at a build of `spark-frost` for the host:

```bash
SPARK_FROST_HOST_LIBRARY=/path/to/libspark_frost.dylib ./gradlew :lib:testDebugUnitTest
```

### Integration tests (live network, real funds)

Integration tests connect to live Spark operators and submit real transactions. They
require funded test wallets and a device / emulator (`ANDROID_SERIAL` picks one when several
are connected); spending on-chain is opt-in per test:

```bash
ANDROID_SERIAL=emulator-5554 ./gradlew :lib:connectedDebugAndroidTest
```

> ⚠️ **Never commit funded mnemonics.** Move them to environment variables read at
> test time. See [CONTRIBUTING.md](CONTRIBUTING.md) for the test config pattern.

## Contributing

PRs welcome! See [CONTRIBUTING.md](CONTRIBUTING.md) for the dev setup, proto
regeneration, native rebuild via `build-frost-android.sh`, coding standards, and the
release process. Please read the [Code of Conduct](CODE_OF_CONDUCT.md) before
contributing.

A Swift implementation of the same protocol lives at
[`spark-swift-sdk`](https://github.com/p-i-g-g-y/spark-swift-sdk).

Generated API documentation is published to
[`p-i-g-g-y.github.io/spark-kotlin-sdk`](https://p-i-g-g-y.github.io/spark-kotlin-sdk/)
on every release tag.

## License

[MIT](LICENSE) © Piggy
