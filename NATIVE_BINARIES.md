# Native binaries

This SDK ships precompiled native libraries that implement the FROST threshold
signing protocol. They are loaded at runtime by the
[`gy.pig.spark.frost.uniffi.spark_frost`](lib/src/main/kotlin/gy/pig/spark/frost/uniffi/spark_frost)
package via [JNA](https://github.com/java-native-access/jna).

> ⚠️ **Security-critical.** These binaries operate on private key material. Treat
> any change to them with the same care as a change to `SparkSigner.kt` —
> reviewer-required, hash-verified, sourced from a pinned upstream commit.

## What's shipped

| File | ABI | Architecture | Android-only | Size |
|---|---|---|---|---|
| `lib/src/main/jniLibs/arm64-v8a/libspark_frost.so` | `arm64-v8a` | ARMv8 64-bit | ✅ | 3 209 856 bytes |
| `lib/src/main/jniLibs/arm64-v8a/libuniffi_spark_frost.so` | `arm64-v8a` | _alias of the above_ | ✅ | 3 209 856 bytes |
| `lib/src/main/jniLibs/armeabi-v7a/libspark_frost.so` | `armeabi-v7a` | ARMv7 32-bit | ✅ | 2 487 800 bytes |
| `lib/src/main/jniLibs/armeabi-v7a/libuniffi_spark_frost.so` | `armeabi-v7a` | _alias of the above_ | ✅ | 2 487 800 bytes |
| `lib/src/main/jniLibs/x86/libspark_frost.so` | `x86` | Intel 32-bit (emulator) | ✅ | 3 273 900 bytes |
| `lib/src/main/jniLibs/x86/libuniffi_spark_frost.so` | `x86` | _alias of the above_ | ✅ | 3 273 900 bytes |
| `lib/src/main/jniLibs/x86_64/libspark_frost.so` | `x86_64` | Intel 64-bit (emulator) | ✅ | 3 288 160 bytes |
| `lib/src/main/jniLibs/x86_64/libuniffi_spark_frost.so` | `x86_64` | _alias of the above_ | ✅ | 3 288 160 bytes |

**Why two names per ABI?** UniFFI's generated Kotlin bindings call
`Native.load("uniffi_spark_frost")`, but the Rust `cdylib` produced by
`spark-frost-uniffi` is named `spark_frost`. We ship the same bytes under both
names so JNA's library lookup resolves either way. The two files in each ABI
directory are byte-identical copies (verify with the table below).

**16 KB ELF alignment.** All four binaries are built with
`RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"` so they pass the Play Store
16 KB page-size requirement (mandatory from 2025-11-01).

## SHA-256 of currently shipped binaries

Recorded on **2026-12-14**. Regenerate with:

```bash
find lib/src/main/jniLibs -name "*.so" | sort | xargs shasum -a 256
```

```
16a77a3906b0c63b43cd636516dd32e63d12ef81e884f96e08466efb074e9768  lib/src/main/jniLibs/arm64-v8a/libspark_frost.so
16a77a3906b0c63b43cd636516dd32e63d12ef81e884f96e08466efb074e9768  lib/src/main/jniLibs/arm64-v8a/libuniffi_spark_frost.so
160bf637a01d768fa6be703038d5f2dfbbe55a4e9ac8384d451a79aaffd3ca15  lib/src/main/jniLibs/armeabi-v7a/libspark_frost.so
160bf637a01d768fa6be703038d5f2dfbbe55a4e9ac8384d451a79aaffd3ca15  lib/src/main/jniLibs/armeabi-v7a/libuniffi_spark_frost.so
0b514728ecba888a3d2868f791681cef88c35e321deb72662c4794432adbd64a  lib/src/main/jniLibs/x86/libspark_frost.so
0b514728ecba888a3d2868f791681cef88c35e321deb72662c4794432adbd64a  lib/src/main/jniLibs/x86/libuniffi_spark_frost.so
3fe3d42014adbc2cd5ae1b92942bd10c2466d1b3ec3d41f8b96a888a670df0ca  lib/src/main/jniLibs/x86_64/libspark_frost.so
3fe3d42014adbc2cd5ae1b92942bd10c2466d1b3ec3d41f8b96a888a670df0ca  lib/src/main/jniLibs/x86_64/libuniffi_spark_frost.so
```

## Upstream provenance

These binaries are compiled from the `spark-frost-uniffi` crate inside the
[`buildonspark/spark`](https://github.com/buildonspark/spark) repository, with
the auditable adaptor-v2 patch in-tree:

- **Upstream commit:** `467d3893d06d6d4c3c2d0c4ea83409ae9c6e9647`
- **Patch applied:** [`scripts/patches/spark-frost-adaptor-v2.patch`](scripts/patches/spark-frost-adaptor-v2.patch)
  (pins `lightsparkdev/frost` to `0248c4be09f878cac5c284244da36ef3a185b001` and
  exposes `adaptor_v2` in `spark-frost` / `spark-frost-uniffi`)
- **Build date:** `2026-12-14`
- **Build environment:** `Docker rust:1.88-bookworm` (`signer/rust-toolchain.toml` → Rust `1.92.0`) + `Android NDK r27c`

Subsequent updates follow the same process — see
[CONTRIBUTING.md → "Rebuilding the FROST native libraries"](CONTRIBUTING.md#rebuilding-the-frost-native-libraries).

## How a reviewer verifies the binaries

Anyone — auditor, security researcher, downstream integrator — can independently
verify that the shipped `.so` files match the upstream Rust source.

### 1. Verify SHA-256 of the shipped files

```bash
cd spark-kotlin-sdk
find lib/src/main/jniLibs -name "*.so" | sort | xargs shasum -a 256
```

Compare against the manifest above. Any mismatch means the binaries have been
tampered with locally — re-clone before continuing.

### 2. Reproduce the build

Requires Docker with ~6 GB free disk. The build is fully containerised so the
host OS doesn't matter:

```bash
./build-frost-android.sh
find lib/src/main/jniLibs -name "*.so" | sort | xargs shasum -a 256
```

The output should match the manifest **bit-for-bit** when both:

- The upstream `buildonspark/spark` commit is the one recorded above, and
- The build is run on the same `rust:1.88-bookworm` Docker base image with
  Android NDK r27c.

`./build-frost-android.sh` pins `SPARK_COMMIT_SHA` to the exact upstream commit
recorded above and applies `scripts/patches/spark-frost-adaptor-v2.patch`
automatically. To test a different upstream commit, pass
`SPARK_COMMIT_SHA=<sha> ./build-frost-android.sh`.

### 3. Read the source

The `spark-frost-uniffi` crate lives at
`signer/spark-frost-uniffi/` inside the
[`buildonspark/spark`](https://github.com/buildonspark/spark) repository. The
public Rust API surface — what UniFFI exposes to Kotlin — is in
`signer/spark-frost-uniffi/src/spark_frost.udl`.

## Reporting a tampered or malicious binary

Do **not** open a public issue. Follow
[SECURITY.md](SECURITY.md) — email `gm@orklabs.com` or use GitHub's private
vulnerability reporting form.

## Why not download the binaries at build time instead?

Two reasons:

1. **Reproducibility.** A consumer building the AAR gets exactly the bytes the
   maintainers built and reviewed. A download step introduces a moving target
   (CDN, mirror, rebuild) that a malicious actor could intercept.
2. **Offline / air-gapped builds.** Several integrators have asked for fully
   offline builds; shipping the binaries in-tree satisfies that.

The trade-off is repository size (~14 MB of `.so` files compressed in git). We
consider that an acceptable cost for a wallet SDK.
