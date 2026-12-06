# Changelog

Semantic versioning. While the LUD-25 draft is unmerged, `0.x` minor bumps may
carry breaking changes; pin an exact version.

## 0.5.0 - 2026-12-06

**Breaking wire update.** Use a mint that supports form POST swaps and timed
certificates. Re-fetch a current certificate for a previously issued note
before treating it as certified.

- Track LUD-25 and LUD-26 at `b071263` and pin conformance 0.19.0.
- Regenerate bindings for the pinned Rust core. Use form POST swaps, public
  note lookups and timed certificates. Keep legacy spend recovery.
- Read structured fees, validate mint credit from a parsed `PayRequest`,
  poll melt settlement and sign tagged LUD-26 registration proofs.

## 0.4.0 - 2026-11-05

Breaking, for wallets as much as for code. `core.sha` moves to lnurlcash-core
v0.3.1 (`93f779d`), which implements the final LUD-26 (luds `92e430f`) and the
LUD-25 taproot unification (`6e865b1`, `50d740a`) that this binding had not yet
taken. Graded against `lnurlcash-conformance` 0.16.2; CI pins that tag.
Bindings and `THIRD_PARTY_NOTICES.txt` are regenerated. The version is not
bumped here.

### What breaks for people's wallets

- **Every seed-derived key-path note gets a new key.** A wallet on this
  version that only scans the LUD-26 tree finds none of the notes it minted
  before. Scan the old tree with the `legacy*` functions below and rotate every
  note found into a LUD-26 key. Until then the notes are safe, just invisible.
- **Every registered Lightning Address stops working.** Its `cx1` is the old
  64-byte shape, which LUD-26 mints no longer decode, and the old proof key
  (index 0 of the address branch) is no share's key. Register a share's `cx1`
  again.
- **A `ck1` is bound to its mint.** It signs a sighash whose prevout commits to
  the mint's hostname, so a `ck1` signed for one mint does not spend at
  another, and one made by an earlier version is read as legacy: still
  spendable at a mint that accepts it, but rotate it.
- **Certificates are bound to the mint's domain**, `LNURLcash:<domain>:<amount_msat>:<hex(Q)>`.
  One signed before luds `92abbb3` names no domain; `verifyNoteSignature` still
  reads it, `verifyNoteSignatureHash` does not.
- **A bearer note's id is `hex(Q)`, not `sha256(preimage)`.** `noteIdOf` now
  returns `hex(Q)` for every spend; `hashK1` is the short form a lookup may
  name it by. Outputs go to the mint as `p1`/`p2` and lookups as `?p=`, a
  hash included: rotate, split, merge and info lookups no longer send `h`,
  `h2` or `?h=` (a mint invoice request still repeats a hash as `h`).
- **Hosts with a port** (`localhost:3338`) derive from the bare hostname, so a
  development wallet against one sees a different tree.

### API changes an app will notice

- Removed: `deriveCashAddressNode`, `deriveNoteSecretKey` (both overloads),
  `deriveNostrAddressNode`, and the three-argument `deriveNotePubkey`.
- `verifyNoteSignature(k1, domain, amountMsat, signature, mintPubkey)` and
  `verifyNoteSignatureHash(id, domain, ...)` gain `domain` as the second
  argument.
- `signNoteOwnership(secretKey, domain)`;
  `recoverNoteOwnershipPubkey(payload, domain)` now returns `NoteOwner(pubkeyXOnly,
  legacy)?` and is null for a spend signed for another mint.
- `signAddressProof(shareSecretKey, action, domain, username, cx1 = null)`:
  the proof is signed by the share's own key and bound to the service and, for
  `register` and `update`, the `cx1`. `action` may now be `update`. New
  `verifyAddressProof`.
- `Cx1` is `Cx1(chainCode, pubkey)` with a 33-byte compressed key (the order is
  BIP-32's); `pubkeyXOnly` is a computed property. `encodeCx1(chainCodeHex,
  pubkeyHex)` takes the chain code FIRST, the reverse of before, and there is an
  `encodeCx1(Cx1)`. A `cx1` is 65 bytes, 113 characters. `cashNodeToCx1` returns
  the `cx1` string, not a `Cx1`.
- `MintFee` gains `addressFeeMsat: Long?` (LUD-26's third `Mint fees` value;
  null means refuse to pay a registration invoice). A `@JvmOverloads`
  constructor keeps the two-argument form.

### Added

- `deriveServiceRoot(root, domain)`: `S = m/139'/d1/d2/d3/d4` from the bare
  lowercase hostname.
