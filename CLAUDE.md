# CLAUDE.md

Be concise. Skip pleasantries. Use bullet points.

## Commands

```bash
mvn clean package                           # build (also builds the Docker image; add -Ddocker.skip=true to skip)
mvn spring-boot:run                         # run locally
mvn test                                    # all tests
mvn test -Dtest=ClassName#methodName        # single test
mvn test -Dgroups=multi                     # multi-instance tests only (two app contexts, one directory)
mvn verify -Pui -Ddocker.skip=true          # browser UI tests (Playwright, headless Chromium; tag "ui")
mvn fmt:format                              # auto-format (fmt-maven-plugin runs in `validate`; build fails on bad formatting)
scripts/vendor-ui.sh                        # re-vendor UI libraries after editing ui-vendor/package.json
scripts/systest.py <app> <keycloak> <dems> <notdems>  # end-to-end test of a deployed instance (see its header for test data)

docker build . --build-arg VERSION=$(mvn help:evaluate -Dexpression=project.version -q -DforceStdout) -t xyz-tile-cache:latest  # after mvn package
docker run -v /tmp/tiles:/tmp/tiles -v /tmp/application.yml:/app/application.yml \
  --rm --name xyz -p 127.0.0.1:8383:8383/tcp xyz-tile-cache:latest
```

## CI/CD

`.github/workflows/`:
- `ci.yml` — `clean verify` on push to `main` and PRs to `main`, plus a `ui-tests` job (`verify -Pui`, Chromium + GDAL installed, screenshots uploaded).
- `release.yml` — manual `workflow_dispatch` with a release version input. Sets `pom.xml`, builds, pushes Docker image (version + `latest`), tags the release, bumps to next `-SNAPSHOT`, pushes back to `main`.
- `check-sources.yml`, `scan.yml` — supplemental checks.

Release secrets: `DOCKER_USERNAME`, `DOCKER_TOKEN`. If branch protection blocks the release push, swap `GITHUB_TOKEN` for a `GH_PAT` in `release.yml` checkout.

## Architecture

Spring Boot 4.2 tile proxy (Spring Framework 7.1, Security 7.2, Jackson 3, Tomcat 11, Java 25) on port 8383. Caches XYZ raster tiles, MVT vector tiles, and ingested GeoTIFFs. Supports XYZ (raster or `.pbf` vector), WMTS-REST, WMTS-KVP, WMS and PMTiles sources, plus `STYLE` layers (MapLibre styles rendered on demand by chiitiler, embedded in the Docker image), and a Nominatim-compatible geocoder over offline areas.

### Tile request flow

```
GET /tilesZYX/{layer}/{z}/{y}/{x}.{ext}[?style=]
  → TileController → TileService (the one TileSourceHandler; dispatch by Layer.SourceType)
       XYZ/WMTS/WMS/LOCAL → RasterTileHandler: Caffeine LoadingCache (TileCacheConfig; xyz.tileCacheBytes)
         miss → OnlineCacheLoader (the only loader; checks the runtime offline flag)
              disk first (DiskTileReader over TileStorage, expiry, stale-if-error)
              else FetchedLayer.buildUrl → HttpFetcher (UpstreamThrottle, LayerRuntimeRegistry breaker)
         → TileWriter.storeTile() (@Async) → TileStorage.write (free-space floor, inventory, eviction)
       PMTILES → pmtilessource/PmtilesManager → PmtilesReader / cached tiles / RemotePmtilesReader
       STYLE, or ?style= → style/StyleTileHandler / TileRenderer (chiitiler)
  → return tile bytes; errors map to statuses in ApiExceptionHandler
```

### Key classes

