# Monocypher (vendored)

SHARE64 uses [Monocypher](https://monocypher.org) 4.0.2 for its cryptography: X25519 key exchange,
XChaCha20-Poly1305 encryption and BLAKE2b hashing. The two source files here are **unmodified** copies of
`src/monocypher.c` and `src/monocypher.h` from the upstream tag `4.0.2`
(https://github.com/LoupVaillant/Monocypher/tree/4.0.2). The license is in `LICENCE.md` (BSD-2-Clause or CC0).

SHA-256 of the files as vendored:

```
02174117935699d418443c75a558a287deb06ef8cf7c1adced61d9047d2f323d  monocypher.c
fcaf6ed771358bb4f40fba016f6518ae86ec02b1b877d2cc35ad92d3a26fd7b3  monocypher.h
a5781770269d2516e52ba4863f790c10a16da4089a1e81823aee19ff1e9026b0  LICENCE.md
```

To check them, download the same files from the tag above and compare. To upgrade, replace both files,
update this list, and run the host test suite (`core-cpp/src/hosttest`), whose known-answer tests will catch
any change in behaviour.
