#!/usr/bin/env bash
#
# Vendors the Spark protos from the reference TypeScript SDK's npm package and regenerates the
# .proto files in lib/src/main/proto, which the Gradle protobuf plugin compiles.
#
# The package ships the protos as a FileDescriptorSet, base64-encoded in
# src/spark-wallet/proto-descriptors.ts. This script only reads the tarball: nothing in it runs.
# The set is kept in protos/spark_descriptors.pb (provenance in protos/README.md), and
# scripts/print-protos.py prints it back as .proto files. The printed files are then compiled and
# checked to give the same descriptors, apart from the Kotlin-only options below.
#
# Usage:
#   npm pack @buildonspark/spark-sdk@0.17.0     # npm checks the registry's integrity hash
#   ./scripts/vendor-protos.sh buildonspark-spark-sdk-0.17.0.tgz
#
#   ./scripts/vendor-protos.sh                  # regenerate from protos/spark_descriptors.pb
#
# Prerequisites: protoc with its well-known types (brew install protobuf; set PROTOC_INCLUDE if
# they are not in protoc's ../include) and python3.
#
# validate/validate.proto is not printed: the vendored copy keeps its comments, and the check
# below confirms it still matches the set.
#
set -euo pipefail

SDK_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DESCRIPTORS="$SDK_ROOT/protos/spark_descriptors.pb"
PROTO_DIR="$SDK_ROOT/lib/src/main/proto"
PRINTER="$SDK_ROOT/scripts/print-protos.py"
PROTOC_INCLUDE="${PROTOC_INCLUDE:-$(dirname "$(command -v protoc)")/../include}"
FILES=(spark.proto spark_token.proto spark_authn.proto common.proto multisig.proto)

# Kotlin-only options. spark_token.proto's messages are top-level classes in package spark_token.
# multisig.proto gets its own Java package because protoc's Kotlin DSL writes the package name
# inside extensions of SigningAuthority, where its `multisig` field shadows it and the generated
# code does not compile.
KOTLIN_OPTIONS=(
    --option 'spark_token.proto:java_package="spark_token"'
    --option 'spark_token.proto:java_multiple_files=true'
    --option 'multisig.proto:java_package="spark_multisig"'
)

if [ $# -ge 1 ]; then
    tarball="$1"
    version="$(tar -xzOf "$tarball" package/package.json | sed -n 's/^  "version": "\(.*\)",$/\1/p')"
    extracted="$(mktemp)"
    trap 'rm -f "$extracted"' EXIT
    tar -xzOf "$tarball" package/src/spark-wallet/proto-descriptors.ts \
        | sed -n 's/^ *"\([A-Za-z0-9+/=]*\)";$/\1/p' \
        | base64 --decode > "$extracted"
    if [ ! -s "$extracted" ]; then
        echo "No descriptor set found in $tarball" >&2
        exit 1
    fi
    mkdir -p "$(dirname "$DESCRIPTORS")"
    mv "$extracted" "$DESCRIPTORS"
    echo "Vendored the descriptor set of @buildonspark/spark-sdk $version"
fi

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

# Text format, with validate's field options decoded by name.
decode() {
    protoc -I"$PROTOC_INCLUDE" -I"$PROTO_DIR" --decode=google.protobuf.FileDescriptorSet \
        google/protobuf/descriptor.proto validate/validate.proto
}

# Print into a scratch directory, next to the vendored validate.proto, and replace the vendored
# files only once the printed ones are shown to compile to the same descriptors.
decode < "$DESCRIPTORS" > "$work/reference.txt"
mkdir -p "$work/proto/validate"
cp "$PROTO_DIR/validate/validate.proto" "$work/proto/validate/"
python3 -I "$PRINTER" print "$work/reference.txt" "$work/proto" "${FILES[@]}" "${KOTLIN_OPTIONS[@]}"

protoc -I"$work/proto" -I"$PROTOC_INCLUDE" --include_imports --descriptor_set_out="$work/printed.pb" "${FILES[@]}"
decode < "$work/printed.pb" > "$work/printed.txt"
python3 -I "$PRINTER" compare "$work/reference.txt" "$work/printed.txt" "${FILES[@]}" validate/validate.proto \
    --ignore-option java_package --ignore-option java_multiple_files
for file in "${FILES[@]}"; do
    cp "$work/proto/$file" "$PROTO_DIR/$file"
done
echo "Printed ${FILES[*]}: they compile to the descriptor set's descriptors, apart from the Kotlin-only options"

shasum -a 256 "$DESCRIPTORS"
