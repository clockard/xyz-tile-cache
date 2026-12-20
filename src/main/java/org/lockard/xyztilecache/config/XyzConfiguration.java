package org.lockard.xyztilecache.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.lockard.xyztilecache.model.BoundingBox;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("xyz")
public class XyzConfiguration {

  private String baseTileDirectory;

  private String importDirectory = "/app/imports";

  private long minFreeDiskBytes = 1_073_741_824L; // 1 GB default

  private long maxImportBytes = 10_737_418_240L; // 10 GiB cap on decompressed import size

  private boolean offline = false;

  private int tileTimeoutSeconds = 1;

  private int layerSyncSeconds = 10;

  private int exportRetentionMinutes = 60;

  private int exportSweepSeconds = 300;

  private int defaultCacheMaxAgeSeconds = 86_400;

  private long tileCacheBytes = 256L * 1024 * 1024;

  private int preloadConcurrency = 4;

  /** The {@code pmtiles} CLI, which extracts areas of PMTiles archives. */
  private String pmtilesCommand = "pmtiles";

  /** How often the tile inventory is written to disk, when anything changed. */
  private int inventoryFlushSeconds = 30;

  /** Force an inventory flush once this many tiles have been reported since the last one. */
  private long inventoryFlushTiles = 10_000L;

  private boolean uiEnabled = true;

  private String adminRole = "admin";

  private final Auth auth = new Auth();

  private final Security security = new Security();

  private final Render render = new Render();

  private final Styles styles = new Styles();

  private final Elevation elevation = new Elevation();

  private final Upstream upstream = new Upstream();

  private final Geocoder geocoder = new Geocoder();

  private final CacheSettings cache = new CacheSettings();

  /**
   * {@code xyz.layers}: layers to seed layers.json with on first start, in its own format (see
   * {@link LayerConfig}).
   */
  private List<Map<String, Object>> layers = new ArrayList<>();

  private List<BoundingBox> boundingBoxes = new ArrayList<>();

  public String getBaseTileDirectory() {
    return baseTileDirectory;
  }

  public void setBaseTileDirectory(String baseTileDirectory) {
    this.baseTileDirectory = baseTileDirectory;
  }

  public String getImportDirectory() {
    return importDirectory;
  }

  public void setImportDirectory(String importDirectory) {
    this.importDirectory = importDirectory;
  }

  public String getPmtilesCommand() {
    return pmtilesCommand;
  }

  public void setPmtilesCommand(String pmtilesCommand) {
    this.pmtilesCommand = pmtilesCommand;
  }

  public long getMinFreeDiskBytes() {
    return minFreeDiskBytes;
  }

  public void setMinFreeDiskBytes(long minFreeDiskBytes) {
    this.minFreeDiskBytes = minFreeDiskBytes;
  }

  public long getMaxImportBytes() {
    return maxImportBytes;
  }

  public void setMaxImportBytes(long maxImportBytes) {
    this.maxImportBytes = maxImportBytes;
  }

  public int getLayerSyncSeconds() {
    return layerSyncSeconds;
  }

  public void setLayerSyncSeconds(int layerSyncSeconds) {
    this.layerSyncSeconds = layerSyncSeconds;
  }

  public int getExportRetentionMinutes() {
    return exportRetentionMinutes;
  }

  public void setExportRetentionMinutes(int exportRetentionMinutes) {
    this.exportRetentionMinutes = exportRetentionMinutes;
  }

  public int getExportSweepSeconds() {
    return exportSweepSeconds;
  }

  public void setExportSweepSeconds(int exportSweepSeconds) {
    this.exportSweepSeconds = exportSweepSeconds;
  }

  public int getDefaultCacheMaxAgeSeconds() {
    return defaultCacheMaxAgeSeconds;
  }

  public void setDefaultCacheMaxAgeSeconds(int defaultCacheMaxAgeSeconds) {
    this.defaultCacheMaxAgeSeconds = defaultCacheMaxAgeSeconds;
  }

  public long getTileCacheBytes() {
    return tileCacheBytes;
  }

  public void setTileCacheBytes(long tileCacheBytes) {
    this.tileCacheBytes = tileCacheBytes;
  }

  public int getInventoryFlushSeconds() {
    return inventoryFlushSeconds;
  }

  public void setInventoryFlushSeconds(int inventoryFlushSeconds) {
    this.inventoryFlushSeconds = inventoryFlushSeconds;
  }

