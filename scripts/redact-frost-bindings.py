#!/usr/bin/env python3
"""Keep secrets out of the toString() of the generated UniFFI records.

A Kotlin data class prints every property, and a ByteArray property every byte
(Arrays.toString), so `KeyPackage(secretKey=[...])` printed the key share it
holds. The bindings are generated, and build-frost-android.sh copies them in
fresh, so the overrides are added here, after generation. Running it again
changes nothing; RedactionTests fails if the overrides are missing.

Usage: scripts/redact-frost-bindings.py [path/to/spark_frost.kt]
"""

import pathlib
import re
import sys

DEFAULT = (
    pathlib.Path(__file__).resolve().parent.parent
    / "lib/src/main/kotlin/gy/pig/spark/frost/uniffi/spark_frost/spark_frost.kt"
)
MARKER = "// Spark SDK: no secret in toString()"

# What each record that holds a secret prints: its public parts only.
RENDERINGS = {
    "AdaptorSignatureResult": '"AdaptorSignatureResult(signature=<redacted>, adaptorPrivateKey=<redacted>)"',
    "KeyPackage": (
        '"KeyPackage(secretKey=<redacted>, publicKey=${`publicKey`.toPublicHex()}, '
        'verifyingKey=${`verifyingKey`.toPublicHex()})"'
    ),
    "SecretShareResult": '"SecretShareResult(threshold=${`threshold`}, index=${`index`}, share=<redacted>)"',
    "SigningNonce": '"SigningNonce(hiding=<redacted>, binding=<redacted>)"',
    "VerifiableSecretShareResult": (
        '"VerifiableSecretShareResult(threshold=${`threshold`}, index=${`index`}, share=<redacted>)"'
    ),
}

HELPER_SIGNATURE = "private fun ByteArray.toPublicHex(): String"
HELPER = f"""
// Spark SDK: hex of the public bytes the toString() overrides above show
// (scripts/redact-frost-bindings.py).
{HELPER_SIGNATURE} = joinToString("") {{ "%02x".format(it) }}
"""


def redact(source: str) -> str:
    for name, rendering in RENDERINGS.items():
        record = re.compile(
            r"^data class " + name + r" \(\n(?:.*\n)*?\) \{\n((?:.*\n)*?)(    companion object\n\}\n)",
            re.MULTILINE,
        )
        match = record.search(source)
        if match is None:
            sys.exit(f"redact-frost-bindings: no data class {name} in the bindings")
        if MARKER in match.group(1):
            continue
        override = (
            f"    {MARKER}, which a data class gives every byte of a\n"
            "    // ByteArray (scripts/redact-frost-bindings.py; RedactionTests).\n"
            "    override fun toString(): String =\n"
            f"        {rendering}\n"
            "\n"
        )
        source = source[: match.start(2)] + override + source[match.start(2) :]
    if HELPER_SIGNATURE not in source:
        source = source.rstrip("\n") + "\n" + HELPER
    return source


def main() -> None:
    path = pathlib.Path(sys.argv[1]) if len(sys.argv) > 1 else DEFAULT
    original = path.read_text()
    redacted = redact(original)
    if redacted != original:
        path.write_text(redacted)


if __name__ == "__main__":
    main()
