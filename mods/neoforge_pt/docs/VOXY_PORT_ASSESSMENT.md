# Voxy port assessment — blocked on licence (s-0455)

Request from Artem (2026-12-18): delete the voxel-hull far-LOD from TexelRT and instead port
https://github.com/MCRcortex/voxy directly into the mod (`neoforge_pt`).

## 1. State right now

* **The voxel-hull LOD is deleted.** `src/main/java/dev/texelrt/vk/VoxelLod.java`, the `RtRenderer` hooks
  (`voxelLod`/`lodCell`/`lodDistance`/`lodMinRatio`/`lodStats` switches, `Section.lodBuf/lodBlas/lodBlasAddr/lodTris`,
  `buildLodBlas`, the per-instance switch, cleanup and counters) and `run_s0451/VoxelLodTest.java` are removed.
  `src/main/java/dev/texelrt/vk/RtRenderer.java` is restored byte-for-byte from `RtRenderer.java.bak_s0451`
  (the backup taken before the LOD patch). No Java source contains `VoxelLod`/`voxelLod` any more.
* **Verification of the removal.** `./gradlew --offline build` → `GRADLE_EXIT=0`; rebuilt
  `build/libs/texelrt-0.1.0.jar` (6,264,620 bytes) contains **0** `VoxelLod` entries; 0 stale classes left;
  log `run_s0455/gradle_removal.log`. The client was not re-run in-game after the removal; stop builds depend on it.
* **The old experiment is kept as history only:** `docs/ACCEL_LOD_PLAN.md` (now with a SUPERSEDED banner),
  `run_s0451/`, `autotest/lod_ingame.txt` (a scene script, no LOD code) and `run_logs/`.
* **Voxy source is cloned for reading only:** `/home/artem/jev_gpu/voxy_ref/repo`, commit
  `1db539c05e86e9d655f4ba4af1a349ef239c938f` ("fix build again", 2026-12-09), `du -sh` 2.8 MB.
* **No Voxy source was copied** into `neoforge_pt`, the harness, the site or any other project. This file only
  records facts about the repository and my own assessment.

## 2. Licence — why there is no port code yet

`LICENSE.md` of MCRcortex/voxy at that commit, in full:

```
# Copyright 2025 MCRcortex
All rights reserved.
Do not redistribute.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT
```

There is no open-source licence in the repository (no SPDX identifier, no grant of rights). "All rights reserved"
means no permission is granted to copy, modify/adapt or distribute the code; a "port" is a modified copy, so it
needs MCRcortex's explicit permission (or a source released under a permissive licence). The warranty sentence is
not a licence grant. Under this licence I must not put Voxy code into Artem's mod on my own initiative, even
privately, and I have not.

This is not legal advice about what Artem may negotiate with MCRcortex; it is the reason the technical work cannot
start without an answer. The question is recorded in ONE for Artem (see the handoff of s-0455 for the q-number).

## 3. What Voxy is (facts read from the clone; no code copied)

* Fabric mod, group `me.cortex`, version `0.2.21-beta`, 231 Java files / ~31,500 lines, 43 GLSL shaders.
* `gradle.properties`: `minecraft_version=26.3`, Fabric Loader `0.19.5`, Fabric API `0.169.0+26.3`, Sodium
  `mc26.3-0.9.4-fabric`, Loom `1.19-SNAPSHOT`; dev-only mixin/integration entries for Iris, Flashback, Vivecraft,
  Nvidium, Chunky, Lithium.
* `fabric.mod.json`: `environment: *`; depends on `minecraft`, `fabricloader >=0.14.22`, `fabric-api`, `sodium`;
  entrypoints `client`, `main`, `modmenu`, `sodium:config_api_user`; two mixin configs (`client.voxy.mixins.json`,
  `common.voxy.mixins.json`); an access widener.
* Mixins: 36 client mixin classes — 13 into Minecraft, 9 into Sodium, 11 into Iris, 2 into Flashback and 1 into
  Nvidium.
* Layering:
  * `common` (66 files): `world` (WorldEngine, WorldSection, WorldUpdater, SaveLoadSystem3, ActiveSectionTracker,
    `other/Mapper`, `other/Mipper`; 9 files, 2,133 lines), `voxelization` (VoxelizedSection,
    WorldVoxilizedSectionMipper, lighting supplier, conversion; 4 files, 369 lines), `thread` (6 files, 878
    lines), `util` (12 files, 1,186 lines), `config` (30 files, 2,245 lines). 6 of the 66 common files import
    `net.minecraft`.
  * `client` (22,253 lines): the Minecraft/Sodium/Iris integration, world ingest and its own OpenGL LOD renderer
    (`client/core/gl`, `client/core/rendering` with section geometry, building, hierarchical and bounding
    packages, model baking, 43 shaders).
  * `src/jmh`: two JMH benchmarks (SaveLoad, WorldUpdater).