  public long getInventoryFlushTiles() {
    return inventoryFlushTiles;
  }

  public void setInventoryFlushTiles(long inventoryFlushTiles) {
    this.inventoryFlushTiles = inventoryFlushTiles;
  }

  public int getPreloadConcurrency() {
    return preloadConcurrency;
  }

  public void setPreloadConcurrency(int preloadConcurrency) {
    this.preloadConcurrency = preloadConcurrency;
  }

  public boolean isUiEnabled() {
    return uiEnabled;
  }

  public void setUiEnabled(boolean uiEnabled) {
    this.uiEnabled = uiEnabled;
  }

  public String getAdminRole() {
    return adminRole;
  }

  public void setAdminRole(String adminRole) {
    this.adminRole = adminRole;
  }

  public List<Map<String, Object>> getLayers() {
    return layers;
  }

  public void setLayers(List<Map<String, Object>> layers) {
    this.layers = layers;
  }

  public List<BoundingBox> getBoundingBoxes() {
    return boundingBoxes;
  }

  public void setBoundingBoxes(List<BoundingBox> boundingBoxes) {
    this.boundingBoxes = boundingBoxes;
  }

  public boolean isOffline() {
    return offline;
  }

  public void setOffline(boolean offline) {
    this.offline = offline;
  }

  public int getTileTimeoutSeconds() {
    return tileTimeoutSeconds;
  }

  public void setTileTimeoutSeconds(int tileTimeoutSeconds) {
    this.tileTimeoutSeconds = tileTimeoutSeconds;
  }

  public Security getSecurity() {
    return security;
  }

  /** HTTP security headers. */
  public static class Security {
    private final Csp csp = new Csp();

    public Csp getCsp() {
      return csp;
    }
  }

  /**
   * Content-Security-Policy sent with every response (see {@code
   * SecurityConfig.contentSecurityPolicy}). Behind a reverse proxy that sets its own policy, or
   * when the UI is embedded in another site, adjust it here.
   */
  public static class Csp {
    /** Send the header at all. */
    private boolean enabled = true;

    /**
     * Extra sources per directive, appended to the built-in ones, e.g. {@code frame-ancestors:
     * "https://portal.example.com"}. Keys are directive names; case, '-' and '_' are ignored, so
     * {@code XYZ_SECURITY_CSP_EXTRA_FRAMEANCESTORS} works. Values are space-separated sources.
     */
    private Map<String, String> extra = new java.util.LinkedHashMap<>();

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    public Map<String, String> getExtra() {
      return extra;
    }

    public void setExtra(Map<String, String> extra) {
      this.extra = extra == null ? new java.util.LinkedHashMap<>() : extra;
    }
  }

  public Auth getAuth() {
    return auth;
  }

  public Render getRender() {
    return render;
  }

  public Styles getStyles() {
    return styles;
  }

  public Elevation getElevation() {
    return elevation;
  }

  public Geocoder getGeocoder() {
    return geocoder;
  }

  public Upstream getUpstream() {
    return upstream;
  }

  public CacheSettings getCache() {
    return cache;
  }

  /**
   * Disk cache lifecycle: quotas and least-recently-used eviction. LOCAL layers (uploaded data) and
   * PMTiles archives are never evicted; only individually cached tiles are.
   */
  public static class CacheSettings {
    /** Cap on all cached tiles together, in bytes; 0 = unlimited. */
    private long maxBytes = 0;

    /** Quota for a layer whose policy sets no {@code maxCacheBytes}; 0 = unlimited. */
    private long defaultLayerMaxBytes = 0;

    /** Eviction stops once usage is down to this share of the quota (hysteresis). */
    private int lowWaterPercent = 90;

    /**
     * Below {@code xyz.minFreeDiskBytes} free, evict cached tiles instead of only refusing to write
     * new ones.
     */
    private boolean evictForFreeSpace = false;

    /** How often quotas and free space are checked in the background, in seconds. */
    private int checkSeconds = 300;

    /**
     * How often the access times of served tiles are written to disk, in seconds. Eviction is least
     * recently <em>used</em> because of these, not least recently fetched.
     */
    private int accessFlushSeconds = 60;

    public long getMaxBytes() {
      return maxBytes;
    }

    public void setMaxBytes(long maxBytes) {
      this.maxBytes = maxBytes;
    }

    public long getDefaultLayerMaxBytes() {
      return defaultLayerMaxBytes;
    }

