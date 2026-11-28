# The performance contract

*Why no Linkpoint app is slowed down by sharing a core. Set at founding,
Nov 28, 2026, at Joe's direction: every platform gets its own fastest
native language and tools.*

## The shape

Three layers, each running at its own rate:

1. **Shell (per platform, native)** — UI and windowing in the platform's
   own fastest stack: Kotlin / Jetpack Compose on Android, Swift /
   SwiftUI on iOS and macOS, C++ / WinUI 3 on Windows, C++ / Qt 6 on
   Linux.
2. **Renderer (per platform, native)** — Filament everywhere, on each
   platform's native graphics API (Metal on Apple platforms, Vulkan on
   Android, Windows and Linux). The base never renders.
3. **Base (shared)** — protocol and session logic: login, circuit,
   messaging, inventory. This work arrives at network rate — messages
   per second, not frames per second.

## The rules

- **The base is never in a frame loop.** No per-frame, per-vertex or
  per-pixel call crosses into the base. The shell pulls state changes
  and pushes user actions; rendering proceeds without it.
- **The boundary is coarse-grained.** One call is one meaningful action
  (log in, send a chat line, teleport, fetch an inventory folder). Bulk
  data moves as buffers, never as item-by-item calls.
- **The base is compiled, not interpreted.** Kotlin/Native emits LLVM
  machine code for the Apple, Windows and Linux artifacts; Android uses
  ART ahead-of-time compilation. Release builds are the only builds
  whose performance counts: Kotlin/Native release mode with
  optimisation, link-time optimisation where the platform toolchain
  offers it.
- **Hot paths inside the base stay lean.** Codec and message loops
  allocate nothing per packet, use primitive arrays, and avoid
  reflection — the standards the Android core already follows.
- **Native tools only, per platform.** Xcode for Apple, MSVC for
  Windows, the system C++ toolchain for Linux, the Android SDK/NDK
  toolchain for Android. No Electron, no web views, no cross-platform
  UI toolkit anywhere in the family.

## What this costs

A real shell per platform is real work per platform — that is the
deliberate trade. What is shared is the part that is expensive to get
*right* (protocol behaviour, verified against real grids). What stays
native is the part that decides whether the app *feels* fast.
