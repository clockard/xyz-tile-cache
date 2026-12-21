<h1>
  <img src="map-logo.png" alt="XYZ Tile Cache logo" width="100" align="middle">&nbsp; XYZ Tile Cache
</h1>

A caching proxy for map tiles. It sits between your map client and any tile source, serving cached tiles from local disk on subsequent requests and switching to a fully offline mode when no network is available.

## Capabilities:

- Raster tile sources — XYZ (standard slippy map), WMTS-REST, WMTS-KVP, and WMS.
- Time-aware sources — weather radar, daily satellite imagery (URL `{time}` substitution or WMTS `TIME` dimension).
- User-uploaded local layers — upload a GeoTIFF and the proxy tiles it and serves it as a `LOCAL` layer: imagery with `gdal2tiles`, elevation data (detected automatically) as terrain-RGB tiles that keep the real heights.
- Elevation (DEM) data — any XYZ, PMTiles or uploaded layer of terrain-RGB tiles (e.g. the bundled AWS Terrain Tiles layer) is cached like any other layer and also served as an [OpenTopoData](https://www.opentopodata.org/)-compatible point and path elevation API, MapLibre `raster-dem` terrain, and Cesium quantized-mesh terrain.
- PMTiles layers — `PMTILES` layers served from a local or remote PMTiles archive, vector or raster as the archive's header declares; areas can be preloaded on demand via a normal preload that includes the layer, and per-layer `initZoom > 0` triggers a world-covering download at startup. A Protomaps basemap archive can also be rendered as raster tiles in a predefined look (`?style=dark`, `light`, `white`, `grayscale`, `black`) while its vector tiles stay available.
- MapLibre style layers — a `STYLE` layer takes a MapLibre `style.json` URL (e.g. the Open Waters Seascape or Seamap charts) and serves it as ordinary PNG/WebP tiles for raster clients (OpenLayers, Leaflet, QGIS). The style, its fonts, sprites and every tile source it uses (vector `.pbf`, raster, Terrarium `.webp` elevation) are stored in the layer's directory; a renderer embedded in the image draws each tile on demand from them, so it also works offline. Rendered images are never stored. One layer can carry several named looks (`?style=topo`) that share its cached sources.
- Place search — a [Nominatim](https://nominatim.org/)-compatible geocoding API (`/nominatim/search`, `reverse`, `lookup`, `status`) that works offline, from OSM extracts or from the names in cached vector tiles, with an optional rate-limited fallback to an upstream Nominatim. The web UI has a search box and "What's here?" on right-click.
- Authenticated layer management — JSON-driven CRUD with Keycloak (JWT) or a single shared admin token, plus per-layer ACLs.
- Tile import/export — download a portable zip of cached raster tiles and/or cached vector tiles (optionally clipped to a bounding box), then re-import it on any other instance. Per-layer ACLs are enforced on both endpoints.
- Startup auto-import — drop zip files into a watched directory and the proxy ingests them on boot, skipping files it has already processed.
- A web UI on `/` for browsing layers, triggering preloads, managing layers, and importing/exporting tiles (toggleable). It shows the elevation under the cursor and has a 3D view (MapLibre or Cesium) that drapes any layer over the terrain.

## How It Works

Architecture diagrams (source: [`docs/architecture.drawio`](docs/architecture.drawio), editable in draw.io):
[components](docs/architecture-1-components.png),
[tile request flow](docs/architecture-2-tile-request-flow.png),
[background jobs and events](docs/architecture-3-jobs-and-events.png).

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
  pmtilesCommand: pmtiles          # the pmtiles CLI (PMTiles extracts for preloads and exports)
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

`layerSyncSeconds` is used when more than one instance of the proxy shares the same `baseTileDirectory` (e.g. behind a load balancer with a shared volume). All layer mutations are persisted to `{baseTileDirectory}/layers.json`; each instance polls the file at this interval and reconciles its in-memory layer map. Changes to a layer's files made on one instance (a cache purge, an import, a style refresh, an uploaded or extracted PMTiles archive) reach the others at the same interval: until then they may still serve what they hold in memory.

#### Several instances on one directory

Any number of instances may share a `baseTileDirectory`; no sticky sessions are needed.

| | Shared (every instance sees it) | Per instance |
|---|---|---|
| Layers, tiles, archives, styles | `layers.json` and the layer directories | the in-memory tile cache (follows within one sync interval) |
| Preloads | `preloads.json`: status, and tile counts written every sync interval by the instance running the job | the job itself, and its live counts |
| Exports | `exports.json` and the finished file (`.exports/{instance}/`): status and download work on any instance, at once | the job itself |
| Geocoder areas | `geocoder-areas.json` and the indexes | the build, and its `progress` (reported only by the instance building) |
| API tokens | `api-tokens.json` | |
| Serve counters, circuit breakers, rate limits | | all of them |

- **A job runs on the instance that accepted it.** Each instance has an id for its lifetime and rewrites `{baseTileDirectory}/.instances/{id}` every `layerSyncSeconds`; jobs record the id of their instance. An instance that shut down, or has not written its file for three intervals, is gone.
- **Only the jobs of an instance that is gone are closed**, at the start of any instance and every sync interval: its `PENDING`/`RUNNING` preloads become `FAILED`, its unfinished geocoder builds become `FAILED` (or `READY` again when an earlier index still serves), and its exports are removed with their files. A starting instance leaves the jobs and files of running instances alone. After a crash (no clean shutdown) this takes three intervals; records written by versions without instance ids are closed at the next start.
- **Deleting works from any instance**: a preload or geocoder area deleted on one instance stops on the instance running it within one sync interval. (A download that has stalled completely stops when its connection does.)
- Keep the hosts' `layerSyncSeconds` the same. Liveness compares file times written by the shared file system, so the hosts' clocks do not need to agree.

### Authentication

```yaml
xyz:
  auth:
    mode: jwt              # jwt | token
    adminToken: ""         # the only credential when mode=token; in jwt mode, set it to accept it too
    clientId: xyz-tile-cache  # OAuth2 client id reported to the UI in jwt mode

spring:
  security:
    oauth2:
      resourceserver:
        jwt:
          issuer-uri: ${KEYCLOAK_ISSUER_URI:}
```

Two auth backends are supported, and the admin token can be used next to Keycloak:

- **`jwt`** (default) — Keycloak resource-server flow. All write endpoints require a Bearer JWT; the user must hold the realm role configured in `xyz.adminRole` (default `admin`). The realm `groups` claim is used for per-layer group ACLs. Set `KEYCLOAK_ISSUER_URI` to your realm URL.
- **`token`** — a single static admin token. Anyone presenting `Authorization: Bearer <xyz.auth.adminToken>` is treated as admin. Per-layer ACLs reduce to "public reads + admin reads" because there is no per-user identity. Useful for headless deployments or when Keycloak is overkill. Leave `KEYCLOAK_ISSUER_URI` unset in this mode.
- **`jwt` with an admin token** — keep `mode: jwt` and set `xyz.auth.adminToken` (env `XYZ_AUTH_ADMINTOKEN`). Keycloak JWTs work as above, and `Authorization: Bearer <xyz.auth.adminToken>` is accepted as admin as well: for scripts, monitoring, or getting in while Keycloak is down. With the token left blank (the default), `jwt` mode accepts JWTs only.

Notes on the admin token:

- It grants the admin role to whoever holds it and has no user identity (requests act as `admin`). Use a long random value (`openssl rand -hex 32`); the server warns at startup when it is shorter than 16 characters, and logs that it is enabled next to Keycloak.
- It is accepted only in the `Authorization: Bearer` header — not as `X-API-Key` or `?key=`. For those, create a personal API token with it.
- A bearer credential that is neither the admin token, a valid JWT nor an API token is answered `401`.
- In the UI, **Login** asks for the token in `token` mode; in `jwt` mode with an admin token it offers both "Sign in with Keycloak" and the token field. `GET /auth/config` reports `"adminToken": true` in that case (never the token itself).

Read access is anonymous-friendly: layers with empty `allowedUsers` and `allowedGroups` lists are public, others require an authenticated principal that matches one of the entries (or the admin role).

#### Personal API tokens

Clients that cannot do the Keycloak login (QGIS, scripts, another instance syncing from this one) use a personal API token. **A token acts as the user who created it, on every endpoint**: the same layers, the same rights (an admin's token can write; a user's token reads what that user can), and exports owned by the same user. Create them in the UI (**API Tokens** in the toolbar) or with the API while signed in:

```bash
curl -X POST https://tiles.example/api-tokens -H "Authorization: Bearer $JWT" \
     -H 'Content-Type: application/json' -d '{"name":"QGIS laptop","lifetimeDays":90}'
# {"token":"xyz_3f9a…_Qk…","info":{"id":"3f9a…","name":"QGIS laptop","expiresAt":"…",…}}
```

The secret is shown only in that response; only its SHA-256 is stored (`api-tokens.json` in the tile directory). Present it as any of:

- `Authorization: Bearer xyz_…` (scripts, other instances)
- `X-API-Key: xyz_…`
- `?key=xyz_…` on any URL — for tile clients that cannot set headers (QGIS XYZ connections, Leaflet). `GET /wmts/1.0.0/WMTSCapabilities.xml?key=…` and `GET /layers/{id}/tilejson?key=…` put the key on every tile URL they return, so clients that only take the capabilities URL work too. Query strings end up in proxy logs and browser history: prefer a header where the client allows it.

| Method | Path | Auth | Description |
|--------|------|------|-------------|
| `GET` | `/api-tokens` | signed in | Your tokens (`id`, `name`, `username`, `groups`, `authorities`, `createdAt`, `expiresAt`, `lastUsedAt`). `?all=true`: everyone's (admin). |
| `POST` | `/api-tokens` | signed in | `{"name": "…", "lifetimeDays": 90}` → `201` with `token` (shown once) and `info`. |
| `DELETE` | `/api-tokens/{id}` | signed in | Revoke one of your tokens (admins: anyone's). |

- The user's identity — subject, `preferred_username`, `groups` and roles — is **copied when the token is created**. A later change in Keycloak (a removed group or role) does not reach existing tokens: revoke and recreate them, or rely on expiry. Admins can list and revoke everyone's tokens.
- Tokens are managed only with an interactive login (or the static admin token): a request authenticated by an API token cannot list, create or revoke tokens, so a leaked token cannot extend itself.
- An invalid, revoked or expired token is answered `401`, never downgraded to anonymous.
- The static admin token (in `token` mode, or next to Keycloak) creates tokens that act as that admin.

```yaml
xyz:
  auth:
    apiTokens:
      enabled: true
      defaultLifetimeDays: 90
      maxLifetimeDays: 365        # 0 = no limit (then lifetimeDays: 0 creates a token that never expires)
      maxPerUser: 20
```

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
| `encoding` | — | `terrarium` or `mapbox`: the layer's tiles are elevation data (terrain-RGB) — see [Elevation (DEM) layers](#elevation-dem-layers). `XYZ`, `LOCAL` and `PMTILES` only. |
| `policy` | — | Upstream and disk policy, see [Using public tile sources responsibly](#using-public-tile-sources-responsibly). `XYZ`, `WMTS_*`, `WMS` and `STYLE` only. |

Empty `allowedUsers` and `allowedGroups` together mean "public layer". A layer with either list non-empty requires authentication for reads; admins always pass.

#### Using public tile sources responsibly

Public tile servers are run on donations and goodwill, and most have usage policies. [OpenStreetMap's](https://operations.osmfoundation.org/policies/tiles/) forbids bulk downloading (preloading an area) and requires a User-Agent that identifies the application and how to reach its operator. Each fetching layer can carry a `policy`:

| Field | Default | Description |
|-------|---------|-------------|
| `policy.preloadAllowed` | `true` | `false` refuses preloads (`POST /preloads` answers 400) and skips the layer in startup `boundingBoxes`. Tiles viewed on the map are still fetched and cached. The bundled `osm` and `osm-us` layers set it. |
| `policy.maxRequestsPerSecond` | no limit | Upstream requests per second for this layer, evenly spaced. |
| `policy.maxConcurrentRequests` | no limit | Upstream requests in flight at once for this layer. |
| `policy.maxCacheBytes` | `xyz.cache.defaultLayerMaxBytes` | Disk quota for the layer's cached tiles, see [Cache lifecycle](#cache-lifecycle). `0` = unlimited. |

```yaml
xyz:
  upstream:
    contact: "ops@example.com"        # appended to the User-Agent: xyz-tile-cache/1.7.0 (+ops@example.com)
    userAgent: ""                     # replace the whole User-Agent; a layer's own header wins
    maxWaitMillis: 5000               # a map request waits this long for a rate-limited source
    maxRetryAfterSeconds: 3600        # cap on how long a 429/503 Retry-After blocks a layer
    hostLimits:                       # requests/second per host, shared by every layer on it
      "[tile.openstreetmap.org]": 2   # brackets keep the dots in the key
  layers:
    - id: osm
      urlTemplate: "https://tile.openstreetmap.org/{z}/{x}/{y}.png"
      policy:
        preloadAllowed: false
        maxRequestsPerSecond: 10
```

- **Rate limits** delay requests rather than drop them. A map request that would wait longer than `xyz.upstream.maxWaitMillis` gets the stale cached tile if there is one, else `503`; preloads always wait, so they run at the allowed rate. Waiting is not a source failure, so it never trips the circuit breaker.
- **429 / Retry-After**: a `429` (or a `503` with `Retry-After`) blocks the layer for the time the source asked for (1 minute when it does not say), capped by `maxRetryAfterSeconds`. Requests in that window are answered from the cache or with `503`, without contacting the source. `/stats` counts them per layer in `upstreamThrottled`, and Prometheus in `xyz_upstream_throttled_total`.
- **User-Agent**: tile, style and TileJSON requests send `xyz-tile-cache/<version>`, plus `(+<contact>)` when `xyz.upstream.contact` is set. Set a `User-Agent` in a layer's `headers` to override it for that layer.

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

`LOCAL` layers have no upstream URL — tiles are read from disk only. They are typically created by uploading a GeoTIFF to `POST /layers/geotiff` (see the API section), which writes XYZ tiles into `{baseTileDirectory}/{id}/`. The optional `id` form field sets the layer id and `name` the display name; without `id`, `name` serves as both:

- **Imagery** is tiled with `gdal2tiles.py`. Bands that are not 8-bit are rescaled to 8-bit first.
- **Elevation data** is tiled as terrain-RGB PNGs that keep the real heights, and the layer gets an `encoding` (see [Elevation (DEM) layers](#elevation-dem-layers)). The upload detects which kind a file is (`elevation=auto`); `elevation=true`/`false` forces it.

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

- **`.mbtiles` uploads are converted** to PMTiles in the cache itself (no external tool), keeping
  the tile type and the MBTiles metadata. To get MBTiles out, export with `format: mbtiles`.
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

### Elevation (DEM) layers

A layer whose tiles are **terrain-RGB** — heights packed into the red, green and blue channels of lossless PNG or WebP tiles — is an elevation layer. Give it an `encoding`:

| `encoding` | Formula | Height steps | Used by |
|---|---|---|---|
| `terrarium` | `h = R×256 + G + B/256 − 32768` | 1/256 m | AWS Terrain Tiles (Mapzen), Mapterhorn |
| `mapbox` | `h = −10000 + (R×65536 + G×256 + B) × 0.1` | 0.1 m | Mapbox Terrain-RGB |

Elevation tiles are cached, preloaded, exported and served offline exactly like any other tiles. On top of that, every elevation layer is:

- a dataset of the [OpenTopoData-compatible elevation API](#elevation-api-opentopodata-compatible) (`/v1/{layer}`);
- a MapLibre `raster-dem` source — its TileJSON (`/layers/{id}/tilejson`) carries the `encoding`;
- Cesium terrain (`/layers/{id}/terrain/`, [quantized-mesh](#cesium-terrain)), generated from the cached tiles.

Elevation layers are data, not pictures, so the web UI keeps them out of the base-map picker and offers them in its **Elevation** picker instead.

```yaml
xyz:
  elevation:
    enabled: true                 # false = no /v1, /datasets, /health or /layers/{id}/terrain endpoints
    maxLocations: 100             # most points per /v1 request (after "samples" expansion)
    decodedCacheBytes: 67108864   # in-memory cache of decoded elevation tiles (64 MiB)
    meshCacheBytes: 67108864      # in-memory cache of generated Cesium terrain tiles (64 MiB)
  layers:
    # Bundled: AWS Terrain Tiles, global, terrarium PNG, zoom 0-15.
    - id: "terrain"
      name: "Terrain (AWS Terrain Tiles)"
      sourceType: XYZ
      maxZoom: 15
      encoding: terrarium
      sourceResolution: { min: 3, max: 90 }   # 3DEP lidar to SRTM, on land
      urlTemplate: "https://s3.amazonaws.com/elevation-tiles-prod/terrarium/{z}/{x}/{y}.png"

    # Mapterhorn global terrain as a remote PMTiles archive (512 px terrarium WebP, ~355 GB, read
    # by HTTP range requests, so only the tiles you use are fetched and cached).
    - id: "mapterhorn"
      name: "Mapterhorn Terrain"
      sourceType: PMTILES
      encoding: terrarium
      urlTemplate: "https://download.mapterhorn.com/planet.pmtiles"
```

Optionally, `sourceResolution: { min: 3, max: 90 }` records the resolution (metres) of the data behind the tiles — a single value as `min` = `max` — and is reported by `/datasets`. DEM uploads fill it in themselves.

In YAML, `encoding` and `sourceResolution` are plain layer fields (for `XYZ`, `LOCAL` and `PMTILES` layers). In the JSON of `POST /layers` and `PUT /layers/{id}`, an `XYZ` layer carries them as `sourceInfo.encoding` and `sourceInfo.sourceResolution` (with the rest of its TileJSON metadata); `LOCAL` and `PMTILES` layers carry them as `encoding` and `sourceResolution`. The layer form in the web UI has **Elevation Encoding** and **Source Resolution** fields that write the right ones.

#### Uploading a DEM

`POST /layers/geotiff` (or **Upload GeoTIFF** in the UI) recognises elevation data on its own: one band of floating-point heights (or SRTM-style `Int16`) within −12,000..9,000 m, or a file that says so through a vertical CRS, a metre/foot unit, or a word like `dem`/`dtm`/`elevation` in its band description or file name. RGB, paletted, 8-bit and plain single-band `UInt16` files are treated as imagery, as are −1..1 indices such as NDVI. The `X-GeoTIFF-Detected` response header (and the UI's confirmation) says what was decided and why. Pass `elevation=true` or `false` to override it.

An elevation upload is reprojected to Web Mercator once per zoom level with `gdalwarp`, onto the exact pixel grid of that level's tiles, and cut into terrain-RGB PNGs:

- **Max zoom** is the first whose pixels are no larger than the source's, capped at 20. Pixels shrink with latitude, so 1 m lidar at 47°N tiles to zoom 17 (0.8 m pixels).
- **NoData** pixels decode to no height, so `/v1` queries fall through to the next dataset there (e.g. `/v1/my-lidar,terrain`). Tiles with no data at all are not written.
- **Size limit:** one zoom level is warped at a time and may need at most 8 GiB as raw floats — roughly a 19 km square of 1 m lidar at mid-latitudes. Larger rasters are rejected with a request to clip or downsample them.
- **Vertical datum** is kept as-is (no geoid conversion), so mixing datasets can show a step where one ends.

#### About the bundled AWS Terrain Tiles

The pyramid goes to zoom 15 (4.8 m pixels at the equator), but the real detail is the underlying source's: 3DEP 10 m (3 m in places) in the US, 5 m north of 60° (ArcticDEM), 2–10 m in the UK, Austria, Norway and New Zealand, 30 m EU-DEM in Europe, SRTM elsewhere (30 m grid, about 90 m of real detail), and 1.8 km ETOPO1 bathymetry in the oceans. No vertical accuracy is published; expect metres with 3DEP and 5–15 m with SRTM, and smoothed summits. The data was built in 2016–2017 and is not updated. Some high-zoom open-ocean tiles are flat at 0 m. Uploaded lidar DEMs are 3–10× finer, even in the US.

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

Errors use HTTP statuses consistently across endpoints: `400` invalid input, `401` sign-in needed, `403` not allowed, `404` not found, `409` conflict (already exists, busy), `502` an upstream or tile source the request needed failed, `503` a source is temporarily blocked or throttled. Every error body is JSON, `{"error": "<message>"}`; the one exception is "no such tile", a `404` with an empty body. The elevation, Nominatim and WMTS endpoints keep the formats of the APIs they imitate.

### Tile endpoints

| Method | Path | Auth | Description |
|--------|------|------|-------------|
| `GET` | `/tilesZYX/{layer}/{z}/{y}/{x}.{ext}` | per-layer | Fetch a tile (ZYX coordinate order). 404 for an unknown layer or a tile outside the grid or the layer's zoom range. A tile the source does not have is 404 for raster layers and 204 for PMTiles layers. 502 when the source failed. |
| `GET` | `/tilesZXY/{layer}/{z}/{x}/{y}.{ext}` | per-layer | Fetch a tile (ZXY coordinate order). |

Both endpoints serve raster (`.png`) and vector (`.mvt`) tiles depending on the layer's `sourceType`. The extension in the URL is accepted but not validated — the `Content-Type` is set by the handler from the tile's magic bytes.

Responses:

- `Access-Control-Allow-Origin: *` on every tile response.
- `Cache-Control` reflects the layer: `max-age=<tileExpirationMinutes>` (or `defaultCacheMaxAgeSeconds` when unset), `immutable` for local/vector tiles, and `public`/`private` matching the layer's ACL.
- `401` for anonymous requests against a private layer; `403` when an authenticated principal lacks access.
- `404` (empty body) for a coordinate outside the valid range for its zoom, above the layer's `maxZoom`, or a tile the source does not have (upstream `404` or empty body, a disk-only layer, offline and not cached). PMTiles layers answer `204` for a tile the archive does not have.
- `502` when the source failed (HTTP error, timeout). `503` when the source's circuit breaker is open or it asked us to back off. A stale disk tile, if there is one, is served instead of either.

### Layer management

| Method | Path | Auth | Description |
|--------|------|------|-------------|
| `GET` | `/layers` | none (filtered) | List configured layers. The response contains only layers the caller can read. |
| `POST` | `/layers` | admin | Add a new layer (JSON body matching the `Layer` schema). 409 on duplicate id; 400 on an invalid id or missing `urlTemplate`. |
| `PUT` | `/layers/{id}` | admin | Replace an existing layer. 404 if missing. |
| `DELETE` | `/layers/{id}` | admin | Remove a layer and delete its cached tiles from disk. |
| `DELETE` | `/layers/{id}/tiles` | admin | Purge cached tiles, keeping the layer: all, or `?bbox=west,south,east,north&minZoom=&maxZoom=`. `202` with a job; see [Cache lifecycle](#cache-lifecycle). |
| `GET` | `/layers/{id}/tiles/purges[/{jobId}]` | admin | Purge jobs of the layer (kept for an hour after they finish). |
| `POST` | `/layers/geotiff` | admin | Multipart upload (`name`, `file`, optional `id`, `allowedUsers`, `allowedGroups`, `elevation`, `encoding`). Registers the GeoTIFF as a `LOCAL` layer. `id` is the layer id (letters, digits, `.`, `-`, `_`) and `name` its display name (any text, up to 200 characters); without `id`, `name` is both and must be a valid id. `elevation=auto` (default) detects elevation data: one band of heights (float or Int16 values within −12,000..9,000 m, not a −1..1 index), or a vertical CRS, a length unit, or a DEM word in the band description or file name. DEMs are tiled as terrain-RGB (`encoding`: `terrarium` default, or `mapbox`), imagery with `gdal2tiles.py`. `true`/`false` force the choice. The `X-GeoTIFF-Detected` response header says which was used and why, e.g. `elevation; single-band Float32, ~788 to 1501`. |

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

A preload is a first-class entity with its own ACL.

For larger areas use a protomaps vector layer. If the area is too large (too many tiles) it's likely the raster tile source will start blocking your requests.

| Method | Path | Auth | Description |
|--------|------|------|-------------|
| `GET` | `/preloads` | none (filtered) | List persisted preloads visible to the caller. |
| `GET` | `/preloads/{id}` | none (filtered) | Status of a single preload (see below). 404 if it does not exist *or* the caller cannot view it. |
| `POST` | `/preloads` | admin | Create a preload (see body below). 400 for invalid input (e.g. a `PMTILES` layer with no `urlTemplate`, or an out-of-range bounding box / zoom). |
| `DELETE` | `/preloads/{id}` | admin | Remove a preload record (does not delete cached tiles). |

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

- `status` — `PENDING` → `RUNNING` → `DONE` / `FAILED`. `errorMessage` is set on `FAILED`, and on a `PENDING` preload whose PMTiles extracts wait for another one (`Waiting for another PMTiles download.`).
- `progress` — raster tile counts, live while the job runs and frozen at its final values afterward. A tile whose fetch errors is counted in `failedTiles` and is *not* retried, so it still counts toward `percentComplete`. `progress` is `null` for vector-only preloads (a `pmtiles extract` reports no intermediate progress) and for preloads created before this field existed.
- A job mixing raster and `PMTILES` layers reaches `DONE` only once the raster tiles and *every* extract are finished, and `FAILED` if any of them fails. Its `progress` covers the raster tiles only, so it can read 100% while an extract is still running — `status` is the authoritative signal.
- Counts are held in memory while a job runs and persisted to `preloads.json` every `layerSyncSeconds` and when it finishes, so polling does not rewrite the file per tile, and another instance on the same directory reports counts at most one interval old. Nothing resumes a preload when the instance running it stops, so a job still `PENDING`/`RUNNING` whose instance is gone is marked `FAILED` (see [Several instances on one directory](#several-instances-on-one-directory)).
- The list endpoint returns the same fields for every visible preload.

If `layers` includes a `PMTILES` layer, the proxy runs `pmtiles extract` against that layer's `urlTemplate` to materialize a PMTiles bundle covering the bounding box (capped at `maxZoom`) and writes it under `{baseTileDirectory}/{layerId}/`.

- One extract per PMTiles source: a preload over several `PMTILES` layers, or over a `STYLE` layer with several PMTiles sources, extracts each of them. `sizeBytes` is their total.
- Extracts run one at a time and are queued, never refused: a preload whose extracts wait behind another download stays `PENDING` until its turn; init downloads (`initZoom`) use the same queue. Deleting a preload drops its waiting extracts and kills a running one.
- The queue is per instance. Two instances on one directory can each run an extract at the same time; they write different files.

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
  "maxZoom": 14,
  "format": "zip"
}
```

`boundingBox`, `minZoom`, `maxZoom` and `format` are all optional. `layers` must be specified. When `boundingBox` is omitted every cached tile under each layer directory is included. `minZoom`/`maxZoom` further restrict the zoom range (clamped by each layer's `maxZoom`). Tiles not present on disk are silently skipped.

`PMTILES` layers are included like any other layer. Without a `boundingBox`, all `.pmtiles` bundles and individually cached `.pbf` tiles in `{baseTileDirectory}/{id}/` are included. With a `boundingBox`, `pmtiles extract` is run on each bundle to produce a cropped copy (skipped with a warning if the CLI is unavailable or fails), and individual `.pbf` tiles are filtered to the bbox.

`format` picks the package:

| `format` | Download | Use |
|----------|----------|-----|
| `zip` (default) | `tile-export-<ts>.zip` in this cache's own layout (below) | Importing into another xyz-tile-cache (`POST /import`). |
| `mbtiles` | One layer: `<layer>-<ts>.mbtiles`. Several: a zip of `<layer>.mbtiles` files. | QGIS, QField, ATAK, OsmAnd, mobile SDKs. MBTiles 1.3: TMS rows, `metadata` with `name`, `format`, `bounds`, `center`, `minzoom`, `maxzoom`, `attribution`, and `json` (`vector_layers`) for vector tiles. |
| `pmtiles` | One layer: `<layer>-<ts>.pmtiles`. Several: a zip of `<layer>.pmtiles` files. | MapLibre / OpenLayers / Leaflet via the `pmtiles` library, static hosting. PMTiles v3, clustered, identical tiles (ocean, empty land) stored once. |

For `mbtiles` and `pmtiles`, each layer's cached `{z}/{x}/{y}` tiles in the bbox and zoom range go into one file; a `PMTILES` layer's archives are read tile by tile and merged with its cached tiles. Vector tiles are stored gzipped (as both formats expect), whether or not the source gzipped them. An elevation layer's `encoding` is written to the metadata, so uploading the `.pmtiles` again (`POST /layers/pmtiles`, or Manage Layers → PMTiles upload) creates an elevation layer. `STYLE` layers are drawn on demand from several sources and can only be exported as `zip` (`400` otherwise). Both formats are imported with the PMTiles upload (MBTiles is converted on upload).

`POST /export` returns 202 Accepted immediately with a job-status object:

```json
{ "id": "a1b2c3d4-...", "status": "PENDING", "filename": "tile-export-20260101-120000.zip", "error": null }
```

`status` cycles through `PENDING → RUNNING → DONE` (or `FAILED`). Poll `GET /exports/{id}` until `status` is `DONE`, then fetch the file from `GET /exports/{id}/download`. The download response is `Content-Type: application/zip` (`application/vnd.sqlite3` for a single `.mbtiles`, `application/vnd.pmtiles` for a single `.pmtiles`); the job entry is deleted after a successful download. Jobs are recorded in `{baseTileDirectory}/exports.json`, so with several instances the status and the download can be asked of any of them; an export is removed when the instance that ran it stops.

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

### Elevation API (OpenTopoData-compatible)

Point and path elevations from any [elevation layer](#elevation-dem-layers), following the [OpenTopoData API](https://www.opentopodata.org/api/) — existing OpenTopoData clients work by pointing them at this host. Datasets are layer ids, and per-layer ACLs apply.

| Method | Path | Auth | Description |
|--------|------|------|-------------|
| `GET`, `POST` | `/v1/{datasets}` | per-layer | Elevations at `locations`. `POST` takes the same fields as a JSON body or form data. |
| `GET` | `/datasets` | none (filtered) | The elevation layers the caller can read (see below). `?location=lat,lng` keeps only those with data at that point. |
| `GET` | `/health` | none | `{"status": "OK"}`. |

`/datasets` returns OpenTopoData's fields (`name`, the id to query with, and `child_datasets`, always empty) plus this cache's own:

```json
{"results": [
   {"name": "terrain", "child_datasets": [], "display_name": "Terrain (AWS Terrain Tiles)",
    "encoding": "terrarium", "max_zoom": 15, "resolution": 4.78,
    "source_resolution": {"min": 3, "max": 90}}],
 "status": "OK"}
```

- **`display_name`** — the layer's name.
- **`encoding`** — `terrarium` or `mapbox`.
- **`max_zoom`** — the zoom heights are read at.
- **`resolution`** — metres per pixel at `max_zoom` on the equator; pixels are smaller by cos(latitude) elsewhere (e.g. ×0.69 at 46°N). It is the resolution of the cached grid, from the tile size seen in decoded tiles (else the layer's TileJSON `tileSize`, else 256 px). The survey behind the tiles can be coarser: AWS Terrain Tiles report 4.78 m but are 10–30 m data in most places.
- **With `?location=lat,lng`** — only the datasets that have an elevation at that point are listed (an uploaded DEM covering somewhere else, or with NoData there, is left out), and two fields change meaning:
  - **`resolution`** is the pixel size *at that point*: corrected for latitude, for the zoom that actually answered there.
  - **`zoom`** is added: that zoom. It is below `max_zoom` where the source has no finer tile, for example a sparse PMTiles archive.

  This costs one tile read per dataset, cached like any other, so it also works offline from cached tiles.

  ```bash
  curl 'http://localhost:8383/datasets?location=46.7055,-121.7576'
  ```
- **`source_resolution`** — `{min, max}` metres of the data behind the tiles: equal for uniform data, a range for mosaics (the bundled `terrain` layer is 3–90 m). Left out when unknown. It comes from the layer's `sourceResolution` setting; a DEM upload records its own native resolution automatically.

Parameters:

- **`locations`** (required) — `lat,lng|lat,lng|…`, or a [Google encoded polyline](https://developers.google.com/maps/documentation/utilities/polylinealgorithm). In JSON bodies also an array of `[lat, lng]` pairs or `{"lat": …, "lng": …}` objects.
- **`samples`** — return this many points evenly spaced along the path through `locations` (a profile).
- **`interpolation`** — `nearest`, `bilinear` (default) or `cubic`.
- **`nodata_value`** — what to return where no dataset has data: `null` (default), `nan`, or an integer such as `-9999`.
- **`format`** — `json` (default) or `geojson` (a FeatureCollection of points with `[lng, lat, elevation]`).
- **Several datasets** — `/v1/my-lidar,terrain` answers each point from the first dataset that has data there.

```bash
curl 'http://localhost:8383/v1/terrain?locations=46.8523,-121.7603|36.0544,-112.14'
```

```json
{"results": [
   {"dataset": "terrain", "elevation": 4386.81, "location": {"lat": 46.8523, "lng": -121.7603}},
   {"dataset": "terrain", "elevation": 2098.73, "location": {"lat": 36.0544, "lng": -112.14}}],
 "status": "OK"}
```

- **Accuracy** — heights are read from the layer's cached tiles at its `maxZoom` (stepping down to coarser zooms where a tile is missing) and interpolated across tile edges. They are as precise as that data, not more; see [About the bundled AWS Terrain Tiles](#about-the-bundled-aws-terrain-tiles).
- **Errors** — `400` with `{"status": "INVALID_REQUEST", "error": "…"}` for a bad parameter, more than `xyz.elevation.maxLocations` points, or a dataset that is unknown, not elevation data, or not readable by the caller (all three get the same answer, so private layer ids cannot be probed). `500` with `"status": "SERVER_ERROR"` when the elevation source is unreachable.
- **`POST /v1/…` needs no token** even though other `POST` endpoints do: it is a read, for location lists too long for a URL.

### Cesium terrain

Every elevation layer is also [quantized-mesh-1.0](https://github.com/CesiumGS/quantized-mesh) terrain for CesiumJS, built on demand from the cached elevation tiles:

| Method | Path | Auth | Description |
|--------|------|------|-------------|
| `GET` | `/layers/{id}/terrain/layer.json` | per-layer | Terrain description: Web Mercator tiling (`"projection": "EPSG:3857"`), TMS rows, zoom 0 to the layer's `maxZoom`. |
| `GET` | `/layers/{id}/terrain/{z}/{x}/{y}.terrain` | per-layer | One gzip-encoded terrain tile; vertex normals for lighting are included when the request's `Accept` header asks for `octvertexnormals`. |

Meshes are simplified to Cesium's error budget for each zoom, subdivided enough that the zoomed-out globe stays round. They are kept in memory only (`xyz.elevation.meshCacheBytes`): offline and in exports they are rebuilt from the cached elevation tiles.

### Geocoding API (Nominatim-compatible)

Search by name or address, and find what is at a location, for the areas you keep offline. The API follows [Nominatim's](https://nominatim.org/release-docs/latest/api/Overview/): point an existing client (Leaflet Control Geocoder, OpenLayers geocoder, scripts) at `http://host:8383/nominatim/` instead of `https://nominatim.openstreetmap.org/`.

| Method | Path | Auth | Description |
|--------|------|------|-------------|
| `GET` | `/nominatim/search` | none (per area) | Free-form `q`, or structured `amenity`, `street`, `city`, `county`, `state`, `country`, `postalcode`. Options: `limit` (≤ `maxResults`, default 10), `viewbox` + `bounded`, `countrycodes`, `layer` (`address`, `poi`, `railway`, `natural`, `manmade`), `featureType` (`country`, `state`, `city`, `settlement`), `exclude_place_ids`, `dedupe`. |
| `GET` | `/nominatim/reverse` | none (per area) | `lat`, `lon`, `zoom` (3 = country … 10 = city … 16 = major streets, 18 = buildings, the default), `layer`. |
| `GET` | `/nominatim/lookup` | none (per area) | `osm_ids=N123,W456,R789`. |
| `GET` | `/nominatim/status` | none | `OK` (text), or `{"status": 0, "message": "OK", "data_updated": …}` with `format=json`; `status` 700 / HTTP 500 when the caller has no area to search. |

All three take `format` (`jsonv2`, the default, `json`, `geojson`, `geocodejson`; no `xml`), `addressdetails`, `extratags`, `namedetails`, `polygon_geojson` and `accept-language` (or the header) for `name:xx` names. Errors are Nominatim's `{"error": {"code": 400, "message": "…"}}`; a reverse lookup with no answer is `{"error": "Unable to geocode"}`.

```bash
curl 'http://localhost:8383/nominatim/search?q=Main+Street,+Springfield&addressdetails=1'
curl 'http://localhost:8383/nominatim/reverse?lat=50.0003&lon=10.001'
```

#### Geocoder areas

The data comes from **geocoder areas**, each a gazetteer (a Lucene index under `{baseTileDirectory}/_geocoder/{id}/`) with its own ACL (`allowedUsers` / `allowedGroups`, as for layers). Searches only see the areas the caller can read. Four sources; whichever is used, the data goes through the same pipeline (classification, addresses, countries, indexing), so results look alike:

- **`PBF_URL`** — an OSM extract (e.g. from [Geofabrik](https://download.geofabrik.de/)) downloaded by the server, read with GDAL's `ogr2ogr` (in the image), clipped to the area's `bbox`. Full quality: every named place, street, POI and house number, with address hierarchies from the administrative boundaries. Rebuilding downloads it again; offline, or when the download fails, the extract already on disk is used.
- **`PBF_UPLOAD`** — the same from an uploaded `.osm.pbf` (or `.osm`) file; without a `bbox` the area covers the whole extract.
- **`OVERPASS`** — OSM data for just the area, straight from the [Overpass API](https://wiki.openstreetmap.org/wiki/Overpass_API): one query per build for the named places, house numbers and boundaries (state level and below) in the `bbox`, read like an extract. Full quality and current to the minute, without downloading a whole country, for town- or county-sized areas (up to `xyz.geocoder.overpass.maxAreaKm2`, 2,500 km² by default). Overpass is a shared service: queries are spaced out, a busy or briefly failing server (429/502/503/504) is asked again after its `Retry-After`, and an answer that reports a runtime error (e.g. a timeout) fails the build instead of producing an empty area. Offline, or when the query fails, a rebuild reuses the last answer.
- **`VECTOR_TILES`** — names harvested from a vector layer's cached tiles (Protomaps or OpenMapTiles schema; other schemas keep any named feature): nothing to download, so it suits areas that were preloaded for offline use. Places, POIs, roads, water and peaks become searchable; addresses are built from the nearest place labels, streets and country outlines (no house numbers unless the tiles carry them, no OSM ids). Over a remote PMTiles layer (e.g. Protomaps) while online, creating the area first downloads its bbox as **one PMTiles extract** (a preload of that layer to the harvest zoom, listed under Downloads; the area shows `preloadId` and waits `PENDING`) and indexes it when the download is done, rather than fetching tiles one by one; the extract waits its turn if another PMTiles download is running. Otherwise tiles come through the layer's normal cache, so offline only cached ones are read; `vectorMaxZoom` (default: the layer's max zoom, at most 14) is the zoom read, capped by `xyz.geocoder.maxVectorTiles`.

Which to use: a country or state → `PBF_URL` (Geofabrik) with a `bbox`; a town or county with full detail → `OVERPASS`; an area already preloaded for offline maps → `VECTOR_TILES`; no network on the server → `PBF_UPLOAD`. In packages, any of them travels as a built index.

| Method | Path | Auth | Description |
|--------|------|------|-------------|
| `GET` | `/geocoder/sources` | none | The configured sources: `id`, `label`, `inputs` (`bbox`, `url`, `file`, `layer`), `rebuildable`, and the `layers` a `layer` input may name. The UI builds its form from this. |
| `POST` | `/geocoder/areas/preview` | admin | Validates a create body and says what creating it would do (`action`, `description`, `warnings`, or `error`); creates nothing. |
| `GET` | `/geocoder/areas` | none (filtered) | Areas the caller can read, with live `progress` while building. |
| `GET` | `/geocoder/areas/{id}` | none (filtered) | One area (404 if unknown *or* not readable). |
| `POST` | `/geocoder/areas` | admin | Create (body below). It starts building (after any download its source starts) unless `"build": false`; `PBF_UPLOAD` areas wait for their file. |
| `PUT` | `/geocoder/areas/{id}` | admin | Change name, ACL or source settings (fields left out are kept). New data needs a rebuild. |
| `POST` | `/geocoder/areas/{id}/build` | admin | Rebuild. 409 while one is running. |
| `POST` | `/geocoder/areas/{id}/upload` | admin | Multipart `file`: an `.osm.pbf` / `.osm` extract; starts a build. |
| `DELETE` | `/geocoder/areas/{id}` | admin | Stop any build; delete the area, its index and extract. |

```json
{"id": "philly", "name": "Philadelphia", "source": "PBF_URL",
 "pbfUrl": "https://download.geofabrik.de/north-america/us/pennsylvania-latest.osm.pbf",
 "bbox": {"west": -75.3, "south": 39.8, "east": -74.9, "north": 40.1},
 "allowedUsers": [], "allowedGroups": []}
```

`status` goes `PENDING` → `BUILDING` → `READY` / `FAILED`. Builds run one at a time in the background; a rebuild that fails keeps serving the previous index (and says so in `error`). An area keeps answering from its previous index while it is rebuilt.

- **World-wide startup download** — a vector layer with `initZoom` (e.g. `XYZ_PROTOMAPS_INIT_ZOOM=5`) is also indexed, as area `{layerId}-world` with the layer's ACL: countries, regions, cities and oceans, as many as the tiles carry at that zoom (zoom 5 has about 3,000 places: large cities, not towns). It is rebuilt when the download is newer, and recreated if deleted; `xyz.geocoder.indexInitDownloads: false` turns this off.
- **Countries in vector-tile areas** come from bundled country outlines ([Natural Earth](https://www.naturalearthdata.com/) 1:10m, public domain, simplified to about 1 km; places up to 25 km off a coast take the nearby country), named as the tiles' country label where its Wikidata id matches. A region label only names places in its own country.
- **With a preload** — after `POST /preloads`, send `POST /geocoder/areas` with `{"source": "VECTOR_TILES", "vectorLayerId": "protomaps", "preloadId": "<the preload's id>"}` (`vectorLayerId` must be one of the preload's layers). The area takes the name, bbox, zoom (at most 14) and ACL it does not set itself from the preload, waits `PENDING`, and is built once the preload is `DONE` (it fails if the preload fails or is deleted). The UI's preload dialog has a "Make place names searchable" box that does this. `POST /preloads` itself no longer accepts a `geocode` block (it is ignored); for an area from an OSM extract, create a `PBF_URL` area as usual.
- **In packages** — zip exports carry the built areas the exporter can read that lie inside the export's bounding box (all of them without one), as `_geocoder/{id}/area.json` plus the index; `"geocoderAreas": ["id", …]` in the export request picks them instead (`[]` for none). The UI's export dialog lists the built areas for the zip format, preselected by the same rule (an area reaching outside the box is unchecked and marked), and sends the checked ones; an area built from a vector layer is not listed but goes with that layer when it is exported. Importing installs an area unless the local one was built later, so a field instance gets search without GDAL or the source data.

#### Upstream fallback

With `xyz.geocoder.upstream.url` set (e.g. `https://nominatim.openstreetmap.org`), a query no local area answers is forwarded upstream and the answer passed through, marked `X-Geocoder-Source: upstream` (or `upstream-cache`). It follows the [Nominatim usage policy](https://operations.osmfoundation.org/policies/nominatim/):

- at most one request per `minIntervalMs` (default 1000) for the whole instance; a caller that would wait longer than `maxWaitMs` gets the local (empty) answer;
- an identifying User-Agent (`userAgent`, else `xyz.upstream.userAgent`, else the cache's default with `xyz.upstream.contact`);
- every answer cached on disk (`_geocoder/.upstream-cache/`): fresh for `cacheTtl` (30 days), and served whatever its age when offline or upstream fails;
- only signed-in callers use it, unless `anonymous: true`, so anonymous traffic cannot spend the instance's quota;
- only Nominatim's own parameters are forwarded (never `key` or other local ones).

The policy forbids bulk downloads and autocomplete, which is why offline areas come from extracts and tiles, and why the UI searches on Enter rather than on every keystroke.

#### Configuration

```yaml
xyz:
  geocoder:
    enabled: true                 # false drops /nominatim/* and /geocoder/areas
    defaultLimit: 10
    maxResults: 40
    ogr2ogrCommand: ogr2ogr
    osmconf: ""                   # GDAL OSM driver config; blank = the bundled one
    maxVectorTiles: 250000
    indexInitDownloads: true      # index a vector layer's world initZoom download as {layerId}-world
    licence: "Data © OpenStreetMap contributors, ODbL 1.0. https://osm.org/copyright"
    overpass:
      url: https://overpass-api.de/api/interpreter   # blank = no OVERPASS source
      maxAreaKm2: 2500
      timeoutSeconds: 180
      minIntervalMs: 5000
      userAgent: ""
    upstream:
      url: ""                     # blank = no fallback
      userAgent: ""
      minIntervalMs: 1000
      maxWaitMs: 3000
      timeoutSeconds: 10
      cacheTtl: 30d
      anonymous: false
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
    { "name": "osm", "tilesServedByInstance": 20000, "cachedTiles": 512004, "cachedBytes": 11238844416,
      "upstreamRequests": 9120, "upstreamThrottled": 0, "maxCacheBytes": 0 },
    { "name": "esri-satellite", "tilesServedByInstance": 25230, "cachedTiles": 300000, "cachedBytes": 8598607872,
      "upstreamRequests": 14002, "upstreamThrottled": 2, "maxCacheBytes": 10737418240 }
  ]
}
```

`cachedTiles` and `cachedBytes` come from the [cached-tile inventory](#cached-tile-inventory) and describe the shared tile directory, so unlike the serve counters they survive a restart. The top-level totals sum only the layers in the `layers` array, so a caller who cannot read a layer never sees its volume through the total either.

`upstreamRequests` and `upstreamThrottled` count this instance's requests to the layer's source and the responses that asked it to slow down. `maxCacheBytes` is the layer's disk quota (`0` = unlimited).

The serve counters are in-memory and reset on restart. With multiple instances behind a load balancer, query each one individually and aggregate client-side.

### Cache lifecycle

Without limits the disk cache only grows. Three controls keep it in check:

- **Purge** — `DELETE /layers/{id}/tiles` deletes a layer's cached tiles in the background and answers `202` with a job (`id`, `status` PENDING/RUNNING/DONE/FAILED, `deletedTiles`, `deletedBytes`). Narrow it with `bbox=west,south,east,north` (tiles intersecting it) and `minZoom`/`maxZoom`. The layer, its style files and PMTiles archives stay; the in-memory copies of purged tiles (tiles, decoded DEM grids, terrain meshes, rendered tiles) are dropped, so the next request fetches them again. LOCAL and PMTILES layers hold uploaded data with no source to refetch from and answer `400`. In the UI: **Manage Layers → Clear cache** (all, or the current map view).
- **Quotas** — `policy.maxCacheBytes` per layer (else `xyz.cache.defaultLayerMaxBytes`), and `xyz.cache.maxBytes` across all layers. Past a quota the least recently used tiles are deleted until usage is down to `lowWaterPercent` (default 90%) of it. Checked after each tile write (from the inventory counters, no disk walk), when a layer's policy changes, and every `checkSeconds`.
- **Free space** — with `xyz.cache.evictForFreeSpace: true`, falling below `xyz.minFreeDiskBytes` evicts tiles across all layers until there is 10% more than that free, instead of only refusing new writes.

"Least recently used" means served, not fetched: served tiles are remembered in memory and their files' access time is set every `accessFlushSeconds` (it works on `noatime` mounts too, and leaves the modification time that tile expiry reads alone). A tile's last use is the later of the two times. Eviction never lists a layer in memory: one pass builds a per-minute histogram of bytes by last use to find the cut-off, a second deletes what is older.

Never evicted: LOCAL layers, PMTiles archives, a STYLE layer's style, glyphs and sprites — only individually cached `{z}/{x}/{y}` tiles (for STYLE layers, those of their `sources/`). Prometheus counts deletions in `xyz_layer_evicted_tiles_total` and `xyz_layer_purged_tiles_total`; `/stats` shows each layer's quota as `maxCacheBytes`.

```yaml
xyz:
  cache:
    maxBytes: 214748364800        # 200 GiB for everything
    defaultLayerMaxBytes: 0       # no per-layer quota unless a layer sets one
    lowWaterPercent: 90
    evictForFreeSpace: true
  layers:
    - id: esri-satellite
      policy:
        maxCacheBytes: 53687091200  # 50 GiB
```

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

## 3D maps

### In the web UI

Pick an elevation layer in the toolbar's **Elevation** picker to see the height under the cursor, then press **3D**. The map switches to a 3D view of the same place: the current base layer draped over that layer's terrain. **Renderer** chooses the library:

- **MapLibre** — reads the terrain-RGB tiles through the layer's TileJSON, with hillshading.
- **Cesium** — reads the [Cesium terrain](#cesium-terrain) built by the cache, with lighting.

In 3D the height readout shows the API's answer next to the height the renderer drew there, which makes it easy to compare an uploaded DEM with the bundled terrain. Pressing **3D** again returns to the 2D map, north up, at the same place. The libraries are only downloaded the first time 3D is used.

### In your own client

The cache serves everything 3D clients need from one origin, with CORS enabled:

```js
// MapLibre GL JS: terrain from the layer's TileJSON. AWS Terrain Tiles are 256 px;
// MapLibre assumes 512 px unless told.
map.addSource('dem', { type: 'raster-dem', url: 'http://localhost:8383/layers/terrain/tilejson', tileSize: 256 });
map.setTerrain({ source: 'dem', exaggeration: 1.5 });
```

```js
// CesiumJS: no Cesium ion token needed.
const terrainProvider = await Cesium.CesiumTerrainProvider.fromUrl(
  'http://localhost:8383/layers/terrain/terrain/', { requestVertexNormals: true });
```

deck.gl's `TerrainLayer` and three.js work from the same tiles: `elevationData: 'http://localhost:8383/tilesZXY/terrain/{z}/{x}/{y}.png'` with the terrarium `elevationDecoder` (`rScaler: 256, gScaler: 1, bScaler: 1/256, offset: -32768`).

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
- **jwt mode** — a JWT holding the admin role, or a user listed in the layer's ACL; also the static `xyz.auth.adminToken` when one is set.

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
- `/actuator/prometheus` and any other actuator endpoint require the admin role, because the metrics carry per-layer identifiers and request volumes that would otherwise leak the names of private layers. Point your scraper at it with the admin token (token mode, or jwt mode with `xyz.auth.adminToken` set) or a service-account JWT holding the admin role, or expose management on a separate, non-public port with `management.server.port`.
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

### Content-Security-Policy

Every response carries a `Content-Security-Policy` header. It protects the UI, which keeps login tokens in `localStorage`, from injected scripts, including bugs in the vendored map libraries (OpenLayers, MapLibre, Cesium):

```
default-src 'self'; script-src 'self' 'wasm-unsafe-eval'; style-src 'self' 'unsafe-inline';
img-src 'self' data: blob:; font-src 'self' data:; connect-src 'self' <keycloak origin>;
worker-src 'self'; child-src 'self'; object-src 'none'; base-uri 'self'; form-action 'self';
frame-ancestors 'self'
```

- **Scripts and workers** come from this origin only. JavaScript `eval` is blocked. `'wasm-unsafe-eval'` only lets Cesium compile its WebAssembly terrain decoders.
- **`connect-src`** adds the origin of `KEYCLOAK_ISSUER_URI`, for the PKCE token exchange and token refresh. That URI must already be the one browsers use, because it has to match the token's `iss` claim.
- **Inline styles** are allowed, because Cesium injects them. Inline scripts and `onclick=` attributes are not.

Two settings adjust it:

```yaml
xyz:
  security:
    csp:
      enabled: true                                   # false = send no CSP header
      extra:                                          # sources appended per directive
        frame-ancestors: "https://portal.example.com" # a site that embeds the UI in an iframe
        script-src: "https://cdn.example.com"         # e.g. a script your proxy injects
```

- **Environment variables:** directive names ignore case, `-` and `_`, so `XYZ_SECURITY_CSP_EXTRA_FRAMEANCESTORS=https://portal.example.com` works. Unknown directives, and values containing `;` or `,`, stop startup rather than being ignored.

**Behind nginx or an API gateway:**
- `'self'` is the origin the browser sees. Serving the UI and API from the same public host, at the root or under a sub-path, needs no change.
- If the proxy adds its own `Content-Security-Policy`, browsers enforce both. The stricter one wins, and a generic policy usually breaks Cesium or login. Either don't add one for this service, or replace ours: `proxy_hide_header Content-Security-Policy;` plus your own `add_header`.
- Pages that embed the UI need `extra.frame-ancestors`. Scripts the proxy injects (SSO banners, analytics, Cloudflare Rocket Loader) need `extra.script-src`, or the injection turned off.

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

Browser tests of the web UI (Playwright, headless Chromium) run with `mvn verify -Pui -Ddocker.skip=true`; install Chromium once with `mvn test-compile exec:java -Dexec.classpathScope=test -Dexec.mainClass=com.microsoft.playwright.CLI -Dexec.args="install chromium"`.

`fmt-maven-plugin` runs in the `validate` phase and will fail the build if code is not formatted. Run `mvn fmt:format` to auto-format.

### Docker build

```bash
mvn clean package
docker build \
  --build-arg VERSION=$(mvn help:evaluate -Dexpression=project.version -q -DforceStdout) \
  -t xyz-tile-cache:latest .
```

The image bundles `gdal-tools` (for GeoTIFF tiling) and the `pmtiles` CLI (for vector preloads). No PMTiles data is baked in at build time — set `initZoom > 0` on a `PMTILES` layer to trigger a world download on first startup, or export tiles from a connected instance and drop the zip into `xyz.importDirectory`.

### UI libraries

The web UI uses OpenLayers (2D), MapLibre GL JS and CesiumJS (3D). They are vendored into `src/main/resources/static`, not fetched from a CDN, so the UI works offline. Their versions are pinned in `ui-vendor/package.json` and its lockfile. To change one, edit `package.json`, then run:

```bash
cd ui-vendor && npm install --ignore-scripts && cd ..   # update the lockfile
scripts/vendor-ui.sh                                    # copy the files and rewrite the manifest
```

`scripts/vendor-ui.sh` records the SHA-256 of every vendored file in `static/vendor/manifest.json`, and `UiVendorManifestTest` fails the build if the files, the manifest and `package.json` disagree — so a version bump (for instance a Dependabot PR) stays red until the script has been run on it. The script also applies one recorded patch to Cesium so it runs under the [Content-Security-Policy](#content-security-policy).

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

Set `xyz.offline: true` (or switch it at runtime with `PUT /config/offline` / the toolbar's Go Offline button) to prevent any outbound requests. The proxy will serve tiles from the local disk cache only and return 404 for anything not already cached; actions that need the network (importing or previewing a style) answer `409`. This is useful for field deployments or air-gapped environments where network access is unavailable. The web UI is served entirely from the application — no external CDN requests are made at runtime.

**Pre-populating the cache** before going offline:

1. **Preload API** — Run with `offline: false` and call `POST /preloads` (or configure `xyz.boundingBoxes`) to fetch and cache tiles from upstream sources. Include a `PMTILES` layer in the preload's `layers` set to also download a PMTiles bundle for the area, or set `initZoom > 0` on a PMTiles layer to download a world-covering bundle at startup.

2. **Export then import** — Export a bounding box of tiles from a connected instance with `POST /export` (include any `PMTILES` layers to export their cached tiles and bundles), then import the resulting zip on the offline target with `POST /import` (or place the zip in `xyz.importDirectory` for automatic ingestion on the next startup).

The two approaches can be combined: preload raster tiles via the API and transfer a separate export zip for layers that require fine-grained bounding-box control.

## CI/CD

GitHub Actions workflows live in `.github/workflows/`:

- **`ci.yml`** — Runs `clean verify` on every push to `main` and on all PRs targeting `main`.
- **`scan.yml`** — Daily Trivy scan of the Docker image and of the UI libraries' lockfile (`ui-vendor/`), reported to the GitHub Security tab; HIGH/CRITICAL image findings start an automated fix attempt.
- **Dependabot** (`.github/dependabot.yml`) — weekly update PRs for the UI libraries in `ui-vendor/` (see [UI libraries](#ui-libraries)).
- **`release.yml`** — Manual `workflow_dispatch` trigger. Sets the requested version in `pom.xml`, builds, tests, pushes a Docker image to Docker Hub (tagged with the version and `latest`), commits and tags the release, then bumps `pom.xml` to the next patch SNAPSHOT and pushes everything back to `main`.

Required secrets for the release workflow: `DOCKER_USERNAME`, `DOCKER_TOKEN`.
