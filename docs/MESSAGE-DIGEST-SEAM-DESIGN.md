# Seam #5 — MessageDigest seam design

Landed 2026-11-28, session 215 (goal:linkpoint-viewer-for-apple-platforms-continual-development), against local HEAD `76230d3` / remote `4587bd26` (AV-7). Drafted in session 211; audit re-verified at landing: `java.security.MessageDigest` in main code is still exactly the two files in §1 (`AccountKey.kt` 17 lines, `Login.kt` 217 lines), no `Mac`/`SecureRandom` anywhere, and the pinned `AccountKey.of("agni", "Test Resident")` vector `35e7e6f1…` re-verified with `sha256sum` this session. Claim: WORK-QUEUE.md item 5 marked IN PROGRESS (this goal, 2026-11-28) in the same commit.

## 1. Audit — what actually uses a digest in main code

`java.security.MessageDigest` in main code is exactly **2 files, 2
algorithms, one-shot use only**:

| File | Lines | Algorithm | Use |
| --- | --- | --- | --- |
| `src/jvmMain/kotlin/app/linkpoint/core/login/AccountKey.kt` | 17 | SHA-256 | `of(gridKey, loginName)` → lowercase hex of `"$gridKey\n$name"` (UTF-8). Storage key for one account on one grid; hashed so the account list is not readable from the preferences file. |
| `src/jvmMain/kotlin/app/linkpoint/core/login/Login.kt` | 217 | MD5 | `object LoginClient` (line 69): `md5Hex(text)` (line 88–89) → lowercase hex; `hashPassword(password)` (line 92) = `"$1$" + md5Hex(password.take(16))`. |

`md5Hex` call sites, all inside `LoginClient.buildParams` (`Login.kt`
lines 125–146):

- `params["passwd"] = hashPassword(req.password)` (line 131) — the
  login password hash sent to the grid.
- `params["mac"] = md5Hex(req.deviceId + ":mac")` (line 137).
- `params["id0"] = md5Hex(req.deviceId)` (line 138).
- `params["viewer_digest"] = md5Hex(ViewerIdentity.IDENTITY)` (line 139).

No other digest use in main code: no `javax.crypto.Mac`, no
`SecureRandom`, no second `MessageDigest` import — verified by grep over
`src/` (`java.security|MessageDigest|Mac.getInstance|SecureRandom|
NoSuchAlgorithm`). `ViewerIdentity` already lives in `commonMain`
(`src/commonMain/kotlin/app/linkpoint/core/ViewerIdentity.kt`), so the
`viewer_digest` input is common-safe today.

Tests that touch digests (both relative, no fixed vectors anywhere):

- `src/jvmTest/kotlin/app/linkpoint/core/AccountKeyTest.kt` — spelling
  equivalence (`"Test Resident"` == `"test.resident"` ==
  `" Test_Resident "` == `"test"`) and grid/account sensitivity. Moves
  to `commonTest` verbatim once `AccountKey` moves.
- `src/jvmTest/kotlin/app/linkpoint/core/LoginTest.kt` lines 28–30 —
  16-char truncation (`hashPassword("0123456789abcdef")` ==
  `hashPassword("0123456789abcdefEXTRA")`), `"$1$"` prefix, `3 + 32`
  length. No fixed MD5 vector is asserted anywhere in the suite.

## 2. What the digests are for — wire vs storage

The two algorithms serve different masters and must not be conflated:

- **MD5 is protocol-mandated, not a security choice.** The grid hashes
  only the first 16 characters of the password and expects the
  `"$1$"` + lowercase-hex-MD5 form; `mac` / `id0` / `viewer_digest`
  are likewise MD5 hex of defined strings. The core must reproduce
  MD5 bit-for-bit or login fails — MD5's cryptographic breakage is
  irrelevant here, and "upgrading" the hash would break the wire.
  Nothing in this seam changes what is hashed, only where the code
  that hashes it lives.
