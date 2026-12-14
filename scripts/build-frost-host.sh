#!/usr/bin/env bash
set -euo pipefail

# Build a host native `libspark_frost.{so,dylib}` from the exact pinned upstream
# `buildonspark/spark` commit and in-tree adaptor-v2 patch used for the Android
# `.so` libraries. Pass the output path in `SPARK_FROST_HOST_LIBRARY` so JVM
# unit tests execute every native FROST test instead of skipping them.

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
SPARK_COMMIT_SHA="${SPARK_COMMIT_SHA:-467d3893d06d6d4c3c2d0c4ea83409ae9c6e9647}"
PATCH_FILE="$REPO_DIR/scripts/patches/spark-frost-adaptor-v2.patch"

case "$(uname -s)" in
    Darwin) LIB_NAME="libspark_frost.dylib" ;;
    Linux)  LIB_NAME="libspark_frost.so" ;;
    *)
        echo "Unsupported host OS: $(uname -s)" >&2
        exit 1
        ;;
esac

OUT_PATH="${1:-$REPO_DIR/build/host-frost/$LIB_NAME}"

if [[ ! -f "$PATCH_FILE" ]]; then
    echo "Missing patch file: $PATCH_FILE" >&2
    exit 1
fi

WORK_DIR="$(mktemp -d)"
trap 'rm -rf "$WORK_DIR"' EXIT

echo "==> Sparse-cloning buildonspark/spark@${SPARK_COMMIT_SHA}..."
git init -q "$WORK_DIR/spark"
git -C "$WORK_DIR/spark" remote add origin https://github.com/buildonspark/spark.git
git -C "$WORK_DIR/spark" config core.sparseCheckout true
git -C "$WORK_DIR/spark" sparse-checkout set signer protos
git -C "$WORK_DIR/spark" fetch -q --depth 1 --filter=blob:none origin "$SPARK_COMMIT_SHA"
git -C "$WORK_DIR/spark" checkout -q FETCH_HEAD

echo "==> Applying $(basename "$PATCH_FILE")..."
git -C "$WORK_DIR/spark" apply "$PATCH_FILE"

cd "$WORK_DIR/spark/signer"
if ! grep -q '"spark-frost-uniffi"' Cargo.toml; then
    sed -i.bak 's/# *"spark-frost-uniffi"/"spark-frost-uniffi"/' Cargo.toml
    rm -f Cargo.toml.bak
fi

echo "==> Building release spark-frost-uniffi for host ($(uname -s)/$(uname -m))..."
cargo build --release -p spark-frost-uniffi

BUILT_LIB="$WORK_DIR/spark/signer/target/release/$LIB_NAME"
if [[ ! -f "$BUILT_LIB" ]]; then
    echo "Expected built library not found: $BUILT_LIB" >&2
    exit 1
fi

mkdir -p "$(dirname "$OUT_PATH")"
cp -f "$BUILT_LIB" "$OUT_PATH"
echo "==> Host FROST library written to: $OUT_PATH"
if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$OUT_PATH"
else
    shasum -a 256 "$OUT_PATH"
fi
