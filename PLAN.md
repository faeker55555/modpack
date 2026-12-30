# PLAN.md — Context, Architecture & Roadmap for FaekPack

This document explains **what this modpack is**, **how all pieces fit together**, and **what needs to be built next** so any contributor or AI agent can orient themselves in under two minutes.

---

## 1. Vision & Core Experience

FaekPack targets a cohesive, **immersive perpetual-winter Minecraft 1.21.1 (NeoForge 21.1.268)** engineering, visuals, and chaotic coop sandbox:

- **Mechanical, Airship & Cozy Winter Sandbox:** *Create* (`6.0.10`) + *Create Aeronautics* (`1.3.3`) + *Sable* (`2.0.6` / testing `2.0.7`) + *Create: Winter Workshop* (`mods/winter_workshop`), paired with perpetual winter, real temperature/cold simulation where Create mechanisms react to cold, and chaotic/funny coop multiplayer gameplay.
- **Dual Renderer Architecture ("RTX vs Non-RTX" + Shared Snow/Ice VFX):**
  - **RTX Mode (*TexelRT*, `mods/neoforge_pt`):** Hardware Vulkan `VK_KHR_ray_query` path tracer writing into a world-space texel irradiance cache, paired with *SPBR Legacy* (labPBR 1.3 normals, roughness, metallic, emission). In RTX mode, **Sodium is bypassed** cleanly so TexelRT drives world rendering.
  - **Non-RTX Mode (*Sodium* + optional reflections-only RT experiment):** Uses Sodium optimization mods when hardware path tracing is toggled off or unavailable.
  - **Shared Snow, Ice & Frost VFX:** *Both* RTX and Non-RTX renderers implement custom VFX for snow, ice, and frost/rime overlays (real-time frost accumulation, ice optics/reflections, winter atmosphere).
- **Interactive CC:Tweaked Displays & Procedural Player Physics:**
  - **CC: Tweaked Area-Light Addon:** Monitors/terminals emit real **per-pixel area lighting** (with 256-color palette and per-pixel brightness control) plus crisp CRT/screen effects (`CC: Graphics`-style terminals).
  - **Procedural Player Animations & Sable Entity Physics:** Procedural player animation rig integrated as a Sable-style physics entity for natural movement on moving airships and contraptions.
- **Zero-Friction Distribution:** Players install **one single jar** (`faekpack-bootstrapper-0.1.0.jar`) instead of manually hunting down jars or re-downloading giant zip bundles on every update.

---

## 2. How the Auto-Downloader Works (`mods/bootstrapper`)

Why a FancyModLoader locator instead of a normal `@Mod`?
A normal `@Mod` runs *after* FML has already scanned `mods/`, which would force players to launch Minecraft twice on every update.

Instead, `faekpack-bootstrapper`:
1. Registers `dev.faekpack.bootstrap.BootstrapLocator` as a Java `ServiceLoader` implementation of `net.neoforged.neoforgespi.locating.IModFileCandidateLocator` with priority `HIGHEST_SYSTEM_PRIORITY + 100` (`1100`).
2. `ModDirTransformerDiscoverer` loads the bootstrapper into FML's `SERVICE` layer **before** `ModsFolderLocator` scans `mods/`.
3. `BootstrapLocator` loads `config/faekpack-bootstrap.json` (creating defaults if absent), fetches `pack/manifest.json` using ETag caching (`.faekpack/manifest.etag` + `.faekpack/cached-manifest.json`), and invokes `PackSyncer`:
   - Filters entries by `profile` (`minimal`, `default`, `full`), `side` (`client` vs `server`), and `ignoredIds`.
   - Verifies local files against `sha512` / `sha256` and `size`.
   - Downloads missing/updated files into `.faekpack/tmp/*.part` with retries, validates checksums, and atomically moves them into `mods/`, `resourcepacks/`, `shaderpacks/`, or `config/`.
   - Uses `.faekpack/state.json` to remove superseded versions of pack-managed files *without* ever touching a player's manually installed mods.
   - Respects `"overwrite": false` for user-editable config files.
   - Falls back gracefully to `.faekpack/cached-manifest.json` when offline.
