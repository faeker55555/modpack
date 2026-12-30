# Terrain LOD (s-0459) - terrain far beyond Minecraft's loaded chunks, up to 256 chunks

Clean-room (no Voxy code). `mc/TerrainLod.java` + shader/renderer hooks.
* Source: the integrated server's saved `region/*.mca` files, read read-only with an own anvil reader. Each chunk -> surface columns (top colour = block model sprite average x biome tint, side colour, height, water blended with sea floor). Never-generated chunks stay empty and are retried every 20 s. Singleplayer only.
* Rings: level j = cells of 2^j blocks (1..32), tiles of 32x32 cells, ring j ends at base*2^j (base = max(192, 1.5 x real radius)), +4 cells overlap. Tile content depends only on (level, tx, tz); 3 worker threads build them, the render thread uploads 2/frame as BLAS (`RtRenderer.putLodTile`, separate `lodSections`, MAX_LOD 1800 instances, culled per ring).
* Shaders: `INFO_FLAT` vertices (tint = albedo, u/v = cell centre, pad = level). `candidateSolidX` hides a cell outside its ring (evB[0..2].z = inner/base/max), `snapTexelLod` lights flat cells on a G-block grid (G = 1..32 by distance). Primary ray tmax 9000.
* Config: `render.terrainLod` (true), `render.terrainLodChunks` (256, 16..256); F8 screen: "Far terrain LOD", "Far LOD range", "Auto resolution" (= render.dynamicResolution, default on).
* Test: `autotest/terrain_lod.txt` (normal world, pregen, landscape shots, lod off/on, dynres on/off). Frames: docs/img/terrain_lod_*_s0459.png; full set run_logs/autotest_20261219T060922.
* Not done: multiplayer sources, LOD where the world was never generated, persistent LOD cache, water reflections on LOD water, haze tuning at 4 km, a test beyond ~700 blocks (only 44 chunks were generated).
