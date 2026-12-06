# The Conformance Program

The post-quantum migration of the monero library stack is a conformance problem, not a
cryptography problem: the algorithms are specified and the implementations exist, and what is
missing is the machine-checked proof that every implementation of every language answers the same
bytes. This document is the seed of that program: the test-vector format everything shares, the
conformance levels an implementation declares, and the registry the algorithms land in.

## The universal test-vector format

One JSON shape carries every vector, whatever generated it: the NIST ACVP suites, the captured
responses of a live server, the fixtures that two implementations hold each other to.

```json
{
  "algorithm": "ml-kem-768",
  "parameterSet": "768",
  "direction": "decapsulate",
  "input": { "privateKey": "hex", "ciphertext": "hex" },
  "expected": { "sharedSecret": "hex" },
  "failureMode": null,
  "provenance": { "source": "post-quantum-cryptography/KAT", "entry": "count = 0", "suite": "kat_MLKEM_768.rsp" }
}
```

A negative vector carries its `failureMode` — the rejection it must answer — and no `expected`.
A differential vector names the two implementations that hold each other in its provenance. Every
runner of every language reads this one shape, which is what makes a vector written for the kotlin
suite the proof of the c implementation too.

The format is live in this repository: `bin/pq_vectors.py` compiles the official suites into it,
the vectors sit under `src/test/resources/pq/vectors/`, and `MoneroPqVectorTest` runs them — the
five entries of the ML-KEM-768 suite and the differential fixture of the c abi, every one a JSON
file the schema above names. A new vector is a new file, not a new test.

## The conformance levels

An implementation declares the level it has proven, and the badge is machine-checked, not
asserted:

- **Level 0, the known answers.** The positive vectors pass: the implementation answers the
  bytes the spec's suites name.
- **Level 1, the rejections.** The negative vectors pass: the malformed inputs fail, and they
  fail uniformly — every rejection path answers the same message shape, because the error paths
  are where cryptography leaks.
- **Level 2, the properties.** The invariant suite passes: the round trips, the malleability
  resistance, the boundary domains, the deterministic recomputations, generated, not enumerated.
- **Level 3, the timing.** The constant-time attestation passes: the secret-touching functions
  answer within the statistical bounds that a dudect-style harness accepts.
- **Level 4, the equivalence.** The differential passes: this implementation and the reference
  answer the same bytes for the same inputs, per commit, in both directions.

The hybrid envelope of `MoneroPq` and the c abi of monero-c hold level 4 against each other for
the envelope flow, and level 0 against the official ML-KEM-768 suite, which is where the program
starts from.

## The algorithm registry

The versioned registry of what an envelope can be built from: the algorithm id, the parameter
set, the key-format prefix, the combiner definition, and the vectors that pin it. The hybrid
X25519 + ML-KEM-768 envelope is the first entry:

| id | suite | key formats | combiner | version byte |
| --- | --- | --- | --- | --- |
| `hybrid-x25519-mlkem768-aes256gcm` | X25519 + ML-KEM-768 | X.509 / PKCS#8 + the raw spec encodings | HKDF-SHA256, salt `MoneroPq-Hybrid-Envelope-v1` | `0x01` |

A later suite — a stronger combiner, ML-KEM-1024, a signature scheme for the attestation layer —
lands as a new registry entry with its own version byte and its own vectors. The reader that
meets a version it does not know answers the uniform failure. No migration rewrites the callers:
the registry is the whole of what changes.

## What each language holds

The kotlin suite of this repository is the first vertical: the KAT against the official vectors,
the property suite, the JDK interop differential, and the cross-implementation fixture with the c
abi. The c suite of monero-c holds the same fixture and its own round trips. Every further
language of the stack — c#, python, dart, typescript — is the same shape against the same
vectors, which is what makes each one a contribution lane instead of a project.