- **SHA-256 is a storage key, not a credential.** `AccountKey.of`
  turns `(gridKey, normalized name)` into an opaque preferences key.
  Its only contract is determinism + the normalization equivalence in
  `AccountKeyTest`; the hex value itself is never sent to a grid.
  (It is still recorded as a fixed vector below, so a future
  implementation change is caught instead of silently re-keying every
  stored account.)

## 3. Decision — hand-rolled common MD5 + SHA-256, no expect/actual

**The seam is a pure-Kotlin `Digests` object in `commonMain`. No
expect/actual, no third-party library, no per-platform crypto API.**

```kotlin
package app.linkpoint.core.digest

object Digests {
    fun md5(bytes: ByteArray): ByteArray
    fun sha256(bytes: ByteArray): ByteArray
    fun md5Hex(text: String): String   // md5(text.encodeToByteArray()) as hex
    fun sha256Hex(text: String): String
    fun ByteArray.toHex(): String      // lowercase, two chars per byte
}
```

Why hand-rolled, following the seam-#4 `XmlLite` precedent exactly:

- The surface is two algorithms, one-shot digest only. No streaming
  updates, no HMAC, no key derivation, no randomness — nothing that
  needs a platform crypto service.
- Both algorithms are small, fully specified public standards
  (MD5: RFC 1321; SHA-256: FIPS 180-4), each a few dozen lines of
  integer arithmetic. The risk is a transcription slip, and the
  mitigation is published known-answer vectors in `commonTest`
  (§6) — the same shape of proof the seam-#4 design relies on.
- The expect/actual alternative would need four platform actuals
  for a two-function surface: JVM `MessageDigest`; Apple via
  CommonCrypto (`CC_MD5`/`CC_SHA256` through cinterop — CryptoKit is
  Swift-only and not C-interop-visible); Linux via OpenSSL libcrypto;
  Windows via BCrypt/CNG. Each actual is a new native-interop risk on
  exactly the Apple targets this goal exists to reach, for zero
  behavioural gain.
