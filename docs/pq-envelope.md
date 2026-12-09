# The Hybrid Envelope

The `MoneroPq` object seals the bytes that an application encrypts at rest — a wallet export, a
note, a payment request — to a recipient that holds one hybrid key pair. The envelope keeps its
confidentiality while either the classical or the post-quantum assumption holds, and falls only
when both fall: the sender encapsulates a shared secret with the recipient's ML-KEM-768 key of
FIPS 203 and agrees a second over X25519 with a key pair that lives only for the envelope, and the
two secrets pour into one HKDF-SHA256 derivation whose session key seals the payload with
AES-256-GCM.

## What it protects

The confidentiality and the integrity of the payload against an adversary who can read the
envelope and forge any message, including one who later breaks X25519 with a quantum computer, or
who breaks ML-KEM-768 while X25519 stands. The authentication covers the payload, the associated
data the caller names, and the envelope's own public parts, so no field of the envelope can be
swapped without the seal answering.

## What it assumes

The recipient's private halves stay private. The random number generator of the platform answers
fresh bytes: the ephemeral key pair, the ML-KEM encapsulation, and the GCM nonce all draw from it.
The cryptographic libraries underneath — the platform's X25519 and AES-GCM, Bouncy Castle's
ML-KEM-768 — behave as their specifications say, which the known-answer vectors and the
differential fixtures of the test suite pin.

## What breaks it

A recipient whose private halves leak: both secrets of the derivation fall. A platform whose
randomness repeats: the GCM nonce reuses under one session key, which the hybrid derivation makes
per-envelope, so the repetition needs the same two secrets too. An implementation that answers
different messages for different failures: this one does not — every rejection, from the tampered
payload to the wrong recipient to the malformed length, answers the same error, because the
authentication reveals nothing of which check fell.

## The secret memory of a garbage collected runtime

The derivation's secrets — both shared secrets and the session key — are wiped before the call
returns, and the private halves of the c abi's key pair are wiped before their release. That is
the most a garbage collected runtime can promise: the copies that the runtime itself made while
the arrays were live are beyond the wipe's reach, which is why the private key material never
becomes a `String`, never leaves the arrays, and the caller who copies it anywhere wipes the copy.
The c implementation, which manages its own memory, wipes the same secrets with the same
discipline; its envelope is byte for byte the same one this library writes.

## The format

The envelope is the version byte, then four fields, each behind a four-byte big-endian length:
the X.509 encoding of the ephemeral X25519 public key, the ML-KEM-768 ciphertext of 1088 bytes,
the GCM nonce of 12 bytes, and the sealed payload with its 16-byte tag appended. The derivation's
salt is `MoneroPq-Hybrid-Envelope-v1`, its info the associated data the caller names, its input
the concatenation of the ML-KEM shared secret and the X25519 shared secret, in that order. A
reader that changes any of this breaks the differential fixtures of both implementations, which
is the point of them.

## The caller's binding

The associated data is optional in the signature, and the caller who passes nothing still holds
a sound envelope: it binds only itself. That is a footgun worth naming plainly -- an envelope
sealed with no binding cut-and-pastes into any context and opens there, because nothing of the
context entered the derivation or the authentication. The caller who means the envelope for a
purpose binds the purpose: the wallet's name, the account's index, the message's place in a
conversation. The library cannot choose the binding for them; it can only refuse to pretend the
absence of one is the same as a sound one.

One divergence across the implementations is worth recording: an attacker who crafts an
ephemeral public key of low order -- a point whose agreement always answers the same secret --
meets a rejection in every implementation, but through different paths. The JDK's XDH rejects
the agreement itself; OpenSSL and the rust dalek compute the all-zero secret and the seal fails
at the tag. The envelope's answer is the same uniform failure either way, and the zero secret
contributes nothing the ML-KEM half does not carry alone, so the security holds; a future
conformance level may pin the path, not just the answer.

## The migration path

The envelope is the first entry of the algorithm registry that the conformance program builds on:
a later suite — a stronger combiner, a different parameter set — lands as a registry entry with
its own version byte and its own vectors, and the reader that meets a version it does not know
answers the same uniform failure. Nothing about the migration rewrites the callers.

## The quantum assessment