- `XyzTileCacheApplication` — `main()` only. `TileCacheConfig` builds the memory cache; `StartupDownloads` runs `xyz.boundingBoxes` preloads and `initZoom` world downloads (PMTiles ones one after another).
- `TileController` — tile endpoints (`/tilesZYX`, `/tilesZXY`); grid check, headers, cache policy and served count are `TileResponses`, which `StyleLayerController`'s sub-source tiles use too; all tiles come from `TileService` (`handler/`), which `DemTileService` and the geocoder's vector harvest also use (as `TileSourceHandler`).
- `ApiExceptionHandler` — the one exception → status mapping (IAE 400, `NoSuchElementException`/`TileNotFoundException` 404, ISE/`LayerAlreadyExistsException` 409, `FetchException` 502, `UpstreamUnavailableException` 503, other `IOException` 500, `AccessDeniedException` 401/403, `ResponseStatusException` as given). Controllers throw; they do not build error responses. Elevation/Nominatim keep their own handlers for their API formats.
- Shared helpers: `tools/ExternalTool` (every external process: GDAL, `pmtiles`; missing tool → `ToolUnavailableException`), `tools/PmtilesCli` (validated `pmtiles extract`), `tools/FileOps` (delete trees, free space), `model/TileFormat` (extensions, content types, magic bytes, gzip), `cache/TileStorage` (on-disk layout `{base}/{tileLayerId}/{z}/{x}/{y}.{ext}`, png fallback, the one tile write path), `service/HttpFetcher` (the upstream `HttpClient`; requests always carry the User-Agent), `cache/RateLimiter`.
- `LayerController` — `/layers` CRUD; persisted via `LayerStore` to `layers.json`.
- `PreloadController` / `PreloadService` / `PreloadStore` — bounding-box preload jobs; `PreloadService` is the only owner of a preload's `JobStatus`; `PreloadFinishedEvent` on DONE/FAILED.
- `pmtilessource/`: `PmtilesManager` (local archives, cached tiles, remote archive per PMTiles layer or STYLE sub-source), `PmtilesDownloader` (`pmtiles extract`; reports only through its future), `PmtilesUploadService` (uploads, layer creation), `PmtilesSourceUrls` (`{date}` builds), `PmtilesTileCache`. `pmtiles/` is the pure format library (reader, writer, header).
- `export/`: `ImportExportController` → `ExportService.submit(request, auth)` (jobs in `ExportStore` = `exports.json`, so any instance reports and serves them; `/export`, `/exports`; files staged in `{base}/.exports/{instanceId}/`, removed with their jobs when that instance is gone; 507 below `minFreeDiskBytes`), `ZipPackageWriter` / `ZipPackageReader` (`/import`), `StartupImportRunner`. Non-layer content goes through `PackageSection` beans (own top-level dir, e.g. `_geocoder/`; `exportFor` adds it to exports). `ExportRequest.format`: `zip` (own layout) or `mbtiles`/`pmtiles` via `export/TileArchiveExporter` (one file per layer; several layers → zip of files; STYLE → 400), using `pmtiles/PmtilesWriter` (clustered v3, dedup, leaf dirs past 16 KiB) and `export/MbtilesWriter` (sqlite-jdbc, TMS rows). `PmtilesReader.forEachTile` iterates archives (inverse Hilbert `zxy`). PMTiles upload reads a DEM `encoding` from archive metadata. MBTiles uploads are converted in-process (`export/MbtilesConverter`: SQLite → `PmtilesWriter`).
- `geotiff/`: `GeoTiffController` → `GeoTiffUploadService` / `GeoTiffTiler` — GeoTIFF upload + tiling (work files under `{base}/.uploads`). `elevation=auto` (default) asks `GeoTiffTiler.detect` → `DemDetector` (gdalinfo -json -approx_stats: one band; float, or Int16, with values in −12000..9000 and not a −1..1 index; or a vertical CRS / length unit / DEM word in band description or file name) — reported in the `X-GeoTIFF-Detected` response header; `true`/`false` force it. Elevation (+ `encoding`) takes the DEM path: `gdalwarp` to a tile-aligned Float32 ENVI raster per zoom, cut into terrain-RGB PNGs by `DemRasterCutter`; the result is a LOCAL layer with `encoding`.
- `ConfigController` — `/config/offline` (offline mode discovery).
- `StatsController`, `AuthConfigController` — `/stats`, `/auth/config` (UI auth discovery).
- `style/` (STYLE layers; `StyleLayer` itself stays in `model/`): `StyleLayerService` (create/update/refresh, per-layer locks), `StyleImporter` (fetch a style, plan sources, write assets; also `/layers/style-preview`), `StyleSourceRules` (accepted URLs/hosts/templates, shared by preview and import), `StyleAssets` (glyphs, sprites), `StyleFiles`, `StyleRewriter`, `StyleLayerController`. Files: the style, `style-manifest.json`, fonts, sprites, data and `sources/{dir}/` tiles all live in `{baseTileDir}/{id}/`; `/layers/{id}/style.json|sources|fonts|sprite|data|refresh`.
- `TileLayerResolver` — resolves `Tile.layerId`; composite ids `{id}/sources/{dir}` are a STYLE layer's sub-sources (XYZ or PMTiles layers built from the manifest, `StyleManifest.tileLayers`; PMTiles ones are opened in `PmtilesManager` under the same composite id) so they use the normal cache/loader/writer pipeline. Loaders, `TileWriter` and `PmtilesManager` must resolve through it, not `LayerStore`.
- `TileRenderer` — calls chiitiler (`xyz.render.url`) for one tile of `/layers/{id}/style.json[?style=]`; memory cache + circuit breaker (`LayerRuntimeRegistry.renderState`: a STYLE layer's own, a separate one for PMTiles). `TileService.getTile(layer, style, ...)` — `?style=` on tile requests: STYLE variants or PMTiles flavors; unknown → `UnknownStyleException` (400).
- `StyleLayer.styles` — named variants (name → URL, may be relative like `?view=topo`); imported into `styles/{name}/`, recorded as `StyleManifest.variants`. Sources with the same tile URL share one `sources/{dir}`; use `StyleManifest.allSources()`, not `sources()`, when touching cached sources.
- `ProtomapsFlavors` — light/dark/white/grayscale/black styles for PMTiles archives in the Protomaps basemap schema (detected from metadata `vector_layers`; marker `.protomaps-basemap`). Styles are generated by `scripts/protomaps-styles/` into `src/main/resources/protomaps/` (don't hand-edit).
- `StyleTileHandler` — renders STYLE tiles via `TileRenderer`; never stores them. The image builds chiitiler's native addon for musl from source (`renderer-build` stage) and `entrypoint.sh` runs it on 127.0.0.1:3000 (`renderer/bind-localhost.mjs`); `XYZ_RENDER_EMBEDDED=false` disables it. `RenderTokenAuthFilter` — read-only `ROLE_RENDERER` from the `renderToken` query param (`xyz.render.serviceToken`).
- `TileJsonService` — TileJSON for any layer (`/layers/{id}/tilejson`).
- Elevation (`elevation/`): a DEM is any XYZ/LOCAL/PMTILES layer with an elevation encoding (`terrarium` | `mapbox`; XYZ: `sourceInfo.encoding`, LOCAL/PMTILES: `encoding`). `Layer.demEncoding()` is the single check. `DemTileService` fetches tiles through `TileService` (as `TileSourceHandler`) (so they are cached/preloaded/exported like any tile) and caches decoded `DemGrid`s (`xyz.elevation.decodedCacheBytes`). `DemTileDecoder` reads PNG/WebP (TwelveMonkeys `imageio-webp`), refuses JPEG.
- `ElevationController` / `ElevationService` — OpenTopoData-compatible API: `GET|POST /v1/{a,b}` (`locations` as `lat,lng|…` or Google polyline, `samples`, `interpolation` nearest/bilinear/cubic, `nodata_value`, `format` json/geojson; comma list = fallback datasets), `GET /datasets` (OpenTopoData's `name`/`child_datasets` plus `display_name`, `encoding`, `max_zoom`, `resolution` = metres/pixel at max zoom on the equator from the tile size `DemTileService` has seen, else TileJSON `tileSize`, else 256, and `source_resolution` {min,max} from `Layer.demSourceResolution()` — `ResolutionRange` stored like `encoding`: XYZ `sourceInfo.sourceResolution`, LOCAL/PMTILES `sourceResolution`; DEM uploads record their native ground resolution; `?location=lat,lng` keeps only datasets with a non-NoData height there via `ElevationService.locate` (same zoom fallback as `/v1`) and reports `resolution` at that latitude for the answering `zoom`), `GET /health`. Datasets are DEM layer ids; unknown/private/non-DEM all answer the same 400 `INVALID_REQUEST`. Sampling is at the layer's `maxZoom`, climbing to coarser zooms where a tile is missing; kernels cross tile edges. `POST /v1/*` is anonymous in `SecurityConfig` (it is a read). `xyz.elevation.enabled=false` drops the controller.
- `TerrainController` / `TerrainService` — Cesium quantized-mesh-1.0 for DEM layers: `/layers/{id}/terrain/layer.json` (`projection: EPSG:3857`, TMS, full `available` pyramid to the layer's `maxZoom`) and `/layers/{id}/terrain/{z}/{x}/{y}.terrain` (gzip; `octvertexnormals` when the `Accept` header asks). Each mesh samples a 257² grid evenly in lon/lat (as Cesium places vertices) via `DemSampler`, meshes it with `Martini` (RTIN) at Cesium's level geometric error plus a curvature limit on triangle size (`TerrainService.maxCurvatureSpan`, else low-zoom tiles are 2 flat triangles and the globe is a polyhedron), encodes with `QuantizedMeshEncoder` (normals from the height grid, not the faces, so tile edges have no lighting seams). Bump `TerrainService.VERSION` when mesh output changes: it is in the tile URLs, so browsers refetch. Meshes live only in memory (`xyz.elevation.meshCacheBytes`).
- UI (`static/index.html` + `static/js/*.js`): classic scripts sharing top-level declarations, loaded in index.html order (`state.js` first: shared state, `apiPath`, `errorMessage`, `showToast`; `main.js` wires the DOM; then `view3d.js`, `geocoder.js`, `toolbar.js`). One file per feature: `auth`, `map` (incl. `xyzTileLayer`, `drawBox`), `protomaps-style`, `preload`, `elevation`, `downloads`, `stats`, `geotiff`, `layer-manager`, `export`, `tokens`, `import`, `offline`. A name declared in two files fails at load (the UI tests catch it). `UiFilter` hides `/js/` with the UI. DEM layers stay out of the base-map picker (`isRawDataLayer` → `isDemLayer`); the toolbar's Elevation picker shows the height under the cursor via `/v1/{id}`; the layer manager shows a DEM badge and copy buttons for TileJSON / Cesium terrain / elevation API URLs.
- Toolbar overflow (`static/js/toolbar.js`): `[data-overflow]` items move (last first) into the hamburger menu (`#toolbar-menu`, outside `#toolbar`) until the bar fits; brand, Layer picker and login area never move (`.tb-tight` compacts them as a last resort). Elements are moved, not cloned, so style any toolbar control for both `#toolbar` and `#toolbar-menu`; give new toolbar items `data-overflow`.
- 3D view (`static/js/view3d.js`): toolbar 3D toggle + Renderer picker. MapLibre (raster-dem from the DEM's TileJSON, hillshade) or Cesium (`CesiumWidget`, quantized-mesh from `/layers/{id}/terrain/`), draping the current base layer (vector layers via their first rendered style). Libraries load on first use; camera is handed over both ways; the readout shows API height next to the renderer's own terrain/mesh height.
- Vendored UI libraries: `ol`, `maplibre-gl`, `cesium` pinned in `ui-vendor/package.json` + lockfile (Dependabot, Trivy fs scan in `scan.yml`), copied by `scripts/vendor-ui.sh` into `static/ol` and `static/vendor/`, hashed into `static/vendor/manifest.json`. `UiVendorManifestTest` fails on any drift — never hand-edit vendored files. The script applies one recorded CSP patch to `Cesium.js` (Knockout's `(0,eval)("this")` → `globalThis`).
- CSP (`security/ContentSecurityPolicy`): `script-src 'self' 'wasm-unsafe-eval'` (no JS eval, no inline scripts/handlers), `worker-src 'self'`, `connect-src 'self'` + the Keycloak issuer origin, inline styles allowed (Cesium needs them). Don't add inline `<script>`/`onclick=`; set styles via the CSSOM. `xyz.security.csp.enabled` turns it off; `xyz.security.csp.extra` (directive → space-separated sources, key normalized so env vars work, unknown directive or `;`/`,` fails startup) appends sources, e.g. `frame-ancestors` behind a portal. Cesium's embedded blob workers are disabled (`delete CESIUM_WORKERS` in `view3d.js`) so its file workers are used.
- Geocoder (`geocoder/`): Nominatim-compatible `/nominatim/search|reverse|lookup|status` (`GeocoderController`; json/jsonv2/geojson/geocodejson via `NominatimFormatter`) over `GeocoderArea`s (`geocoder-areas.json`, `GeocoderAreaStore`; ACL like layers; `GeocoderAreaController`: `/geocoder/sources`, `/geocoder/areas` CRUD + `/preview` + `/build` + `/upload`). Each area is a Lucene index (`GeocoderIndex`) in `{baseTileDir}/_geocoder/{id}/index-*`, named by the `current` file; `GeocoderService.activate` swaps it, readers are ref-counted (`Lease`); areas with `builtAt` answer (also while rebuilding); results from several areas are re-scored on a common scale (`GeocoderService.rescore`).
- Geocoder sources — one pipeline, thin connectors; keep it that way: every source yields `SourceFeature` (OSM-style tags + geometry) from one of two readers, `OsmFileReader` (ogr2ogr + bundled `geocoder/osmconf.ini`; PBF and XML) or `VectorTileReader` (`MvtReader` + `VectorSchema`, Protomaps/OMT → OSM tags). `GazetteerPipeline` does everything after that once: context (admin areas, place points, streets, linking place nodes into boundaries), joining split pieces when the reader `splitsFeatures`, country outlines (`CountryBoundaries`, Natural Earth, `scripts/geocoder-countries.py`) whenever a source has no country area, a state's `ISO3166-2` overriding a coarse outline, containment against ~5 m polygons, classification (`OsmTags`), addresses (`AddressResolver`). Readers state `Capabilities`; the pipeline never checks the source type. A `SourceConnector` bean per source (`PbfUrlConnector`, `PbfUploadConnector`, `VectorTilesConnector`, `OverpassConnector`) in `GeocoderSources` validates, describes itself for `/preview`, starts downloads (the PMTiles-extract preload for remote PMTiles), and opens a reader; `OsmExtractFiles` is the shared fetch (retries 429/503/504, verifier)/upload/sniff. `GeocoderBuildService` is orchestration only (queue, status, preload waits, recovery); `WorldDownloadIndexer` indexes `initZoom` downloads as `{layer}-world`. A new source = a connector (+ a reader only if its format is new). `GazetteerParityTest` + `src/test/resources/geocoder/golden/` pin the indexes: regenerate (`-Dgeocoder.golden.write=true`) only for intended changes, and review the diff. Tests stub ogr2ogr with recorded output (`GeocoderTestData`); `OsmFileReaderGdalTest` runs real GDAL when present (`-Dxyz.test.ogr2ogr=`). `NominatimProxy`: upstream fallback at query time (not a source). `GeocoderPackage` puts built areas in zip exports. `GeocoderArea.pending/withSettingsOf/...` copy areas (don't restate the 15-field constructor). UI: `static/js/geocoder.js` builds its area form from `/sources` and `/preview` (no source rules in JS); search on Enter only (Nominatim policy).
- `XyzConfiguration` — `@ConfigurationProperties("xyz")` for `application.yml`.
- `Layer` (sealed): `FetchedLayer` (XYZ, WMTS REST/KVP, WMS; `buildUrl`), `LocalLayer`, `PmtilesLayer` (`storesOwnTiles()`: never evicted, immutable), `StyleLayer`. `sourceKey()` = everything that changes the upstream request (type, URL, XYZ `scheme`/`format`, WMS/WMTS-KVP request parameters; not time settings or headers): it decides `UPDATED_SOURCE` (data removed) vs `UPDATED_METADATA` (data kept). `LayerSourceKeyTest` lists every field of the fetched types on one side; add new fields there. `sourceInfo()` is null except for XYZ.
- `LayerChangedEvent(layerId, kind, before, after, remote)` — the one event for layer changes. Listeners ask it a question, they do not list kinds: `contentChanged()` (drop memory copies, reopen archives; everything but a metadata edit), `filesObsolete()` (delete files; never for a remote event), `sourceChanged()`, `removed()`. `CONTENT_CHANGED` = files changed, definition did not (purge, import, style install/refresh, new PMTiles archive): publish it only through `LayerStore.contentChanged(id)` and do nothing else by hand. `TileWriter.onLayerChanged` is the only place that deletes a layer's files (rule in its Javadoc; a re-sourced PMTiles layer keeps its archives) and runs first (`@Order(DELETES_FILES)`), then `StyleFiles` (`FORGETS_FILES`), then the rest.
- Several instances on one `baseTileDirectory`: `LayerStore.syncLayers` (every `xyz.layerSyncSeconds`) publishes what another instance changed as `remote` events — the full `layers.json` difference, then `CONTENT_CHANGED` for layers whose `{layerDir}/.content-changed` token is new (written by `contentChanged`). A remote event only updates memory; the instance that made the change did the disk work.
- Background jobs across instances: `store/InstanceRegistry` — a random `id()` per run, heartbeat file `{base}/.instances/{id}` every `layerSyncSeconds` (own thread), `isAlive(id)` (missing, or three ticks older than this instance's own file = dead; null = dead). `Preload.instanceId`, `GeocoderArea.instanceId` (set while queued/waiting/building; `inProgress()`), `ExportJob.instanceId` name who runs a job. Recovery (`PreloadService.failInterruptedPreloads`, `GeocoderBuildService.recoverInterrupted`, `ExportService.removeExportsOfDeadInstances`) runs at startup and every sync tick and touches only jobs whose instance is dead, deciding on the stored record under the file lock (`PreloadStore.change`, `GeocoderAreaStore.update`, `ExportStore.removeIf`), never on the in-memory copy. The same tick (`syncJobs`) cancels a job whose record another instance deleted and writes running preloads' tile counts. New startup clean-up of shared files must ask `isAlive` first.
- `LayerRuntimeRegistry` — per tile-layer-id breaker (exponential 100ms→60s; PROCEED / BLOCK / RETRY; closed again on `UPDATED_SOURCE`) and counters; `LayerStore` is persistence and change events only (`getLayers()` is read-only).
- `LayerPolicy` — optional `policy` on XYZ/WMTS/WMS/STYLE records (`preloadAllowed`, `maxRequestsPerSecond`, `maxConcurrentRequests`, `maxCacheBytes`); `Layer.effectivePolicy()` never null. Records have only their canonical constructor (tests use `TestLayers` factories). STYLE sub-sources inherit the rate limits (`StyleSource.toTileLayer`).
- `UpstreamThrottle` — per-layer and per-host (`xyz.upstream.hostLimits`) rate limits + per-layer concurrency in `OnlineCacheLoader`, and the User-Agent (`xyz.upstream.userAgent` / `contact`; a layer `User-Agent` header wins). Map requests wait ≤ `maxWaitMillis` then 503; `UpstreamThrottle.bulk(...)` (preloads) always waits. Waiting never trips the breaker. 429 / 503+Retry-After → `UpstreamThrottledException` → `LayerRuntimeState.sourceThrottled` blocks the layer for Retry-After (cap `maxRetryAfterSeconds`). `preloadAllowed: false` → `PreloadService.submit` 400s; startup bounding boxes skip the layer.
- `TileWriter` — async persistence through `TileStorage`; removes a layer's tiles on `UPDATED_SOURCE`/`REMOVED`.
- `XyzUtil` — XYZ ↔ lat/lon math; bbox → tile enumeration.
- Cache lifecycle (`cache/`): `TileFiles` (walks a layer dir's `{z}/{x}/{y}` tiles, incl. STYLE `sources/*/`; `isEvictable` = not LOCAL/PMTILES), `CachePurgeService` (`DELETE /layers/{id}/tiles`, async job, announces `CONTENT_CHANGED` so memory caches drop the layer), `CacheEvictionService` (quota = `policy.maxCacheBytes` else `xyz.cache.defaultLayerMaxBytes`, global `xyz.cache.maxBytes`, `evictForFreeSpace`; two-pass histogram LRU down to `lowWaterPercent`; triggered from `TileStorage.write`), `TileAccessRecorder` (`RasterTileHandler` records serves; flush sets atime only — mtime drives expiry).
- `SecurityConfig`, `AdminTokenAuthFilter`, `LayerAccessService` (`requireRead`), `Roles` (authorities, claim names), `UiFilter` — see Authentication.
- Background jobs (preloads, exports, cache purges) report `model/JobStatus`.

### Configuration

`xyz.layers` in `application.yml` seeds `layers.json` on first start; entries use the layers.json format (`id`, `name`, `sourceType`, `urlTemplate` with `{x}`/`{y}`/`{z}`/optional `{time}`, ...), read by `config/LayerConfig` into the same records (kebab-case keys accepted; XYZ may put `minZoom`/`tileSize`/`encoding`/`scheme`/`sourceResolution` beside the layer; configured WMS layers default to transparent; unknown `sourceType` fails startup). `xyz.boundingBoxes` triggers background preload at startup.

### Testing

- WireMock mocks tile HTTP sources; `@TempDir` + `@DynamicPropertySource` isolate disk/config.
- Integration tests use `MockMvc` with full Spring context. `LayerTest` is a pure unit test for blocking strategy.
- `TestAuth.admin([name])` / `TestAuth.user(name, groups...)` for signed-in MockMvc calls; `LayerProps` builds `xyz.layers` entries; `TestLayers` has the record factories.
- UI tests (`ui/*UiTest`, tag `ui`, `UiTestBase`): real app on a random port, token auth, WireMock sources, headless Chromium; fail on any console error, page error or CSP violation; screenshots in `target/ui-artifacts/`. Add one for UI changes.
- Multi-instance tests (tag `multi`, in the default build; `mvn test -Dgroups=multi` runs only them): `TwoInstanceTestBase.start()` starts another full application context on the test's shared `@TempDir` (`xyz.layerSyncSeconds=1`, own MockMvc); `letInstancesSync()` waits out a sync tick. `JsonFileStore`'s in-JVM lock is per lock file so the contexts take turns like processes.
- `MultiInstanceHazardTests` holds the cross-instance behaviour (`stop(instance)` = a clean shutdown of one). `@KnownHazard("H…, fixed in …")` marks a test of behaviour the app does not have yet: it passes while an assertion fails and fails once all hold. The fix removes the annotation; never weaken the test instead.
- `test` Spring profile (set in `surefire`) loads `src/test/resources/application-test.yml` to stub `spring.security.oauth2.resourceserver.jwt.*` so no Keycloak is needed. Authenticated requests use `SecurityMockMvcRequestPostProcessors.jwt()`.
- Boot 4 test conventions: `@SpringBootTest` no longer provides `MockMvc`/`TestRestTemplate`. Add `@AutoConfigureMockMvc` (`org.springframework.boot.webmvc.test.autoconfigure`) and, for `TestRestTemplate` (`org.springframework.boot.resttestclient`), `@AutoConfigureTestRestTemplate`. Use `@MockitoBean`, not `@MockBean`.
- Unit tests that need a mapper use `JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES).build()` to match `application.yml`.
- `application-test.yml` sets `xyz.styles.importOnStartup=false` so the default STYLE layers never fetch from the internet in tests.
- `LayersJsonGoldenTest` + `src/test/resources/golden/` pin the on-disk `layers.json` format written by 1.x. Do not regenerate the golden file to make it pass.

### Jackson 3 gotchas

- Packages are `tools.jackson.*`; only `jackson-annotations` stays `com.fasterxml.jackson.annotation`. Mapper type is `JsonMapper`; `JacksonException` is unchecked.
- Stores/import-export wrap `JacksonException` as `IOException` (`JsonFileStore`, `ZipPackageReader`). Keep that: callers' `catch (IOException)` implements the corrupt-file recovery (e.g. `TileInventoryStore.init`).
- Layer records carry explicit `@JsonProperty` on every component; keep annotating new ones. Don't add `@JsonIgnore` methods to `Layer` named like a record component (Jackson 3 links them and drops the component on read).
- Jackson 3 ignores unknown JSON fields and rejects null for primitives by default. `spring.jackson.deserialization.fail-on-null-for-primitives=false` in `application.yml` keeps old files with omitted numbers loading.

## Authentication

Write endpoints (`POST/PUT/DELETE`) require a bearer token with the realm role configured by `xyz.adminRole` (default `admin`). GET endpoints are anonymous-friendly: per-layer `allowedUsers` / `allowedGroups` (empty = public) gate reads. Admins bypass per-layer ACL.

- `Layer.allowedUsers` / `Layer.allowedGroups` — persisted in `layers.json`; settable via `POST /layers`, `PUT /layers/{name}`.
- `LayerAccessService` — single source of truth for read decisions; used by tile endpoints and `GET /layers` (filters by access).
- `SecurityConfig` — Spring Security filter chain. Maps Keycloak `realm_access.roles` → `ROLE_*`; group ACL pulls from the `groups` JWT claim.

### Personal API tokens

- `ApiTokenService` / `ApiTokenAuthFilter` / `ApiTokenStore` (`api-tokens.json`) / `ApiTokenController` (`/api-tokens`, any signed-in user). Token `xyz_<16 hex id>_<43 char secret>`, SHA-256 stored. On use it becomes a `JwtAuthenticationToken` (name = creator's `sub`; claims `preferred_username`, `groups`, `realm_access.roles`, `xyz_api_token`; authorities copied at creation), so `LayerAccessService`, admin rules and export ownership need no changes. Presented as Bearer / `X-API-Key` / `?key=`; the filter runs before the JWT and admin-token filters, which skip `xyz_` tokens (`SecurityConfig.keycloakTokensOnly`, `AdminTokenAuthFilter`). `ApiTokenService.isApiToken(auth)` — token requests cannot manage tokens. WMTS capabilities / TileJSON append `?key=` to tile URLs when the request used one.

### Auth modes (`xyz.auth.mode`)

- `jwt` (default) — Keycloak resource-server flow. Set `KEYCLOAK_ISSUER_URI`.
- `token` — single static token in `xyz.auth.adminToken` presented as `Authorization: Bearer <token>`. Treated as admin. Per-layer ACLs reduce to public + admin (no per-user identity). Leave `KEYCLOAK_ISSUER_URI` unset (default empty so Spring skips `JwtDecoder` autoconfig).

### Local Keycloak

```bash
docker compose up -d keycloak              # :8080, imports realm
bash scripts/keycloak/setup.sh             # waits + prints token-fetch curls
bash scripts/keycloak/setup.sh --reseed    # delete + re-import
```

Test users (password `password`) are seeded by the realm import; `setup.sh` prints them. Override the issuer per env with `KEYCLOAK_ISSUER_URI` (default `http://localhost:8080/realms/xyz-tile-cache`).
