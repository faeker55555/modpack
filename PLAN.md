# PLAN.md — Context, Architecture & Roadmap for FaekPack

This document explains **what this modpack is**, **how all pieces fit together**, and **what needs to be built next** so any contributor or AI agent can orient themselves in under two minutes.

---

## 1. Vision & Core Experience

FaekPack targets a cohesive **Minecraft 1.21.1 (NeoForge 21.1.268)** engineering + visuals experience:

- **Mechanical & Physics Sandbox:** *Create* (`6.0.10`) + *Create Aeronautics* (`1.3.3`) + *Sable* (`2.0.6`) so players can build real physics-driven airships, vehicles, and contraptions.
- **Hardware Path-Traced Rendering ("Minecraft RTX for Java"):** *TexelRT* (`mods/neoforge_pt`), an experimental Vulkan `VK_KHR_ray_query` path tracer that writes into a world-space texel irradiance cache, paired with *SPBR Legacy* (labPBR 1.3 normals, roughness, metallic, emission).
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

## 3. Integrated TexelRT (`mods/neoforge_pt`) & GitHub Releases

`mods/neoforge_pt` is the clean, version-controlled home of **TexelRT** (`dev.texelrt`, modId `texelrt`):
- Java mod + Vulkan LWJGL 3.3.3 renderer (`src/main/java/dev/texelrt/`)
- GLSL compute / ray-query passes compiled to SPIR-V via `glslc` (`shaders/*.comp`, `*.glsl`)
- Multithreaded geometry packing & BVH helper in Rust (`rust/src/*.rs` -> `texelrt-geom`)
- Headless GPU test harness (`harness.sh`) and live dev-client harness (`mcrun.sh`)

How it integrates with the modpack:
- `mods/neoforge_pt/build.gradle` resolves `Create` (`6.0.10+mc1.21.1`) and `Flywheel` (`1.0.6`) `compileOnly` dependencies from Maven (with optional local `libs/compile/` fallback) so no third-party jars need to be committed to git.
- GitHub Actions (`.github/workflows/build-and-release.yml`) builds both `faekpack-bootstrapper` and `texelrt` on tagged releases (`v*`), and attaches `texelrt-<version>.jar` + `faekpack-bootstrapper-<version>.jar` to GitHub Releases.
- `pack/manifest.json` points the `texelrt` entry to the pinned GitHub Release asset URL + `sha256`.

---

## 4. Profiles & Mod Lineup

| Profile | Included Mods / Assets | Intended Use |
|---|---|---|
| `minimal` | `texelrt`, `create`, `sable`, `faekpack-info` | Fast smoke testing & minimal Create + RT dev setups |
| `default` | `minimal` + `create-aeronautics`, `jei`, `ferrite-core`, `spbr` (optional labPBR) | Recommended player & airship experience |
| `full` | `default` + `cc-tweaked`, `architectury-api`, `exposure` | Extended sandbox with ComputerCraft & in-game photography |

---

## 5. Compatibility Rules & Hard Constraints

1. **No Sodium / Iris in default profiles until tested with TexelRT:** TexelRT renders via Vulkan `ray_query` and presents directly to GL (`GlPresenter`), replacing vanilla world rendering when enabled. Any rendering/culling mod (`Sodium`, `ImmediatelyFast`, `EntityCulling`) must be live-tested with `mcrun.sh` before promotion to `default`.
2. **Sable pinned at `2.0.6`:** `TexelRT`'s `SableBridge` was developed and verified against `sable-neoforge-1.21.1-2.0.6.jar`. Upgrading to `2.0.7+` requires testing `autotest/sable_basic.txt` and `autotest/sable_refl.txt`.
3. **Voxy license block:** Do **not** copy code from `MCRcortex/voxy` (proprietary "All rights reserved" license). See `mods/neoforge_pt/docs/VOXY_PORT_ASSESSMENT.md`.
4. **Linux x86_64 native helper for TexelRT:** Currently `mods/neoforge_pt` bundles `texelrt/native/linux-x86_64/texelrt-geom`. Windows/macOS support is a planned task on `BOARD.md`.

---

## 6. Roadmap

- **Phase 1 (Done — v0.1.0):** Clean megarepo structure, `mods/bootstrapper` (`IModFileCandidateLocator` + CLI + `@Mod("faekpack")` companion + unit/HTTP tests), `mods/neoforge_pt` clean build from Maven, `pack/manifest.json` with verified SHA-512/SHA-256 hashes, GitHub Release `v0.1.0`, CI workflow, and agent/contributor docs.
- **Phase 2 (Next):** Live end-to-end launch test of `faekpack-bootstrapper-0.1.0.jar` inside NeoForge 21.1.268 (`runClient` / `mcrun.sh`), headless `harness.sh` CI check, and tuned default configs in `pack/overrides/config/`.
- **Phase 3 (Gameplay & Polish):** Curated Create + Aeronautics + TexelRT starter world/quests, shader/PBR pack tuning, optional mod profiles (`server-qol`, `computercraft`), and Windows `texelrt-geom.exe` cross-compilation.
