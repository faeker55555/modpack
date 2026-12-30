# BOARD.md — FaekPack Agent & Contributor Coordination Board

This is the live coordination board for humans and AI sessions working on `faekpack`.

## Rules
1. **Claim before you code:** Set a task's `Status` to `IN_PROGRESS`, fill in `Owner / Model`, and declare the files/directories you will touch.
2. **Respect file ownership:** Don't edit files actively owned by another `IN_PROGRESS` task without leaving a note or coordinating first.
3. **Append to the Work Log:** Sign every log entry with `date | owner | model | task | verified result`.
4. **Evidence over claims:** Record the exact command you ran and its outcome (e.g. `./gradlew build`, `verify_manifest.py --online`, `mcrun.sh` FPS/log).
5. **Model attribution is required:** Always state which model performed the work (`gemini`, `claude-opus-4`, `gpt-5`, `human-only`, etc.).

---

## Task Queue

| ID | Priority | Status | Owner / Model | Task | Acceptance Criteria |
|---|---|---|---|---|---|
| `T-001` | HIGH | `DONE` | `s-0636` (`gemini`) | Scaffold megarepo, `mods/bootstrapper`, integrate `mods/neoforge_pt`, verify builds, publish `v0.1.0` & push | `scripts/build_all.sh` passes, `PackSyncerTest` passes, `verify_manifest.py --online` passes, pushed to `faeker55555/modpack` |
| `T-002` | HIGH | `OPEN` | — | Live end-to-end NeoForge 21.1.268 launch test of `faekpack-bootstrapper-0.1.0.jar` in fresh `run/mods/` | Drop only `faekpack-bootstrapper-0.1.0.jar` in an empty `mods/`, launch NeoForge, verify all manifest mods + `texelrt` + `faekpack` companion load on first launch and `/faekpack status` works |
| `T-003` | MEDIUM | `OPEN` | — | Test upgrading `sable` from `2.0.6` to `2.0.7+mc1.21.1` with `TexelRT` + `Create Aeronautics` + `Winter Workshop` | `mcrun.sh test aero autotest/sable_basic.txt` and `sable_refl.txt` pass with no `SableBridge` errors |
| `T-004` | MEDIUM | `OPEN` | — | Evaluate QoL & optimization mods (`Jade`, `Sodium`, `ModernFix`) for compatibility with `TexelRT` | Verified live frame times & zero `GlPresenter`/mixin conflicts (coordinated with `T-010` RTX/Non-RTX bypass) before adding to `default` |
| `T-005` | MEDIUM | `OPEN` | — | Add curated `pack/overrides/config/` defaults (TexelRT Balanced preset, Create client defaults, keybind hints) | Defaults applied cleanly on first sync without clobbering existing user edits (`overwrite: false`) |
| `T-006` | MEDIUM | `OPEN` | — | Cross-compile `texelrt-geom` for Windows `x86_64` in CI and bundle in `mods/neoforge_pt` | `build.gradle` stages `texelrt/native/windows-x86_64/texelrt-geom.exe` when built on Windows or cross-target |
| `T-007` | LOW | `OPEN` | — | Add in-game Mod Menu / Config screen button in `faekpack-companion` to switch profiles & open `BOARD.md`/repo URL | Clicking Config in NeoForge Mods screen opens profile selector |
| `T-008` | LOW | `OPEN` | — | Add GitHub-latest-release auto-resolution option in `manifest.json` (`githubLatestRepo`) or release bumper script | Script `scripts/bump_texelrt_release.py` updates `texelrt` URL + `sha256` + `size` cleanly |
| `T-009` | HIGH | `OPEN` | — | Wire `mods/winter_workshop` (`Create: Winter Workshop 1.0.0`, authored by `fazarinda`) to Maven/Modrinth deps, CI release & `pack/manifest.json` | `(cd mods/winter_workshop && ./gradlew --console=plain build)` succeeds cleanly without manual `libs/` jars; CI attaches `winter-workshop-*.jar` and `manifest.json` references it |
| `T-010` | HIGH | `OPEN` | — | Dual-renderer mode toggle: `RTX` (`TexelRT`, bypassing Sodium) vs `Non-RTX` (`Sodium` + optional `reflections-only RT` mode) | Player can switch RTX on/off cleanly; Non-RTX runs with Sodium optimizations, RTX cleanly bypasses Sodium with zero mixin/presenter conflicts |
| `T-011` | HIGH | `OPEN` | — | Custom snow, ice & frost/rime VFX shared across both RTX (`TexelRT`) and Non-RTX renderers | Both renderers implement snow/ice visuals and frost/rime shader feedback consistently |
| `T-012` | HIGH | `OPEN` | — | Perpetual winter, real temperature/cold simulation & Create mechanism thermal reactions (plus liquid-sugar/confectionery mechanics) | World stays in winter, ambient temperature affects player & Create contraptions/machines, and frost shader responds to cold |
| `T-013` | MEDIUM | `OPEN` | — | `CC: Tweaked` per-pixel area-light monitor addon (256 colors, per-pixel brightness, TexelRT area-light emission & `CC: Graphics` terminal style) | Monitors emit colored area lights based on pixel RGB + brightness; supports 256 colors and crisp screen/reflection visuals |
| `T-014` | MEDIUM | `OPEN` | — | Procedural player animations & Sable-entity physics integration for players | Procedural limb/body animations active and player physics integrates cleanly with Sable contraptions/airships |
| `T-015` | MEDIUM | `OPEN` | — | Curate & test chaotic/funny coop multiplayer mod(s) for group play | Selected coop mod(s) verified in multiplayer NeoForge 21.1.268 alongside `Create` + `Aeronautics` + `Winter Workshop` |
| `T-016` | HIGH | `DONE` | `s-0638` (`gemini`) | Import `mods/winter_workshop` sources and plan group-chat brainstorm (`RTX/Non-RTX`, winter/temp, `CC` area lights, Sable player physics, coop) into `PLAN.md` & `BOARD.md`, push to GitHub | `mods/winter_workshop/` imported cleanly (no build caches/jars), `PLAN.md`/`BOARD.md`/`README.md` updated, `verify_manifest.py` passes, pushed to `origin/main` |
| `T-017` | HIGH | `DONE` | `s-0639` (`gemini`) | Add required `mezzconfig` (`0.7.6`) dependency for `jei` to `pack/manifest.json` | `verify_manifest.py --online` passes and NeoForge no longer fails with missing `mezz_config` |
| `T-018` | HIGH | `DONE` | `s-0642` (`gemini`) | Sync TexelRT ice/snow PBR fixups, mirror ice, and unified reflections from `neoforge_pt`, release `v0.1.1`, and push | `scripts/build_all.sh` passes, `texelrt-0.1.0.jar` (`d2ba2829ce14...`) published to GitHub Release `v0.1.1`, `verify_manifest.py --online` passes, pushed to `origin/main` |

