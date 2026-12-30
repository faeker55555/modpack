# docs/MEMORY.md — Verified Technical Facts & Pitfalls

Short, factual notes verified in this repository so future sessions and contributors don't hit the same walls.

- **Minecraft / NeoForge target:** Minecraft `1.21.1`, NeoForge `21.1.268`, FancyModLoader `4.0.45`, Java `21`.
- **Early mod download mechanism:** In FML `4.0.45`, `ModDirTransformerDiscoverer` checks `TransformerDiscovererConstants.SERVICES`, which includes `IModFileCandidateLocator`. Providing `META-INF/services/net.neoforged.neoforgespi.locating.IModFileCandidateLocator` with `getPriority() = HIGHEST_SYSTEM_PRIORITY + 100` (`1100`) runs `BootstrapLocator` in the `SERVICE` layer **before** `ModsFolderLocator`, so downloaded jars load in the same launch.
- **No external libs in `mods/bootstrapper`:** Because `BootstrapLocator` runs in FML's `SERVICE` layer, third-party libraries (like Gson) are not on its classpath. Keep `mods/bootstrapper` pure JDK 21 + `neoforgespi` + `slf4j-api`.
- **Companion mod injection:** `ModDirTransformerDiscoverer` excludes the outer `faekpack-bootstrapper.jar` from `ModsFolderLocator` because it's a service jar. Extracting `META-INF/faekpack/faekpack-companion.jar` to `.faekpack/cache/` and passing it to `pipeline.addPath(...)` cleanly registers `@Mod("faekpack")` in the `GAME` layer without JPMS duplicate-module errors.
- **TexelRT build dependencies:** `mods/neoforge_pt` needs JDK 21 (`javac`), `glslc` (for 11 SPIR-V shaders), and `cargo` (for `rust/texelrt-geom`). `Create` and `Flywheel` `compileOnly` dependencies resolve from `https://api.modrinth.com/maven` and `https://maven.createmod.net` (or `libs/compile/` if present offline).
- **Modrinth hashes:** Modrinth API v2 provides `sha512` and `sha1` (not `sha256`). `PackSyncer` supports both `sha512` and `sha256`.
- **Voxy license block:** `github.com/MCRcortex/voxy` is proprietary ("All rights reserved, Do not redistribute"). Never copy Voxy code into `mods/neoforge_pt`.