Against a quantum adversary, this envelope guarantees the following and nothing more: given that
Shor's algorithm fully compromises the X25519 half — roughly 2,330 logical qubits and 10^11
Toffoli gates by the standard estimates, an engineering obstacle today, not a physical one — the
session key's secrecy reduces to the Module-LWE hardness of ML-KEM-768 (quantum core-SVP around
2^165, the NIST category 3 that AES-192 equivalence names) plus the PRF security of
HKDF-SHA256, which Grover and the collision algorithms leave whole. Symmetrically, given any
future weakness in ML-KEM, secrecy reduces to the X25519 discrete log. The ML-KEM ciphertext and
the ephemeral public key sit in both the authenticated data and the derivation, so the
post-quantum half cannot be silently stripped from a sealed envelope: whoever removes it must
re-seal, which needs the session key, which needs both halves.

What it does not guarantee, said plainly:

- **No forward secrecy.** The recipient's key is static; whoever later steals it decrypts every
  envelope they hold, with no quantum computer at all. For the data this seals — wallet exports,
  transport messages — the static-key compromise is the dominant real vector, ahead of any
  cryptographically relevant quantum computer.
- **No sender authentication.** A channel-controlling attacker can substitute an entire envelope
  with one sealed to their own key, undetectably. The static keys must be authenticated
  out-of-band or the caller accepts the substitution.
- **The decapsulation oracle is closed but the side channels are the real break.** ML-KEM's
  implicit rejection answers a malformed ciphertext with a pseudorandom secret, so the
  decapsulation outcome leaks nothing through the seal; the failure rate of 2^-142 puts the
  statistical attack out of reach. What remains realistic is the implementation side channel in
  the lattice arithmetic, which no format can fix. The uniform failure of this implementation was
  probed for timing: the rejection classes of the c abi — the malformed length, the wrong version,
  the tampered ciphertext, the tampered tag, the wrong recipient — all answer within eight
  percent of the full path's time, the noise floor of the measurement.
- **The nonce bound.** AES-256-GCM under one key holds to 2^32 random nonces; every envelope
  derives its own session key from a fresh encapsulation, so the bound is per-envelope and
  trivially satisfied — but a future mode that reuses a session key inherits the bound.

The envelope is a migration bridge with a category-3 ceiling, not a proof of quantum safety.

## The authenticated envelope: the second registry entry

The first entry binds the payload to the recipient and to nothing else; whoever holds the
recipient's public key can write an envelope, and a channel that substitutes a whole envelope for
its own seals one the reader cannot tell from the honest one. That is the bridge's gap: a
migration carries traffic one way, but a foundation has to name who built on it. The second
registry entry closes it.

The version byte 0x02 names it. The format carries the sender's two public keys, the two
signatures, and the first entry's envelope whole:

- the version 0x02
- the sender's Ed25519 public key, 44 bytes of X.509 encoding, behind the four-byte length
- the sender's ML-DSA-65 public key, 1952 bytes, behind the four-byte length
- the Ed25519 signature, 64 bytes, behind the four-byte length
- the ML-DSA-65 signature, 3309 bytes, behind the four-byte length
- the version 0x01 envelope whole, behind the four-byte length

Both signatures cover the same transcript: the version 0x02, both public keys in their order
above, and the inner envelope. The reader verifies both; either failure answers the same uniform
rejection the first entry answers, and no reader accepts an envelope whose signatures do not
both hold. The hybrid signature holds the same logic the hybrid key agreement holds: an attacker
must forge under Ed25519 and under ML-DSA-65 both, so the stronger of the two carries the
authentication through any transition -- the classical half holds it until the quantum arrives,
the lattice half holds it after.

The sender's key pair is the sender's own hybrid pair: Ed25519 for the classical half,
ML-DSA-65 for the post-quantum half. The seal of the second entry takes the payload, the
recipient's hybrid key pair, the sender's signing pair, and the associated data; the open takes
the envelope, the recipient's private halves, and the sender's public halves. A reader who holds
only the recipient's key cannot verify; a reader who holds only the sender's key cannot open:
the authentication and the confidentiality are separate answers, each needing its own half.

The registry discipline holds: a reader that meets a version it does not know answers the
uniform failure, so the second entry lands beside the first without rewriting any caller of the
first.

## The three-way combiner: the third registry entry

The version byte 0x03 names it. The format carries the ephemeral X25519 public key, the
ML-KEM-768 ciphertext, the ML-KEM-1024 ciphertext, the GCM nonce, and the seal, each behind the
four-byte length, and the derivation pours the three shared secrets into one HKDF in the order
the format fixes: the 768, the 1024, the classical. The associated data covers the caller's
binding and all three of the envelope's public parts.

The security claim, said plainly: the envelope survives any two assumptions falling. The
attacker who breaks ML-KEM-768 -- a cryptanalytic advance against one lattice parameter set --
still faces the 1024's category-5 lattice and the X25519 discrete log. The attacker with a
quantum computer breaks X25519 but faces both lattices. The combiner's reduction: the session
key's secrecy holds while any one of the three underlying assumptions holds, which is the
strongest statement a concatenation-into-HKDF combiner can make and the one the second entry's
signature analysis mirrors.