---

## Work Log (Append-Only)

- **2026-12-30 | `s-0636` | Model: `gemini` | `T-001`:** Created initial megarepo structure (`PLAN.md`, `BOARD.md`, `AGENTS.md`, `CONTRIBUTING.md`, `README.md`, `docs/MEMORY.md`, GitHub templates & Actions workflow). Built `mods/neoforge_pt` cleanly from Maven (`Create 6.0.10`, `Flywheel 1.0.6`, 11 GLSL->SPIR-V shaders, Rust `texelrt-geom`) -> `texelrt-0.1.0.jar` (`6.7M`, `sha256: c5eae0c735b869ca31b872b4014d62d7a27bd3bdfc9bf80c477849bbd3e8c227`). Implemented and built `mods/bootstrapper` (`BootstrapLocator` FML `IModFileCandidateLocator` + CLI + embedded `@Mod("faekpack")` companion) -> `faekpack-bootstrapper-0.1.0.jar` (`43K`, `sha256: ae1c2892ae3a71aea0515187d05c1a3b8c8f73f12edc4766361f9c7cbcbb17e5`), `PackSyncerTest` JUnit 5 suite passed. Verified `pack/manifest.json` (11 entries across `minimal`, `default`, `full`).
- **2026-12-30 | `s-0638` | Model: `gemini` | `T-016`:** Imported `winter-workshop-1.0.0-sources.zip` (234 entries from `fazarinda`) into `mods/winter_workshop/` (no jars/caches), updated `.gitignore` for `mods/winter_workshop/libs/`, documented the full group-chat brainstorm (`T-009`..`T-015`: dual RTX/Non-RTX renderer with Sodium bypass + shared snow/ice VFX, perpetual winter + temperature simulation + Create thermal reactions, `CC: Tweaked` 256-color per-pixel area-light monitors, procedural Sable-entity player animations, and chaotic coop mods) in `PLAN.md`, `BOARD.md`, and `README.md`. Verified with `python3 scripts/verify_manifest.py` (`OK`).
- **2026-12-30 | `s-0639` | Model: `gemini` | `T-017`:** Added `mezzconfig` (`mezz_config-1.21.1-neoforge-0.7.6-standalone.jar`, Modrinth `7tEfOcA7`) to `pack/manifest.json` (`default` and `full` profiles) to satisfy `jei` 19.76.1.484's required `mezz_config >= 0.6.10, < 1.0.0` dependency. Verified with `python3 scripts/verify_manifest.py --online` and `PackSyncerTest`.
- **2026-12-30 | `s-0642` | Model: `gemini` | `T-018`:** Synced `src/` and `shaders/` from `jev_gpu/neoforge_pt` (`s-0641` ice/snow `MaterialFixups`, `iceMirror` config/mesher toggle, and unified `common.glsl` `mirrorDir`/`mirrorRadiance` across opaque, rain, glass/ice, water, and LOD) into `mods/neoforge_pt/`. Ran `./scripts/build_all.sh` -> `texelrt-0.1.0.jar` (`7063574` bytes, `sha256: d2ba2829ce14616dbfed7cdbfc3f61c2f2bb9eb648f9d6a821b1881a72b4ba1b`, matching `s-0641` build). Updated `pack/manifest.json` (`v0.1.1`) and verified `python3 scripts/verify_manifest.py --online`.
