# FaekPack Frost (`faek_frost`)

Perpetual winter: temperature, texel-level rime (иней) and snow, and a snow world.

- **Temperature** (`Temperature.at`): biome, height, time of day, rain, shelter (sky light), heat (block light).
- **Frost field**: one amount per column around the player; builds up in about a minute, melts in seconds near heat.
  Only sky-exposed faces frost (a roof keeps the ground dry).
- **Pattern** (`assets/faek_frost/shaders/include/frost_pattern.glsl`): 16 texels per block, used by both renderers.
- **Vanilla / Sodium**: own overlay mesh, no terrain shader or mesher mixins. Radius 7 chunks.
- **TexelRT**: reads `FrostApi` by reflection and applies the pattern to path traced albedo and roughness.
  TexelRT's shader build includes the pattern from this directory.
- **Snow world** (`config/faek_frost-startup.toml`, `wholeWorldSnow`, default on): every biome snows, water freezes,
  loaded chunks get snow layers and short grass / ferns are removed. **This changes blocks in the saved world.**
- Commands: `/frost temp`, `/frost set 0..1`, `/frost auto`, `/frost hud`. `-Dfaek_frost.perf=true` logs CPU cost.

## Snow-logging

Snow under and inside fences, walls, plants etc. is done by Snow! Real Magic! (with Kiwi); frost only asks it to fill
blocks that snow reaches. Optional at runtime.

## Sodium

Use Sodium **0.8.13** for NeoForge 1.21.1 with Sable 2.0.6 / Create Aeronautics 1.3.3. Older than 0.8.12-alpha.2 is
rejected by Sable; 0.8.14 and 0.8.15 reject the Veil 4.3.2 bundled with it.

## Not covered

Sable sub-levels (airships), water surfaces, entities. No gameplay effect of cold yet.

Test: `cd mods/neoforge_pt && ./mcrun.sh test frost autotest/frost_stage.txt` (build this mod first).
