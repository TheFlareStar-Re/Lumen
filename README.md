# Lumen

[简体中文](README_CN.md)

**A lightweight, region-based server-side light engine for Minecraft 1.20.1 (Forge).**

Lumen replaces hot paths of the vanilla Minecraft lighting pipeline with a parallel, region-owned lighting engine designed for high runtime update throughput, fast worldgen chunk lighting, bounded memory usage, and clean chunk/level lifecycle management.

## Branches

| Branch | Loader | Minecraft | Java |
|---|---|---|---|
| `neo/1.21.1` | NeoForge | `1.21.1` | 21 |
| `forge/1.20.1` | Forge | `1.20.1` | 17 |

## Key Improvements & 1.20.1 Port Highlights

- **Per-dimension runtime isolation & border-safe routing**: Separates runtime light managers per dimension, fixes cross-chunk border routing and bulk write bounds tracking, and verifies the target `LightChunk` instance on the light thread before publishing results so stale updates cannot overwrite newer chunks.
- **Section-level snapshots**: Captures lightweight `PalettedContainer` section snapshots on the main thread with a `maybeHas` fast path for uniform sections, caches static material mappings per section, samples shape-dependent blocks (`useShapeForLightOcclusion`) only where needed, and performs array unpacking on worker threads.
- **Vanilla light source activation before publish**: Ensures `setLightEnabled(chunkPos, true)` is enabled before queuing computed light sections in `ThreadedLevelLightEngineMixin`, preventing dark sky-padding sections and fallback updates after taking over `lightChunk`.
- **Bounded memory, idle eviction & array pooling**:
  - `JobAdmission` bounds in-flight worker tasks.
  - Region cache enforces a configurable memory budget (`cacheBudgetMB`, default `32` MiB) and idle eviction (`regionIdleTimeoutSeconds`, default `20` s).
  - Reference counting protects cached region arrays across in-flight worker computation and publication.
  - `RegionLightDataPool` and eviction handoff reuse region arrays instead of repeatedly allocating large primitive buffers.
- **Chunk & level unload cleanup**:
  - Uses `WeakReference` + `refersTo` for cached chunk identity checks so lighting caches never retain unloaded chunks.
  - Subscribes to `ChunkEvent.Unload` and `LevelEvent.Unload` on `ServerLevel`: invalidates affected core and halo regions, bumps region epochs, drops stale pending commits, recycles idle arrays, and shuts down managers on level unload.
- **Worldgen static row material reuse**: `WorldgenMaterialRows` fills uniform sections directly and caches 16-block static rows (verified by state identity) during worldgen lighting extraction.
- **Sky light frontier seeding**: Tracks column light stop heights and seeds only active frontier boundaries into the propagation queue, skipping redundant interior max-light propagation.
- **Forge 1.20.1 adaptations**:
  - Releases vanilla light tickets via `ChunkMapAccessor#lumen$releaseLightTicket` when `lightChunk` completes.
  - Ships `pack.mcmeta` (`pack_format: 15`) and Mixin SRG refmap (`lumen.refmap.json`) for Forge 47.x.
  - Removes the 1.21.1-only Sable compatibility mixin while keeping all core engine optimizations and tests intact.

## Configuration

Server configuration file: `lumen-server.toml`.

| Key | Default | Range | Description |
|---|---:|---|---|
| `enabled` | `true` | `true` / `false` | Master switch for Lumen |
| `regionChunks` | `1` | `1..16` | Region width/depth in chunks |
| `haloChunks` | `0` | `0..2` | Halo border chunks around each region |
| `maxBatchChunks` | `64` | `1..512` | Max chunks processed per runtime batch |
| `maxCachedRegions` | `128` | `1..4096` | Max cached runtime regions per dimension |
| `cacheBudgetMB` | `32` | `1..4096` | Max runtime lighting region cache memory budget in MiB |
| `regionIdleTimeoutSeconds` | `20` | `0..3600` | Seconds before idle cached regions are evicted (`0` disables) |
| `enableWorldgen` | `true` | `true` / `false` | Enable Lumen during worldgen `lightChunk` |
| `enableRuntime` | `true` | `true` / `false` | Enable Lumen for runtime block/sky light updates |
| `enableSky` | `true` | `true` / `false` | Enable Lumen sky light calculation |
| `enableBlock` | `true` | `true` / `false` | Enable Lumen block light calculation |
| `verboseLogging` | `false` | `true` / `false` | Enable verbose logging |
| `debug` | `false` | `true` / `false` | Enable diagnostic/benchmark instrumentation |

All options can also be overridden via JVM system properties using the `lumen.*` prefix (e.g. `-Dlumen.debug=true`).

## Compatibility

- **Starlight** / **ScalableLux** (or other light-engine replacements): Incompatible; use only one light engine mod at a time.

## Building & Testing

Requires **Java 17** (Gradle 8.8 + ForgeGradle 6):

```bash
./gradlew test build
```

Includes 12 unit test suites (50 test cases) covering block/sky light propagation, section snapshots, worldgen material row reuse, cache budget & idle eviction, chunk unload retention, job admission, and vanilla sky storage publishing.

Build output: `build/libs/lumen-forge-1.20.1-1.0.0.jar`.

## License & Credits

- Licensed under the [Mozilla Public License 2.0 (MPL-2.0)](LICENSE).
- Based on **Lucis** by **DenisMasterHerobrine**.
