<h1>
  <img src="map-logo.png" alt="XYZ Tile Cache logo" width="100" align="middle">&nbsp; XYZ Tile Cache
</h1>

A caching proxy for map tiles. It sits between your map client and any tile source, serving cached tiles from local disk on subsequent requests and switching to a fully offline mode when no network is available.

## Capabilities:

- Raster tile sources — XYZ (standard slippy map), WMTS-REST, WMTS-KVP, and WMS.
- Time-aware sources — weather radar, daily satellite imagery (URL `{time}` substitution or WMTS `TIME` dimension).
- User-uploaded local layers — upload a GeoTIFF and the proxy tiles it with `gdal2tiles` and serves it as a `LOCAL` layer.
- PMTiles layers — `PMTILES` layers served from a local or remote PMTiles archive, vector or raster as the archive's header declares; areas can be preloaded on demand via a normal preload that includes the layer, and per-layer `initZoom > 0` triggers a world-covering download at startup. A Protomaps basemap archive can also be rendered as raster tiles in a predefined look (`?style=dark`, `light`, `white`, `grayscale`, `black`) while its vector tiles stay available.
- MapLibre style layers — a `STYLE` layer takes a MapLibre `style.json` URL (e.g. the Open Waters Seascape or Seamap charts) and serves it as ordinary PNG/WebP tiles for raster clients (OpenLayers, Leaflet, QGIS). The style, its fonts, sprites and every tile source it uses (vector `.pbf`, raster, Terrarium `.webp` elevation) are stored in the layer's directory; a renderer embedded in the image draws each tile on demand from them, so it also works offline. Rendered images are never stored. One layer can carry several named looks (`?style=topo`) that share its cached sources.
- Authenticated layer management — JSON-driven CRUD with Keycloak (JWT) or a single shared admin token, plus per-layer ACLs.
- Tile import/export — download a portable zip of cached raster tiles and/or cached vector tiles (optionally clipped to a bounding box), then re-import it on any other instance. Per-layer ACLs are enforced on both endpoints.
- Startup auto-import — drop zip files into a watched directory and the proxy ingests them on boot, skipping files it has already processed.
- A web UI on `/` for browsing layers, triggering preloads, managing layers, and importing/exporting tiles (toggleable).

## How It Works

```mermaid
flowchart TD
    Client([Map Client]) -->|"GET /tilesZYX/#123;layer#125;/#123;z#125;/#123;y#125;/#123;x#125;.png"| App

    App --> Bounds{Coords in range?}
    Bounds -->|no| NotFound([404 Not Found])
    Bounds -->|yes| ACL{Per-layer ACL}
    ACL -->|deny| Forbidden([401 / 403])
    ACL -->|allow| MemCache{In-memory cache\nsize-bounded by bytes}

    MemCache -->|hit| Response([Return tile])
    MemCache -->|miss| DiskCache{Disk cache}

    DiskCache -->|hit, fresh| Response
    DiskCache -->|miss / offline=false| CB{Circuit breaker}
    DiskCache -->|miss / offline=true| NotFound

    CB -->|BLOCK — source recently failed| Unavailable([503 Service Unavailable])
    CB -->|PROCEED or RETRY| Fetch[HTTP fetch\nfrom tile source]

    Fetch -->|success| AsyncWrite[Async write\nto disk]
    AsyncWrite --> Response
    Fetch -->|404 / empty body| NotFound
    Fetch -->|error / timeout| SourceFailed[Mark source failed\nstart backoff]
    SourceFailed -->|stale disk tile exists| Response
    SourceFailed -->|otherwise| Unavailable
```

On a cache miss the loader first checks disk, then the circuit breaker state, then makes an outbound HTTP request. Successful tiles are written to disk asynchronously so the response is not delayed.

Key behaviours:

