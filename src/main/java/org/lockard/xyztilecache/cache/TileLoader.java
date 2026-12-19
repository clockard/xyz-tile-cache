package org.lockard.xyztilecache.cache;

import com.github.benmanes.caffeine.cache.CacheLoader;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.lockard.xyztilecache.cache.DiskTileReader.DiskTile;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.FetchedLayer;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.Tile;
import org.lockard.xyztilecache.model.TileFileLayer;
import org.lockard.xyztilecache.service.HttpFetcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The memory cache's only loader: a tile comes from disk, else from the layer's source (unless the
 * runtime offline flag is set), else an expired disk copy is served as stale when the source fails
 * or is blocked. No tile is {@link TileNotFoundException}; a failed source {@link
 * TileSourceException}, a blocked one {@link UpstreamUnavailableException}.
 */
@Component
public class TileLoader implements CacheLoader<Tile, CachedTile> {
  private static final Logger LOGGER = LoggerFactory.getLogger(TileLoader.class);

  static final String UPSTREAM_FETCH_TIMER = "xyz_upstream_fetch_seconds";
  static final String THROTTLED_COUNTER = "xyz_upstream_throttled_total";

  private final XyzConfiguration configuration;
  private final LayerRuntimeRegistry runtime;
  private final TileLayerResolver resolver;

  private final DiskTileReader disk;

  private final TileWriter tileWriter;

  private final HttpFetcher http;

  private final MeterRegistry meterRegistry;

  private final UpstreamThrottle throttle;

  private final ConcurrentMap<String, CountDownLatch> retryLatches = new ConcurrentHashMap<>();

  public TileLoader(
      final XyzConfiguration configuration,
      final TileWriter tileWriter,
      final LayerRuntimeRegistry runtime,
      final MeterRegistry meterRegistry,
      final TileLayerResolver resolver,
      final UpstreamThrottle throttle,
      final HttpFetcher http,
      final TileStorage storage) {
    this.http = http;
    this.configuration = configuration;
    this.throttle = throttle;
    this.runtime = runtime;
    this.resolver = resolver;
    disk = new DiskTileReader(configuration, storage);
    this.tileWriter = tileWriter;
    this.meterRegistry = meterRegistry;
  }

