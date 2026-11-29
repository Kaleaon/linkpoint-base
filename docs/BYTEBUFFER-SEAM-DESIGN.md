# Seam #6 — ByteBuffer codec seam: design

*WORK-QUEUE item 6. Provenance: drafted twice by the sibling goals —
the Apple goal's session 212 (re-verified verbatim by its sessions
219 and 221) and the Windows goal's session 6 — and reconciled +
landed in-repo by the claiming session (main session at Joe's
direction, 2026-11-28), in the claim commit. Where the two drafts
disagreed, §3 records the reconciliation and the tree fact that
decided it. The implementation-landing section is appended by the
landing commit.*

## 1. Audit — `java.nio` in main code (re-verified 2026-11-28, tree at remote `56c2b0aa`)

Exactly **3 files, 11 references**. No channels, no direct buffers, no
memory-mapped IO, no `java.nio.charset` — the codec's entire NIO
surface is read-only cursors over a wrapped `ByteArray`.

| File | Lines | Order | ByteBuffer operations used |
|---|---|---|---|
| `net/Wire.kt` (`WireReader`, buf at :259) | 309 | `LITTLE_ENDIAN` | `wrap.order(LE)`, `remaining()`, `get()`, `.short`, `.int`, `.long`, `.float`, `get(ByteArray)`; `guard(n)` = `require(remaining >= n)` → `"Truncated message"` |
| `llsd/LlsdBinary.kt` | 155 | big-endian (default) | `wrap`, `position(pos)`/`position()`, `hasRemaining()`, `get()`, `.int`, `.double`, `.long`, `remaining()`, `get(ByteArray)`; catches `BufferUnderflowException` → `IllegalArgumentException("Truncated LLSD", e)` |
| `scene/KeyframeMotion.kt` (`private class Reader`, buf at :291) | 483 | `LITTLE_ENDIAN` | `wrap.order(LE)`, `.short`, `.int`, `.float`, `get()`, absolute `get(end)` NUL-scan, `position()`/`position(end+1)`, `limit()`, `duplicate()`, `get(ByteArray)`; no guards — underflow propagates to `decode()`'s `catch (Exception)` → null |

Adjacent JVM leaks in the same files / the codec's blast radius
(audited the same day):

- **Float-bits conversions** (`java.lang.Float`): `Wire.kt`
  `WireWriter.f32` (`floatToIntBits`); `scene/ObjectDecoder.kt:240`
  (`Bytes.f32`, `intBitsToFloat`); `scene/TextureEntry.kt:71`
  (`floatAt`); `terrain/BitReader.kt` / `BitWriter` (`float()` /
  `float`). Common `Float.toBits()` / `Float.fromBits()` are
  bit-identical (same 32-bit pattern, NaN canonicalised the same
  way, `-0.0` sign preserved). Only the `Wire.kt` site is inside a
  file this seam moves; the other three are one-line prep for their
  own files' move chunks (§9).
- **`java.lang.Math.toRadians`** at `KeyframeMotion.kt`
  (`mayaQuatZyx`, the legacy 0.1 Euler path) — a commonMain compile
  error of the same class seam #9 closed in `TerrainComposition`.
  Swapped with the file's move; the replacement formula is pinned
  bit-exact against the JDK by a probe before the swap (the probe's
  verdict: `angdeg * (PI / 180.0)` matches `Math.toRadians`
  bit-for-bit over 200k values on JDK 21; the naive
  `angdeg / 180.0 * PI` form does not).
- `KeyframeMotion`'s `java.util.TreeMap` is **already gone** —
  seam #9 step 5 swapped it in place (plain map + sorted reads).
  The Apple draft's §5 gating is stale on this point.
- `Wire.kt`'s writer sink is **already common** — seam #9 step 1
  swapped `ByteArrayOutputStream` → `core/io/ByteArrayBuilder` in
  place. The file's only remaining JVM couplings are the reader
  cursor and `floatToIntBits`.

