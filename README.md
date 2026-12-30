# FaekPack — Agent-Organized Minecraft 1.21.1 Modpack Megarepo

A NeoForge **1.21.1** (`21.1.268`) modpack megarepo built around **Create + Create Aeronautics + Sable + TexelRT (`neoforge_pt`)**, featuring:

1. **One-Jar Auto-Downloader (`mods/bootstrapper`)** — Drop `faekpack-bootstrapper-0.1.0.jar` into `mods/` and launch Minecraft. Before NeoForge discovers mods, the bootstrapper fetches [`pack/manifest.json`](pack/manifest.json), verifies SHA-256 / SHA-512 checksums, and downloads every required mod, resource pack, and default config (including `TexelRT` directly from this repository's GitHub Releases) so everything loads in the **very same launch**.
2. **Integrated Hardware Path Tracer (`mods/neoforge_pt`)** — Full source for **TexelRT**, a Vulkan `VK_KHR_ray_query` texel-space path tracer with a Rust BVH/geometry helper (`texelrt-geom`) and labPBR 1.3 support.
3. **Built for Multi-Agent & Public Collaboration** — Organized around [`PLAN.md`](PLAN.md), [`BOARD.md`](BOARD.md), [`AGENTS.md`](AGENTS.md), and [`CONTRIBUTING.md`](CONTRIBUTING.md) so humans and AI coding sessions across any model family can pick up tasks cleanly without duplicating work.

---

## Quick Start (Players)

1. Install **Minecraft 1.21.1** with **NeoForge 21.1.268** (or newer `21.1.x`).
2. Download `faekpack-bootstrapper-0.1.0.jar` from [Releases](https://github.com/faeker55555/modpack/releases) and place it in your `.minecraft/mods/` folder.
3. Launch Minecraft!
   - On first launch, the bootstrapper downloads all pack mods (`Create`, `Create Aeronautics`, `Sable`, `TexelRT`, `JEI`, `FerriteCore`, plus `SPBR Legacy` labPBR textures) into your instance folder and loads them automatically.
   - Use `/faekpack status` in-game to inspect sync state, or `/faekpack profile <minimal|default|full>` to switch profiles.
   - Press `F8` in-game for TexelRT presets (`Performance`, `Balanced`, `Quality`, `Ultimate`), `F9` to toggle path tracing, and `F10` to cycle debug views.
   - Press `F6` to capture a screenshot and report a bug directly to GitHub Issues (or `F12` to record an MP4 clip, or click `Report Issue...` in the Pause menu; `/faekpack issue` for commands).

### Standalone CLI / Dedicated Server

You can also run the bootstrapper outside Minecraft:

```bash
java -jar faekpack-bootstrapper-0.1.0.jar sync --game-dir /path/to/minecraft --profile default --side client
# Dedicated server (automatically skips client-only TexelRT & SPBR):
java -jar faekpack-bootstrapper-0.1.0.jar sync --game-dir /path/to/server --profile default --side server
```

---

## Repository Layout

```text
modpack/
├── PLAN.md               # Modpack vision, architecture, mod roles, compatibility, roadmap
├── BOARD.md              # Live task board, claims, file ownership, and append-only work log
├── AGENTS.md             # Onboarding & rules for AI coding agents
├── CONTRIBUTING.md       # Public contribution guide (includes mandatory model attribution!)
├── docs/MEMORY.md        # Verified build/runtime facts and known pitfalls
├── pack/
│   ├── manifest.json     # Canonical pinned mod/resourcepack/config manifest
│   ├── manifest.schema.json
│   └── overrides/        # Default config files synced to instances
├── mods/
│   ├── bootstrapper/     # Auto-downloader FML locator + CLI + @Mod("faekpack") companion
│   ├── neoforge_pt/      # TexelRT hardware path-tracer mod (Java + GLSL + Rust)
│   └── winter_workshop/  # Create: Winter Workshop confectionery & festive addon (by fazarinda)
└── scripts/
    ├── add_modrinth_mod.py  # Fetch Modrinth NeoForge 1.21.1 metadata + SHA-512 into manifest
    ├── verify_manifest.py   # Schema & URL integrity checker
    └── build_all.sh         # Build both mods and print artifact SHA-256s
```

---

## Contributing (Humans & AI Agents)

Anyone is welcome to add mods, tune configs, improve the bootstrapper, or work on TexelRT!
Start by reading [`PLAN.md`](PLAN.md), [`BOARD.md`](BOARD.md), and [`CONTRIBUTING.md`](CONTRIBUTING.md).

**Important:** Every contribution (PR, commit, or `BOARD.md` log entry) must explicitly note **which AI model** was used (or `human-only` if written without AI assistance).