    public void setDefaultLayerMaxBytes(long defaultLayerMaxBytes) {
      this.defaultLayerMaxBytes = defaultLayerMaxBytes;
    }

    public int getLowWaterPercent() {
      return lowWaterPercent;
    }

    public void setLowWaterPercent(int lowWaterPercent) {
      this.lowWaterPercent = lowWaterPercent;
    }

    public boolean isEvictForFreeSpace() {
      return evictForFreeSpace;
    }

    public void setEvictForFreeSpace(boolean evictForFreeSpace) {
      this.evictForFreeSpace = evictForFreeSpace;
    }

    public int getCheckSeconds() {
      return checkSeconds;
    }

    public void setCheckSeconds(int checkSeconds) {
      this.checkSeconds = checkSeconds;
    }

    public int getAccessFlushSeconds() {
      return accessFlushSeconds;
    }

    public void setAccessFlushSeconds(int accessFlushSeconds) {
      this.accessFlushSeconds = accessFlushSeconds;
    }
  }

  /**
   * How the cache behaves towards the tile sources it fetches from: how it identifies itself and
   * how fast it may ask. Per-layer limits are in each layer's {@code policy}.
   */
  public static class Upstream {
    /**
     * User-Agent sent with tile and style requests. Empty: {@code xyz-tile-cache/<version>}, plus
     * the contact when one is set. A layer's own {@code User-Agent} header wins.
     */
    private String userAgent = "";

    /**
     * How the operators of tile sources can reach you (an email address or URL), appended to the
     * default User-Agent. OpenStreetMap's tile usage policy asks for one.
     */
    private String contact = "";

    /**
     * Longest a map tile request waits for a rate-limited source before it is answered as
     * unavailable (stale tile if there is one). Preloads always wait.
     */
    private long maxWaitMillis = 5_000;

    /**
     * Requests per second per upstream host, for hosts several layers share, e.g. {@code
     * tile.openstreetmap.org: 2}. Keys are host names (lower case).
     */
    private Map<String, Double> hostLimits = new java.util.LinkedHashMap<>();

    /** Longest a 429/503 Retry-After may block a layer (longer values are capped). */
    private long maxRetryAfterSeconds = 3_600;

    public String getUserAgent() {
      return userAgent;
    }

    public void setUserAgent(String userAgent) {
      this.userAgent = userAgent == null ? "" : userAgent;
    }

    public String getContact() {
      return contact;
    }

    public void setContact(String contact) {
      this.contact = contact == null ? "" : contact;
    }

    public long getMaxWaitMillis() {
      return maxWaitMillis;
    }

    public void setMaxWaitMillis(long maxWaitMillis) {
      this.maxWaitMillis = maxWaitMillis;
    }

    public Map<String, Double> getHostLimits() {
      return hostLimits;
    }

    public void setHostLimits(Map<String, Double> hostLimits) {
      this.hostLimits = hostLimits == null ? new java.util.LinkedHashMap<>() : hostLimits;
    }

    public long getMaxRetryAfterSeconds() {
      return maxRetryAfterSeconds;
    }

    public void setMaxRetryAfterSeconds(long maxRetryAfterSeconds) {
      this.maxRetryAfterSeconds = maxRetryAfterSeconds;
    }
  }

  /**
   * Elevation (DEM) settings. Any XYZ, LOCAL or PMTILES layer with an {@code encoding} is a DEM
   * dataset for the OpenTopoData-style {@code /v1/{dataset}} API and the Cesium terrain endpoints.
   */
  public static class Elevation {
    /** Serve {@code /v1/**}, {@code /datasets}, {@code /health} and the terrain endpoints. */
    private boolean enabled = true;

    /** Most locations (after {@code samples} expansion) one request may ask for. */
    private int maxLocations = 100;

    /** In-memory cache of decoded DEM tiles (float grids), in bytes. */
    private long decodedCacheBytes = 64L * 1024 * 1024;

    /** In-memory cache of generated quantized-mesh terrain tiles, in bytes. */
    private long meshCacheBytes = 64L * 1024 * 1024;

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    public int getMaxLocations() {
      return maxLocations;
    }

    public void setMaxLocations(int maxLocations) {
      this.maxLocations = maxLocations;
    }

    public long getDecodedCacheBytes() {
      return decodedCacheBytes;
    }

    public void setDecodedCacheBytes(long decodedCacheBytes) {
      this.decodedCacheBytes = decodedCacheBytes;
    }