- No third-party KMP digest library: the core's `commonMain`
  dependencies are JetBrains-only (same posture that ruled out Ktor
  in the seam-#3 design), and a crypto dependency would break it for
  ~250 lines of standard arithmetic.

## 4. Correctness rules (the port must preserve these exactly)

1. **UTF-8 via `String.encodeToByteArray()`** (kotlin.text, common).
   No `java.nio.charset` seam is needed anywhere in this seam.
2. **Hex by hand.** The JVM code uses `"%02x".format(it)`; `String.
   format` does not exist in common code. `toHex()` maps each byte
   to two lowercase hex chars (`0123456789abcdef`) — output must be
   byte-identical to the JVM form, including leading zeros.
3. **`hashPassword` truncation is `take(16)` on Kotlin Chars.**
   Preserve the JVM behaviour verbatim: truncate the string to its
   first 16 UTF-16 code units, *then* UTF-8-encode. Do not "fix" it
   to 16 code points — a password with an astral character at the
   boundary would hash differently, and the grid expects the JVM
   form. Recorded here so a future reviewer does not "correct" it.
4. **MD5: little-endian words, 64-bit bit-length in the padding.**
   SHA-256: big-endian words, 64-bit bit-length. Both pad with
   `0x80` + zeros to the block boundary; the length block is the
   part the 56/64-byte vectors below exist to catch.
5. **`AccountKey` normalization is already common-safe** (trim /
   lowercase / separator collapse / `" resident"` default — pure
   string ops). It moves unchanged; only its one `MessageDigest`
   line changes to `Digests.sha256Hex`.
6. **One-shot only.** No `update()`/`digest()` streaming API is
   added. If a future consumer needs streaming (none exists today),
   that is a new design, not a quiet extension of this one.

## 5. Migration steps

1. **Enabling chunk (this seam's step 1).** New files only, no
   existing file touched: `commonMain/.../digest/Digests.kt`
   (MD5 + SHA-256 + hex) and `commonTest/.../digest/DigestsTest.kt`
   (§6 vectors). Move `AccountKey.kt` to `commonMain` in the same
   chunk — after the one-line swap it has zero JVM imports — and
   move `AccountKeyTest.kt` to `commonTest` verbatim. Verify: JVM
   suite green (non-socket subset, per the standing sandbox rule);
   the new common tests run on JVM now and on native targets when
   a real Kotlin/Native toolchain runs them.
2. **Login re-point (gated, not this chunk).** `LoginClient.md5Hex`
   / `hashPassword` delegate to `Digests` when `Login.kt` itself
   moves to `commonMain`. That move is gated on seam #3 (HTTP —
   `Login.kt` imports `app.linkpoint.core.net.Http`) and seam #4
   (XML — the login response is parsed via `Llsd`/`XmlRpc`).
   `LoginTest`'s digest assertions move with it; the fixed wire
   vectors in §6 are added at that point.
3. **Delete, don't shim.** Once step 2 lands there is no JVM
   `MessageDigest` use left in main code and no expect/actual to
   maintain — the JVM target uses the common implementation too.
   Verify by re-running the §1 grep: zero hits in `src/*/main`.
   (Contrast with seams #2/#3, where a real platform capability
   forces expect/actual — digests need none.)

## 6. Test vectors (all verified 2026-11-28 with system tools, not invented)

Published known-answer vectors — the cross-platform proof. Every
value below was produced by `md5sum` / `sha256sum` on the exact
input bytes during session 211:

**MD5 (RFC 1321) / SHA-256 (FIPS 180-4) — algorithm vectors:**

| Input | MD5 | SHA-256 |
| --- | --- | --- |
| `""` | `d41d8cd98f00b204e9800998ecf8427e` | `e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855` |
| `"abc"` | `900150983cd24fb0d6963f7d28e17f72` | `ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad` |
| `"a"` × 56 (padding boundary) | `3b0c8ac703f828b04c6c197006d17218` | `b35439a4ac6f0948b6d6f9e3c6af0f5f590ce20f1bde7090ef7970686ec6738a` |
| `"a"` × 64 (full block) | `014842d480b571495a4a0363793f7367` | `ffe054fe7ae0cb6dc65c3af9b61d5209f439851db43d0ba5997337df154668eb` |

Plus the RFC 1321 one-million-`'a'` MD5 vector
(`7707d6ae4e027c70eea2a935c2296f21`) as the multi-block exercise —
its value is the published constant, to be asserted, not computed
at authoring time.

**Wire vectors — the core's own values (same system-tool run):**

| Expression | Value |
| --- | --- |
| `md5Hex("x")` | `9dd4e461268c8034f5c8564e155c67a6` |
| `hashPassword("x")` | `$1$9dd4e461268c8034f5c8564e155c67a6` |
| `hashPassword("0123456789abcdef")` | `$1$4032af8d61035123906e58e067140cc5` |
| `md5Hex("dev-1")` (`id0` for deviceId `"dev-1"`) | `1a6fd60a34f639eee11bf9e6b9689441` |
| `md5Hex("dev-1:mac")` (`mac` for deviceId `"dev-1"`) | `9421e53f0d2ee3c32f5081d447911d98` |
| `AccountKey.of("agni", "Test Resident")` | `35e7e6f135b438fbb728d4d7475427f6836ea6ec7eddcd9813d64296f2408dd1` |

The last row pins the storage key: any future change to the SHA-256
implementation or the normalization must fail loudly here rather
than silently re-keying stored accounts.

## 7. Consumer gates

- `AccountKey` — moves in step 1. No main-code caller inside the
  base was found (its consumer is the app layer's account storage);
  nothing gates it.
- `LoginClient` (`Login.kt`) — gated on seam #3 (HTTP) + seam #4
  (XML), per the session-208 finding that `Caps` / `EventQueue` /
  `Login` cannot move until #4 lands. The digest functions move
  first; the consumer follows its own gates.
- `ViewerSession` — untouched by this seam (it consumes `Login`
  through the session, not digests directly).

## 8. Open points

- **`platform = "Android"` is hardcoded in `buildParams`
  (`Login.kt` line 135).** Out of this seam's scope, but the Login
  move must not carry it to Apple targets verbatim — the platform
  string needs a per-platform source (or a constructor parameter)
  when `Login.kt` moves. Flagged here so the Login-move chunk does
  not inherit it silently.
- **No streaming API** (§4 rule 6) — deliberate; revisit only if a
  consumer needs it.
- **MD5 deprecation lint:** a future linter may flag MD5 use. Any
  suppression must cite this design (§2): MD5 here is wire
  compatibility with the grid, not a security mechanism.

## Verification (at landing, session 215)

- Audit re-run by grep over `src/` at HEAD `76230d3` (2 files, §1);
  no `Mac`/`SecureRandom` anywhere in main code.
- The pinned `AccountKey.of("agni", "Test Resident")` vector
  (`35e7e6f1…`) re-verified with `sha256sum` this session; all other
  §6 vectors were produced by `md5sum`/`sha256sum` in session 211,
  not copied from memory.
- Design-only chunk: no code changed, no tests to run.
  Apple-side status UNVERIFIED-ON-APPLE. Disk 56 GB free.

## Implementation landing (main session, 2026-11-28)

§5 step 1 landed, together with the digest half of step 2:

- `src/commonMain/kotlin/app/linkpoint/core/digest/Digests.kt` —
  the §3 surface exactly (`md5` / `sha256` / `md5Hex` / `sha256Hex` /
  member `ByteArray.toHex()`), one-shot only.
- `AccountKey.kt` moved to `commonMain` on `Digests.sha256Hex`;
  `AccountKeyTest.kt` moved to `commonTest` (same assertions, in the
  commonTest kotlin.test idiom) plus the §6 pinned storage vector
  (`35e7e6f1…`) as a test.
- `LoginClient.md5Hex` now delegates to `Digests.md5Hex`, and the §6
  wire vectors (`md5Hex("x")`, `id0`/`mac` for deviceId `"dev-1"`)
  are pinned in `LoginTest`. The §5 step-2 gate governs `Login.kt`'s
  *move* to commonMain (still waiting on seams #3/#4); the digest
  call itself is re-pointed now, so step 3's end-state — zero
  `java.security.MessageDigest` in main code — is already reached
  and grep-verified over `src/` (no `Mac`/`SecureRandom` either).
  Nothing remains for the delete step.
- One staleness in §1/§4, recorded rather than silently rewritten:
  §1 describes `hashPassword` as unconditional `take(16)`. The
  password fix (landed after this design) made truncation
  conditional on the Second Life login server (LibreMetaverse
  parity, live-proved against OpenSim). The delegation preserves
  the current behaviour byte-for-byte; §4 rule 3's warning stands
  for the SL branch.
- Vectors: RFC 1321 full suite + million-'a'; FIPS 180-4 empty /
  "abc" / 56-byte / million-'a'; §6 boundary (56/64-byte) and wire
  vectors; the password cross-checks — md5("LinkpointTest2026") =
  `097a1d489af583af9dddce3bc6933add` and its truncated form
  `a7e79b5614ca4c76745ea6b4153e91e2`. All expected values are the
  published constants or were cross-checked with `md5sum` /
  `sha256sum`, never produced by the implementation under test.
- Verification: full non-socket suite once (Joe's exclusions:
  SessionTest, SessionRobustnessTest, UdpSocketContractTest,
  RegionSwitchTest, SoundProtocolTest, RadarTest, MockGridTest,
  MockGridSoundTest, SocialTest) — **397 tests, OK** (385 baseline
  + 12 new: 10 DigestsTest, AccountKey pinned vector, LoginTest
  wire vectors). The known TeleportSessionLifecycleTest flake did
  not fire. Apple-side status UNVERIFIED-ON-APPLE (common code,
  JVM-verified; native compilation awaits a real toolchain).