- **In-memory cache** — a size-bounded [Caffeine](https://github.com/ben-manes/caffeine) cache keyed by layer id + coordinates (default budget `xyz.tileCacheBytes`, 256 MiB), so layer edits never orphan cached tiles.
- **Circuit breaker** — a source that returns errors or times out is blocked with exponential backoff (100 ms → 60 s) to avoid hammering unavailable upstreams; while blocked the layer answers `503`. An upstream `404` or empty body is *not* a failure (it is normal for tiles outside a source's coverage), so it never trips the breaker.
- **Stale-if-error** — when a disk tile has expired (`tileExpirationMinutes`) but the upstream refresh fails or the breaker is open, the stale tile is served rather than an error. In offline mode the expiry check is skipped entirely.
- **Coordinate validation** — `z`, `x`, `y` outside the valid range for the zoom level return `404` before any upstream request is made.

## Configuration

All settings live in `application.yml`. Mount your own file at `/app/application.yml` inside the container to override the defaults shipped in the image.

Spring Boot maps any property to the matching environment variable using its standard rules (`xyz.auth.mode` → `XYZ_AUTH_MODE`, `xyz.baseTileDirectory` → `XYZ_BASETILEDIRECTORY`, etc.), so most tuning can be done with `-e` flags without remounting a config file.

### Core settings

```yaml
server:
  port: 8383                       # listening port

spring:
  servlet:
    multipart:
      max-file-size: 10GB          # cap on GeoTIFF/import uploads
      max-request-size: 10GB

xyz:
  baseTileDirectory: "/tmp/tiles"  # root directory for the tile disk cache
  minFreeDiskBytes: 1073741824     # stop caching new tiles when free disk drops below this (default 1 GB)
  offline: false                   # true = serve from disk only, never make outbound requests
  tileTimeoutSeconds: 5            # per-request timeout for outbound tile fetches
  tileCacheBytes: 268435456        # in-memory tile cache budget in bytes (default 256 MiB)
  inventoryFlushSeconds: 30        # how often cached-tile totals are written to tile-inventory.json
  inventoryFlushTiles: 10000       # also flush once this many tiles have been reported
  defaultCacheMaxAgeSeconds: 86400 # Cache-Control max-age for tiles with no tileExpirationMinutes
  preloadConcurrency: 4            # parallel tile fetches per preload job
  layerSyncSeconds: 10             # how often to re-read layers.json so multiple instances stay in sync
  exportRetentionMinutes: 60       # how long a finished export stays downloadable before it is swept
  exportSweepSeconds: 300          # how often the export sweeper runs
  maxImportBytes: 10737418240      # cap on total decompressed bytes accepted by POST /import (default 10 GiB)
  uiEnabled: true                  # set to false to disable the web UI (UI paths return 404)
  adminRole: admin                 # Keycloak realm role required for write operations
  importDirectory: "/app/imports"  # directory scanned for zip files to auto-import on startup
```

`importDirectory` is scanned once at startup. Any `*.zip` file not yet listed in `{importDirectory}/.imported` is ingested as the admin user, then recorded in `.imported` so it is not re-processed on the next start. If the directory does not exist, startup imports are skipped. Set the property to an empty string to disable startup imports entirely.

`minFreeDiskBytes` is a floor on free disk space. The proxy keeps writing tiles until the underlying filesystem has less than this many bytes free, then stops accepting new tiles; existing tiles are still served. The same floor guards `POST /import`.

`tileCacheBytes` bounds the in-memory (hot) tile cache by total tile bytes rather than a fixed tile count — larger tiles therefore evict sooner. It is independent of the on-disk cache, which is bounded only by `minFreeDiskBytes`.

`defaultCacheMaxAgeSeconds` sets the `Cache-Control: max-age` on tile responses for layers that do not define `tileExpirationMinutes`. Layers with `tileExpirationMinutes > 0` advertise that value instead; immutable local/vector tiles advertise a one-year immutable max-age.

`layerSyncSeconds` is used when more than one instance of the proxy shares the same `baseTileDirectory` (e.g. behind a load balancer with a shared volume). All layer mutations are persisted to `{baseTileDirectory}/layers.json`; each instance polls the file at this interval and reconciles its in-memory layer map.

### Authentication

```yaml
xyz:
  auth:
    mode: jwt              # jwt | token
    adminToken: ""         # used when mode=token
    clientId: xyz-tile-cache  # OAuth2 client id reported to the UI in jwt mode

spring:
  security:
    oauth2:
      resourceserver:
        jwt:
          issuer-uri: ${KEYCLOAK_ISSUER_URI:}
```

Two auth backends are supported:

- **`jwt`** (default) — Keycloak resource-server flow. All write endpoints require a Bearer JWT; the user must hold the realm role configured in `xyz.adminRole` (default `admin`). The realm `groups` claim is used for per-layer group ACLs. Set `KEYCLOAK_ISSUER_URI` to your realm URL.
- **`token`** — a single static admin token. Anyone presenting `Authorization: Bearer <xyz.auth.adminToken>` is treated as admin. Per-layer ACLs reduce to "public reads + admin reads" because there is no per-user identity. Useful for headless deployments or when Keycloak is overkill. Leave `KEYCLOAK_ISSUER_URI` unset in this mode.

Read access is anonymous-friendly: layers with empty `allowedUsers` and `allowedGroups` lists are public, others require an authenticated principal that matches one of the entries (or the admin role).

### Layers

Layers are the tile sources the proxy knows about. Each layer needs an `id` (used in tile URLs and as the storage subdirectory), a human-readable `name` (shown in the UI), and a source URL template. If `id` is omitted, `name` is used as the id (back-compat with older configs).

#### Per-layer common fields

| Field | Default | Description |
|-------|---------|-------------|
| `id` | — | Stable identifier used in tile URLs and as the on-disk subdirectory. Must match `[A-Za-z0-9][A-Za-z0-9._-]{0,63}` (letters/digits/`.`/`-`/`_`, starting with a letter or digit). |
| `name` | — | Display name shown in the UI. |
| `sourceType` | `XYZ` | One of `XYZ`, `WMTS_REST`, `WMTS_KVP`, `WMS`, `LOCAL`, `PMTILES`. `VECTOR_PMTILES` is accepted as a legacy spelling of `PMTILES`. |
| `urlTemplate` | — | Source URL pattern (omit for `LOCAL`). |
| `maxZoom` | `22` (`15` for `PMTILES`) | Tile requests above this zoom return 404. Applied whether the layer comes from YAML or `POST /layers`. |
| `attribution` | — | Free-form string included in `GET /layers` responses. |
| `headers` | `{}` | Map of HTTP headers added to outbound tile fetches (e.g. `Referer`, `User-Agent`). |
| `tileExpirationMinutes` | `0` | Cached tiles older than this are refetched. `0` = never expire. |
| `timeFormat` | `yyyy-MM-dd'T'HH:mm:ss'Z'` | Java `DateTimeFormatter` pattern for `{time}` substitution. |
| `allowedUsers` | `[]` | Read-access ACL — usernames from the JWT `preferred_username` claim. |
| `allowedGroups` | `[]` | Read-access ACL — group names from the JWT `groups` claim. |

Empty `allowedUsers` and `allowedGroups` together mean "public layer". A layer with either list non-empty requires authentication for reads; admins always pass.

#### XYZ (standard slippy map)

```yaml
xyz:
  layers:
    - id: "osm"
      name: "OpenStreetMap"
      sourceType: XYZ                              # default, can be omitted
      urlTemplate: "https://tile.openstreetmap.org/{z}/{x}/{y}.png"
      maxZoom: 19
      attribution: "© OpenStreetMap contributors"
      headers:
        Referer: "https://myapp.example.com"
```

#### WMTS — RESTful style

```yaml
    - id: "usgs-topo"
      name: "USGS Topo"
      sourceType: WMTS_REST
      urlTemplate: "https://basemap.nationalmap.gov/arcgis/rest/services/USGSTopo/MapServer/WMTS/tile/1.0.0/USGSTopo/default/GoogleMapsCompatible/{TileMatrix}/{TileRow}/{TileCol}"
      maxZoom: 17
```

The placeholders `{TileMatrix}`, `{TileRow}`, `{TileCol}` are substituted with `z`, `y`, `x` respectively.

#### WMTS — KVP (query parameter) style

```yaml
    - id: "imagery-wmts"
      name: "World Imagery (WMTS)"
      sourceType: WMTS_KVP
      urlTemplate: "https://services.arcgisonline.com/arcgis/rest/services/World_Imagery/MapServer/WMTS"
      wmtsLayerName: "World_Imagery"
      wmtsTileMatrixSet: "EPSG:3857"     # default
      wmtsStyle: "default"               # default
      wmtsFormat: "image/png"            # default
```

The standard WMTS `GetTile` query string is built automatically from the `wmts*` properties.

#### Time-aware layers

Layers where the tile URL or WMTS request includes a date/time (weather radar, daily satellite composites):

```yaml
    # XYZ with time in the URL path
    - id: "accu-weather"
      name: "AccuWeather Radar"
      sourceType: XYZ
      urlTemplate: "https://api.accuweather.com/maps/v1/radar/globalSIR/zxy/{time}/{z}/{y}/{x}.png?apikey=YOUR_KEY"
      timeFormat: "yyyy-MM-dd'T'HH:mm:ss'Z'"
      tileExpirationMinutes: 5

    # WMTS-KVP with a TIME dimension (NASA GIBS daily MODIS imagery)
    - id: "nasa-terra-truecolor"
      name: "NASA Terra True Color"
      sourceType: WMTS_KVP
      urlTemplate: "https://gibs.earthdata.nasa.gov/wmts/epsg3857/best/wmts.cgi"
      wmtsLayerName: "MODIS_Terra_CorrectedReflectance_TrueColor"
      wmtsTileMatrixSet: "GoogleMapsCompatible_Level9"
      wmtsFormat: "image/jpeg"
      wmtsTime: true                          # appends &TIME={time} to the KVP request
      timeFormat: "yyyy-MM-dd"                # NASA GIBS expects YYYY-MM-DD
      tileExpirationMinutes: 1440             # daily product — expire after 24 h
```

The current time is substituted into `{time}` using the layer's `timeFormat` at request time.

#### WMS layers

A `WMS` layer turns each tile request into a `GetMap` call for that tile's extent, so any WMS
service becomes an XYZ tile source the cache can serve and preload like any other.

```yaml
- id: "states-wms"
  name: "US States (WMS)"
  sourceType: WMS
  urlTemplate: "https://ahocevar.com/geoserver/wms"   # base endpoint, no query needed
  wmsLayers: "topp:states"        # required; comma-separated for multiple layers
  wmsStyles: ""                   # blank = the server's default style
  wmsFormat: "image/png"          # also sets the cached tile's file extension
  wmsVersion: "1.3.0"             # or "1.1.1"
  wmsTransparent: true
  wmsTileSize: 256                # WIDTH/HEIGHT sent to the server
  wmsTime: false                  # true adds TIME=, formatted with timeFormat
  wmsExtraParams:                 # vendor parameters, passed through as given
    CQL_FILTER: "STATE_NAME='Colorado'"
```

**Tiles are always requested in `EPSG:3857`.** WMS 1.3.0 reversed the axis order of geographic
CRSs relative to 1.1.1, so the same `BBOX` in EPSG:4326 means `lat,lon` under one version and
`lon,lat` under the other — the usual cause of a WMS layer coming back transposed. Web Mercator is
easting/northing in both versions and is the grid tiles are served on anyway, so requesting it
avoids the ambiguity. A server that cannot deliver EPSG:3857 is not supported.

`wmsVersion` only changes how the projection parameter is spelled: `CRS` for 1.3.0, `SRS` for
1.1.1. If `urlTemplate` already carries a query string (`.../ows?authkey=…`), the GetMap parameters
are appended to it.

Layers with `wmsTime: true` are excluded from preload for the same reason as other time-varying
sources: the tiles they return are already stale by the next request.

#### LOCAL layers (uploaded GeoTIFFs)

`LOCAL` layers have no upstream URL — tiles are read from disk only. They are typically created by uploading a GeoTIFF to `POST /layers/geotiff` (see the API section); the proxy runs `gdal2tiles.py` against the file and writes XYZ tiles into `{baseTileDirectory}/{id}/`.

### PMTiles layers (PMTILES)

PMTiles layers are configured as regular layers in `xyz.layers` with `sourceType: PMTILES`. The `urlTemplate` field points to the PMTiles source — either a local file path or a remote HTTPS URL. Per-layer ACL and `maxZoom` rules apply exactly as for raster layers.

#### Uploading archives

Archives can be uploaded rather than placed on the server's filesystem by hand. The web UI exposes
this in the layer form; the endpoints are:

| Method | Path | Auth | Description |
|--------|------|------|-------------|
| `POST` | `/layers/pmtiles` | admin | Creates a PMTiles layer from one or more uploaded archives. Multipart: `files` (repeatable), `id`, and optionally `name`, `maxZoom`, `attribution`, `allowedUsers`, `allowedGroups`. |
| `POST` | `/layers/{id}/pmtiles` | admin | Adds archives to an existing PMTiles layer. Multipart: `files` (repeatable). |

```bash
curl -X POST http://localhost:8383/layers/pmtiles \
  -H "Authorization: Bearer $TOKEN" \
  -F id=basemap -F name="Basemap" \
  -F files=@world.pmtiles -F files=@cities.pmtiles
```

- **`.mbtiles` uploads are converted** to PMTiles with the bundled `pmtiles` CLI, which carries the
  tile type across. Conversion is one-way; there is no PMTiles-to-MBTiles export. If the CLI is
  missing the endpoint answers `422`.
- **Uploads are identified by content**, not by file extension.
- **Everything is validated before anything is installed** — readable as PMTiles, and of the layer's
  tile type. A rejected upload leaves no partial archive and no half-created layer.
- **A layer uploaded this way needs no `urlTemplate`**: it is served from the archives in its
  directory.
- Both endpoints are **synchronous**. Converting a very large MBTiles holds the request open for
  the duration, so mind any proxy read timeout in front of the cache.

> This source type was called `VECTOR_PMTILES` before raster archives were supported. That spelling is still accepted in `application.yml` and in existing `layers.json` files, so no config change is required; layers are rewritten as `PMTILES` the next time they are saved.

#### Vector or raster: one tile type per layer

A PMTiles archive is a container, not a format: its header declares whether it holds vector (MVT)
tiles or raster ones (PNG, JPEG, WebP, AVIF). The cache reads that header and serves each layer
accordingly — content type, cached-tile extension, TileJSON `format`, and the WMTS `Format` all
follow the archive rather than the source type's name. A raster PMTiles layer therefore serves
`image/png` at `.../{z}/{x}/{y}.png`, not protobuf.

**A layer serves exactly one tile type.** The layer's configured `urlTemplate` archive decides it;
any other archive in the layer's directory that holds a different type is refused, logged, and left
out rather than mixed in:

```
Refusing PMTiles archive /tiles/basemap/aerial.pmtiles for layer 'basemap': it holds PNG tiles
but the layer serves MVT. A layer carries one tile type; give this archive its own layer.
```

This keeps a single content type and a single tile URL per layer, which is what clients and the
capabilities documents assume. To serve both kinds, configure two layers — one per archive. There
is no limit on how many PMTiles layers you can define.

Archives of the *same* type still stack as before: bbox extracts downloaded into the layer
directory are consulted ahead of the full source archive.

```yaml
xyz:
  layers:
    - id: "protomaps"
      name: "Protomaps Vector"
      sourceType: PMTILES
      maxZoom: 15
      urlTemplate: "${PMTILES_SOURCE_URL:https://build.protomaps.com/{date}.pmtiles}"
      initZoom: "${XYZ_PROTOMAPS_INIT_ZOOM:0}"
```

| Field | Default | Description |
|-------|---------|-------------|
| `urlTemplate` | — | Local file path (`/var/data/basemap.pmtiles`) or remote URL (`https://…`). The `{date}` placeholder becomes the newest published build (YYYYMMDD): today (UTC), else up to 7 days back, checked with HEAD requests on first use and remembered for an hour. Protomaps does not publish every day, so a fixed "yesterday" could point at a missing file. |
| `maxZoom` | `22` | Tile requests above this zoom return 404; also the `--maxzoom` cap when `pmtiles extract` is invoked during a preload. |
| `initZoom` | `0` | When `> 0` and `urlTemplate` is a remote URL, triggers a world-covering PMTiles download at startup (zoom 0 → `initZoom`) if the output file does not yet exist. The downloaded bundle is written to `{baseTileDirectory}/{id}/`. |

PMTiles bundles for a layer are stored in `{baseTileDirectory}/{id}/`. All `.pmtiles` files found there are opened as local readers. Individually fetched remote tiles are cached at `{baseTileDirectory}/{id}/{z}/{x}/{y}.pbf`.

**Tile lookup order:** local PMTiles readers → individual tile disk cache → remote URL via HTTP range requests (if not offline). Fetched remote tiles are cached to disk asynchronously.

Override the remote source URL per environment with the `PMTILES_SOURCE_URL` env var (substituted in the YAML default above).

#### Rendered flavors (`?style=`)

An archive in the [Protomaps basemap](https://docs.protomaps.com/basemaps/layers) schema (such as
`build.protomaps.com`) can also be served as raster tiles in one of the Protomaps flavors, the
looks on maps.protomaps.com:

```
/tilesZYX/protomaps/{z}/{y}/{x}.png?style=dark     # light | dark | white | grayscale | black
```

- The extension picks the image format (`png`, `webp`, `jpg`). Without `?style` (or with
  `?style=vector`) the layer serves its raw vector tiles as before.
- The embedded renderer draws each tile from the layer's own cached vector tiles, so a flavor
  works offline wherever the vector tiles are cached. Rendered images are never stored. Rendered
  zooms go up to 22, overzooming the archive's deepest tiles.
- A layer offers flavors when its archive's metadata lists the schema's `earth`, `water`, `roads`
  and `places` layers. `GET /layers/{id}/styles` lists them; other archives return 400 for
  `?style=`.
- The flavors' sprites are bundled in the jar. Their fonts are fetched on first use from
  `xyz.render.protomapsAssetsUrl` (default `https://protomaps.github.io/basemaps-assets`) and
  stored in the layer's directory (`fonts/`).
- The styles are generated from `@protomaps/basemaps` (English labels) and bundled, with their
  sprites, in `src/main/resources/protomaps/`. To upgrade, bump the version in
  `scripts/protomaps-styles/package.json`, then run `npm ci && npm run generate` there.

### MapLibre style layers (STYLE)

A `STYLE` layer's `urlTemplate` is a MapLibre `style.json`. Rendering options: `format` (`png`,
`webp`, `jpg`), `tileSize` (256 or 512) and `scale` (2 for high-DPI tiles).

`styles` adds named variants of the style (e.g. Seascape's `?view=topo` or `?unit=ft`). A tile
request picks one with `?style=<name>`; without it the layer draws its own style. Each value is a
style URL, absolute or relative to `urlTemplate`. Variants share the layer's cached sources: a
source with the same tile URL is cached once, whichever style uses it. Their fonts and sprites
are shared too when they are the same as the default style's; otherwise they are stored under
`styles/{name}/`. A request's `.png`/`.webp`/`.jpg` with `?style=` also picks the image format.

```yaml
xyz:
  layers:
    - id: seascape
      name: "Open Waters Seascape"
      sourceType: STYLE
      urlTemplate: "https://tiles.openwaters.io/seascape/style.json"
      format: png
      tileSize: 256
      excludedSources: [osm]       # tile.openstreetmap.org blocks tile caches
      styles:                      # optional: /tilesZYX/seascape/{z}/{y}/{x}.png?style=topo
        topo: "?view=topo"
        feet: "?unit=ft"
```

`excludedSources` lists style sources to leave out of the layer. They are dropped on import
together with every style layer that draws from them, so they are neither fetched nor drawn.
When you enter a style URL in the UI's layer form, it lists the style's sources, and unticking
one adds it to `excludedSources`. That list comes from `POST /layers/style-preview {"url": …}`
(admin only). Changing `excludedSources` re-imports the style and keeps the cached tiles of
sources that are still included.

`excludedLayers` lists style layer ids to leave out. This works at any granularity, e.g.
Seamap's `background`, `land_area` and base-map layers, so land shows whatever is underneath when
the tiles are drawn over satellite imagery (use `png` or `webp`; `jpg` has no transparency).
Layers are left out when the style is served, so changing the list takes effect immediately
without re-importing. The form lists the style layers grouped by source, with a filter box.
Leaving out a layer can't separate colours inside one layer: Seascape's land colour, for example,
is part of the same layer that shades the water.

Three Open Waters charts ship in `application.yml`: `seascape`, `seascape-topo` and `seamap`.
They are not for navigation.

Creating the layer (`POST /layers`) imports the style before the layer exists; if the import
fails, nothing is created. Everything lives in `{baseTileDirectory}/{id}/`:

```
style.json, style-manifest.json            the style and what the import found
fonts/{fontstack}/{range}.pbf              glyphs
sprite/{id}[@2x].{json,png}                sprites
data/{file}                                GeoJSON / image sources
sources/{source}/{z}/{x}/{y}.{ext}         cached tiles of each tile source
sources/{source}/*.pmtiles                 archives of a pmtiles:// source (bbox extracts)
styles/{name}/style.json                   a named variant (plus fonts/ and sprite/ if its own)
```

Each tile request is drawn by the embedded renderer
([chiitiler](https://github.com/Kanahiro/chiitiler)) from `/layers/{id}/style.json`. That copy of the style points every source, glyph and sprite back at
this cache. Source tiles are fetched and cached on demand like any XYZ tile and served offline.

The import has these rules:
- Sources on `xyz.styles.excludedSourceHosts` are dropped together with their style layers.
  The default is `tile.openstreetmap.org`, whose tile policy forbids bulk caching.
- `video` sources are dropped.
- Tile URLs with placeholders other than `{z}/{x}/{y}` are dropped.
- `mapbox://` is rejected.
- `pmtiles://` sources are cached like `PMTILES` layers, in `sources/{source}/`. Tiles come
  from archives there first (a preload extracts the bbox with `pmtiles extract`), then
  individually cached tiles, then the remote archive when online. Archives are exported and
  imported with the layer, so these sources work offline too.
- Styles that depend on JavaScript at runtime (`map.addImage`, custom protocols) can't be
  captured.
- Each drop is listed in the manifest's `warnings`.

Changing a layer's style URL re-imports it and discards its cache. `POST /layers/{id}/refresh`
re-imports from the same URL and keeps the tiles of sources that did not change. STYLE layers
defined in `application.yml` are imported after startup (`xyz.styles.importOnStartup`, not in
offline mode).

Preloading a STYLE layer fills its sources, each limited to its own zoom range. Exporting one
always includes all style files (named variants too), plus the source tiles inside the bbox and
zoom range.

Exports are meant to be imported by offline instances, so an online export first fetches any
glyph ranges not stored yet (all ranges of every font stack the style uses). The same goes for a
PMTiles basemap layer's flavors: the export carries their glyphs and the layer's basemap marker,
so the flavors stay available offline even with only cached tiles and no archive. Their sprites
are in the jar.

```yaml
xyz:
  render:
    url: ${XYZ_RENDER_URL:}                # chiitiler; blank = STYLE tiles return 503
    internalBaseUrl: ${XYZ_RENDER_INTERNAL_BASE_URL:}  # how the renderer reaches the cache
    serviceToken: ${XYZ_RENDER_SERVICE_TOKEN:}   # needed when STYLE layers have ACLs
    memoryCacheBytes: 0                    # optional in-memory cache of rendered tiles
    maxAgeSeconds: 300                     # browser Cache-Control for rendered tiles
    margin: 0                              # extra pixels rendered per side (edge labels)
    protomapsAssetsUrl: https://protomaps.github.io/basemaps-assets  # PMTiles flavors' fonts
  styles:
    excludedSourceHosts: [tile.openstreetmap.org]
    prefetchGlyphs: true                   # else glyph ranges are fetched on first use
    importOnStartup: true
```

The renderer can't send headers, so it authenticates with `serviceToken` passed as a
`renderToken` query parameter on the internal style's URLs. The token is read-only: GET/HEAD,
every layer. It is only handed back to a caller that already presents it.

#### Embedded renderer (Docker image)

The Docker image runs chiitiler next to the JVM, so STYLE layers need no extra container.
`entrypoint.sh` starts it on `127.0.0.1:3000` (only reachable inside the container) and restarts
it if it exits; the image sets `XYZ_RENDER_URL=http://127.0.0.1:3000` and
`XYZ_RENDER_INTERNAL_BASE_URL=http://127.0.0.1:8383`. With no `XYZ_RENDER_SERVICE_TOKEN` set, a
random one is generated at each start. The container health check covers the renderer too.

| Variable | Default | |
|---|---|---|
| `XYZ_RENDER_EMBEDDED` | `true` | `false` skips the renderer; then point `XYZ_RENDER_URL` at an external one, or blank it |
| `CHIITILER_PROCESSES` | `0` | render processes; `0` = one per CPU |
| `CHIITILER_PORT` | `3000` | change `XYZ_RENDER_URL` with it |

Outside Docker (`mvn spring-boot:run`) STYLE tiles return 503 unless `xyz.render.url` points at
a running chiitiler. Keep an external renderer on an internal network.

### Startup bounding-box preloading

Define one or more bounding boxes to fill the disk cache automatically at startup.
The proxy fetches every tile for all configured layers across zoom 0 → `maxZoom`.

> **Warning:** Only do this for small areas. For large areas use a `PMTILES` layer with vector preloading instead — a raster source will usually start blocking your requests before a large raster preload finishes.

```yaml
xyz:
  boundingBoxes:
    - maxZoom: 8
      north: 50.0
      south: 24.0
      east: -66.0
      west: -125.0
```

Every configured bounding box runs at startup. They are processed in parallel, and within each job tiles are fetched with up to `xyz.preloadConcurrency` concurrent requests. Preloading is slow for large areas at high zoom levels — at zoom 12, the contiguous US contains roughly 250 000 tiles per layer.

For ad-hoc preloads use the `POST /preloads` API instead; those are persisted, can be named, and can target a specific subset of layers.

## REST API

### Tile endpoints

| Method | Path | Auth | Description |
|--------|------|------|-------------|
| `GET` | `/tilesZYX/{layer}/{z}/{y}/{x}.{ext}` | per-layer | Fetch a tile (ZYX coordinate order). |
| `GET` | `/tilesZXY/{layer}/{z}/{x}/{y}.{ext}` | per-layer | Fetch a tile (ZXY coordinate order). |

Both endpoints serve raster (`.png`) and vector (`.mvt`) tiles depending on the layer's `sourceType`. The extension in the URL is accepted but not validated — the `Content-Type` is set by the handler from the tile's magic bytes.

Responses:

- `Access-Control-Allow-Origin: *` on every tile response.
- `Cache-Control` reflects the layer: `max-age=<tileExpirationMinutes>` (or `defaultCacheMaxAgeSeconds` when unset), `immutable` for local/vector tiles, and `public`/`private` matching the layer's ACL.
- `401` for anonymous requests against a private layer; `403` when an authenticated principal lacks access.
- `404` for a coordinate outside the valid range for its zoom, above the layer's `maxZoom`, or absent upstream. `503` when the source's circuit breaker is open (unless a stale disk tile can be served).

### Layer management

| Method | Path | Auth | Description |
|--------|------|------|-------------|
| `GET` | `/layers` | none (filtered) | List configured layers. The response contains only layers the caller can read. |
| `POST` | `/layers` | admin | Add a new layer (JSON body matching the `Layer` schema). 409 on duplicate id; 400 on an invalid id or missing `urlTemplate`. |
| `PUT` | `/layers/{id}` | admin | Replace an existing layer. 404 if missing. |
| `DELETE` | `/layers/{id}` | admin | Remove a layer and delete its cached tiles from disk. |
| `POST` | `/layers/geotiff` | admin | Multipart upload (`name`, `file`, optional `allowedUsers`, `allowedGroups`). Tiles the GeoTIFF with `gdal2tiles.py` and registers it as a `LOCAL` layer. |

STYLE layers also serve (per the layer's ACL). PMTiles basemap layers serve `styles`,
`style.json?style=<flavor>`, `fonts` and `sprite` for their flavors:

| Method | Path | Auth | Description |
|--------|------|------|-------------|
| `GET` | `/layers/{id}/styles` | per-layer | Any layer: `{"default": "default"\|"vector", "styles": [...]}`, the names `?style=` accepts on its tiles. |
| `GET` | `/layers/{id}/style.json` | per-layer | The style, pointing at this cache (`?internal=true`: at `xyz.render.internalBaseUrl`; `?style=<name>`: a variant or flavor). |
| `GET` | `/layers/{id}/sources/{source}/{z}/{x}/{y}.{ext}` | per-layer | A cached tile of one of the style's sources. |
| `GET` | `/layers/{id}/fonts/{fontstack}/{range}.pbf`, `/sprite/{name}.{json,png}`, `/data/{file}` | per-layer | Glyphs (missing ranges are empty), sprites (fetched on first use if missing), GeoJSON/image data. A variant's own fonts and sprites are under `/layers/{id}/styles/{name}/`. |
| `POST` | `/layers/{id}/refresh` | admin | Re-import the style from its URL. |
| `POST` | `/layers/style-preview` | admin | `{"url": …}` → the style's name, its sources (type, URL, number of style layers, and whether the import would drop it anyway) and its style layers (id, type, source, source-layer). |

Layer changes are persisted immediately to `{baseTileDirectory}/layers.json` and survive restarts. On first startup the file is created from the layers defined in `application.yml`; subsequent restarts (and other instances pointed at the same volume) load from this file instead.

### Preloads

The current preload model is a first-class entity with its own ACL.
Legacy `POST /preload` is still accepted for back-compat but does not persist a record.

For larger areas use a protomaps vector layer. If the area is too large (too many tiles) it's likely the raster tile source will start blocking your requests.

| Method | Path | Auth | Description |
|--------|------|------|-------------|
| `GET` | `/preloads` | none (filtered) | List persisted preloads visible to the caller. |
| `GET` | `/preloads/{id}` | none (filtered) | Status of a single preload (see below). 404 if it does not exist *or* the caller cannot view it. |
| `POST` | `/preloads` | admin | Create a preload (see body below). 409 if a vector download is already in progress; 400 for invalid input (e.g. a `PMTILES` layer with no `urlTemplate`, or an out-of-range bounding box / zoom). |
| `DELETE` | `/preloads/{id}` | admin | Remove a preload record (does not delete cached tiles). |
| `POST` | `/preload` | admin | Legacy fire-and-forget preload (not persisted). |

`POST /preloads` body:

```json
{
  "name": "philly-z14",
  "boundingBox": {
    "north": 40.1, "south": 39.8, "east": -74.9, "west": -75.3
  },
  "maxZoom": 14,
  "layers": ["osm", "esri-satellite", "protomaps"],
  "allowedUsers": [],
  "allowedGroups": ["team-imagery"]
}
```

#### Preload status

`POST /preloads` returns 202 with the same object shape as `GET /preloads/{id}`, so a client can hold onto the `id` and poll it:

```json
{
  "id": "0f1c…",
  "name": "philly-z14",
  "status": "RUNNING",
  "errorMessage": null,
  "startedAt": "2026-08-12T18:44:04.598Z",
  "finishedAt": null,
  "progress": {
    "totalTiles": 20964,
    "completedTiles": 8112,
    "failedTiles": 3,
    "percentComplete": 38
  }
}
```

- `status` — `PENDING` → `RUNNING` → `DONE` / `FAILED`. `errorMessage` is set on `FAILED`.
- `progress` — raster tile counts, live while the job runs and frozen at its final values afterward. A tile whose fetch errors is counted in `failedTiles` and is *not* retried, so it still counts toward `percentComplete`. `progress` is `null` for vector-only preloads (a `pmtiles extract` reports no intermediate progress) and for preloads created before this field existed.
- A job mixing raster and `PMTILES` layers reaches `DONE` only once *both* halves finish, and `FAILED` if either one does. Its `progress` covers the raster tiles only, so it can read 100% while the vector extract is still running — `status` is the authoritative signal.
- Counts are held in memory while a job runs and persisted to `preloads.json` when it finishes, so polling does not rewrite the file per tile. Nothing resumes a preload across a restart, so any job still `PENDING`/`RUNNING` at startup is marked `FAILED`.
- The list endpoint returns the same fields for every visible preload.

If `layers` includes a `PMTILES` layer, the proxy runs `pmtiles extract` against that layer's `urlTemplate` to materialize a PMTiles bundle covering the bounding box (capped at `maxZoom`) and writes it under `{baseTileDirectory}/{layerId}/`. Only one vector download runs at a time.

### Import & Export

| Method | Path | Auth | Description |
|--------|------|------|-------------|
| `POST` | `/export` | authenticated | Submit an async export job. Returns 202 with a job-status object. |
| `GET` | `/exports` | authenticated | List export jobs submitted by the current user. |
| `GET` | `/exports/{id}` | authenticated | Get the status of a specific export job. |
| `GET` | `/exports/{id}/download` | authenticated | Download the completed export zip (removes the job after transfer). |
| `POST` | `/import` | admin | Upload a zip (same format) to seed the cache on this instance. |

Export requires an authenticated principal; import requires the admin role. Per-layer ACLs are enforced:
- **Export** — each requested layer is checked with `layerAccessService.canRead`. Admin users bypass this check; non-admin JWT users may only export layers their token grants access to.
- **Import** — each zip entry's layer is checked the same way. Importing tiles to a layer the caller cannot read returns 403 and the entire upload is rejected. Creating a brand-new layer via import additionally requires the admin role (consistent with `POST /layers`).

#### Export request body

```json
{
  "layers": ["osm", "esri-satellite", "protomaps"],
  "boundingBox": {
    "north": 40.1, "south": 39.8, "east": -74.9, "west": -75.3,
    "maxZoom": 14
  },
  "minZoom": 8,
  "maxZoom": 14
}
```

`boundingBox`, `minZoom`, and `maxZoom` are all optional. `layers` must be specified. When `boundingBox` is omitted every cached tile under each layer directory is included. `minZoom`/`maxZoom` further restrict the zoom range (clamped by each layer's `maxZoom`). Tiles not present on disk are silently skipped.

`PMTILES` layers are included like any other layer. Without a `boundingBox`, all `.pmtiles` bundles and individually cached `.pbf` tiles in `{baseTileDirectory}/{id}/` are included. With a `boundingBox`, `pmtiles extract` is run on each bundle to produce a cropped copy (skipped with a warning if the CLI is unavailable or fails), and individual `.pbf` tiles are filtered to the bbox.

`POST /export` returns 202 Accepted immediately with a job-status object:

```json
{ "id": "a1b2c3d4-...", "status": "PENDING", "filename": "tile-export-20260101-120000.zip", "error": null }
```

`status` cycles through `PENDING → RUNNING → DONE` (or `FAILED`). Poll `GET /exports/{id}` until `status` is `DONE`, then fetch the file from `GET /exports/{id}/download`. The download response is `Content-Type: application/zip`; the job entry is deleted after a successful download.

#### Export zip layout

```
osm/layer.json
osm/8/45/102.png
osm/8/45/103.png
...
esri-satellite/layer.json
esri-satellite/8/45/102.png
protomaps/layer.json
protomaps/region.pmtiles
protomaps/8/45/102.pbf
```

Every layer (raster or vector) occupies a top-level directory named by its id, containing `layer.json` and tile files. Raster tile files use `{z}/{x}/{y}.png` layout; `PMTILES` layers store archives as `{name}.pmtiles` and individually cached tiles as `{z}/{x}/{y}.{ext}`, where the extension follows the archive's tile type (`.pbf` for vector, `.png`/`.jpg`/`.webp` for raster).

#### Import response

```json
{
  "layersAdded": ["new-layer"],
  "layersSkipped": ["existing-layer"],
  "tilesWritten": 1842,
  "pmtilesImported": 1
}
```

`layersAdded` — layers registered from `layer.json` entries not already in the layer store.
`layersSkipped` — layers whose id already existed; the existing definition is kept but tiles are still written.
`tilesWritten` — total number of raster `.png` tile files and individually cached `.pbf` vector tiles written (existing tiles are overwritten).
`pmtilesImported` — number of `.pmtiles` bundles successfully written and registered.

PMTiles bundles in `{layerId}/*.pmtiles` entries are written to `{baseTileDirectory}/{layerId}/` and immediately registered for serving by the corresponding `PMTILES` layer.

#### Startup auto-import

Any `*.zip` files placed in `xyz.importDirectory` (default `/app/imports`) are imported automatically on startup as the admin user. The proxy records processed filenames in `{importDirectory}/.imported` and skips any file already listed there, so files are safe to leave in place across restarts.

```bash
# Copy a previously exported zip into the watched directory before starting the container
cp ~/tiles-backup.zip /path/to/imports/
docker run ... -v /path/to/imports:/app/imports xyz-tile-cache:latest
```

### Runtime config

| Method | Path | Auth | Description |
|--------|------|------|-------------|
| `GET` | `/config/offline` | none | Returns `{"offline": true/false}`. |
| `PUT` | `/config/offline` | admin | Toggles offline mode at runtime (no restart required). Body: `{"offline": true}`. |

Offline mode can also be set at startup via `xyz.offline` in `application.yml` or the `XYZ_OFFLINE` env var. The `PUT` endpoint lets you switch it on or off without restarting the container.

### Stats

| Method | Path | Auth | Description |
|--------|------|------|-------------|
| `GET` | `/stats` | none (filtered) | Per-instance tile-serve counters and free disk space. The `layers` array is filtered to the layers the caller can read, exactly like `GET /layers`. |
| `POST` | `/stats/reconcile` | admin | Rebuilds the cached-tile totals by walking the tile directory. Returns `202` immediately; the scan runs in the background and can take minutes on a large cache. |

```json
{
  "instanceId": "12345@hostname",
  "tilesServedByInstance": 45230,
  "cachedTiles": 812004,
  "cachedBytes": 19837452288,
  "diskFreeBytes": 132100997120,
  "layers": [
    { "name": "osm", "tilesServedByInstance": 20000, "cachedTiles": 512004, "cachedBytes": 11238844416 },
    { "name": "esri-satellite", "tilesServedByInstance": 25230, "cachedTiles": 300000, "cachedBytes": 8598607872 }
  ]
}
```

`cachedTiles` and `cachedBytes` come from the [cached-tile inventory](#cached-tile-inventory) and describe the shared tile directory, so unlike the serve counters they survive a restart. The top-level totals sum only the layers in the `layers` array, so a caller who cannot read a layer never sees its volume through the total either.

The serve counters are in-memory and reset on restart. With multiple instances behind a load balancer, query each one individually and aggregate client-side.

### Cached-tile inventory

The per-layer disk totals behind the `xyz_layer_cached_tiles` and `xyz_layer_cached_bytes` gauges are **not** in-memory — they are maintained as tiles are written and persisted to `tile-inventory.json` in the tile directory.

- **Startup does not walk the cache.** The totals load from the file, so boot time is independent of how many tile files exist.
- **Every writer reports in**: live tile fetches, preloads, zip imports, GeoTIFF tiling, remote vector-tile caching, and PMTiles downloads. Refreshing an expired tile is counted as a size change, not as an extra tile.
- **A PMTiles archive counts toward bytes but not toward the tile count** — it is one file holding many tiles.
- **Writes are batched.** The file is written on a timer when something changed (`xyz.inventoryFlushSeconds`), once a burst crosses `xyz.inventoryFlushTiles`, and on shutdown. Never per tile.
- **The directory is walked only when the totals cannot be trusted**: the first start after upgrading, a start following an unclean shutdown (detected by a missing `tile-inventory.clean` marker), a corrupt inventory file, or an explicit `POST /stats/reconcile`. Scans always run in the background.

Totals are advisory statistics — they never gate serving — so if they ever look wrong, `POST /stats/reconcile` rebuilds them from disk.

With several instances sharing one tile directory, each flush applies that instance's changes to whatever the file currently holds rather than overwriting it, so their contributions merge instead of clobbering each other.

### Auth discovery

| Method | Path | Auth | Description |
|--------|------|------|-------------|
| `GET` | `/auth/config` | none | Returns `{mode, issuerUri, clientId}` (jwt) or `{mode: "token"}` so the UI knows which login flow to use. |

## Using it as a WMTS server

Every readable layer is also published as an **OGC WMTS 1.0.0** service, so desktop GIS (QGIS, ArcGIS) and web map libraries can consume the cache directly — no XYZ-specific configuration required.

### Capabilities endpoints

| Method | Path | Description |
|--------|------|-------------|
| `GET` | `/wmts/1.0.0/WMTSCapabilities.xml` | RESTful capabilities document. |
| `GET` | `/wmts?service=WMTS&request=GetCapabilities` | KVP capabilities entrypoint (same document). |

Only **GetCapabilities** is implemented. Tiles are served through the RESTful `ResourceURL` template advertised inside the document — there is no KVP `GetTile`. Every compliant WMTS client reads that template automatically, so pointing the client at the capabilities URL is all that is needed.

### What the document declares

- **TileMatrixSet** — the standard `GoogleMapsCompatible` well-known scale set: EPSG:3857 (Web Mercator), 256×256 tiles, zoom levels 0–22.
- Each layer links to that matrix set. A layer whose `maxZoom` is below 22 also advertises `TileMatrixSetLimits`, so clients stop requesting tiles past the layer's real max zoom.
- **Layer identifier** = the layer `id`. **Style** = `default`. **Format** follows the layer (`image/png`, `image/jpeg`, `image/webp`, or, for a `PMTILES` layer, whatever its archive holds — `application/vnd.mapbox-vector-tile` for vector, the image type for raster).
- **Tile `ResourceURL` template** points back at this service's own tile endpoint:

  ```
  {baseUrl}/tilesZXY/{layerId}/{TileMatrix}/{TileCol}/{TileRow}.{ext}
  ```

  i.e. `{TileMatrix}` = `z`, `{TileCol}` = `x`, `{TileRow}` = `y`.

> **Base URL:** the document builds absolute URLs from the incoming request's host and port. Front the service with the same public hostname the client uses (or a reverse proxy that preserves the `Host` / `X-Forwarded-*` headers) so the advertised links resolve for the client.

### Access control

The capabilities document lists only the layers the caller may read. Public layers (empty `allowedUsers` and `allowedGroups`) appear anonymously; private layers appear only when the request carries a valid token.

To consume a private layer, send `Authorization: Bearer <token>` on **both** the capabilities request and the tile requests:

- **token mode** — the static `xyz.auth.adminToken`.
- **jwt mode** — a JWT holding the admin role, or a user listed in the layer's ACL.

## Security

### Authentication & authorization

- All `POST`/`PUT`/`DELETE` endpoints require the realm role configured in `xyz.adminRole` (default `admin`). Exceptions: `POST /export` and `POST /layers/geotiff` require only an authenticated principal.
- All `GET` endpoints are anonymous-friendly. Per-layer reads are gated by `LayerAccessService`:
  - empty `allowedUsers` *and* `allowedGroups` → public.
  - admin role → bypasses ACLs.
  - else the JWT must contain `preferred_username` in `allowedUsers` or any `groups` entry in `allowedGroups`.
- The same read ACL filters what `GET /layers`, `GET /stats`, the WMTS capabilities document, and the TileJSON endpoint expose — a caller never sees the existence of a layer they cannot read.
- In `token` mode there is no per-user identity, so private layers are effectively admin-only.

### Actuator / metrics

- `/actuator/health/**` and `/actuator/info` are public (for container health probes).
- `/actuator/prometheus` and any other actuator endpoint require the admin role, because the metrics carry per-layer identifiers and request volumes that would otherwise leak the names of private layers. Point your scraper at it with the admin token (token mode) or a service-account JWT holding the admin role, or expose management on a separate, non-public port with `management.server.port`.
- Only `health`, `info`, and `prometheus` are exposed at all (`management.endpoints.web.exposure.include`).

### Input hardening

- **Layer ids** must match `[A-Za-z0-9][A-Za-z0-9._-]{0,63}` on both `POST /layers` and import, so a layer id can never traverse outside `baseTileDirectory`.
- **GeoTIFF/PMTiles tooling** is invoked with argument lists (never a shell), and output paths are confined to `baseTileDirectory`.
- **Import** (`POST /import`) rejects zip-slip paths, caps total decompressed size at `xyz.maxImportBytes`, and refuses to write once free disk falls below `minFreeDiskBytes`.

### CORS

CORS is handled centrally by Spring Security's `CorsFilter`, configured by the `corsConfigurationSource` bean in `SecurityConfig`:

- **Origins** — `*`. Any origin may read public data, and any origin may read whatever the token it presents is authorized for.
- **Methods** — `GET`, `HEAD`, `POST`, `PUT`, `DELETE`, `OPTIONS`, so browser-driven writes work, not just reads.
- **Credentials** — disabled. That is what allows the `*` wildcard origin; tokens travel in the `Authorization` header, never in cookies.
- **Preflight** — `OPTIONS` is answered by the filter before authorization runs, and needs no `Authorization` header. (Preflights never carry one, so a preflight reaching the authorization rules would be rejected `401` and the real request would never be sent.)

Because authentication is Bearer-token only — no cookies, no ambient credentials — the wildcard origin is not a CSRF vector: a hostile page can issue the request but cannot supply a token. Note that CORS headers appear only on responses to requests that carry an `Origin` header, which is normal browser behaviour; `curl` will not show them unless you send one.

To restrict which origins may read tiles, either narrow `corsConfigurationSource` or front the service with a proxy that overrides the headers.

## Local Keycloak (for testing the JWT flow)

```bash
docker compose up -d keycloak                   # starts Keycloak on :8080, imports the realm
bash scripts/keycloak/setup.sh                  # waits for ready, prints token-fetch curls
bash scripts/keycloak/setup.sh --reseed         # delete + re-import realm
```

Test users (all password `password`):

| User | Roles | Groups |
|------|-------|--------|
| `alice` | `admin` | `admins` |
| `bob` | — | `team-foresters` |
| `carol` | — | `team-imagery` |
| `dan` | — | — |

Token fetch:

```bash
TOKEN=$(curl -s -X POST http://localhost:8080/realms/xyz-tile-cache/protocol/openid-connect/token \
  -d grant_type=password -d client_id=xyz-tile-cache \
  -d username=alice -d password=password | jq -r .access_token)

curl -H "Authorization: Bearer $TOKEN" http://localhost:8383/layers
```

Override the issuer URI per environment with `KEYCLOAK_ISSUER_URI`.

## Build & Run

### Local build

```bash
mvn clean package
mvn spring-boot:run
```

`fmt-maven-plugin` runs in the `validate` phase and will fail the build if code is not formatted. Run `mvn fmt:format` to auto-format.

### Docker build

```bash
mvn clean package
docker build \
  --build-arg VERSION=$(mvn help:evaluate -Dexpression=project.version -q -DforceStdout) \
  -t xyz-tile-cache:latest .
```

The image bundles `gdal-tools` (for GeoTIFF tiling) and the `pmtiles` CLI (for vector preloads). No PMTiles data is baked in at build time — set `initZoom > 0` on a `PMTILES` layer to trigger a world download on first startup, or export tiles from a connected instance and drop the zip into `xyz.importDirectory`.

### Docker run

```bash
docker run \
  -v /path/to/tiles:/tmp/tiles \
  -v /path/to/application.yml:/app/application.yml \
  --rm --name xyz \
  -p 127.0.0.1:8383:8383/tcp \
  xyz-tile-cache:latest
```

Omit the second `-v` to use the bundled defaults (all included public sources, `/tmp/tiles` storage, JWT auth pointing at `KEYCLOAK_ISSUER_URI`).

For a quick token-mode deployment with no Keycloak:

```bash
docker run \
  -v /path/to/tiles:/tmp/tiles \
  -e XYZ_AUTH_MODE=token \
  -e XYZ_AUTH_ADMINTOKEN=changeme \
  --rm --name xyz \
  -p 127.0.0.1:8383:8383/tcp \
  xyz-tile-cache:latest
```

### Docker Compose

The bundled `docker-compose.yml` brings up Keycloak alongside the tile-cache (which renders `STYLE` layers itself) and wires `KEYCLOAK_ISSUER_URI` and `SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_JWK_SET_URI` so the containers can talk:

```bash
docker compose up -d
bash scripts/keycloak/setup.sh
```

## Offline Mode

Set `xyz.offline: true` to prevent any outbound requests. The proxy will serve tiles from the local disk cache only and return 404 for anything not already cached. This is useful for field deployments or air-gapped environments where network access is unavailable. The web UI is served entirely from the application — no external CDN requests are made at runtime.

**Pre-populating the cache** before going offline:

1. **Preload API** — Run with `offline: false` and call `POST /preloads` (or configure `xyz.boundingBoxes`) to fetch and cache tiles from upstream sources. Include a `PMTILES` layer in the preload's `layers` set to also download a PMTiles bundle for the area, or set `initZoom > 0` on a PMTiles layer to download a world-covering bundle at startup.

2. **Export then import** — Export a bounding box of tiles from a connected instance with `POST /export` (include any `PMTILES` layers to export their cached tiles and bundles), then import the resulting zip on the offline target with `POST /import` (or place the zip in `xyz.importDirectory` for automatic ingestion on the next startup).

The two approaches can be combined: preload raster tiles via the API and transfer a separate export zip for layers that require fine-grained bounding-box control.

## CI/CD

Two GitHub Actions workflows live in `.github/workflows/`:

- **`ci.yml`** — Runs `clean verify` on every push to `main` and on all PRs targeting `main`.
- **`release.yml`** — Manual `workflow_dispatch` trigger. Sets the requested version in `pom.xml`, builds, tests, pushes a Docker image to Docker Hub (tagged with the version and `latest`), commits and tags the release, then bumps `pom.xml` to the next patch SNAPSHOT and pushes everything back to `main`.

Required secrets for the release workflow: `DOCKER_USERNAME`, `DOCKER_TOKEN`.
