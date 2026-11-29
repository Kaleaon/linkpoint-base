# XML seam — decision and migration plan

LANDED 2026-11-28 (Apple goal, session 210) — WORK-QUEUE item 4 claimed
by this goal. Drafted session 209; audit re-verified against the tree at
local HEAD `7beab78` (remote `1121e509`, tree `95598aca` — identical both
sides): `javax.xml`/`org.w3c.dom` in main code is still exactly the two
files below, `java.util.Base64` still exactly the same two files, and the
AV-5 commit between the draft audit (`92c2a1b`) and this landing touched
only `WORK-QUEUE.md`, `ViewerSession.kt`, `Messages.kt`, and the new AV-5
files/tests — `Llsd.kt`/`XmlRpc.kt` untouched.

## Decision

The XML seam is the smallest seam after HTTP, and its shape is dictated
by how little of the DOM the code actually uses. Both parsers use exactly
three DOM operations — element children, `tagName`, `textContent` — so
the design is a **hand-rolled minimal XML parser in `commonMain`**, not
a library and not expect/actual platform DOMs:

- `Llsd` (XML form) + `XmlRpc` move from `jvmMain` to `commonMain`
  almost verbatim. Their *writers* (`Llsd.toXml`, `XmlRpc.methodCall`)
  are already pure string-building — they move unchanged except for the
  two type swaps below.
- The *readers* (`Llsd.parseXml`, `XmlRpc.parseResponse`) swap the
  `DocumentBuilderFactory` + `org.w3c.dom` parse for a new common
  `XmlLite` parser (~150 lines) that produces a tiny element tree
  (`tag`, `attributes`, `children`, `text`) with exactly the semantics
  the two readers rely on.
- **No kotlinx-serialization-xml.** Considered and set aside: it is a
  third-party (non-JetBrains) dependency, its annotation model does not
  fit the untyped `Any?` value model both files produce, and the core's
  `commonMain` dependencies today are only JetBrains libraries
  (coroutines 1.10.2, serialization core/json 1.8.1) — same reasoning as
  the HTTP seam's no-Ktor decision (session 208).
- **No expect/actual platform DOMs.** Considered and set aside:
  `NSXMLParser` (Apple), `libxml2`/expat (Linux/Windows), `DocumentBuilder`
  (JVM) diverge in error behaviour, entity handling, and text
  normalisation — one hand-rolled parser gives one deterministic
  behaviour on every target, testable against the existing vectors.
- **Base64 moves with this seam.** `java.util.Base64` in main code is
  used by exactly these two files (verified by grep) — it is this seam's
  business, not seam #9's broadly. The enabling chunk lands a small
  common Base64 codec (standard alphabet encode; MIME-tolerant decode,
  matching `Base64.getMimeDecoder()`'s line-break/whitespace tolerance
  — LLSD binary values from servers may be line-wrapped).