  @Override
  public CachedTile load(final Tile tile) throws InterruptedException, IOException {
    if (!(resolver.resolve(tile.layerId()).orElse(null) instanceof TileFileLayer layer)) {
      // PMTiles and STYLE layers are served by their own handlers.
      throw new TileNotFoundException(
          "Layer %s is not configured, or keeps no tile files.".formatted(tile.layerId()));
    }

    byte[] staleBytes = null;
    try {
      Optional<DiskTile> onDisk = disk.load(tile, layer);
      if (onDisk.isPresent() && !onDisk.get().expired()) {
        LOGGER.debug("Tile {} found in local file cache.", tile);
        return CachedTile.fresh(onDisk.get().data());
      }
      // Keep expired bytes around: if the source turns out to be unavailable, serving stale
      // beats answering 502/503 for a tile we actually have.
      staleBytes = onDisk.map(DiskTile::data).orElse(null);
    } catch (IOException e) {
      LOGGER.debug("Failed to read tile {} from the local file cache.", tile, e);
    }

    if (!(layer instanceof FetchedLayer fetched)) {
      throw new TileNotFoundException(
          "Tile %s is not on disk, and %s layers have no source to fetch it from."
              .formatted(tile, layer.sourceType()));
    }

    if (configuration.isOffline()) {
      throw new TileNotFoundException(
          "Offline mode is enabled; tile %s not in local cache.".formatted(tile));
    }

    String layerId = layer.effectiveId();
    LayerRuntimeState state = runtime.state(tile.layerId());
    final var requestStrategy = state.requestStrategy();
    if (requestStrategy == RequestStrategy.PROCEED) {
      return loadOnlineOrStale(tile, fetched, state, staleBytes);
    }
    if (requestStrategy == RequestStrategy.BLOCK) {
      return blockedOrStale(layerId, staleBytes);
    }

    // RETRY: one thread probes the source; concurrent callers wait on a latch and then re-read
    // the state so they get a clean PROCEED / BLOCK answer instead of a false "blocked".
    CountDownLatch ourLatch = new CountDownLatch(1);
    CountDownLatch existing = retryLatches.putIfAbsent(layerId, ourLatch);
    if (existing == null) {
      LOGGER.info("Retrying source for layer {}.", layerId);
      try {
        return loadOnlineOrStale(tile, fetched, state, staleBytes);
      } finally {
        retryLatches.remove(layerId);
        ourLatch.countDown();
      }
    }
    try {
      existing.await(configuration.getTileTimeoutSeconds() + 1L, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedException("Interrupted while waiting for retry of layer " + layerId);
    }
    RequestStrategy after = state.requestStrategy();
    if (after == RequestStrategy.PROCEED) {
      return loadOnlineOrStale(tile, fetched, state, staleBytes);
    }
    return blockedOrStale(layerId, staleBytes);
  }

  /**
   * Fetches from the source; if the fetch fails and expired disk bytes exist, answers them as
   * stale. A source that answers it has no tile ({@link TileNotFoundException}) does not resurrect
   * a stale copy.
   */
  private CachedTile loadOnlineOrStale(
      final Tile tile,
      final FetchedLayer layer,
      final LayerRuntimeState state,
      final byte[] staleBytes)
      throws InterruptedException, IOException {
    try {
      return CachedTile.fresh(loadTileOnline(tile, layer, state));
    } catch (IOException e) {
      if (staleBytes != null) {
        LOGGER.debug("Upstream failed for {}; serving stale disk tile.", tile);
        return CachedTile.stale(staleBytes);
      }
      throw e;
    }
  }

  private CachedTile blockedOrStale(final String layerId, final byte[] staleBytes)
      throws UpstreamUnavailableException {
    if (staleBytes != null) {
      return CachedTile.stale(staleBytes);
    }
    throw new UpstreamUnavailableException(
        "Source for layer %s is temporarily blocked.".formatted(layerId));
  }

  private byte[] loadTileOnline(
      final Tile tile, final FetchedLayer layer, final LayerRuntimeState state)
      throws InterruptedException, IOException {
    LOGGER.debug("Loading tile {} from an online source.", tile);
    final URI uri;
    try {
      uri = new URI(buildTileUrl(tile, layer));
    } catch (URISyntaxException e) {
      throw new TileSourceException("Invalid tile URL for %s.".formatted(tile), e);
    }
    final byte[] tileData;
    // Waiting for a rate-limit slot is not a source failure: it stays outside the breaker.
    try (UpstreamThrottle.Permit ignored = throttle.acquire(layer, uri)) {
      Timer.Sample sample = Timer.start(meterRegistry);
      state.incrementUpstreamRequests();
      try {
        tileData = getTileFromSource(tile, layer, uri);
      } catch (UpstreamThrottledException e) {
        state.sourceThrottled(e.retryAfter());
        sample.stop(upstreamTimer(layer.effectiveId(), "throttled"));
        meterRegistry.counter(THROTTLED_COUNTER, "layer", layer.effectiveId()).increment();
        LOGGER.warn(
            "Source for layer {} asked to back off for {} s (HTTP {}).",
            layer.effectiveId(),
            e.retryAfter().toSeconds(),
            e.status());
        throw e;
      } catch (TileNotFoundException e) {
        // The source answered; a missing tile is not a source failure.
        state.sourceSucceeded();
        sample.stop(upstreamTimer(layer.effectiveId(), "not_found"));
        throw e;
      } catch (InterruptedException e) {
        state.sourceFailed();
        sample.stop(upstreamTimer(layer.effectiveId(), "failure"));
        throw e;
      } catch (IOException e) {
        state.sourceFailed();
        sample.stop(upstreamTimer(layer.effectiveId(), "failure"));
        throw new TileSourceException(
            "Source for layer %s failed: %s".formatted(layer.effectiveId(), e.getMessage()), e);
      }

      if (tileData != null && tileData.length > 0) {
        state.sourceSucceeded();
        sample.stop(upstreamTimer(layer.effectiveId(), "success"));
        tileWriter.storeTile(tile, layer, tileData);
        return tileData;
      }
      // Empty body: the source answered but has no tile — also not a source failure.
      state.sourceSucceeded();
      sample.stop(upstreamTimer(layer.effectiveId(), "not_found"));
      throw new TileNotFoundException("Empty tile body for %s.".formatted(tile));
    }
  }

  private Timer upstreamTimer(String layerId, String outcome) {
    return Timer.builder(UPSTREAM_FETCH_TIMER)
        .description("Upstream tile-source HTTP fetch duration.")
        .tags(Tags.of(Tag.of("layer", layerId), Tag.of("outcome", outcome)))
        .publishPercentileHistogram()
        .register(meterRegistry);
  }

  private String buildTileUrl(Tile tile, FetchedLayer layer) {
    String timeStr = layer.doesUrlHaveTime() ? currentTimeString(layer.timeFormat()) : null;
    return layer.buildUrl(tile.z(), tile.x(), tile.y(), timeStr);
  }

  private static String currentTimeString(String pattern) {
    return java.time.Instant.ofEpochMilli(System.currentTimeMillis())
        .atZone(java.time.ZoneOffset.UTC)
        .format(java.time.format.DateTimeFormatter.ofPattern(pattern));
  }

  private byte[] getTileFromSource(Tile tile, Layer layer, URI uri)
      throws InterruptedException, IOException {
    LOGGER.debug("Tile url for {}: {}", tile, uri);
    // Identify the cache honestly (tile usage policies ask for it) unless the layer sets its own.
    final var layerHeaders = new java.util.TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
    layerHeaders.putAll(layer.headers());
    final var requestBuilder =
        http.request(uri, layerHeaders.remove("User-Agent"))
            .GET()
            .timeout(Duration.of(configuration.getTileTimeoutSeconds(), ChronoUnit.SECONDS));
    layerHeaders.forEach(requestBuilder::header);

    var response =
        http.client().send(requestBuilder.build(), HttpResponse.BodyHandlers.ofByteArray());
    int status = response.statusCode();
    if (status == 404) {
      throw new TileNotFoundException("Upstream returned HTTP 404 for tile " + tile);
    }
    var retryAfter = RetryAfter.parse(response.headers().firstValue("Retry-After").orElse(null));
    if (status == 429 || (status == 503 && retryAfter.isPresent())) {
      // A 429 without Retry-After still means "slow down": back off for a minute.
      java.time.Duration wait = retryAfter.orElse(java.time.Duration.ofMinutes(1));
      if (wait.compareTo(maxRetryAfter()) > 0) {
        wait = maxRetryAfter();
      }
      throw new UpstreamThrottledException(
          "Upstream returned HTTP " + status + " for tile " + tile, status, wait);
    }
    if (status < 200 || status >= 300) {
      throw new IOException("Upstream returned HTTP " + status + " for tile " + tile);
    }
    return response.body();
  }

  private java.time.Duration maxRetryAfter() {
    return java.time.Duration.ofSeconds(
        Math.max(1, configuration.getUpstream().getMaxRetryAfterSeconds()));
  }
}