- `deriveNoteKey(S, NotePath)` with `NotePath.Wallet`, `Change` and `Share`
  (`S/a'/0/i`, `S/a'/1/i`, `S/a'/2/n'/i`) returning `NoteKey(secretKey, pubkey,
  outputKey)`, and `deriveWalletNoteKey`, `deriveChangeNoteKey` and
  `deriveShareNoteKey` for the same without the wrapper. Levels are plain
  `Int`, so Java needs no `UInt`; `NoteKey.toString()` does not print the secret.
- `deriveShareNode(S, account, share)` and `deriveNotePubkey(cx1, index)`
  (BIP-32 CKDpub, with a `Long` overload for Java).
- `deriveNostrServiceRoot(secretKey, domain)`, replacing
  `deriveNostrAddressNode`.
- Read-only, for sweeping notes minted before LUD-26: `legacyBranchNode`,
  `legacyCx1Of`, `legacyDeriveNotePubkey`, `legacyDeriveNoteSecretKey` and
  `LEGACY_PURPOSE_WALLET`, `_CHANGE` and `_LIGHTNING_ADDRESS`.
- Tests: the `lud26` vectors of spec-vectors.json (both seeds and accounts,
  wallet, change and share notes, the `cx1`s, the key-path `ck1` and the three
  registration proofs), part2.json's service roots, certificates, address
  proofs and legacy tweak, all through the Kotlin facade.
- `third-party-license-overrides/r-efi-6.0.0-AUTHORS.txt`: `r-efi 6.0.0`
  (via `getrandom 0.4`) ships no licence file, only the `AUTHORS` text carrying
  its MIT, Apache-2.0 and LGPL grants.

Not wrapped yet: `checkNote`, `checkNoteUrl`, `checkNoteCertificate`,
`checkSpend` and the `cw1` helpers from the core, and LUD-26's internal
transfer (`internalTransferRequest`). They are in the generated bindings.

## 0.3.0 — 2026-09-16

### Ownership and address proofs sign a sha256 digest, not the raw message

Breaking: a `ck1` produced by 0.2.x no longer verifies against the pubkey it
embeds unless it is re-signed under this version.