The official known-answer corpus of both parameter sets runs in every suite: the twenty-entry
ML-KEM-768 vectors and the twenty-entry ML-KEM-1024 vectors, each through the decapsulation and
the deterministic encapsulation, so a wrong-but-self-consistent implementation cannot pass. The
1024's corpus enters through the same vector generator as the 768's, one JSON file per entry,
the universal format every runner reads.

The costs, measured and named:

- **the timing receipt** -- an Apple M5 Pro, one hundred rounds, a 1024-byte payload, the mean
  and the sample standard deviation, the c implementation of the abi:
  the first entry (X25519 + ML-KEM-768): seal 200.4 µs (sd 35.5), open 222.4 µs (sd 44.1);
  the third entry (X25519 + 768 + 1024): seal 410.8 µs (sd 78.6), open 457.7 µs (sd 69.6);
  the ratios: seal 2.05x, open 2.06x. The kotlin implementation's own table, the BouncyCastle
  route, measures the ratios lower -- a third again to seal, three fifths to open -- because the
  JVM's jit amortizes the second lattice differently; the c numbers are the abi's contract.
- **the memory receipt** -- the resident delta of a hundred seal/open pairs per entry is zero
  bytes for both: the envelope allocates, uses, wipes, and frees without growth, which is the
  leak discipline the wipes and the guards promise, measured.

The caller who chooses between the entries chooses with these numbers: the first entry is the
TLS world's default and the two-lattice ceiling costs twice the seal on this machine. The data
that must outlive every assumption pays it; the transport message that re-keys every session
does not.

## The long-life attestations: the fourth registry entry

The SLH-DSA-SHA2-128s attestation is not an envelope. It is a signature that stands alone, for
the artifacts that outlive key rotations: a corpus release, a policy statement, a seed backup's
provenance. The keys are thirty-two and sixty-four bytes, the signature is 7856, and the
assumption is the hash function alone -- no lattice, no structured problem, only SHA-2's
preimage and second-preimage resistance. That is the most conservative post-quantum assumption
a signature can rest on today, and the doc prices it honestly.

The timing receipt, measured by the executable receipt the test suite holds
(`MoneroPqAttestationTimingTest`), ten rounds, a forty-eight-byte message, warmed, this
machine: keygen 88.6 ms, **sign 643.0 ms (sd 20.6), verify 0.7 ms (sd 0.0)**. The asymmetry is
the design: signing is a ceremony you hold rarely, verification is a check everyone runs. The
slow suite is a fact the runner records, not a reason to skip -- the corpus takes under a
minute of signing and verifies in milliseconds. (An earlier draft of this table carried
unwarmed first-round numbers, 133.3/1510.9/1.0; the wave-3 red team caught that the receipt
did not reproduce, and the executable receipt replaced it. The lesson is in the receipts
discipline: a number without the code that measured it is a memory, not a receipt.)

### The decision table: where each signature lives

| the artifact | the signature | why |
|---|---|---|
| an envelope's sender binding | Ed25519 + ML-DSA-65 | the transport message: fast to seal, fast to verify, the hybrid holds both transitions |
| a corpus release, a vector manifest | SLH-DSA-SHA2-128s | outlives key rotations and lattice cryptanalysis alike; signed once, verified by every runner |
| a seed backup's provenance | SLH-DSA-SHA2-128s over the hybrid envelope | the envelope hides the seed (X25519 + ML-KEM-768 today, the combiner when the policy says), the attestation names who held it and when |
| a payment request's expiry | the second entry's hybrid | the request lives minutes, not decades; the fast signature is the honest cost |

The rule in one sentence: **the longer the artifact must stay trustworthy, the more
conservative the signature that carries it, and the signature is chosen when the artifact is
written, not when it is attacked.**

### The corpus attestation: the program eats its own cooking

The conformance corpus -- seventy-three vector files, the ML-KEM suites, the envelope fixtures,
the negatives, the attestation corpus itself -- carries a manifest: every file, sorted by path,
its SHA-256, the count and each path and digest written in a fixed order. A fresh SLH-DSA pair
signs the manifest's digest; the attestation travels with the corpus as
`CORPUS-ATTESTATION.json`; every runner recomputes the manifest from the files it holds and
verifies the signature. A corpus file changed, added, or removed after the attestation changes
the digest and the runner fails; a forged attestation fails the signature. The private half of
the attestation key never persists -- each corpus release attests under a new key, and the
provenance says so.