- **UUID moves with this seam's type swap.** `Llsd`'s `uuid` handling
  swaps `java.util.UUID` for the common `Uuid`
  (`src/commonMain/.../base/Uuid.kt`, seam #1's enabling chunk):
  `UUID.fromString` → `Uuid.fromString`, `NIL_UUID` → `Uuid.ZERO`,
  `is UUID` → `is Uuid`. Strictness delta recorded, not guessed:
  `Uuid.fromString` is strict-canonical and rejects the lenient forms
  `java.util.UUID.fromString` accepts; `docs/UUID-DECISION.md` audited
  no core call site as depending on them, and wire UUIDs are canonical
  by the LLSD spec — the enabling chunk re-checks the test vectors for
  any lenient form before landing.

## Audit — the complete XML surface (2026-11-28, tree at 7beab78)

`javax.xml` / `org.w3c.dom` in main code (excluding tests): exactly two files.

| File | Lines | JVM couplings | Role |
| --- | --- | --- | --- |
| `llsd/Llsd.kt` | 127 | `ByteArrayInputStream`, `java.util.Base64`, `java.util.UUID`, `DocumentBuilderFactory`, `org.w3c.dom` | LLSD XML parse + write; value model `Any?` |
| `login/XmlRpc.kt` | 121 | `ByteArrayInputStream`, `java.util.Base64`, `java.util.UUID`, `DocumentBuilderFactory`, `org.w3c.dom` | XML-RPC `methodCall` write + `parseResponse` read; `Fault` exception |

Total: 248 lines. No other file in `src/` touches `javax.xml` or
`org.w3c.dom` (verified by grep over `src/commonMain` + `src/jvmMain` +
`src/jvmTest`).

**The DOM surface actually used** (both files, the whole of it):

- `children(e)` / `kids(e)` — element children only, in document order.
- `e.tagName` — dispatch on the tag.
- `e.textContent` — concatenation of all descendant text (used on leaf
  elements; for `<string>`/`<uri>` it is the whole value).
- Nothing else: no attributes are ever read (the `encoding="base64"`
  attribute on `<binary>` is ignored by the parser), no namespaces, no
  comments, no processing instructions, no CDATA in practice.

**XXE hardening today (must be preserved, and is test-covered):**
both files set `disallow-doctype-decl = true`,
`external-general-entities = false`, `external-parameter-entities =
false`, `isExpandEntityReferences = false`. `LoginTest.llsdRejectsDoctype`
asserts a `<!DOCTYPE … [<!ENTITY …>]>` document throws. The hand-rolled
parser is *stronger* by construction: it rejects any `<!DOCTYPE` outright
and never fetches anything external — there is no entity expansion to
disable. The ported test must keep asserting the throw.

**Value-model semantics the parser must reproduce exactly:**

- LLSD: `undef`→null, `boolean`→`text=="1" || equals("true", ignoreCase)`,
  `integer`→empty→0 else `toLong().toInt()` (truncating), `real`→empty→0.0
  else `toDouble()`, `string`/`uri`→raw text, `uuid`→empty→nil else
  `fromString`, `date`→`LlsdDate(trimmed)`, `binary`→MIME Base64 decode of
  trimmed text, `map`→strict `<key>`/value pairs (`require` on a
  non-`<key>` at an even position), `array`→children in order, unknown
  tag→`IllegalArgumentException`. Root must be `<llsd>`; empty root→null.
- XML-RPC: `string`→text, `int`/`i4`→Int, `i8`→Long when out of Int range
  else Int, `boolean`→`"1"` or `"true"`, `double`→`toDoubleOrNull() ?: 0.0`,
  `base64`→MIME decode, `dateTime.iso8601`→trimmed string, `nil`→null,
  `struct`→`LinkedHashMap`, `array`→`<data>`'s `<value>` children.
  `parseResponse` throws `Fault(code, text)` on `<fault>`, requires
  `<methodResponse>` root and a `<params>`/`<param>`/`<value>` chain,
  wraps unparseable XML as `IllegalArgumentException("The server's
  response was not valid XML", cause)`. A bare `<value>` with no typed
  child returns its text.
- Writers: `Llsd.toXml` escapes only `& < >` (no quote escaping — record
  as-is, do not "fix" in the move); `Double` appended via
  `StringBuilder.append(Double)`; `Long` truncated to `Int` on write;
  `XmlRpc.methodCall` escapes the same three characters. **Check item
  for the enabling chunk:** `Double.toString()` formatting parity
  JVM-vs-Native for extreme values (round-trip test today covers only
  `2.5`); add vectors for `1.0e-7` and `1e20` in `commonTest`.

**Consumers — every one in `jvmMain`, none constructs the parsers:**

- `Llsd`: `Caps` (fetch + `EventQueue` long-poll), `ViewerSession`
  (environment fetch, inventory folder fetch), `Windlight`
  (preset parse), `CentralBake`, `VoiceSignaling`.
- `XmlRpc`: `Login` only (`LoginClient.login`, `methodCall` +
  `parseResponse` + `Fault`).
- `LlsdDate` is also used by `LlsdBinary.kt` (binary/notation LLSD) —
  it moves to `commonMain` with `Llsd.kt`; `LlsdBinary` itself stays
  `jvmMain` (see scope note below).

**Tests to port to `commonTest` (from `LoginTest.kt`):**
`llsdRoundTrip` (map with int, list of string/double/bool/null/UUID,
byte array — note it uses `java.util.UUID.randomUUID()`, becomes
`Uuid.random()`), `llsdRejectsDoctype` (the XXE test), `requestCarriesIdentityAndNoRawDeviceId`
(`methodCall` string assertions), `faultBecomesFailure`
(`parseResponse` fault path, via `FakeHttp` — the fake moves with seam
#3's enabling chunk; if seam #4 lands first, the fault test stays JVM
until then). `MockGrid` (test-only) keeps using `Llsd.toXml`/`parseXml`
from the common location — no change needed once the move lands.

## Scope — what is NOT this seam

- **`LlsdBinary.kt` (155 lines) is NOT seam #4.** Binary + notation
  LLSD uses `java.nio.ByteBuffer` (seam #6) and `java.util.UUID`
  (seam #1); it moves only when both of those land. It shares the
  `LlsdDate` type with `Llsd.kt`, which is fine — the type moves,
  the file stays `jvmMain` and imports it from common.
- **No binary-LLSD work here.** The XML seam covers the `application/llsd+xml`
  and XML-RPC paths only; mesh headers / zlib-compressed binary LLSD
  (`LlMesh` via `LlsdBinary`) are unaffected.
- **`Contacts.kt`'s `java.net.URI` is seam #9**, not this seam (same
  exclusion as session 208).

## The `XmlLite` parser (commonMain — sketch; code lands in the enabling chunk)

```kotlin
class XmlLite {
    data class Element(val tag: String, val attributes: Map<String, String>, val children: List<Element>, val text: String)
    // text = concatenation of all descendant text nodes, entities decoded.
    // Throws IllegalArgumentException on: DOCTYPE anywhere, undefined entity,
    // mismatched/unclosed tag, junk after the root element, empty input.
}
```

Required behaviour (audited from the two readers, not a wish list):

- Elements, self-closing tags, attributes (parsed past correctly —
  quoted values may contain `>`), text, comments `<!-- … -->` (skipped),
  processing instructions `<? … ?>` (skipped, incl. the `<?xml …?>`
  declaration), CDATA `<![CDATA[…]]>` (kept as text — DOM `textContent`
  includes it, and a server could send it).
- Entity decoding in text and attribute values: the five predefined
  (`&amp; &lt; &gt; &quot; &apos;`) plus numeric refs (`&#…;`,
  `&#x…;`). Anything else — including `&x;` from a DOCTYPE entity —
  throws. No DTD, no external entities, no entity expansion, ever.
- `textContent` semantics: concatenation of *all* descendant text
  nodes, in order — matches the DOM calls the readers make.
- Whitespace: preserved verbatim inside leaf text (the readers trim
  where the DOM code trims — `boolean`/`integer`/`real`/`uuid`/`date`
  trim, `string`/`uri` do not). The parser must not normalise
  whitespace; the readers own trimming, as today.
- Errors are `IllegalArgumentException` (matching today's
  `require(...)` / `throw IllegalArgumentException(...)` sites) so the
  ported tests' `assertThrows` classes still hold.

## Platform actuals

None. That is the point of the seam: the parser is pure common Kotlin
with no platform APIs, so there is one implementation for JVM, Apple,
Linux, and Windows alike. The JVM keeps no `DocumentBuilderFactory`
path — the common parser replaces it everywhere, including on JVM/Android.

## Open points for the enabling chunk (do not guess)

1. **Parser home.** `XmlLite` as a new file in `commonMain/.../llsd/`
   (or a shared `xml/` package — `XmlRpc` lives in `login/`; decide by
   proximity to the two readers, not by aesthetics). It is used only by
   these two files; do not over-generalise it into a public XML API.
2. **Base64 codec home.** A small common `Base64` (encode standard,
   decode MIME-tolerant) — one file, used by `Llsd` + `XmlRpc` only.
   Do not pull it into seam #9's scope; seam #9 keeps Streams/Inflater.
3. **Lenient-UUID re-check.** Before landing, grep the test vectors and
   `MockGrid` fixtures for any non-canonical UUID string fed to
   `Llsd.parseXml` — if one exists, the strict `Uuid.fromString`
   breaks it and the enabling chunk must handle it explicitly.
4. **Consumer move order is gated, not free.** Moving `Llsd`/`XmlRpc`
   does NOT move any consumer: `Caps`/`EventQueue` need seam #3's
   `Http` in common first; `Login` needs seam #3 too; `ViewerSession`
   needs seams 7+8; `Windlight`/`CentralBake`/`VoiceSignaling` — verify
   each file's remaining JVM couplings at its own move time. The
   enabling chunk moves the two files + `XmlLite` + Base64 + the
   ported tests only.
5. **Fault type.** `XmlRpc.Fault` is a plain `Exception` subclass —
   common-safe as-is. No expect/actual needed.

## Migration plan (later sessions, one bounded chunk each)

1. **Enabling chunk:** land `XmlLite` + common Base64 in `commonMain`;
   move `Llsd` + `XmlRpc` (type swaps only: `Uuid`, Base64, parser);
   move `LlsdDate` with them; port `llsdRoundTrip`,
   `llsdRejectsDoctype`, `requestCarriesIdentityAndNoRawDeviceId` to
   `commonTest` (fault test follows seam #3's fake). JVM suite stays
   green (non-socket 122/122 baseline). Live verification against the
   local OpenSim instance (fixed port 9000) — login + a caps seed
   fetch — since the readers' behaviour is exercised end-to-end there.
2. **Caps + EventQueue → commonMain**, once seam #3 (HTTP) lands —
   they need `Http` common first; this seam is their other gate.
3. **Login → commonMain**, once seam #3 lands (`XmlRpc` + `Http` both
   common then).
4. **Windlight / CentralBake / VoiceSignaling → commonMain**, each
   when its own remaining couplings clear (verify per file at move time).
5. **`ViewerSession` → commonMain** last for this seam (needs 7+8);
   when it moves, the XML seam is done — every consumer common, zero
   platform XML code anywhere.
6. **LlsdBinary → commonMain** separately, when seams #1 + #6 land —
   not this seam's chunk, but its `LlsdDate` import resolves to the
   common type from step 1 onward.

## Verification of this chunk (the design landing)

- Audit re-verified by grep against the tree at local `7beab78`
  (remote `1121e509`, tree `95598aca` both sides):
  `javax.xml`/`org.w3c.dom` in main code is exactly the two files above;
  `java.util.Base64` in main code is exactly the same two files;
  `Llsd` consumers are the 5 files listed (+ `Login` for `XmlRpc`);
  `LlsdBinary.kt` confirmed `ByteBuffer` + `UUID` (seams #6 + #1,
  out of scope); common `Uuid` confirmed with `ZERO`, strict-canonical
  `fromString`, `random()`; `build.gradle.kts` confirmed with no XML
  library and `commonMain` deps limited to coroutines + serialization;
  `LoginTest` confirmed as the test home for the round-trip, DOCTYPE,
  methodCall-string, and fault cases.
- Design-only chunk: no code changed, no tests to run. Claim + landing
  pushed this session (remote HEAD verified `1121e509` stable before
  the push; local tree clean).

## Session rules added (session 209)

- **R209.1:** A seam whose readers use only `children`/`tagName`/
  `textContent` takes a hand-rolled common parser, not a library and
  not expect/actual platform DOMs — audit the DOM surface actually
  used, not the import list, to decide. The parser must reproduce the
  readers' trimming and error contracts exactly, and any test-covered
  hardening (here: DOCTYPE rejection) must survive the port as an
  asserted test.
- **R209.2:** `java.util.Base64` in main code lives in exactly two
  files — audit Base64's footprint before assigning it to seam #9's
  "Streams / Inflater / Base64" bucket. A utility used by one seam's
  files moves with that seam. Same check applies to any shared utility
  named in the queue: grep first, assign second.

## Implementation landing (enabling chunk — main session, 2026-11-28)

Landed as designed: `XmlLite` (commonMain, `llsd/`), the common
`Base64` codec (same package — its decode semantics were probed
against the JDK's MIME decoder first, an 18-case battery covering
wrapping, junk characters, unpadded finals and malformed padding, and
are pinned by `Base64ParityTest` in jvmTest), and `Llsd` + `XmlRpc` +
`LlsdDate` moved to commonMain with only the type swaps (writers
byte-identical). Tests ported to commonTest (`LlsdXmlTest`), the
design's Double vectors added (1.0E-7 / 1.0E20 write format +
round-trip). Live verification per the plan: production login +
`Caps.fetch` against the local OpenSim instance with the moved
readers (10 caps returned).

Deviations and gaps found — recorded, not silently absorbed:

1. **Open point 4 under-counted the type swap's ripple.** It said the
   enabling chunk moves "the two files + XmlLite + Base64 + the
   ported tests only", but the uuid type swap changes what
   `Llsd.parseXml` returns, and four jvmMain readers cast those values
   to `java.util.UUID`: `ViewerSession.fetchInventoryFolder` (request
   values out, folder/category/item/asset ids back),
   `ViewerSession`'s event-body casts (GroupID, parcel OwnerID,
   MediaID — `SimEvent` bodies are EventQueue LLSD, so they are this
   seam's output), and `CentralBake.requestBake`'s texture list; plus
   two test fixtures (`MockGrid`'s inventory reply,
   `CentralBakeTest.successReply`). Unconverted, every one of those
   casts fails *silently* at runtime (the suite would still have
   compiled and mostly passed). All now convert at the boundary via
   `UuidBridge` — the seam-#1 interim pattern — and retire with their
   files' own UUID-migration chunks.
2. **`requestCarriesIdentityAndNoRawDeviceId` was not ported
   verbatim.** It calls `LoginClient.buildParams` (jvmMain), and
   commonTest must not depend on jvmMain. commonTest carries a
   seam-level equivalent (same assertions over a params map of
   `buildParams`' shape); the end-to-end original stays in
   `LoginTest`. Same for `faultBecomesFailure`: it stays in
   `LoginTest`, and commonTest pins `XmlRpc.parseResponse`'s `Fault`
   directly.
3. **`Llsd.parseXml(ByteArray)` decodes UTF-8.** The DOM byte path
   honoured the XML declaration's encoding; LLSD is UTF-8 by spec and
   the String overload always forced UTF-8, so no in-spec behaviour
   changes.
4. **Native `Double.toString` parity** for the new vectors remains
   labelled unverified, as all native-target compilation is.

## Implementation landing (step 2 — Caps + EventQueue, main session, 2026-11-28)

Step 2 of the migration plan landed as the same chunk as seam #3's
step 3 (both designs sequence the move there; seam #3's `Http` had
landed in commonMain, clearing this step's gate). `Caps.kt` —
`Caps`, `SimEvent`, `EventQueue` — moved `jvmMain` → `commonMain`
with content byte-identical: its only parser dependency is the
now-common `Llsd`, and the file carries no JVM coupling of its own
(see the seam-#3 step-3 landing section in
docs/HTTP-SEAM-DESIGN.md for the full audit, verification, and live
proof — production login + caps seed fetch against the local
OpenSim, 10 caps). No deviation from this design. Remaining:
steps 3–5 (Login next — its gates have cleared — then Windlight /
CentralBake / VoiceSignaling, ViewerSession last) and step 6
(`LlsdBinary`, on seams #1 + #6).

## Implementation landing (step 3 — Login, main session, 2026-11-28)

Step 3 of the migration plan landed as the same chunk as seam #3's
step 4 (both designs sequence the move there; `Login`'s gates —
seam #3's `Http` and this seam's `XmlRpc`, both common — had
cleared). `Login.kt` moved `jvmMain` → `commonMain`; its three JVM
couplings (an HTTP `IOException`, a `java.net.URI` host lookup,
and `java.util.UUID` skeleton ids) were replaced by the common
`HttpException`, a small common host parser, and `Uuid.parse`
respectively, and `InventoryFolder` moved to commonMain with it
(its ids are the common `Uuid`; jvmMain boundary conversions ride
`UuidBridge`). The digest design's §8 flag was discharged in the
same chunk: `platform` is now a `LoginRequest` parameter
defaulting to "Android", so the wire bytes of every existing
consumer are unchanged. See the seam-#3 step-4 landing section in
docs/HTTP-SEAM-DESIGN.md for the full audit, verification
(non-socket suite 417 green), and live proof (production login +
caps seed fetch against the local OpenSim, 10 caps, the
17-character-password account). Remaining: steps 4–5 (Windlight /
CentralBake / VoiceSignaling, ViewerSession last) and step 6
(`LlsdBinary`, on seams #1 + #6).

## Implementation landing (step 4 — gate audit + the two cleared files, main session, 2026-11-28)

Step 4 of the migration plan ("Windlight / CentralBake /
VoiceSignaling → commonMain, each when its own remaining couplings
clear — verify per file at move time") was worked as a per-file
gate audit of the whole named set plus the asset fetchers seam #3's
step 4 groups with it. The rule applied, uniformly: a file moves
iff its own body is JVM-coupling-free **and** everything it
references is already in commonMain. Two files cleared; both moved
as pure renames (git records 100% similarity, zero content edits),
and no consumer changed:

- **`env/Environment.kt`** (`Env`, `Sky`, `Water`, `SkyState`) —
  imports are the common `Llsd` helpers (`asLlsdMap`/`asLlsdList`)
  and `kotlin.math` only. Its consumers (`RegionEnvironment`,
  `Windlight`, `ViewerSession`, `EnvTest`) stay where they are and
  consume it from common unchanged.
- **`voice/SdpMunger.kt`** — stdlib only (`Regex`, string ops); no
  JVM coupling and no reference to any `jvmMain` type. Its sole
  consumer (`VoiceSession`) stays `jvmMain` and calls it as before.

Everything else in the step's scope stayed, each on a named gate:

- **`env/Windlight.kt`** — its one coupling is the bundled-preset
  load: `Windlight::class.java.getResourceAsStream("/windlight/$name.xml")`
  (the `presets` lazy). The eight preset XMLs already live in
  `src/commonMain/resources/windlight/`, but **no design specifies
  a common bundled-resource loader** (expect/actual or otherwise),
  so the file is gated on that unspecified seam — not on #6/#7/#8/#9.
  Improvising a resource seam inside this chunk was declined, per
  the queue's no-improvisation rule.
- **`env/RegionEnvironment.kt`** — no JVM coupling of its own;
  transitively gated on `Windlight` (`sample()` calls
  `Windlight.sky` / `estimatedSunHour`).
- **The bake cluster** (`scene/BakedTextures.kt`,
  `scene/CentralBake.kt`, `scene/BakeController.kt`) — gated on
  `AppearanceTextures`, defined in `scene/AppearanceTextureEntry.kt`,
  whose `pack()` writer uses `java.io.ByteArrayOutputStream`
  (seam #9): `BakeOutcome.Baked` carries the type and
  `BakeController` calls `AppearanceTextures.fromFaceList`, so
  neither bake file can move before it. The cluster also shares a
  `java.util.UUID` value web (`BakedTexture.magicId`,
  `IMG_DEFAULT_AVATAR` / `IMG_DEFAULT`,
  `BakeReply.Success.textures`, `BakeController.bakedTextureUrl`)
  whose per-file seam-#1 migration rides with the cluster move,
  per the `Login` pattern, once seam #9 clears the linchpin file.
- **Voice cluster** (`voice/VoiceSession.kt`, `VoiceController.kt`,
  `VoiceSignaling.kt`, `VoiceTypes.kt`, `VoiceEngine.kt`,
  `SlData.kt`) — gated on seam #8 via `VoiceSession`'s
  `java.util.concurrent.atomic.AtomicReference<SpatialUpdate?>`
  (the pending-spatial slot). `VoiceController` owns the session
  (transitive); `VoiceSignaling`'s own deps are common (`Llsd`,
  `Http`) but it constructs/returns `VoiceTypes` types
  (`ParcelVoiceInfo`, `VoiceCandidate`); `VoiceTypes` carries
  `java.util.UUID` fields (`VoiceParticipant.agentId`) — the
  cluster's seam-#1 ride-along; `VoiceEngine`'s interfaces name
  `VoiceTypes` types; `SlData` parses `java.util.UUID.fromString`
  keys (the lenient parser — the strict-canonical common `Uuid`
  swap is a move-time decision for that chunk) and its only
  consumer is `VoiceSession`. Both designs move Voice* as one
  cluster, so no UUID-carrying leaf was split out of it.

Verification: full non-socket suite once, with the standing
exclusions — 417 tests run, the 417 baseline; the single failure
was `TextureTest.fetcherDownloadsDecodesAndRemembersFailures`,
the documented load-dependent flake (a 5 s wall-clock poll budget
around a J2K decode; the same test and signature the enabling
chunk recorded; 2 of 4 isolated runs fully green, and this
chunk's diff is exactly the two renames above, outside the
texture path). Live proof: production `LoginClient.login` +
`Caps.fetch` against the local OpenSim instance with the moved
code — login succeeded (agent `602328bc…`, inventory root
`65190d3d…`, 20 skeleton folders) and the seed fetch returned
the expected 10 caps (the first attempt hit the grid's
"already logged in" artefact; a spaced retry passed). Native
compilation of the moved files is JVM-verified only —
UNVERIFIED-ON-APPLE, per the standing label. Remaining in this
design: step 4's gated files (above), step 5 (`ViewerSession`),
step 6 (`LlsdBinary`, on seams #1 + #6).

## Step 4 follow-up (seam #8 chunk, main session, 2026-11-28)

Seam #8 (docs/CONCURRENCY-SEAM-DESIGN.md) landed and cleared two of
this step's gates: **the Voice cluster moved to commonMain** (all
six files; `VoiceSession`'s `AtomicReference` was the root gate)
and **`TextureData` moved** (its `ConcurrentHashMap` was the gate;
its decode dependency `J2kDecoder` moved with it after a
`System.arraycopy` → `copyInto` swap). Still gated from this
step's set: `AssetFetcher` (seam #9 via `LlMesh`), `AnimationFetcher`
(seam #6 via `KeyframeMotion`), `SoundFetcher`'s move (the
`SoundScene`/`SoundAssets` web + its seam-#7 clock default; its
seam-#8 lock migration is applied in place), the bake cluster
(seam #9), and `Windlight` (the unspecified resource-loader seam).
Suite 423; live login + caps proof passed. See the seam-#8 design
doc's implementation-landing section for the full record.