    public long getMeshCacheBytes() {
      return meshCacheBytes;
    }

    public void setMeshCacheBytes(long meshCacheBytes) {
      this.meshCacheBytes = meshCacheBytes;
    }
  }

  /**
   * Renderer sidecar (chiitiler) settings. STYLE layers are drawn on demand by the sidecar from a
   * MapLibre style whose sources point back at this cache; the rendered images are never stored.
   */
  public static class Render {
    /** Base URL of the renderer, e.g. {@code http://renderer:3000}. Blank disables rendering. */
    private String url = "";

    /**
     * Base URL the renderer uses to reach this cache, e.g. {@code http://xyz:8383}. Written into
     * the internal copy of each style. Blank falls back to the request's own base URL.
     */
    private String internalBaseUrl = "";

    /**
     * Read-only token the renderer presents (as a {@code renderToken} query parameter, since the
     * renderer cannot send headers) when it fetches style assets and source tiles. Blank: the
     * renderer is anonymous and can only read public layers.
     */
    private String serviceToken = "";

    /** In-memory cache for rendered tiles; 0 (default) renders every request. */
    private long memoryCacheBytes = 0L;

    /** {@code Cache-Control: max-age} sent to browsers for rendered tiles. */
    private int maxAgeSeconds = 300;

    /** Extra pixels rendered around each tile and cropped, so labels at tile edges are not cut. */
    private int margin = 0;

    /** Timeout for one render request to the sidecar. */
    private int timeoutSeconds = 30;

    /**
     * Where the Protomaps flavors' fonts are fetched from (then stored per layer): {@code
     * {url}/fonts/{fontstack}/{range}.pbf}. Their sprites are bundled in the jar.
     */
    private String protomapsAssetsUrl = "https://protomaps.github.io/basemaps-assets";

    public String getProtomapsAssetsUrl() {
      return protomapsAssetsUrl;
    }

    public void setProtomapsAssetsUrl(String protomapsAssetsUrl) {
      this.protomapsAssetsUrl = protomapsAssetsUrl;
    }

    public String getUrl() {
      return url;
    }

    public void setUrl(String url) {
      this.url = url;
    }

    public String getInternalBaseUrl() {
      return internalBaseUrl;
    }

    public void setInternalBaseUrl(String internalBaseUrl) {
      this.internalBaseUrl = internalBaseUrl;
    }

    public String getServiceToken() {
      return serviceToken;
    }

    public void setServiceToken(String serviceToken) {
      this.serviceToken = serviceToken;
    }

    public long getMemoryCacheBytes() {
      return memoryCacheBytes;
    }

    public void setMemoryCacheBytes(long memoryCacheBytes) {
      this.memoryCacheBytes = memoryCacheBytes;
    }

    public int getMaxAgeSeconds() {
      return maxAgeSeconds;
    }

    public void setMaxAgeSeconds(int maxAgeSeconds) {
      this.maxAgeSeconds = maxAgeSeconds;
    }

    public int getMargin() {
      return margin;
    }

    public void setMargin(int margin) {
      this.margin = margin;
    }

    public int getTimeoutSeconds() {
      return timeoutSeconds;
    }

    public void setTimeoutSeconds(int timeoutSeconds) {
      this.timeoutSeconds = timeoutSeconds;
    }
  }

  /** Settings for STYLE (MapLibre style) layers. */
  public static class Styles {
    /** Sources whose tile URLs point at these hosts are dropped on import. */
    private List<String> excludedSourceHosts = new ArrayList<>();

    /** Download every glyph range of the style's fonts at import (else fetched on first use). */
    private boolean prefetchGlyphs = true;

    /**
     * Import STYLE layers that have no stored style yet (e.g. defined in application.yml) after
     * startup. Skipped in offline mode.
     */
    private boolean importOnStartup = true;

    public List<String> getExcludedSourceHosts() {
      return excludedSourceHosts;
    }

    public void setExcludedSourceHosts(List<String> excludedSourceHosts) {
      this.excludedSourceHosts = excludedSourceHosts;
    }

    public boolean isPrefetchGlyphs() {
      return prefetchGlyphs;
    }

    public void setPrefetchGlyphs(boolean prefetchGlyphs) {
      this.prefetchGlyphs = prefetchGlyphs;
    }

    public boolean isImportOnStartup() {
      return importOnStartup;
    }