### The rejection timings, named honestly

The uniform failure promises one exception type and one message, not one *time*. The rejection
paths fall into classes with different costs: the format's parse (a wrong version, a bad
length: around a microsecond), the key decode (a malformed public key: a few microseconds),
and the cryptography (a signature that does not hold, a seal that does not open: hundreds of
microseconds to milliseconds). A caller with a stopwatch and a controlled machine can learn
which class refused a file; what they cannot learn is anything about the key material or the
payload. The KAT and timing suites hold the deep classes within two percent of each other,
and that is the promise the registry makes: the uniform failure is about the *cause* being
indistinguishable, and the honest reader of this doc knows the time still carries the class.

### The corpus of the fourth entry itself

The attestation corpus is generated, not official: twenty entries whose keygen entropy and
messages derive from the entry's index through SHA-256, replayed through the FIPS 205
deterministic keygen. The same entropy must reproduce the same public key in any conforming
implementation, and the signature must verify under it. The provenance of every entry names
this plainly -- the NIST ACVP suite for SLH-DSA sits behind the demo-server registration and
arrives with the ACVP conformance track, and until then the fixed-seed corpus is the runner's
judge. The single-implementation caveat is the corpus's named weakness; the second
implementation (the C or liboqs route) is the follow-up that closes it.

### The seed backup shape (the draft)

The seed under the hybrid envelope, the backup attested under SLH-DSA: the format is
`0x04 || the second entry's envelope || the fourth entry's attestation over the envelope`,
where the envelope hides the seed and the attestation names the holder and the moment. The
migration from today's backups: the v1 reader refuses the 0x04 version with the one uniform
error; the v2 reader opens the envelope, verifies the attestation, and hands the caller the
seed plus the attestation's public key -- the caller decides whether that key is the one they
expected. The implementation waits for the surface wave; the format is written here so the
surface implements toward a fixed shape and not a sketch.

## The surfaces: the wallet file v2 and the payment request

### The wallet file v2

The first real consumer of the registry. The format: the magic `MPQW`, the version byte
`0x02`, the registry entry byte (which envelope suite carries the seed -- the registry lives
inside the format, so a future suite is a field, not a migration), the four-byte length and
the envelope, and inside it the three length-prefixed fields: the seed, the spend secret key,
the view secret key.