What is NOT `ByteBuffer` (and therefore not this seam's problem):
`PacketCodec.decode` (manual `data[i]` indexing; zero-coding is pure
`ByteArray`), `Msg` / `PacketFlags` / `Packet` (pure constants/data),
`LlsdNotation` (hand-rolled `ByteArray` + index already), the
hand-rolled cursors in `ObjectDecoder.Bytes` (:233) and
`Particles.Cursor` (:75) — unification onto the common cursor is a
recorded follow-up (§9), not part of this seam.

Test-side `ByteBuffer` use (`MeshAndSceneTest`,
`SessionRobustnessTest`, `mock/Encoders`) is JVM test code and stays
JVM; the `commonTest` equivalents for this seam are written fresh
against the common API (§7), not ported from those helpers.

## 2. Wire contract (preserve byte-identically)

- **Message bodies are little-endian** (`WireReader`); **LLSD binary
  is big-endian** (`LlsdBinary` relies on `ByteBuffer`'s default
  order). The order is a property of the *format*, never of the
  platform — there is no host order anywhere in this seam.
- **UUIDs are 16 sequential bytes, most-significant first**, in both
  paths — byte-order-neutral. `WireReader.uuid()` stays byte-wise;
  it is not "simplified" into a u64 pair.
- **IPADDR / IPPORT are network order (big-endian)** in
  `WireReader.ipv4` / `port`, built from raw `bytes()` — they do not
  inherit the reader's LE order.
- **f32 is IEEE-754 bits, nothing more**: `Float.toBits()` /
  `Float.fromBits()` replace `floatToIntBits` / `intBitsToFloat`
  with identical results.
- **Truncation contract**: `WireReader` throws
  `IllegalArgumentException("Truncated message")`; `LlsdBinary`
  throws `IllegalArgumentException("Truncated LLSD")` (today by
  wrapping `BufferUnderflowException`; after the swap the cursor
  throws it directly — exception type + message preserved, the
  wrapped JVM cause is not part of the contract). `KeyframeMotion`'s
  reader throws into `decode()`'s catch-all → null, as today.
- **Zero-coding, message-number encoding, appended-ACK layout
  unchanged** — already pure `ByteArray`; the seam moves them, it
  does not touch them.

## 3. Decision — hand-rolled common `ByteCursor`, read-only, no expect/actual

One hand-written, dependency-free, **read-only** cursor class in
`commonMain`. Same ruling shape as seams #4 (XML), #5 (digests) and
#9 (streams); opposite shape to seam #3 (HTTP), for opposite
reasons — HTTP needs platform TLS stacks, the byte codec needs
identical bytes on every target.

**Reconciliation of the two drafts** (recorded, not silent):

- *Scope.* The Windows draft absorbed a writer side
  (`ByteWriter` + a growable sink); the Apple draft scoped reads
  only, leaving encoding to seam #9. Seam #9 has since **landed**
  and gave the writer its common sink (`ByteArrayBuilder`, already
  swapped into `Wire.kt` in place) — the read-only scope is the one
  that matches the tree. No `ByteWriter` is created.
- *Order handling.* The Windows draft chose one primitive pair with
  an explicit `ByteOrder` enum taken at construction; the Apple
  draft chose per-method suffixes (`u16LE` / `u16BE`). **Suffixes
  win**: the three call sites are fixed-order, and a mutable or
  constructor order flag would let a call site silently read in the
  wrong order — the exact failure §2 calls load-bearing. Each
  method name states its order at every call.
- *Home package.* The Apple draft left `net` vs a new `codec`
  package open; the Windows draft proposed `core.bytes`. Seam #9
  has since established `app.linkpoint.core.io` as the home of the
  core's byte utilities (`ByteArrayBuilder`, `ZlibInflater`,
  `IntMath`) — `ByteCursor` lands there.
- *Truncation message.* Neither draft specified how the two
  call-site messages survive a shared cursor. The cursor takes a
  `truncatedMessage` constructor parameter (default `"Truncated"`);
  `WireReader` passes `"Truncated message"`, `LlsdBinary` passes
  `"Truncated LLSD"`, so each site's observable contract is exact.

Reasons for the hand-rolled shape (both drafts agree):

1. **Determinism is the requirement.** This is the most-tested code
   in the tree (`WireTest` + `WireConformanceTest` against the
   canonical master template vectors, the 118 `.anim` fixtures,
   mesh/LLSD vectors). A codec that assembles fields differently
   per platform is a viewer that misreads the grid on one platform
   only, with no local signal. Pure Kotlin assembles the same bytes
   on JVM, mingwX64, linuxX64, Apple and Android from one source.
2. **Almost nothing here actually needs `ByteBuffer`.** Each site
   uses it as a positioned index over a `ByteArray`. There is no
   direct buffer, no view, no flip/compact, no memory-mapped file —
   nothing `ByteBuffer` does that a `ByteArray` + `pos` cannot.