    public void setImportOnStartup(boolean importOnStartup) {
      this.importOnStartup = importOnStartup;
    }
  }

  public static class Auth {
    public enum Mode {
      JWT,
      TOKEN
    }

    private Mode mode = Mode.JWT;
    private String adminToken = "";
    private String clientId = "xyz-tile-cache";
    private final ApiTokens apiTokens = new ApiTokens();

    public ApiTokens getApiTokens() {
      return apiTokens;
    }

    public Mode getMode() {
      return mode;
    }

    public void setMode(Mode mode) {
      this.mode = mode;
    }

    public String getAdminToken() {
      return adminToken;
    }

    public void setAdminToken(String adminToken) {
      this.adminToken = adminToken;
    }

    /** A static admin token is configured: the only credential in token mode, extra in jwt mode. */
    public boolean hasAdminToken() {
      return adminToken != null && !adminToken.isBlank();
    }

    public String getClientId() {
      return clientId;
    }

    public void setClientId(String clientId) {
      this.clientId = clientId;
    }
  }

  /** Personal API tokens: each acts as the user who created it. */
  public static class ApiTokens {
    /** Accept and issue tokens at all. */
    private boolean enabled = true;

    /** Lifetime of a token created without one, in days; 0 = never expires. */
    private int defaultLifetimeDays = 90;

    /** Longest lifetime a user may ask for, in days; 0 = no limit (tokens may never expire). */
    private int maxLifetimeDays = 365;

    /** Most tokens one user may hold. */
    private int maxPerUser = 20;

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    public int getDefaultLifetimeDays() {
      return defaultLifetimeDays;
    }

    public void setDefaultLifetimeDays(int defaultLifetimeDays) {
      this.defaultLifetimeDays = defaultLifetimeDays;
    }

    public int getMaxLifetimeDays() {
      return maxLifetimeDays;
    }

    public void setMaxLifetimeDays(int maxLifetimeDays) {
      this.maxLifetimeDays = maxLifetimeDays;
    }

    public int getMaxPerUser() {
      return maxPerUser;
    }

    public void setMaxPerUser(int maxPerUser) {
      this.maxPerUser = maxPerUser;
    }
  }

  /**
   * Offline geocoder ({@code /nominatim/*}): gazetteers built per area from OSM extracts or cached
   * vector tiles, with an optional rate-limited fallback to an upstream Nominatim.
   */
  public static class Geocoder {
    /** Serve {@code /nominatim/*} and {@code /geocoder/areas}. */
    private boolean enabled = true;

    /** Results per search when the request gives no {@code limit}. */
    private int defaultLimit = 10;

    /** Most results one search may ask for (Nominatim's own cap is 40). */
    private int maxResults = 40;

    /** GDAL's {@code ogr2ogr}, which reads OSM PBF/XML extracts. */
    private String ogr2ogrCommand = "ogr2ogr";

    /** GDAL OSM driver configuration; blank = the bundled {@code geocoder/osmconf.ini}. */
    private String osmconf = "";

    /**
     * Make a vector layer's world-wide startup download ({@code initZoom}) searchable: an area
     * {@code {layerId}-world} is created and rebuilt whenever the download is newer.
     */
    private boolean indexInitDownloads = true;

    public boolean isIndexInitDownloads() {
      return indexInitDownloads;
    }

    public void setIndexInitDownloads(boolean indexInitDownloads) {
      this.indexInitDownloads = indexInitDownloads;
    }

    /** Most tiles one vector-tile harvest reads (at the harvest zoom). */
    private long maxVectorTiles = 250_000;

    /** Reported as {@code licence} in every answer. */
    private String licence =
        "Data \u00a9 OpenStreetMap contributors, ODbL 1.0. https://osm.org/copyright";

    private final GeocoderUpstream upstream = new GeocoderUpstream();

    private final Overpass overpass = new Overpass();

    public Overpass getOverpass() {
      return overpass;
    }

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    public int getDefaultLimit() {
      return defaultLimit;
    }

    public void setDefaultLimit(int defaultLimit) {
      this.defaultLimit = defaultLimit;
    }

    public int getMaxResults() {
      return maxResults;
    }

    public void setMaxResults(int maxResults) {
      this.maxResults = maxResults;
    }

    public String getOgr2ogrCommand() {
      return ogr2ogrCommand;
    }

    public void setOgr2ogrCommand(String ogr2ogrCommand) {
      this.ogr2ogrCommand = ogr2ogrCommand;
    }