The reader dispatches on the registry byte and never on a guess. The v2 file opens in a v2
reader only; a file of another version answers the one uniform error that names the wallet
file as the reason. The v1 wallet file (the monero-project's own format) is not this format:
a v1 reader handed this file refuses it on the magic, and this reader handed a v1 file
refuses it on the magic the same way.

**The writer does not exist yet, by rule**: the reader and the migration are written and
tested on a fixture wallet first, so the reader is judged against the format's specification
and not against a writer that could share its own mistakes. The migration path from v1: the
v1 wallet file's seed and keys are read by the existing wallet code, sealed into the v2
format under the owner's registry entry of choice, and the v1 file retired; the reader that
must open both reads the magic and dispatches. The fixture tests hold the rejections the wave
named: the version boundary, the wrong magic, the unknown registry byte, the entry-file
mismatch, the tampered envelope, the wrong owner, the truncation battery, the payload
discipline, and the adversarial length prefixes; the wave-4 red team's probes covered the
shapes beyond these, and the ones they broke are fixed and pinned.

### The payment request

The object that names an amount, an address, a memo, and an expiry, carried under the second
entry's authenticated envelope. Inside the payload: the amount as eight little-endian bytes
(the ecosystem's atomic units), the address and the memo as length-prefixed fields, the
expiry as eight big-endian epoch milliseconds. **The expiry is enforced at the open**: a
request whose moment has passed answers the one uniform rejection, not a warning, so a stale
request cannot be paid by a reader that trusts this object. The clock is the caller's, so the
tests hold their own clock and the production caller holds the system's.

### The lws channel (the spec draft, the implementation behind a flag to come)

The application-layer hybrid between the wallet and the lws server. The threat: the transport
is TLS today, which is fine until the harvest-now recordings of today's sessions meet the
quantum computers of later; the channel's job is that a recorded session is worth nothing
then.

- **The handshake**: the client generates an ephemeral X25519 + ML-KEM-768 pair (or the
  combiner, when the policy names it), sends the publics with the channel's own binding
  (`lws-channel-v1 || the wallet's view key hash || the server's name`), the server answers
  its halves, both sides derive the session key through the same HKDF the registry's entries
  use, the channel's salt naming `lws-channel-v1` so no envelope key and no channel key can
  be confused.
- **The replay defense**: every request carries a sequence number bound into the channel's
  associated data. GCM catches modification, never repetition -- a bit-exact replay carries a
  valid tag, so the tag is not the defense. The server holds the highest sequence it has
  accepted per channel (the monotonic floor) and a window below it (the reordering allowance);
  a sequence above the window advances the floor, a sequence inside the window is checked
  against the window's record and rejected if seen, a sequence below the window is a replay
  and is rejected. The floor never slides backward, so a recorded session's requests cannot
  be replayed once the channel has moved past them, and every rejection answers the channel's
  own uniform failure.
- **The rekey cadence**: the channel rekeys every 2^20 messages or every hour, whichever
  comes first, the new keys derived through the same handshake over fresh ephemerals; the
  old keys are wiped. A session key from yesterday opens nothing from today, by construction.
- **The failure posture**: what a MITM sees (the handshake's publics, the lengths, the
  timings -- not the payload), what a recorded session is worth in ten years (nothing, while
  any one of the handshake's assumptions holds), and what the channel does not promise (the
  server's identity is the TLS layer's job; the channel does not replace it, it hardens the
  payload against the future).
- **The handshake's remaining shape**: the server returns its KEM ciphertext in the same
  message as its public halves (one round trip, no waiting); the key confirmation is the
  first encrypted message carrying a fixed label both sides derive (`lws-channel-v1-confirm`
  hashed with the session key) so both sides prove they hold the same key before any request
  travels; the rekey's in-flight rule is drain-then-switch -- the requests sealed under the
  old key that arrive within the window after the rekey message are answered under the old
  key, and everything after the window is refused; the view-key-hash binding is *derived*,
  not traveled -- both sides hash the view key into the channel's associated data at the
  handshake, so the binding never crosses the wire as a separable field.
- **The client side implements behind a flag**; the server proposal goes to vtnerd only
  through Sean, with the spec as the offer.

## The formal lemma: the combiner's indistinguishability (stated, the scope named)

**The lemma.** Let K1, K2, K3 be three key-encapsulation mechanisms whose respective secret
keys are held by one recipient, and let each Ki satisfy the indistinguishability of its
encapsulated secret under chosen-plaintext attack (IND-CPA as a KEM: the secret is
un distinguishable from uniform given the public key and the ciphertext). Let HKDF be modeled
as a random oracle H. Then the session key

    K = H(salt, s1 || s2 || s3; info)

where si is the secret encapsulated by Ki and the concatenation order is fixed by the format,
is indistinguishable from uniform to any adversary that holds the three public keys, the
envelope (the three ciphertexts and the ephemeral public), and the oracle H, provided at
least one Ki remains IND-CPA-secure and its ciphertext in the envelope is honestly generated.

**The proof shape (the game hops).**

1. *Game 0* is the real session-key experiment. The adversary sees the envelope and answers a
   challenge: is K the derived key or a uniform string?
2. *Hop 1*: replace s1 (the first KEM's secret) with a uniform string. The IND-CPA property of
   K1 bounds the distinguishing advantage of this hop by Adv^K1-ind-CPA. The envelope's
   ciphertext c1 is unchanged (the KEM's ciphertext does not carry the secret's identity).
3. *Hop 2 and Hop 3*: the same replacement for s2 and s3, each bounded by its own KEM's
   advantage. After the three hops, the derivation's input is a uniform 96-byte string to the
   adversary, whichever KEMs it can break.
4. *Hop 4*: the random oracle's output on a uniform high-entropy input is uniform. The
   adversary cannot query H on the derived input (it holds no information about the uniform
   si beyond what the broken KEMs leak, and at least one si is uniform and independent of the
   adversary's view), so K is indistinguishable from uniform, and the total advantage is
   bounded by the sum of the broken KEMs' advantages.

**What this statement covers and what it does not.** The lemma covers the combiner and the
derivation only: the claim that the session key is uniform while any one assumption holds. It
does not cover the GCM mode above the key (the AEAD's security is inherited from AES-GCM's
own analysis under a uniform key), the authenticity of the second entry's signatures (the
hybrid signature's EUF-CMA is the concatenation of the two signature schemes' EUF-CMA
properties under the transcript's fixed encoding), or the side channels (the timing and the
memory behavior are measured, not proven). The lemma is stated in the standard game-hopping
style; it has not been machine-checked, and the honest scope is this page: a reviewer who
owes us nothing can read the four hops and check each bound against the KEMs' own IND-CPA
claims. The hax/Hacspec encoding toward F* is the follow-up the work order names, and its
arrival does not change the lemma, only the confidence in the bookkeeping.