BIP-340's own reference implementation, and most conforming Schnorr signers
(`libsecp256k1`'s `schnorrsig` module included), only accept a 32-byte
message; 0.2.0's `ck1` signed the raw 9-byte `LNURLcash` string directly,
which only worked because the underlying Rust core's Schnorr library is more
permissive than that, and would not have interoperated with an off-the-shelf
signer. Matches `lnurl-wallet#167`/`#168` and `luds#6de59b2`.

- `signNoteOwnership` now signs `sha256("LNURLcash")` instead of the raw
  string. `recoverNoteOwnershipPubkey` verifies against that digest first,
  then falls back to the pre-2026-09-16 raw-message scheme so a note minted
  under 0.2.x stays redeemable until it is rotated - `signNoteOwnership`
  never produces that shape anymore, only read back.
- `signAddressProof` now signs `sha256(message)`, for the same reason:
  `username` is variable-length, so the raw message would otherwise only
  rarely land on 32 bytes. No fallback here - a register/unregister proof is
  a fresh action a wallet initiates itself, never a stored bearer secret read
  back later.
- `core.sha` moves to lnurlcash-core's post-digest-fix `main`; bindings and
  `THIRD_PARTY_NOTICES.txt` regenerated and graded against
  `lnurlcash-conformance` 0.13.0.

## 0.2.0 — 2026-09-16

### `ck1` now carries a BIP-340 Schnorr ownership proof, and the address branch has no separate purpose

Both are breaking, incompatible with every `ck1`/`cx1` produced by 0.1.x.

- `ck1` is bech32m over the note's 32-byte x-only public key followed by a
  64-byte Schnorr signature over the raw UTF-8 bytes of `LNURLcash`, replacing
  the former 65-byte recoverable-ECDSA encoding. `signNoteOwnership` and
  `encodeCk1`'s return/argument sizes change accordingly; `cs1` mint
  certificates are unaffected.
- `deriveCashAddressNode` is now the literal `m/139'/d1/d2/d3/d4` path LUD-25's
  text specifies, not a separate `m/139'/1'` sub-purpose. The earlier hop only
  existed to dodge a collision with a now-removed Part 1 seed-derivation
  extension that was never part of the spec.
- `cashSecretAt` and `deriveCashSecret` are removed along with that extension;
  Part 1 notes are plain randomness, as LUD-25's own text always specified.
- `core.sha` moves to lnurlcash-core's post-hop-removal `main`; bindings and
  `THIRD_PARTY_NOTICES.txt` regenerated and graded against
  `lnurlcash-conformance` 0.12.0.

## 0.1.1 — 2026-09-15

### Complete licence material in Maven artifacts

- Embed the project MIT licence and the pinned Rust core dependency notices in
  every published jar and aar, including sources and javadoc artifacts.
- Generate the third-party notice set from the exact `core.sha` commit's
  locked, feature-enabled normal dependency graph, and make CI fail if it
  drifts.
- Verify every archive's notice entries byte-for-byte before publication, and
  require the Android aar's detached signature alongside the jar, POM and
  Gradle module signatures.

## 0.1.0 — 2026-09-12

### Reference address proofs and compact note URLs

- Add `signAddressProof` for the reference mint's signed
  register/update/unregister flow, using the address branch's index-0 key and
  binding the proof to both action and normalised username.
- Read the declared amount from an amount-bearing `cs1` when no separate
  `amount` exists, and omit that duplicate parameter when rebuilding a URL
  carrying a current certificate.
- Regenerate the checked-in UniFFI bindings and grade both behaviours against
  `lnurlcash-conformance` 0.11.0 vectors.

### Amount-bearing mint certificates

- Add `encodeCs1WithAmount`, `decodeCs1WithAmount` and `isCs1WithAmount` for
  the current wire format, whose human-readable prefix carries the amount with
  BOLT 11 amount rules. `decodeCs1WithAmount` returns the new `Cs1` data class.
- Keep `encodeCs1`, `decodeCs1` and `isCs1` unchanged for legacy fixed-prefix
  certificates. Add `decodeAnyCs1` and `isAnyCs1` for migrations that must
  accept both formats.
- Signature verification accepts both formats, matching the reference kit;
  callers can decode and compare the carried amount separately when needed.
- Regenerate the checked-in UniFFI bindings from the additive Rust core API and
  grade the current format against `lnurlcash-conformance` 0.11.0 vectors.

### Java note derivation

- Add `long` index overloads for `deriveNotePubkey` and `deriveNoteSecretKey`,
  callable from Java under their ordinary names. They accept `0..4294967295`
  and reject out-of-range values before converting to `UInt`. Existing Kotlin
  `UInt` overloads and their JVM signatures are unchanged.

### No-signer legacy compatibility

The reference mint signs a legacy hash output with a raw Part 1 signature when
a signer is available and may omit it in no-signer mode. The committed
TypeScript reference wallet requires it; this library keeps a tolerant default
and exposes the strict behaviour as policy. `bindings/` is regenerated against
the corresponding core API.

- `LnurlcashClient(requireSignatures)` now defaults to **false**. In no-signer
  mode the signature is null and the outcome is `Confirmed`. Set it true to
  match the strict reference wallet and demand the raw Part 1 signature.
- A `cp1` output is owed its `cs1` certificate whatever the options say. A
  rotate, split or merge naming one (sent as `p1`, or `p2` for a split's
  change) that comes back without `sig` (or `sig2` for the change) is
  `MutationOutcome.Unverifiable`, carrying the fresh secrets as before: none
  for the `WithHash` calls, which never saw what stands behind the output.
- A signature present on a hash output passes through as before.
- New `LnurlcashClient(requireMintPubkey)`, default true, takes over the
  `withdrawRequest` `mintPubkey` check that `requireSignatures` used to carry.
  A Part 1-only service that publishes no `mintPubkey` is admitted with it
  false.

The client builds one `FfiPolicy` from the two options and hands
`parseMutation` the outputs each request named, so the core can tell a `cp1`
output from a hash. A re-sent mutation is the same request, outputs and all,
so a lost answer to a `cp1` output is still held to its certificate on the
second attempt.

Graded against `lnurlcash-conformance` 0.10.0, now the pinned ref in ci: every
case of `responses.json`, through the client over a loopback service, a 500, a
dropped connection and a timeout included, with the three `cp1` cases driven
by their `output` or `change` field. Each case whose outputs are all hashes
also goes through the call that draws its own secrets, grading which outcomes
carry them out.

If you relied on the default to refuse unsigned plain notes, set
`requireSignatures = true`. If you want notes a recipient can check offline,
hold `cp1` notes, which are the only kind the spec now certifies.

### LUD-25 Part 2: notes keyed by a public key

`core.sha` moves to the `lnurlcash-core` commit that adds Part 2, and
`bindings/` is regenerated against it in the same change. The facade exposes
all of it, under the TypeScript kit's names in Kotlin casing, hex in and hex
out as everywhere else.

- The four bech32m strings: `encodeCp1`/`decodeCp1`/`isCp1` (a note's x-only
  key), the same for `Ck1` (the ownership signature that spends it), `Cs1` (the
  mint's certificate) and `Cx1` (a watch-only branch, decoded to the new `Cx1`
  data class). Decoders return null for anything that is not exactly their
  type, and never throw.
- `deriveNotePubkey` (watch-only, from a `cx1`) and `deriveNoteSecretKey`, with
  `index` any `UInt`, never hardened.
- `signNoteOwnership` and `recoverNoteOwnershipPubkey`.
- `noteIdOf` and `noteLookupOf`: the id a mint files either kind of note under,
  and what to look one up by without disclosing it. Compare notes by the
  first, never by k1.
- `deriveCashAddressNode` and `cashNodeToCx1`: the reference wallet's
  `m/139'/1'/d1..d4` branch, not the draft text's `m/139'/d1..d4`.
- `deriveNostrCashSeed` and `deriveNostrAddressNode`: an extension, not LUD-25,
  rooting a branch in a Nostr identity key.
- `deriveCashMaster` and `deriveCashChild`, for walking a path this library
  does not name.
- `verifyNoteSignatureHash`, checking a certificate by the note's key or hash
  for a caller that holds the id but not the k1. `verifyNoteSignature` now
  takes a `ck1` as the k1 and a `cs1` as the signature.

On the wire a `ck1` goes anywhere a k1 does, including `resolveNoteInput`,
`fetchNoteInfo` and `melt`. A `cp1` goes anywhere an output does, through four
new client calls that take an output the caller already holds:
`rotateWithHash`, `splitWithHash` and `mergeWithHash` send it as `p1`/`p2` where
a hash keeps `h`/`h2`, and `requestMintInvoiceWithHash` sends it as the comment
alone. `buildNoteInfoUrlByHash` sends a `cp1` as `p`. None of the `WithHash`
calls ever sees the secret behind its output, so an `Unknown` or
`Unverifiable` from one carries no secrets: the caller has to have saved it
first.

`fetchNoteInfo` compares the service's echoed k1 as the note it names rather
than as a string. One note has more than one valid `ck1` (anyone can flip one
to its high-S twin), so a service echoing a different `ck1` that recovers to
the same key has named the same note; one naming any other note is still
refused.

Graded against `lnurlcash-conformance` 0.9.0 through the facade, so the FFI
boundary is graded too: every field of `part2.json` (eight
branches of seven notes, the four certificates and the valid and invalid
strings), each `ck1` recovered to its note key and each `cs1` to the mint's,
and all four `nostr-seed.json` cases.

### Three more fields off a mint address

`MintAddress` gains `nodeUris`, `sunsetDate` and `outstandingNotesMsat`, which
the reference mint publishes and `lnurlcash-core` now reads. `core.sha` moves
to that commit and `bindings/` is regenerated against it in the same change.

- `nodeUris` — every address the service's node announces. `nodeUri` is the
  first of them; a node behind Tor as well as clearnet has more. Null rather
  than an empty list when there are none.
- `sunsetDate` — the day the service plans to close, ISO-8601. Validated in the
  core as a real calendar day and dropped otherwise. A plain `String`, not a
  date type: nothing enforces or verifies it, so it is a prompt to move notes
  rather than a deadline to compute against.
- `outstandingNotesMsat` — what the service says it owes. `0` and null are
  different answers.

### Published to Maven Central

- The jar now carries the native core for linux-x86-64, linux-aarch64,
  darwin-x86-64, darwin-aarch64 and win32-x86-64, under the resource prefixes
  JNA computes, so `implementation("com.lnurlcash:lnurlcash-kotlin")`
  is all a consumer needs. No sibling checkout, no `jna.library.path`, no
  `cargo` on the machine.
- The bindings module publishes as `lnurlcash-kotlin-bindings` and arrives
  transitively. It was previously rendered into the POM as
  `lnurlcash-kotlin:bindings:unspecified`, a coordinate that does not exist and
  could never have resolved, so the published POM would have been broken on
  arrival.
- `core.sha` pins the exact `lnurlcash-core` commit a release is built from.
  Every native comes from it, and the release regenerates the bindings against
  it and fails on any difference — a binding that disagrees with the library it
  calls is undefined behaviour on a money path, and it is invisible from either
  side alone.
- Publishing refuses a native set with a hole in it. A missing platform is not
  a degraded release, it is an `UnsatisfiedLinkError` for everyone on that
  platform, and a version on Central cannot be withdrawn. Checked twice: once
  against the directory, and once by opening the jar that is about to be
  published, because a file can sit on disk and still not be packaged. The
  second check also rejects anything under a kilobyte, which is what a
  placeholder from a local rehearsal looks like.
- Windows on aarch64 as well, so the only JVM platform not covered is Android,
  which needs its own ABIs and an AAR.
- Real Dokka javadoc for `lnurlcash-kotlin`. Central only requires a javadoc
  artifact to exist, and an empty one helps nobody when `explicitApi()` has
  already forced the public API to be documented.
- **Android.** `lnurlcash-kotlin-android` is an aar carrying the core built
  against the NDK for `arm64-v8a`, `armeabi-v7a`, `x86_64` and `x86`, minSdk
  21. Separate from the jar because the two share no native code, and AGP would
  package the desktop `.so`/`.dylib`/`.dll` into every APK as dead java
  resources. It is assembled by a Zip task rather than by AGP, so this build
  still needs no Android SDK, and `android-verify/` proves the result by
  resolving it through AGP and running the FFI on an emulator against the
  conformance vectors.
- Built against Kotlin 2.0 metadata and a Kotlin 2.0 stdlib rather than the
  2.4.10 that compiles it. A Kotlin compiler reads metadata at most one minor
  above its own, so 2.4 metadata locked out every consumer below 2.3 —
  including the Kotlin 2.2 built into AGP 9, which is where most Android
  projects will be. The published stdlib dependency was doing the same damage
  from the other direction: Gradle resolves to the highest version, so a 2.4.10
  stdlib dragged consumers up whether or not they could read it.
- The release can be dry run: it builds all six natives and assembles both
  modules without uploading, so the cross-platform builds are not attempted for
  the first time during a release that cannot be taken back. It needs none of
  the publishing secrets.

### Seed-recoverable note secrets, and the private lookup a restore needs

- `deriveCashRoot`, `deriveCashDomainNode`, `deriveCashSecret`,
  `cashSecretAt`, `cashDomainIndices`: LUD-25's `m/139'` scheme, from the Rust
  core. Nodes cross as 64 bytes of hex - `privateKey || chainCode` - so
  nothing here has to model a BIP-32 key.
- `deriveNoteRoot` / `deriveNoteSecret`: the pre-spec HMAC scheme, so notes
  minted under it stay findable. Not what to mint under.
- `buildNoteInfoUrlByHash`: LUD-25's `?h=` informational GET, which is what a
  restore walk should use. Asking by secret publishes the very indices the
  wallet is about to mint under.
- Bindings regenerated. The new derivation vectors are driven through the
  Kotlin facade rather than the core directly, so the FFI boundary is graded
  too: every value crosses as hex, and a marshalling mistake there would be
  invisible from either side alone.

First release. An idiomatic Kotlin wrapper over
[lnurlcash-core](https://github.com/lnurlcash/lnurlcash-core), checked
against the shared
[conformance vectors](https://github.com/lnurlcash/lnurlcash-conformance)
and the adversarial mock mint.

### Design notes

**A note owed a certificate is refused without one, and only that note.** A
`cp1` note is owed its `cs1`, so a confirmed mutation to one without it
returns `MutationOutcome.Unverifiable` whatever the options say. A legacy hash
may be unsigned in no-signer mode and passes under the tolerant default, unless
`requireSignatures` asks for the raw Part 1 signature. And `fetchNoteInfo` throws for a `withdrawRequest`
publishing no valid `mintPubkey`, unless `requireMintPubkey` is off.

`Unverifiable` is its own case rather than a `Rejected`, which would say the
operation did not happen, and rather than an `Unknown`, which would say nobody
can tell. The mutation LANDED: the note exists at the key or hash the wallet
disclosed, and whatever stands behind it is the only key to it. A caller
matching on `MutationOutcome` gets a compiler error until it handles that,
which is the whole point of the sealed interface.

**A mutation whose answer was lost is re-sent, and usually completes.** LUD-25
gained a "Retrying a mutation" section: a service MUST answer a byte-identical
rotate, split or merge with the success it already returned. That closes the
hazard this library's OkHttp dependency was working around, so the client
re-sends deliberately - `mutationRetries`, default one extra attempt.

Never a melt, which carries `pr`, is paid asynchronously and has no replay
guarantee; never a definitive refusal, which is the service's considered
answer; and the same `FfiRequest` goes out each attempt rather than a rebuilt
one, because the replay is matched on the k1 set, `h`, `h2` and `amount` - a
regenerated secret would make the retry a different mutation, and a second real
burn. Transport-level retries stay off regardless: a deliberate retry this
library counts is a different thing from an invisible one it does not.

**Minting is comment-bound, and the payment preimage is only settlement proof.**
The draft keyed a fresh note by the invoice's payment preimage until 31 August
2026, when that fallback was removed outright: a preimage propagates to every
node that forwarded the payment, routinely before the payer has finished
processing it, so a note keyed by one is a note all of them can spend. A WALLET
now chooses the secret itself, before any invoice exists, and hands the SERVICE
only `sha256(secret)` in a mandatory LUD-12 `comment`; a minting `payRequest`
must advertise `commentAllowed >= 64` or it cannot mint at all. `requestMintInvoice` takes the secret the
caller will hold the note by - persist it before paying, because the service
holds nothing that could reconstruct it.

**The mint address carries the node stats under their wire names.** lnurl-mint
advertises `nodeCapacity` in msat, so `nodeCapacityMsat` is a rename and is
mapped explicitly — the TypeScript sibling shipped that rename unmapped and
read null for every mint.



**Mutations return `MutationOutcome`, they do not throw.** The dangerous case
is not an error but an *unknown*, and a `catch` block invites treating "the
answer was lost" as "it did not happen". `MutationOutcome.Unknown` carries the
fresh secrets and is a branch the compiler will not let a caller ignore.

**OkHttp, not `java.net.http`.** The JDK's client retries idempotent GETs on a
mid-flight connection reset and offers no way to switch that off. Every
LNURLcash mutation is a GET that is not idempotent, so a retry gets "already
spent" for its second attempt and reports a definitive rejection — discarding
the fresh secret of a note the service just minted. Found by running the
adversarial mock mint's `dropAfterMutation` mode, which failed two tests until
the transport changed.

**Amounts cross as `Long`, not `ULong`.** The bindings speak `ULong` because
Rust says `u64`; that is awkward from Kotlin and unusable from Java, and 21
million BTC is 2.1e15 msat — about a thousandth of `Long.MAX_VALUE`.

**The bindings are a separate Gradle module.** They are generated, so they
cannot satisfy the explicit-API rules the hand-written wrapper is held to, and
keeping them apart makes the "do not edit" boundary impossible to miss.

**The FFI error field is `detail`, not `message`.** `message` collided with
`Throwable.message` in the generated Kotlin and made every call site ambiguous;
the Rust core was renamed to suit its bindings.
