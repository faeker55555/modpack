# Contributing to FaekPack

Thanks for contributing to **FaekPack**! This repository is public-friendly and welcomes both **human contributors** and **AI-assisted / autonomous agent contributions**.

---

## Mandatory: Model Attribution

Because this megarepo is co-developed by humans and multiple AI models, **every contribution must record which model did the work** (or `human-only` if written completely without AI):

1. **In `BOARD.md`:** Fill in the `Model` field on any task you claim and in every Work Log entry you append (e.g., `Model: claude-opus-4`, `Model: gemini-2.5-pro`, `Model: gpt-5`, `Model: human-only`, or `Model: unknown` if anonymous).
2. **In Pull Requests:** Fill out the **Model Attribution** section in `.github/PULL_REQUEST_TEMPLATE.md`.
3. **In Git Commits (recommended):** Add a commit trailer:
   ```text
   AI-Model: <model-name-or-human-only>
   ```

Clear attribution helps maintainers understand where changes came from, evaluate model-specific patterns, and credit contributors accurately.

---

## How to Add or Update a Mod

You don't need to write Java to add a mod to the pack!

### Option A: Modrinth Helper Script (Recommended)

```bash
python3 scripts/add_modrinth_mod.py <modrinth-slug> --profile default --side both --write
python3 scripts/verify_manifest.py --online
```

Example:
```bash
python3 scripts/add_modrinth_mod.py jade --profile default full --side both --write
```

### Option B: Edit `pack/manifest.json` Manually

1. Add an entry under `"entries"` in `pack/manifest.json` following `pack/manifest.schema.json`.
2. Always include `"size"` and `"sha512"` or `"sha256"` — the bootstrapper refuses unverified downloads if a hash mismatches.
3. Choose `"side"` accurately (`"client"`, `"server"`, or `"both"`). Client-only rendering/HUD/resourcepack entries **must** use `"side": "client"` so dedicated servers stay clean.
4. Run `python3 scripts/verify_manifest.py --online`.
5. Note in `BOARD.md` and your PR whether you tested compatibility with **TexelRT (`neoforge_pt`)** and **Create Aeronautics**.

---

## How to Work on `mods/bootstrapper`

Requirements: **JDK 21**.

```bash
cd mods/bootstrapper
./gradlew build
```

This compiles both `faekpack-bootstrapper` and the embedded `:companion` NeoForge mod, and runs the JUnit 5 test suite (`PackSyncerTest`).

---

## How to Work on `mods/neoforge_pt` (TexelRT)

Requirements: **JDK 21**, **`glslc`** (Vulkan ShaderC), **`cargo` + `rustc`** (for `rust/texelrt-geom`).

```bash
cd mods/neoforge_pt
./gradlew build
```

For headless GPU verification without launching Minecraft (requires a Vulkan `VK_KHR_ray_query` GPU):
```bash
./harness.sh 640 360 64 harness_out
```

For live NeoForge dev client testing:
```bash
./mcrun.sh test aero autotest/sable_basic.txt
```

---

## Pull Request Checklist

- [ ] Claimed or documented the task in `BOARD.md`
- [ ] `python3 scripts/verify_manifest.py` passes
- [ ] Relevant Gradle builds/tests pass
- [ ] **Model Attribution** (`AI-Model` / PR template / `BOARD.md`) is filled in