* Third-party imports in `common`: fastutil, LWJGL (`MemoryUtil`, `MemoryStack`, `PointerBuffer` and
  `org.lwjgl.util.lmdb`), gson, commons-lang3, JetBrains annotations, Fabric loader API.
* In short: a complete rasterising far-LOD mod (storage, ingest, mipmap hierarchy and renderer) for a much newer
  Minecraft/Fabric/Sodium stack than ours.

## 4. Our mod, for comparison

`neoforge_pt` is NeoForge 1.21.1 (NeoForge `21.1.268`, ModDevGradle `2.0.150`, Mojang mappings), Java 21,
LWJGL 3.3.3, with its own Vulkan `ray_query` path tracer. It has no Fabric API, no Sodium integration and no
raster world renderer of its own; the world geometry is 16^3 sections of 32-byte vertices built into BLASs and
traced through a camera-relative TLAS.

## 5. What a direct port would involve (even with permission)

1. **Loader, mappings and version gap.** Voxy is a Fabric mod for Minecraft 26.3 with Fabric API entrypoints, an
   access widener and 36 mixins into Minecraft, Sodium, Iris, Flashback and Nvidium. TexelRT is a NeoForge 1.21.1 mod that
   uses Mojang mappings. Every touched Minecraft class has to be moved to the 1.21.1 API, Fabric entrypoints and
   events have to become NeoForge ones, and the Sodium/Iris/Flashback mixins either dropped or rewritten
   (TexelRT does not depend on them). This is the mechanical but large part; the 6 `net.minecraft` imports in
   `common` are the small part.
2. **Renderer.** Voxy's own LOD rendering is OpenGL rasterisation through its raw buffers and 43 shaders. The
   path tracer cannot consume that; far sections have to be converted into BLAS geometry in TexelRT's vertex
   format (position, uv, tint, info, anim; section-local 0..16), with lighting and material data taken from
   Voxy's voxel sections. That mesher/adaptor is new code written for TexelRT, not a copy of Voxy's renderer.
3. **Reusable core (if licensed):** the multi-level section model, the mipmap/mipping logic, the ingest pipeline
   and the LMDB-backed save/load (LMDB comes through `org.lwjgl.util.lmdb`, a native dependency TexelRT does not
   have today).
4. **TexelRT-specific work after that:** ingest from the live client (chunks we already see, or world generation),
   BLAS build for coarse sections, distance-based LOD selection in `writeInstances`, far lighting/texel handling,
   texel-history invalidation when a section changes LOD, and in-game perf/visual checks.
5. **Size.** The voxel-hull attempt that was just removed was about 300 lines of geometry inside `putSection` plus
   experiments. Voxy is ~31,500 lines of Java with a rendering stack and 36 mixins; a permitted port would be a
   multi-session project, not a single-session change.

## 6. Options for Artem

* **A — permission.** If MCRcortex has given (or gives) written permission to port Voxy into TexelRT, keep that
  permission on file in the repo and the port can start. Since the licence is all-rights-reserved, permission has
  to come from MCRcortex explicitly (a permissive fork or relicense would work too).
* **B — clean-room alternative.** Build a Voxy-*style* hierarchical voxel LOD from scratch for TexelRT: a
  multi-resolution section hierarchy with mipmap generation and ingest, meshed into BLAS sections. That is my own
  design and code (no Voxy source copied, only the general idea of a level-of-detail hierarchy, which is not
  protected), so the licence is not an issue. It replaces both the removed voxel-hull attempt and the idea of a
  direct port.
* **C — no LOD system for now.** That is the current state after the removal; the trace-pass/sampling work
  remains the other open direction.

## 7. Files and processes

* Reference clone: `/home/artem/jev_gpu/voxy_ref/repo` (all rights reserved; do not copy from it into the mod
  without permission; the clone is only for evaluation and can be deleted at any time).
* Removal verification: `/home/artem/jev_gpu/neoforge_pt/run_s0455/gradle_removal.log`.
* No GPU lock was needed for this work; no background jobs were started.
