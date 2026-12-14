package org.lockard.xyztilecache.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.lockard.xyztilecache.model.BoundingBox;
import org.lockard.xyztilecache.model.Layer;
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

  private final CacheSettings cache = new CacheSettings();

  private final Sync sync = new Sync();

  private final Map<String, Layer> layers = new ConcurrentHashMap<>();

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

  public Map<String, Layer> getLayers() {
    return layers;
  }

  public void setLayers(List<LayerProperties> layers) {
    this.layers.clear();
    layers.forEach(
        p -> {
          Layer l = p.toLayer();
          this.layers.put(l.effectiveId(), l);
        });
  }

  /** Programmatic seeding path used by tests. Bypasses the {@link LayerProperties} shim. */
  public void installLayers(List<Layer> layers) {
    this.layers.clear();
    layers.forEach(l -> this.layers.put(l.effectiveId(), l));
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

  public Upstream getUpstream() {
    return upstream;
  }

  public CacheSettings getCache() {
    return cache;
  }

  public Sync getSync() {
    return sync;
  }

  /**
   * Instance-to-instance sync: this instance (a field node) pulls layers and changed tiles from
   * other instances (HQ) whenever there is a link. HQ needs nothing configured; it answers {@code
   * /sync/manifest} and {@code /sync/tiles} for any caller that can read the layers.
   */
  public static class Sync {
    private List<SyncSource> sources = new ArrayList<>();

    public List<SyncSource> getSources() {
      return sources;
    }

    public void setSources(List<SyncSource> sources) {
      this.sources = sources == null ? new ArrayList<>() : sources;
    }
  }

  /** One instance to pull from. */
  public static class SyncSource {
    /** Name used in {@code /sync/status} and {@code POST /sync/run?source=}. */
    private String name;

    /** Base URL of the other instance, e.g. {@code https://hq.example/tiles}. */
    private String url;

    /** A personal API token on that instance ({@code xyz_...}); empty = anonymous. */
    private String token = "";

    /** Layer ids to pull; empty = every layer the token can read there. */
    private List<String> layers = new ArrayList<>();

    /** Only tiles in this area; null = everywhere. */
    private BoundingBox boundingBox;

    private Integer minZoom;
    private Integer maxZoom;

    /** Spring cron expression, e.g. {@code "0 0 * * * *"} (hourly); empty = only on request. */
    private String schedule = "";

    /** Create layers that exist there but not here. */
    private boolean createLayers = true;

    /** Overwrite local layer definitions with theirs (same id) when they differ. */
    private boolean updateLayers = false;

    /** Tiles per {@code /sync/tiles} request. */
    private int batchSize = 200;

    /** Bandwidth cap in bytes per second; 0 = unlimited. */
    private long maxBytesPerSecond = 0;

    public String getName() {
      return name;
    }

    public void setName(String name) {
      this.name = name;
    }

    public String getUrl() {
      return url;
    }

    public void setUrl(String url) {
      this.url = url;
    }

    public String getToken() {
      return token;
    }

    public void setToken(String token) {
      this.token = token == null ? "" : token;
    }

    public List<String> getLayers() {
      return layers;
    }

    public void setLayers(List<String> layers) {
      this.layers = layers == null ? new ArrayList<>() : layers;
    }

    public BoundingBox getBoundingBox() {
      return boundingBox;
    }

    public void setBoundingBox(BoundingBox boundingBox) {
      this.boundingBox = boundingBox;
    }

    public Integer getMinZoom() {
      return minZoom;
    }

    public void setMinZoom(Integer minZoom) {
      this.minZoom = minZoom;
    }

    public Integer getMaxZoom() {
      return maxZoom;
    }

    public void setMaxZoom(Integer maxZoom) {
      this.maxZoom = maxZoom;
    }

    public String getSchedule() {
      return schedule;
    }

    public void setSchedule(String schedule) {
      this.schedule = schedule == null ? "" : schedule;
    }

    public boolean isCreateLayers() {
      return createLayers;
    }

    public void setCreateLayers(boolean createLayers) {
      this.createLayers = createLayers;
    }

    public boolean isUpdateLayers() {
      return updateLayers;
    }

    public void setUpdateLayers(boolean updateLayers) {
      this.updateLayers = updateLayers;
    }

    public int getBatchSize() {
      return batchSize;
    }

    public void setBatchSize(int batchSize) {
      this.batchSize = batchSize;
    }

    public long getMaxBytesPerSecond() {
      return maxBytesPerSecond;
    }

    public void setMaxBytesPerSecond(long maxBytesPerSecond) {
      this.maxBytesPerSecond = maxBytesPerSecond;
    }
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
}