3. **The platform buffer stories are all worse.** Kotlin/Native has
   no `java.nio`; WinRT's `IBuffer` is a COM abstraction with the
   wrong shape for a field cursor; Apple has no equivalent cursor
   type to cinterop against. Expect/actual would duplicate the
   codec per target on the exact path the circuit depends on.
4. **Zero new dependencies.** `kotlinx-io` / okio are streaming
   `Buffer`/`Source`/`Sink` APIs — the wrong shape for a
   random-access field reader with a position, and far more surface
   than this seam needs.

## 4. API shape

```kotlin
package app.linkpoint.core.io

/** Positioned read-only field cursor over a byte array. Throws IllegalArgumentException on truncation. */
class ByteCursor(
    val data: ByteArray,
    var pos: Int = 0,
    val limit: Int = data.size,
    private val truncatedMessage: String = "Truncated",
) {
    val remaining: Int get() = limit - pos
    fun u8(): Int            // one byte, masked (0..255)
    fun s8(): Int            // one byte, signed (-128..127)
    fun u16LE(): Int; fun u16BE(): Int
    fun s16LE(): Int; fun s16BE(): Int
    fun u32LE(): Long; fun u32BE(): Long
    fun s32LE(): Int; fun s32BE(): Int
    fun u64LE(): Long; fun u64BE(): Long   // u64 == s64 bit pattern; one method per order
    fun f32LE(): Float; fun f32BE(): Float  // Float.fromBits of the u32 read
    fun f64LE(): Double; fun f64BE(): Double
    fun bytes(n: Int): ByteArray            // guarded copy of the next n bytes
    fun peekByteAt(index: Int): Int         // absolute masked read (KeyframeMotion's NUL scan)
    fun copy(): ByteCursor                  // shares the array + limit, own pos (replaces duplicate())
}
```

Every multi-byte read assembles manually with `and 0xFF` masking on
each byte (the signed-byte rule) and is guarded by
`require(remaining >= n)` semantics that throw
`IllegalArgumentException(truncatedMessage)` — never an
index-out-of-bounds accident with a different type or message.

Public-API preservation (call sites do not change shape):
`WireReader` / `WireWriter` / `PacketCodec` / `Packet` / `Msg` /
`PacketFlags` keep identical public signatures; internally
`WireReader` delegates to `ByteCursor(bytes, truncatedMessage =
"Truncated message")` and keeps its own `guard(n)` (same message)
in front of every read, exactly as today.

## 5. Per-consumer migration

- **`net/Wire.kt` → commonMain.** Cursor swap (§4) +
  `WireWriter.f32` → `s32(v.toBits())`; the `java.nio` /
  `java.lang.Float` imports disappear. The file's other deps are
  already common (`app.linkpoint.base.Uuid`,
  `core/io/ByteArrayBuilder`). Consumers (`Circuit`, `Messages`,
  `ObjectDecoder`) stay jvmMain and call the same signatures.
