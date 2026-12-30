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
| `T-003` | MEDIUM | `OPEN` | — | Test upgrading `sable` from `2.0.6` to `2.0.7+mc1.21.1` with `TexelRT` + `Create Aeronautics` | `mcrun.sh test aero autotest/sable_basic.txt` and `sable_refl.txt` pass with no `SableBridge` errors |
| `T-004` | MEDIUM | `OPEN` | — | Evaluate QoL & optimization mods (`Jade`, `Sodium`, `ModernFix`) for compatibility with `TexelRT` | Verified live frame times & zero `GlPresenter`/mixin conflicts before adding to `default` |
| `T-005` | MEDIUM | `OPEN` | — | Add curated `pack/overrides/config/` defaults (TexelRT Balanced preset, Create client defaults, keybind hints) | Defaults applied cleanly on first sync without clobbering existing user edits (`overwrite: false`) |
| `T-006` | MEDIUM | `OPEN` | — | Cross-compile `texelrt-geom` for Windows `x86_64` in CI and bundle in `mods/neoforge_pt` | `build.gradle` stages `texelrt/native/windows-x86_64/texelrt-geom.exe` when built on Windows or cross-target |
| `T-007` | LOW | `OPEN` | — | Add in-game Mod Menu / Config screen button in `faekpack-companion` to switch profiles & open `BOARD.md`/repo URL | Clicking Config in NeoForge Mods screen opens profile selector |
| `T-008` | LOW | `OPEN` | — | Add GitHub-latest-release auto-resolution option in `manifest.json` (`githubLatestRepo`) or release bumper script | Script `scripts/bump_texelrt_release.py` updates `texelrt` URL + `sha256` + `size` cleanly |

---

## Work Log (Append-Only)

- **2026-12-30 | `s-0636` | Model: `gemini` | `T-001`:** Created initial megarepo structure (`PLAN.md`, `BOARD.md`, `AGENTS.md`, `CONTRIBUTING.md`, `README.md`, `docs/MEMORY.md`, GitHub templates & Actions workflow). Built `mods/neoforge_pt` cleanly from Maven (`Create 6.0.10`, `Flywheel 1.0.6`, 11 GLSL->SPIR-V shaders, Rust `texelrt-geom`) -> `texelrt-0.1.0.jar` (`6.7M`, `sha256: c5eae0c735b869ca31b872b4014d62d7a27bd3bdfc9bf80c477849bbd3e8c227`). Implemented and built `mods/bootstrapper` (`BootstrapLocator` FML `IModFileCandidateLocator` + CLI + embedded `@Mod("faekpack")` companion) -> `faekpack-bootstrapper-0.1.0.jar` (`43K`, `sha256: ae1c2892ae3a71aea0515187d05c1a3b8c8f73f12edc4766361f9c7cbcbb17e5`), `PackSyncerTest` JUnit 5 suite passed. Verified `pack/manifest.json` (11 entries across `minimal`, `default`, `full`).