    public String getOsmconf() {
      return osmconf;
    }

    public void setOsmconf(String osmconf) {
      this.osmconf = osmconf;
    }

    public long getMaxVectorTiles() {
      return maxVectorTiles;
    }

    public void setMaxVectorTiles(long maxVectorTiles) {
      this.maxVectorTiles = maxVectorTiles;
    }

    public String getLicence() {
      return licence;
    }

    public void setLicence(String licence) {
      this.licence = licence;
    }

    public GeocoderUpstream getUpstream() {
      return upstream;
    }
  }

  /**
   * Upstream Nominatim asked when the local gazetteers have no answer. Nominatim's usage policy
   * allows at most one request per second, a User-Agent that identifies the application, and
   * requires caching: answers are kept on disk and still served when offline.
   */
  public static class GeocoderUpstream {
    /** e.g. {@code https://nominatim.openstreetmap.org}; blank = no fallback. */
    private String url = "";

    /** blank = the cache's own User-Agent ({@code xyz.upstream.userAgent}). */
    private String userAgent = "";

    /** Spacing between upstream requests (whole instance). */
    private long minIntervalMs = 1000;

    /** A request that would wait longer than this for its turn gets the local answer. */
    private long maxWaitMs = 3000;

    private int timeoutSeconds = 10;

    /** How long a cached upstream answer is fresh; stale ones are still served when offline. */
    private java.time.Duration cacheTtl = java.time.Duration.ofDays(30);

    /** Let anonymous callers use the fallback (they share the instance's upstream quota). */
    private boolean anonymous = false;

    public String getUrl() {
      return url;
    }

    public void setUrl(String url) {
      this.url = url;
    }

    public String getUserAgent() {
      return userAgent;
    }

    public void setUserAgent(String userAgent) {
      this.userAgent = userAgent;
    }

    public long getMinIntervalMs() {
      return minIntervalMs;
    }

    public void setMinIntervalMs(long minIntervalMs) {
      this.minIntervalMs = minIntervalMs;
    }

    public long getMaxWaitMs() {
      return maxWaitMs;
    }

    public void setMaxWaitMs(long maxWaitMs) {
      this.maxWaitMs = maxWaitMs;
    }

    public int getTimeoutSeconds() {
      return timeoutSeconds;
    }

    public void setTimeoutSeconds(int timeoutSeconds) {
      this.timeoutSeconds = timeoutSeconds;
    }

    public java.time.Duration getCacheTtl() {
      return cacheTtl;
    }

    public void setCacheTtl(java.time.Duration cacheTtl) {
      this.cacheTtl = cacheTtl;
    }

    public boolean isAnonymous() {
      return anonymous;
    }

    public void setAnonymous(boolean anonymous) {
      this.anonymous = anonymous;
    }
  }

  /**
   * Overpass API, a geocoder source: one query per build for the named places, addresses and
   * boundaries in an area's bbox. Overpass is shared and has a fair-use policy, hence the area cap,
   * the spacing between queries and a User-Agent that identifies the instance.
   */
  public static class Overpass {
    /** blank = the source is off. */
    private String url = "https://overpass-api.de/api/interpreter";

    /** Largest area one query may cover; larger regions should use an extract (Geofabrik). */
    private double maxAreaKm2 = 2_500;

    /** Server-side time limit of a query (Overpass's {@code [timeout:]}). */
    private int timeoutSeconds = 180;

    /** Spacing between queries from this instance. */
    private long minIntervalMs = 5_000;

    /** blank = the cache's own User-Agent. */
    private String userAgent = "";

    public String getUrl() {
      return url;
    }

    public void setUrl(String url) {
      this.url = url;
    }

    public double getMaxAreaKm2() {
      return maxAreaKm2;
    }

    public void setMaxAreaKm2(double maxAreaKm2) {
      this.maxAreaKm2 = maxAreaKm2;
    }

    public int getTimeoutSeconds() {
      return timeoutSeconds;
    }

    public void setTimeoutSeconds(int timeoutSeconds) {
      this.timeoutSeconds = timeoutSeconds;
    }

    public long getMinIntervalMs() {
      return minIntervalMs;
    }

    public void setMinIntervalMs(long minIntervalMs) {
      this.minIntervalMs = minIntervalMs;
    }

    public String getUserAgent() {
      return userAgent;
    }

    public void setUserAgent(String userAgent) {
      this.userAgent = userAgent;
    }
  }
}
