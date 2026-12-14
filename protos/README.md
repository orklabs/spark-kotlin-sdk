# Protos

`spark_descriptors.pb` is the Spark protocol as a protobuf `FileDescriptorSet`. It holds
`spark.proto`, `spark_token.proto`, `spark_authn.proto`, `common.proto` and `multisig.proto`,
with their imports. `scripts/vendor-protos.sh` prints those five back as the `.proto` files in
`lib/src/main/proto`, which the Gradle protobuf plugin compiles, and checks that the printed files
compile to the same descriptors.

| | |
|---|---|
| Source | `@buildonspark/spark-sdk` 0.17.0 on npm (published 2026-12-03), `src/spark-wallet/proto-descriptors.ts` |
| Tarball integrity | `sha512-/jfP0MWKQeuSQ5JueoB0vpevnEXn3Pom/Ye1PThQjpKyfBwQUGzplgoHNJwLpwpX/toWttFCSyM4sOh1mMp1zQ==`, the registry's `dist.integrity` |
| `spark_descriptors.pb` SHA-256 | `927ac46e3028406ef4296ffca17c6dae657b10dba5048d0981c01e9f1e64596d` |

It is the same file as spark-swift-sdk's `Protos/spark_descriptors.pb`.

The `.proto` files used to come from the `buildonspark/spark` GitHub mirror, last at `0b3a32a`
(2026-08-24). The mirror has not synced since, and the npm package ships only this descriptor
set, the same one the reference SDK reads its field numbers from.

A descriptor set carries no comments, so the printed files have none. The documented fields are
in the package's TypeScript bindings, `src/proto/*.ts`.

The printed files add three Kotlin-only options the set does not carry, and the check ignores
them:

- `spark_token.proto`: `java_package = "spark_token"` and `java_multiple_files = true`, so its
  messages are top-level classes in package `spark_token`;
- `multisig.proto`: `java_package = "spark_multisig"`, because protoc's Kotlin DSL writes the
  package name inside extensions of `SigningAuthority`, where its `multisig` field shadows it and
  the generated code does not compile.

`validate/validate.proto` is not printed: the vendored copy keeps its comments, and the script
checks that it still matches the set.

To read the set as text:

```bash
protoc -I"$(brew --prefix)/include" -Ilib/src/main/proto \
  --decode=google.protobuf.FileDescriptorSet \
  google/protobuf/descriptor.proto validate/validate.proto < protos/spark_descriptors.pb
```

To update it, see "Regenerating Protobufs" in `CONTRIBUTING.md`.