- **`llsd/LlsdBinary.kt` → commonMain**, with its seam-#1 ride-along
  in the same move (UUID-DECISION step 3): the `'u'` branch's
  `UUID(msb, lsb)` → common `Uuid(msb, lsb)` and notation's
  `java.util.UUID.fromString(36 chars)` → `Uuid.fromString` — both
  sites are canonical by construction per the UUID leniency audit
  (fixed-width reads), so strict-canonical parsing changes no
  observable behaviour. This makes `LlsdBinary`'s value model match
  the common `Llsd` (XML) model, which already yields `Uuid`.
  **Silent-cast sweep (the seam-#4 trap)**: the only main-code
  consumer is `LlMesh`, which reads values via `asLlsdMap` /
  `asLlsdList` and `as? Number` / `as? String` / `as? ByteArray`
  casts — no `java.util.UUID` cast exists on its values; the only
  test consumer (`MeshAndSceneTest` notation test) asserts no UUID
  value. The trap is verified closed before the swap, not after.
  The reader delegates to `ByteCursor(data, pos, truncatedMessage =
  "Truncated LLSD")`; `read()` keeps its `require(remaining > 0)`
  and its `bytes(b, n)` keeps `require(n >= 0 && n <= remaining)`
  with its own `"Truncated LLSD data"` message; the
  `BufferUnderflowException` catch in `parse()` is deleted.
  `read()`'s type byte is read via `s8().toChar()` so the
  `"Unknown LLSD type '$t'"` message reproduces the old
  signed-byte semantics exactly, including for bytes ≥ 0x80.
  `Parsed.end` comes from the cursor's `pos`.
- **`scene/KeyframeMotion.kt` → commonMain**, with its seam-#1
  ride-along: `FORCE_NO_LOOP` and `decode(bytes, assetId)` take the
  common `Uuid` (`Uuid.fromString` for the two canonical literals).
  The `Reader` delegates to `ByteCursor` (LE methods); the NUL scan
  uses `peekByteAt`, `bytesSlice` uses `copy()`, `fixedName16` uses
  `bytes(16)`, constraint bytes use `u8()`. `Math.toRadians` →
  the probed bit-exact common formula (§1). Consumers:
  `AnimationFetcher` (moves with it, below) and tests.
  `AnimationPlayer` keeps its `java.util.UUID` API and is untouched;
  its loader lambda in `ViewerSession` bridges with `toBase()` —
  the established boundary pattern.
- **`scene/AnimationFetcher.kt` → commonMain.** Its remaining
  couplings were seam #8's `ConcurrentHashMap` (→
  `core/concurrent/SynchronizedMap`, whose surface — `get`,
  `putIfAbsent`, `containsKey`, `clear` — covers every call site)
  and seam #1's `java.util.UUID` (→ common `Uuid`). `Http` /
  `HttpException` / coroutines are already common. The one jvmMain
  consumer is `ViewerSession`'s `animationPlayer` loader lambda:
  `animationAssets.request(id.toBase())` (one-line bridge;
  `ViewerSession` already imports `toBase`).
