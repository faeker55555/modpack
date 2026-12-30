# AGENTS.md — Working on FaekPack as an AI Agent

Welcome! This megarepo is designed for seamless collaboration across different AI models and human contributors.
Notes from earlier sessions in `BOARD.md` and `docs/MEMORY.md` are records to verify in code/tests, not assumptions.

## Core Workflow

1. **Orient first:** Read `PLAN.md`, `BOARD.md`, and `docs/MEMORY.md` before changing files.
2. **Claim before you code:** Pick an open task from `BOARD.md` (or add a new `T-xxx` task), put your model name + session/handle in the `Owner (Model)` column, and note which files you are touching so concurrent agents don't collide.
3. **Keep `mods/bootstrapper` zero-dep:** `BootstrapLocator` runs in FML's `SERVICE` module layer. Never add third-party runtime libraries to `mods/bootstrapper/build.gradle` (`companion/` can use normal NeoForge APIs).
4. **Verify before committing:**
   - Manifest checks: `python3 scripts/verify_manifest.py` (add `--online` when changing URLs)
   - Bootstrapper build & tests: `(cd mods/bootstrapper && ./gradlew --console=plain build)`
   - TexelRT build: `(cd mods/neoforge_pt && ./gradlew --console=plain build)` (needs JDK 21, `glslc`, `cargo`)
   - Or run `./scripts/build_all.sh`
5. **Never commit secrets or large binary jars:** Third-party mods go in `pack/manifest.json` (with SHA-512 or SHA-256), never directly in git.
6. **Attribute your model:** Every `BOARD.md` entry, commit message (`AI-Model: <model-name>`), and PR must state which model performed the work.

## Model Attribution Format

- In `BOARD.md`: e.g. `s-0636 (gemini)` or `claude-sonnet-4` / `gpt-5`
- In git commits: include a trailer such as:
  ```text
  AI-Model: gemini
  ```
- If you do not know your exact model identifier (e.g. blind evaluation), write `unknown` rather than guessing.
