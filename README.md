# lnurlcash-kotlin

LNURLcash ([LUD-25 draft](https://github.com/lnurl/luds/pull/301)) bearer notes
for Kotlin and the JVM, over the audited
[Rust core](https://github.com/lnurlcash/lnurlcash-core).

```kotlin
dependencies {
    implementation("com.lnurlcash:lnurlcash-kotlin:0.4.0")
}
```

Early `0.x`, tracking a **draft** spec. Pin an exact version.

The jar carries the native core for every platform a JVM is likely to be on, so
there is nothing to build and no `jna.library.path` to set:

| | x86-64 | aarch64 |
|---|---|---|
| Linux (glibc 2.34+) | yes | yes |
| macOS | yes | yes |
| Windows | yes | yes |

Anywhere else — Alpine and its musl libc, FreeBSD, 32-bit anything — build
[the core](https://github.com/lnurlcash/lnurlcash-core) yourself and
point `-Djna.library.path` at it. The Kotlin side is unchanged either way.

On **Android**, depend on the aar instead. Same API, same vectors, ABIs under
`jni/` where AGP expects them rather than desktop libraries at the root of a
jar:

```kotlin
dependencies {
    implementation("com.lnurlcash:lnurlcash-kotlin-android:0.4.0")
}
```

`arm64-v8a`, `armeabi-v7a`, `x86_64` and `x86`, minSdk 21. Nothing else to
configure: it brings JNA's Android aar with it, so `libjnidispatch.so` is
packaged too.

### Kotlin version

Built against Kotlin 2.0 metadata and a Kotlin 2.0 stdlib, deliberately. A
Kotlin compiler reads metadata up to one minor version above its own, so a
library built with 2.4 cannot be consumed by anything below 2.3 — which
includes the Kotlin 2.2 built into AGP 9. Anything from Kotlin 2.0 upward can
use this, and a consumer on a later Kotlin keeps their own stdlib.

## Wire protocol and settlement

This branch tracks LUD-25 and LUD-26 at `b071263`, with conformance 0.19.0.
Note lookups send the public reference as `p`. The spend stays in the wallet
until it submits a swap or melt.

Rotate, split and merge send a form-encoded POST. Each output has a `p`
and each output except the last has an `amount`; the last receives the
remainder. The mint returns the output certificates in the same order in
`c`. Persist every fresh secret on `Unknown` or `Unverifiable`.

Melt sends a LUD-03 GET with the invoice in `pr`. Use the note's advertised
withdrawal bounds when choosing the payment amount. The lower bound lets a
whole-sat invoice melt a note that has a millisatoshi remainder. The mint
keeps any remainder. After `OK`, poll the receipt's verification URL with
`fetchMeltStatus` to learn whether the payment settled or the note was restored.

`mutationRetries` bounds retries after a lost answer (default one extra
attempt). Each retry reuses the original request and outputs, or the same
melt invoice. The client disables transport-level retries and redirects.

`LnurlcashClient()` requires a certificate for each swap output and a
`mintPubkey` on note lookups. An explicit `requireSignatures = false` admits
unsigned bearer outputs for compatibility.

## Usage

```kotlin
val client = LnurlcashClient()

val url = resolveNoteInput(scanned) ?: error("not a note")
val info = client.fetchNoteInfo(url)          // what is it actually worth?
println("${info.maxWithdrawableMsat} msat")

when (val outcome = client.rotate(info.callback, info.k1)) {
    is MutationOutcome.Confirmed -> save(outcome.value.k1)
    is MutationOutcome.Rejected  -> show(outcome.error)
    is MutationOutcome.Unknown   -> {
        save(outcome.newSecrets)               // first. always.
        when (client.probeBurnedNote(url)) {
            NoteFate.LIVE    -> {}             // nothing landed; those secrets are worthless
            NoteFate.GONE    -> {}             // the burn landed; those secrets ARE the note
            NoteFate.UNKNOWN -> {}             // keep everything, try again later
        }
    }
    // landed without a required certificate
    is MutationOutcome.Unverifiable -> save(outcome.newSecrets)
}
```

That `when` is the reason this wrapper exists. Mutating operations return
[`MutationOutcome`](src/main/kotlin/com/lnurlcash/Types.kt)
rather than throwing, because the dangerous case is not an error — it is an
*unknown*. A `try`/`catch` invites treating "the answer was lost" as "it did
not happen", and for a rotate that already burned the input, that reasoning
destroys money. Making `Unknown` a branch the compiler will not let you ignore
is the whole point.

`getOrThrow()` exists for when you genuinely do not care, and says so.

### Minting

Pass the parsed `PayRequest` to `requestMintInvoice` or
`requestMintInvoiceWithHash`. The client checks the advertised fees and
returns the invoice's `creditMsat`, the amount the note will hold. Persist
the note's spend before paying the invoice.

## Notes keyed by a public key (LUD-25) and LUD-26 derivation

Every note is a taproot output key `Q`, written `cp1...`. The wallet keeps the
secret key behind it, and the mint only ever sees `Q`. To spend the note you
hand over `ck1...`: the 32-byte `Q` followed by a BIP-340 Schnorr signature by
that key over the BIP-341 sighash of a canonical spend whose prevout is bound
to the mint's domain. A `ck1` therefore spends at one mint only, which is why
signing and checking one take the domain. A bearer note (a 64-hex preimage) is
the same thing with a hashlock for a spending condition. The mint's
certificate, `cs1...`, carries the note amount in its prefix using BOLT 11
amount rules and contains the signature over
`LNURLcash:<domain>:<amount_msat>:<hex(Q)>:<t>`. A recipient can therefore recover
the amount and the mint signature, and check the note offline.

LUD-26 says how a wallet derives those keys from a seed: plain BIP-32 below a
per-mint root `S = m/139'/d1/d2/d3/d4`, with wallet notes at `S/a'/0/i`,
change at `S/a'/1/i` and share notes at `S/a'/2/n'/i`. A share is exported to a
mint as a `cx1`, so the mint can credit the holder's next key without being
able to spend it.

```kotlin
val root = deriveCashRoot(seedHex)                            // m/139', bearer material
val s = deriveServiceRoot(root, "mint.example")               // per mint; any URL or host, port dropped

// a note the wallet holds: account 0, wallet chain, index 0
val key = deriveNoteKey(s, NotePath.Wallet(account = 0, index = 0))
val cp1 = encodeCp1(key.outputKey)                            // what a wallet names as an output
val ck1 = encodeCk1(signNoteOwnership(key.secretKey, "mint.example")) // the bearer secret

// persist the index (or the key) FIRST: this library never sees what stands behind an output
client.rotateWithHash(info.callback, oldK1, cp1)

verifyNoteSignature(ck1, "mint.example", amountMsat, cs1, mintPubkey)   // offline
val certificate = decodeCs1WithAmount(cs1)!!                  // amount, signature and Unix time

// a share, for a Lightning Address
val node = deriveShareNode(s, account = 0, share = 0)         // bearer material
val cx1 = cashNodeToCx1(node)                                 // watch-only: hand this to the mint
val next = deriveNotePubkey(cx1, 0u)                          // what the mint credits at index 0
val proof = signAddressProof(node.take(64), "register", "mint.example", "alice", cx1)
```

`NotePath` is `Wallet`, `Change` or `Share`, with plain `Int` levels (all are
below 2^31), so it reads the same from Java.
`deriveWalletNoteKey`, `deriveChangeNoteKey` and `deriveShareNoteKey` are the
same call without the wrapper. `NoteKey.toString()` does not print the secret.

`encodeCs1WithAmount(amountMsat, signatureHex, signedAt)`,
`decodeCs1WithAmount` and `isCs1WithAmount` use the current timed certificate.
The four-byte timestamp follows the recoverable signature and is covered by
it. Refresh earlier certificates from the mint before relying on them for
offline verification. The existing spend stays readable.

Registration proofs are signed by the share's own key and bound to the service,
the lowercased username and, for `register` and `update`, the `cx1` put on
file: `signAddressProof(shareKey, action, domain, username, cx1)` returns the
raw 64-byte BIP-340 signature, and `verifyAddressProof` is the service's check.
`action` is `register`, `update` or `unregister` (which takes no `cx1`).

Notes derived before LUD-26 sit at keys the new tree does not find. They stay
readable for sweeping: `legacyBranchNode(root, host)` (the host as stored, port
included), `legacyCx1Of`, `legacyDeriveNotePubkey` and
`legacyDeriveNoteSecretKey`, with `purpose` one of the `LEGACY_PURPOSE_*`
constants or `null` for the scheme before purposes. Rotate what you find into a
LUD-26 key; never mint under them.

From Java, `deriveNotePubkey(cx1, long)` takes an index in `0..4294967295`;
values outside that range throw `IllegalArgumentException`. The Kotlin `UInt`
overload remains available.

```java
String s = LnurlcashKt.deriveServiceRoot(cashRoot, "mint.example");
NoteKey key = LnurlcashKt.deriveNoteKey(s, new NotePath.Wallet(0, 0));
String cx1 = LnurlcashKt.cashNodeToCx1(LnurlcashKt.deriveShareNode(s, 0, 0));
String next = LnurlcashKt.deriveNotePubkey(cx1, 0L);
```

The wire takes both kinds. A `ck1` goes anywhere a k1 does. An output goes
anywhere an output does as a `cp1` or a bearer note's hash:
`requestMintInvoiceWithHash` sends it as the comment (a hash also sends `h`),
`rotateWithHash`, `splitWithHash` and `mergeWithHash` send it as repeated
`p` form fields. `buildNoteInfoUrlByHash` uses `p` in the lookup URL.

`noteIdOf(k1)` is the id a mint files any spend under, `hex(Q)`, and
`noteLookupOf(k1)` what to look a note up by without disclosing it: the hash
for a preimage, the `cp1` for anything else. Note that a bearer note's id is no
longer `sha256(preimage)`; `hashK1` is the short form, not the id. A `ck1` is
deterministic from its note key and domain, so seed recovery reproduces it byte
for byte. The decoder and lookup helpers also accept the old 65-byte
recoverable-ECDSA shape so existing notes remain spendable; rotate those into
a current 96-byte Schnorr `ck1` rather than issuing new legacy values. Compare
notes by id. `fetchNoteInfo` checks the spend locally and looks it up by its public reference.

Three things worth knowing:

- **The `WithHash` mutations carry no secrets.** They never see the key behind
  the output, so an `Unknown` or `Unverifiable` from one hands nothing back.
  Save it before the call.
- **The tree is below a per-mint root, not one branch.** A wallet on this
  version that scans only the LUD-26 tree finds none of the notes it minted
  under 0.3.0 or earlier; sweep them with the `legacy*` functions.
- **A `cx1` links every note on its share.** It spends nothing, but whoever
  holds it can list every key on the share and ask the mint about each one.

`deriveNostrServiceRoot(secretKey, domain)` roots the same tree in a Nostr
identity key, for a holder with no BIP-39 words. That one is an extension, not
LUD-26; a mint sees an ordinary `cx1` either way.

## What is in Rust and what is in Kotlin

The money-critical logic — request building, response classification, signature
verification, fee arithmetic — lives in
[lnurlcash-core](https://github.com/lnurlcash/lnurlcash-core) and is
shared with the Swift bindings. One audited implementation, not a hand-written
port drifting away from a draft spec.

Kotlin owns the HTTP, the coroutines, and the types. The bindings themselves
are generated by UniFFI into the `:bindings` module and are never edited by
hand — `scripts/generate-bindings.sh` regenerates them, and CI diffs the result.

Amounts cross as `Long`, not the bindings' `ULong`: `ULong` is awkward from
Kotlin and unusable from Java, and 21 million BTC is 2.1e15 msat — about a
thousandth of `Long.MAX_VALUE`.

## The other three things that will cost you money

**Never let the service generate a replacement secret.** On rotate, split and
merge this library draws a fresh 32 bytes and discloses only `sha256(secret)`.
A service-issued replacement has, structurally, been seen by that service.

**A melt's confirmation means "in flight", not "spent".** The service pays
asynchronously and only burns the note once the payment settles, restoring it
if the payment fails. A failed melt is never reported back — only observed as
the note becoming spendable again. `LnurlcashException.NotePending` means
retry, never spent.

**Rotate the instant you claim a minted note.** The preimage that mints a note
is generated by the service, and if it serves LUD-21 `verify`, anyone who saw
the unpaid invoice can poll for it. First rotater wins.

## Building

```bash
./scripts/build-core.sh            # cargo build --release --features ffi
./scripts/generate-bindings.sh     # regenerate the UniFFI bindings
./scripts/generate-third-party-notices.sh
gradle build
```

Tests need `node` and the
[conformance repo](https://github.com/lnurlcash/lnurlcash-conformance)
alongside this one, or `LNURLCASH_CONFORMANCE` pointing at it — and that
checkout needs its own `npm ci`, because the adversarial mock mint is a Node
process with dependencies of its own:

```bash
git clone https://github.com/lnurlcash/lnurlcash-conformance ../lnurlcash-conformance
(cd ../lnurlcash-conformance && npm ci)
```

They run the same vectors as the TypeScript, Python, Rust and Go
implementations, plus the adversarial mock mint.

Releases are their own thing; see [RELEASING.md](RELEASING.md).

## Android

`lnurlcash-kotlin-android` is a real aar: the same Kotlin, plus the core built
against the NDK for four ABIs under `jni/`. It is a separate artifact rather
than a variant of the jar because the two share no native code, and AGP would
otherwise package the desktop `.so`, `.dylib` and `.dll` into every APK as dead
java resources.

The aar is assembled by hand rather than by the Android Gradle Plugin, which
keeps this build free of the Android SDK. Nothing about that is correct by
construction, so `android-verify/` is a real consumer project that resolves the
aar by coordinate and runs the FFI on an emulator against the shared
conformance vectors. It runs in ci on every change. A library whose native
loading is only inspected, never executed, is a library nobody has tested.

```bash
./scripts/build-android-core.sh            # four ABIs, needs the NDK
gradle :lnurlcash-kotlin-android:publishToMavenLocal
(cd android-verify && ./gradlew connectedDebugAndroidTest)   # needs a device
```

## Kotlin Multiplatform

A UniFFI aar does not fit KMP cleanly. If pure-KMP support is ever needed, the
conformance vectors are what would make a hand-written implementation
acceptable, and the public API here would not change.

## Reference implementations

Both by dni, both MIT: [lnurl-mint](https://github.com/dni/lnurl-mint) and
[lnurl-wallet](https://github.com/dni/lnurl-wallet).

The wider ecosystem — wallets, mints, hardware and the sibling ports — is
indexed in [awesome-lnurlcash](https://github.com/lnurlcash/awesome-lnurlcash).

## License

MIT.