- **`scene/AssetFetcher.kt` → commonMain** (`MeshFetcher` +
  `SculptFetcher`). Same two swaps as `AnimationFetcher`
  (`ConcurrentHashMap` → `SynchronizedMap`, `java.util.UUID` →
  common `Uuid` — the caches ride the file's own move chunk, as
  seam #9's landing note recorded). Deps: `LlMesh` (moves below),
  `J2kImage` / `J2kHeader` / `J2kDecoder` (commonMain since seam
  #8), `Http` (common). No jvmMain consumer exists; test consumers
  bridge with `toBase()` at their call sites (`MockGridTest`,
  `RiggedMeshTest`, `OpenSimLiveTest`,
  `OpenSimLiveSessionTest`) — the same pattern `TextureFetcher`'s
  seam-#8 move already established in those files.
- **`scene/LlMesh.kt` → commonMain.** Its streams couplings were
  swapped by seam #9 in place (`ByteArrayBuilder`, `ZlibInflater`);
  its only remaining gate was `LlsdBinary` (above). One enabling
  extraction rides with it: `MeshFace` is defined in
  `scene/PrimVolume.kt`, whose own audit is **not** clean —
  `PrimVolume` consumes `PrimParams` from jvmMain `Objects.kt`
  (seam #1's web), so the file stays. `MeshFace` itself is a plain
  array-carrying class with no dependency beyond its fields, so it
  is extracted verbatim into commonMain `scene/MeshFace.kt` (the
  `InventoryFolder`-with-`Login` precedent) and `PrimVolume.kt`
  keeps `PrimMesh` + the builder in jvmMain, referencing the common
  `MeshFace`. `Sculpt.kt` is likewise audited clean but is not
  required by any file in this chunk; it stays jvmMain (§9).

## 6. Gating — before / after

| File | Before seam #6 | After seam #6 |
|---|---|---|
| `net/Wire.kt` | #6 cursor + #9 sink | **moves** (#9 sink already landed) |
| `llsd/LlsdBinary.kt` | #6 cursor + #1 UUID | **moves** (ride-along in this chunk) |
| `scene/KeyframeMotion.kt` | #6 cursor + #1 UUID + #9 TreeMap | **moves** (TreeMap done by #9; ride-along here) |
| `scene/AnimationFetcher.kt` | #6 via KeyframeMotion + #8 cache + #1 UUID | **moves** |
| `scene/AssetFetcher.kt` | #6+#1 via LlMesh + own caches | **moves** |
| `scene/LlMesh.kt` | #6+#1 via LlsdBinary | **moves** (with the `MeshFace` extraction) |
| `scene/PrimVolume.kt` | `PrimParams` (Objects.kt, #1 web) | stays jvmMain; `MeshFace` extracted to commonMain |

Still gated after this seam, unchanged: `Circuit` / `Messages` /
`ObjectDecoder` (their own couplings — items 2/7/8 and their move
chunks), `ViewerSession` last (items 7+8), `Windlight` (resource
loader design), `SoundFetcher`'s move (the `SoundScene` web + its
item-7 clock default).

## 7. Golden vectors + contract tests

Computed with `python3 struct` on literal byte strings (Windows
draft §6; no repo code executed). Asserted in `commonTest` when the
module lands, alongside the Apple draft's contract tests (BE/LE
round-trips, truncation failures, `peekByteAt` / `copy()`
equivalence with the old `duplicate()` behaviour) and a
deterministic-seed random round-trip sweep:

| Assertion | Value |
|---|---|
| LE `u32` of `01 02 03 04` | `0x04030201` (67,305,985) |
| BE `s32` of `01 02 03 04` | `0x01020304` (16,909,060) |
| LE `f32` bits of `100.0f` | `0x42C80000` |
| LE `f32` bits of `-0.0f` | `0x80000000` (sign bit survives — `toBits`/`fromBits` preserve it; `==` would not) |
| BE `f64` bits of `1.0` | `0x3FF0000000000000` |
| LE `u16` of `FF FF` | `65535` (unsigned — a missed `and 0xFF` reads `-1`) |
| BE `u64` of `00 01 02 03 04 05 06 07` | `0x0001020304050607` |

Plus an `LlsdBinary` commonTest pin: binary `'u'` and notation `'u'`
both yield the common `Uuid` (equal to `Uuid.fromString` of the
canonical text), and truncated binary input throws
`IllegalArgumentException("Truncated LLSD")`.

Existing tests that become the regression net (unchanged
expectations; they stay in `jvmTest` and call the moved code):
`WireTest` + `WireConformanceTest` (canonical master template
vectors in `test-vectors/protocol/`), `KeyframeMotionTest` (all 118
built-in `.anim` fixtures: 1,946 joint entries, exactly the kit's 4
dummy entries), `MeshAndSceneTest`, `RiggedMeshTest`. The
differential oracle is this suite + §7's vectors — no old
implementation is kept around as a harness (the Windows draft's
step-4 harness is satisfied by the suite it names: `WireTest` +
`WireConformanceTest` + randomized round-trip identity, which lands
as the `commonTest` sweep).

## 8. Migration steps (as executed by the claiming chunk)

1. Land `core/io/ByteCursor.kt` in commonMain + `commonTest`
   vectors (§7). No call-site change yet.
2. Swap the three readers onto `ByteCursor` in place
   (`WireReader`, `LlsdBinary.read`, `KeyframeMotion.Reader`) +
   `WireWriter.f32` → `toBits()`; suite green on the JVM.
3. Move the files (§5) with their seam-#1 ride-alongs and the
   fetcher cache swaps; bridge the jvmMain/test call sites
   (`ViewerSession` loader lambda; the four fetcher test files;
   `KeyframeMotionTest`'s `assetId` values).
4. Common-source audit: `commonMain` compiles alone (only the
   skeleton's `platformName` expect error, by design) — proves no
   moved file references a JVM type or a jvmMain file.
5. Full non-socket JVM suite once (Joe's exclusions) + live proof:
   production `LoginClient.login` + `Caps.fetch` against the local
   OpenSim with the moved code.
6. Sweep: verify zero `java.nio` in main code; delete the imports.

Native compilation of the moved files remains JVM-verified only —
UNVERIFIED-ON-NATIVE until a real Kotlin/Native toolchain runs
them, per the queue's standing label.

## 9. Open points / follow-ups (recorded, not in this chunk)

- **Cursor unification follow-up**: `ObjectDecoder.Bytes` (:233)
  and `Particles.Cursor` (:75) are hand-rolled cursors that could
  adopt `ByteCursor`; they work, and migrating them widens the
  blast radius beyond this seam. Their float-bits one-liners
  (`ObjectDecoder.Bytes.f32`, `TextureEntry.floatAt`,
  `BitReader`/`BitWriter.float`) land as prep in their own files'
  move chunks.
- **`scene/Sculpt.kt`** audited clean (imports: common `J2kImage` +
  `kotlin.math`) but not moved — nothing in this chunk requires it;
  it rides the next scene move chunk.
- Whether `u64` needs a signed alias name — one method per order is
  enough; no call site reads clearer with an `s64` alias today.

## 10. Implementation landing (2026-11-28, main session at Joe's direction)

Landed as designed, with three corrections recorded against the
claim-commit text of this document (the landing commit carries
them):

- **§5's `PrimVolume` claim was wrong.** The claim text said the
  file's audit was clean (imports `kotlin.math` only). The first
  compile proved otherwise: `PrimVolume` consumes `PrimParams`
  from jvmMain `Objects.kt` — imports alone do not show
  same-package references, and the audit missed them. The landing
  therefore extracts `MeshFace` verbatim into commonMain
  `scene/MeshFace.kt` and leaves `PrimVolume.kt` (with `PrimMesh`)
  in jvmMain. §5/§6 are corrected in the landing commit.
- **§1's `Math.toRadians` formula was wrong.** The claim text
  asserted the JDK computes `angdeg / 180.0 * PI`. The pre-swap
  probe (JDK 21, 200,000 values incl. edge cases) shows
  `angdeg * (PI / 180.0)` is the bit-identical form (0 mismatches;
  the `/ 180 * PI` form mismatches 49,204 times). The code uses
  the probed form; §1 is corrected in the landing commit.
- **`ByteCursor`'s first cut composed reads from guarded
  sub-reads**, so a truncated multi-byte read consumed bytes
  before throwing — `ByteBuffer`'s primitive reads are atomic.
  The seam's own `limitBoundsEveryRead` vector caught it in the
  first suite run; the reads now guard their full width and
  assemble directly. (The same run's second failure was a
  test-side bug — the float sweep compared against a different
  random value than the one encoded — fixed in the test.)

**As landed.** `core/io/ByteCursor.kt` (§4's surface, plus the
atomicity note in its doc). Moves, all to commonMain: `net/Wire.kt`
(cursor + `f32` → `toBits()`), `llsd/LlsdBinary.kt` (cursor + the
seam-#1 ride-along; the `BufferUnderflowException` catch is gone
and `read()`'s type byte goes through `s8().toChar()` so the
unknown-type message matches the old signed-byte semantics),
`scene/KeyframeMotion.kt` (cursor + UUID ride-along + the
`toRadians` swap), `scene/AnimationFetcher.kt` and
`scene/AssetFetcher.kt` (`SynchronizedMap` caches + UUID
ride-alongs), `scene/LlMesh.kt`, and the extracted
`scene/MeshFace.kt`. Bridges: `ViewerSession`'s animation loader
lambda (`id.toBase()`), and the test consumers
(`AnimationPlayerTest`, `KeyframeMotionTest`'s `assetId` values,
`MockGridTest`, `RiggedMeshTest`, `OpenSimLiveTest`,
`OpenSimLiveSessionTest`). Zero `java.nio` remains in main code
(grep-verified; test-side use stays JVM, per §1).

**Verification.** Common-source audit: `commonMain` compiled alone
shows exactly three errors, all `expect` declarations without
actuals in a common-only compile — `platformName` (the skeleton's
by-design seam), `createHttp` (seam #3) and `createUdpSocket`
(seam #2) — i.e. no moved file references a JVM type or a jvmMain
file. Non-socket suite: first run 460 tests with the two
ByteCursor failures above plus the documented load-dependent
`TextureTest` flake (green in isolation, as recorded since seam
#4); after the fixes, a targeted run of the nine affected classes
passed 94/94 and the final full run is **460 tests, all green**
(446 baseline + 14 new: `ByteCursorTest` 9, `LlsdBinaryCommonTest`
5). Live proof: production `LoginClient.login` + `Caps.fetch`
against the local OpenSim with the moved code — agent
`602328bc-15b7-4a9b-b81a-27005d389ff4`, 20 skeleton folders,
exactly the 10 expected caps (three attempts spaced over ~5
minutes were needed against the grid's "already logged in"
artefact; the passing run is the proof). Native compilation of
the moved files remains JVM-verified only — UNVERIFIED-ON-NATIVE,
per the standing label.

**Consumer follow-up.** linkpoint-pc's `View3DPanel` constructs
`MeshFetcher`/`SculptFetcher` and calls them with
`java.util.UUID`; its next build against base bridges via
`UuidBridge.toBase()` (the seam-#8/#9 pattern). The base suite
does not compile that repo.