4. Extracts the embedded `@Mod("faekpack")` companion (`META-INF/faekpack/faekpack-companion.jar`) into `.faekpack/cache/` and adds it to `IDiscoveryPipeline` so players also get `/faekpack status` and `/faekpack profile <name>` in-game.
5. `ModsFolderLocator` then runs immediately afterwards and loads every downloaded mod in the **same launch**.
6. Outside Minecraft, `java -jar faekpack-bootstrapper-0.1.0.jar sync|verify|status|profiles` exposes the exact same engine for CI, servers, and manual testing.

**Important invariant:** Because `BootstrapLocator` runs in FML's `SERVICE` layer (where third-party mod libraries like Gson are not guaranteed to exist), `mods/bootstrapper` uses **zero external runtime dependencies** — only JDK 21 (`java.net.http`, `java.security`, `javax.swing`) + `neoforgespi` + `slf4j-api`. Keep it dependency-free!

---

## 3. Integrated First-Party Mods (`mods/`) & GitHub Releases

### `mods/neoforge_pt` — TexelRT
- Java mod + Vulkan LWJGL 3.3.3 renderer (`src/main/java/dev/texelrt/`)
- GLSL compute / ray-query passes compiled to SPIR-V via `glslc` (`shaders/*.comp`, `*.glsl`)
- Multithreaded geometry packing & BVH helper in Rust (`rust/src/*.rs` -> `texelrt-geom`)
- Headless GPU test harness (`harness.sh`) and live dev-client harness (`mcrun.sh`)
- Resolves `Create` (`6.0.10+mc1.21.1`) and `Flywheel` (`1.0.6`) `compileOnly` dependencies from Maven; GitHub Actions publishes `texelrt-<version>.jar` to GitHub Releases and `pack/manifest.json` pins its asset URL + `sha256`.

### `mods/winter_workshop` — Create: Winter Workshop (authored by `fazarinda`)
- Confectionery & cozy winter Create addon (`dev.winter`, modId `winter_workshop`, `1.0.0`):
  - Heated basin caramel syrup + copper candy molds + autonomous berry coating + mechanical candy puller (`candy_cane`, liquid sugar / festive treats).
  - Signable gift boxes preserving container components, festive garlands, glass baubles, hot chocolate mugs, cast-iron stove, lantern theatre, and wind-up snow globe.
- **Integration TODO (`T-009`):** Wire `mods/winter_workshop/build.gradle` to resolve `Create` / `JEI` from Maven/Modrinth (removing local `libs/` dependency for CI), add to `.github/workflows/build-and-release.yml`, and publish into `pack/manifest.json`.

---

## 4. Planned Gameplay & Rendering Systems (Design Brainstorm 2026-12-30)

1. **Dual Renderer Toggle (`T-010`) + Shared Snow/Ice VFX (`T-011`):**
   - Switchable **RTX mode** (`TexelRT`, bypassing Sodium) vs **Non-RTX mode** (Sodium-accelerated rasterization, plus optional *reflections-only RT* exploration).
   - Shared snow, ice, and frost/rime shaders & VFX implemented across both renderers so every player gets the winter look regardless of GPU/mode.
2. **Perpetual Winter, Temperature Simulation & Create Reactions (`T-012`):**
   - Always-winter world state with real temperature/cold simulation and frost shader feedback.
   - Create kinetic/thermal mechanisms react to ambient cold (icing, heating requirements, cold-driven confectionery/liquid-sugar reactions).
3. **CC:Tweaked Area Light & Emissive Displays (`T-013`):**
   - Custom `CC: Tweaked` addon where monitor pixels act as true **area lights** (per-pixel brightness + 256-color support) feeding into lighting / TexelRT, plus stylized CRT/screen effects (`CC: Graphics`-inspired terminals and sharp cut-to-black reflection moments).
