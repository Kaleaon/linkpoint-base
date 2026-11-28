# UUID unification — decision and migration plan

*WORK-QUEUE item 1. Claimed 2026-11-28 by
goal:linkpoint-viewer-new-version-continual-development (session 175).
Enabling chunk landed session 175; per-file migration follows in later
sessions, one bounded chunk each.*

## Decision

**The common type is `app.linkpoint.base.Uuid`** (already in
`src/commonMain/kotlin/app/linkpoint/base/Uuid.kt`). The migrated core
adopts it; `java.util.UUID` leaves the core entirely. No expect/actual
alias — the base type is pure common Kotlin (two `Long`s, no platform
APIs), so every target compiles it unchanged.

Why this type, not a wrapper around `java.util.UUID`:

- Its representation *is* the wire representation: UUIDs travel as 16
  raw bytes, most significant first (`Wire.uuid` / `Wire.uuid()`), and
  the base type is exactly `(mostSignificantBits, leastSignificantBits)`.
- It already has the surface the core needs: canonical lowercase
  `toString()`, strict `parse()` (nullable), `ZERO`, value
  `equals`/`hashCode` (UUIDs are map keys throughout the core).
- The two capabilities it lacked for the core are added in the enabling
  chunk (below), in common code, so no new seam is created.

## Leniency audit — the one behaviour gap, and why it is safe

`java.util.UUID.fromString` is lenient: it splits on `-` and accepts
any five hex fields, of any length (short forms like `1-2-3-4-5` parse;
over-long fields are silently truncated by the shifts; uppercase is
accepted). `Uuid.parse` is strict: exactly 36 characters,
`8-4-4-4-12`, hyphens at 8/13/18/23, hex only (uppercase accepted,
`toString` always emits lowercase canonical — identical to
`java.util.UUID.toString`).

Every `fromString` call site in the core was audited (2026-11-28);
none depends on a lenient form:

| Site | Input source | Verdict |
|---|---|---|
| `ViewerSession.kt:123-124` | login XML-RPC `agent_id` / `session_id` | grid emits canonical form; direct (throwing) use preserved via new `Uuid.fromString` |
| `ViewerSession.kt:127,131` | login `inventoryRootId`, buddy-list ids | already `runCatching { … }.getOrNull()` — failure-tolerant |
| `Llsd.kt:59` | LLSD XML `<uuid>` text | canonical text; empty string already maps to `NIL_UUID` |
| `LlsdBinary.kt:119` | LLSD binary `'u'`, exactly 36 ASCII chars | canonical by construction (fixed-width read) |
| `Login.kt:202-203` | login XML-RPC `folder_id` / `parent_id` | already `runCatching { … }.getOrNull()` |
| `TextureEntry.kt:27` | constant `5748decc-f629-461c-9a36-a35a221fe21f` | canonical literal |

The wire codec never parses text at all (`Wire.kt:235,269-273`
reads/writes 16 raw bytes). No test or fixture feeds a non-canonical
UUID string. Conclusion: strict-canonical parsing changes no
observable behaviour; the strictness is a (documented) tightening, not
a behaviour change.

## Count correction

docs/CORE-MIGRATION.md says "14 files". Re-counted 2026-11-28:
**18 files in `jvmMain`** use `java.util.UUID` (plus 16 files in
`jvmTest`, which migrate with their files):

`ViewerSession`, `SoundEvents`, `SoundFetcher`, `SoundScene`,
`TextureData`, `Llsd`, `LlsdBinary`, `Login`, `Models`,
`ErrorRecoveryManager`, `Messages`, `Wire`, `AssetFetcher`,
`ObjectDecoder`, `Objects`, `Particles`, `SceneStore`, `TextureEntry`.

(`Login` and `SceneStore` are missing from the migration doc's list.)

## Capability gaps found in the audit, closed in the enabling chunk

- `UUID.randomUUID()` — 3 main-code sites (`ViewerSession.kt:677`
  IM session id; `ErrorRecoveryManager.kt:15,33` diagnostic ids as
  strings). Added `Uuid.random()`: version-4, via `kotlin.random`
  (common code, no platform API), version nibble `4`, variant `10xx`.
- Throwing `fromString` — `ViewerSession.kt:123-124` calls it directly.
  Added `Uuid.fromString(text): Uuid`, throwing
  `IllegalArgumentException` on malformed input (same contract as
  `java.util.UUID.fromString`, strict-canonical — see leniency audit).
- `UUID(0, 0)` zero — already `Uuid.ZERO`. `UUID(msb, lsb)`
  constructor — same shape as the base primary constructor.
  `mostSignificantBits` / `leastSignificantBits` — public vals, same.
  `Messages.imSessionId` xors the two longs — works on the vals.
- No use anywhere of `version()`, `variant()`,
  `nameUUIDFromBytes`, `clockSequence`, `timestamp` — nothing else to
  port.

## Migration plan (later sessions, one bounded chunk each)

Dependency order — codec first, consumers after; the `jvmTest` suite
stays green on the non-socket classes at every step (socket tests
cannot run in this sandbox — standing fact):

1. `Wire` — the codec: `uuid(v)` / `uuid()` read-write on the base
   type. Foundation; everything else follows.
2. `Messages` (+ `NULL_UUID` → `Uuid.ZERO`, `imSessionId` xor).
3. `Llsd` / `LlsdBinary` (+ `NIL_UUID` → `Uuid.ZERO`).
4. `Models`, `Objects`, `ObjectDecoder`, `Particles`, `TextureEntry`,
   `TextureData`.
5. `AssetFetcher`, `SceneStore`, `Login`, `ErrorRecoveryManager`,
   sound trio (`SoundEvents`, `SoundFetcher`, `SoundScene`).
6. `ViewerSession` last (largest consumer; login-result parsing,
   `UUID.randomUUID()` → `Uuid.random()`, `UUID(0, 0)` → `Uuid.ZERO`).
7. `jvmTest` files migrate with the files they exercise; the
   `UuidTest` added in the enabling chunk stays in `commonTest` as the
   type's own suite.

Wire behaviour is unchanged throughout: 16 raw bytes, most
significant first; `toString` canonical lowercase. Nothing in this
item touches the wire vectors or the socket tests' expectations.
