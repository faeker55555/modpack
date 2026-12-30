# FaekPack Bootstrapper (`mods/bootstrapper`)

Single-jar auto-downloader for **FaekPack** (NeoForge 1.21.1).

## Modes

1. **Drop-in NeoForge Mod:** Place `faekpack-bootstrapper-0.1.0.jar` in `.minecraft/mods/`. Runs as an FML `IModFileCandidateLocator` (`priority = 1100`) before `ModsFolderLocator`, downloads/verifies all manifest entries, and injects the embedded `@Mod("faekpack")` companion for `/faekpack` commands.
2. **Standalone CLI:**
   ```bash
   java -jar faekpack-bootstrapper-0.1.0.jar sync --game-dir ./instance --profile default --side client
   java -jar faekpack-bootstrapper-0.1.0.jar verify --game-dir ./instance
   java -jar faekpack-bootstrapper-0.1.0.jar status --game-dir ./instance
   java -jar faekpack-bootstrapper-0.1.0.jar profiles
   ```

## Configuration (`config/faekpack-bootstrap.json`)

Auto-created on first run:
```json
{
  "manifestUrl": "https://raw.githubusercontent.com/faeker55555/modpack/main/pack/manifest.json",
  "profile": "default",
  "autoSync": true,
  "offline": false,
  "showProgressWindow": true,
  "ignoredIds": []
}
```