4. **Procedural Player Animations & Sable Entity Physics (`T-014`):**
   - Procedural animation rig + treating the player as a Sable-compatible physics entity for smooth airship/contraption traversal.
5. **Chaotic / Funny Coop Multiplayer Mods (`T-015`):**
   - Curate and integrate playful, chaotic coop multiplayer mechanics/mods tuned for group sessions.

---

## 5. Profiles & Mod Lineup

| Profile | Included Mods / Assets | Intended Use |
|---|---|---|
| `minimal` | `texelrt`, `create`, `sable`, `faekpack-info` | Fast smoke testing & minimal Create + RT dev setups |
| `default` | `minimal` + `create-aeronautics`, `jei`, `ferrite-core`, `spbr` (optional labPBR) *(planned: `winter_workshop`, winter/temp mod, coop mod, Non-RTX Sodium toggle)* | Recommended player & airship winter experience |
| `full` | `default` + `cc-tweaked`, `architectury-api`, `exposure` *(planned: CC area-light addon)* | Extended sandbox with ComputerCraft area lights & in-game photography |

---

## 6. Compatibility Rules & Hard Constraints

1. **Sodium Bypass in RTX Mode:** TexelRT renders via Vulkan `ray_query` and presents directly to GL (`GlPresenter`), replacing vanilla world rendering when enabled. Any rendering/culling mod (`Sodium`, `ImmediatelyFast`, `EntityCulling`) must either be cleanly bypassed when RTX mode is active (`T-010`) or live-tested with `mcrun.sh` before promotion to `default`.
2. **Sable pinned at `2.0.6` (investigating `2.0.7`):** `TexelRT`'s `SableBridge` was developed and verified against `sable-neoforge-1.21.1-2.0.6.jar`. Note that `Create: Winter Workshop` tested against `Sable 2.0.7` — upgrading `Sable` in `pack/manifest.json` requires testing `autotest/sable_basic.txt` and `autotest/sable_refl.txt` (`T-003`).
3. **Voxy license block:** Do **not** copy code from `MCRcortex/voxy` (proprietary "All rights reserved" license). See `mods/neoforge_pt/docs/VOXY_PORT_ASSESSMENT.md`.
4. **Linux x86_64 native helper for TexelRT:** Currently `mods/neoforge_pt` bundles `texelrt/native/linux-x86_64/texelrt-geom`. Windows/macOS support is tracked on `BOARD.md` (`T-006`).

---

## 7. Roadmap

- **Phase 1 (Done — v0.1.0):** Clean megarepo structure, `mods/bootstrapper` (`IModFileCandidateLocator` + CLI + `@Mod("faekpack")` companion + unit/HTTP tests), `mods/neoforge_pt` clean build from Maven, `pack/manifest.json` with verified SHA-512/SHA-256 hashes, GitHub Release `v0.1.0`, CI workflow, and agent/contributor docs.
- **Phase 1.5 (In Progress):** Integrated `mods/winter_workshop` source (`T-009` CI/Maven wiring next) and captured the full winter/dual-renderer/CC-area-light/coop roadmap (`T-010`..`T-015`).
- **Phase 2 (Next):** Live end-to-end launch test of `faekpack-bootstrapper-0.1.0.jar` inside NeoForge 21.1.268 (`runClient` / `mcrun.sh`), dual RTX/Non-RTX Sodium bypass architecture, `Create: Winter Workshop` build/release wiring, and tuned default configs in `pack/overrides/config/`.
- **Phase 3 (Gameplay & Polish):** Perpetual winter + temperature simulation with Create thermal reactions, shared snow/ice/frost VFX, `CC: Tweaked` per-pixel area-light addon, procedural Sable-entity player animations, chaotic coop mods, and Windows `texelrt-geom.exe` cross-compilation.
