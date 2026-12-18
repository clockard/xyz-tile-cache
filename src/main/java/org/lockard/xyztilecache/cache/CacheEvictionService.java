package org.lockard.xyztilecache.cache;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.LayerChangedEvent;
import org.lockard.xyztilecache.store.LayerStore;
import org.lockard.xyztilecache.store.TileInventoryStore;
import org.lockard.xyztilecache.tools.FileOps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Keeps the disk cache within its quotas by deleting the least recently used tiles: per layer
 * ({@code policy.maxCacheBytes}, else {@code xyz.cache.defaultLayerMaxBytes}), over all layers
 * ({@code xyz.cache.maxBytes}), and optionally to keep {@code xyz.minFreeDiskBytes} free.
 *
 * <p>Eviction goes down to {@code lowWaterPercent} of the quota so it does not run again after
 * every write. It never loads a layer's file list into memory: a first pass builds a histogram of
 * bytes by last use (one bucket per minute), which gives the cut-off time; a second pass deletes
 * the tiles older than it. Only individually cached tiles are evicted (see {@link TileFiles}).
 */
@Service
public class CacheEvictionService {

  private static final Logger LOGGER = LoggerFactory.getLogger(CacheEvictionService.class);
  static final String EVICTED_COUNTER = "xyz_layer_evicted_tiles_total";
  private static final long BUCKET_MILLIS = 60_000;
  private static final String GLOBAL = "\u0000global";

  private final XyzConfiguration configuration;
  private final LayerStore layerStore;
  private final TileInventoryStore inventory;
  private final MeterRegistry meterRegistry;
  private final ExecutorService worker =
      Executors.newSingleThreadExecutor(Thread.ofVirtual().name("cache-eviction").factory());
  private final Set<String> queued = ConcurrentHashMap.newKeySet();

  public CacheEvictionService(
      XyzConfiguration configuration,
      LayerStore layerStore,
      TileInventoryStore inventory,
      MeterRegistry meterRegistry) {
    this.configuration = configuration;
    this.layerStore = layerStore;
    this.inventory = inventory;
    this.meterRegistry = meterRegistry;
  }

  @PreDestroy
  void shutdown() {
    worker.shutdownNow();
  }

  /** The disk quota of {@code layer} in bytes; 0 = unlimited (also for unevictable layers). */
  public long quotaFor(Layer layer) {
    if (!TileFiles.isEvictable(layer)) return 0;
    Long own = layer.effectivePolicy().maxCacheBytes();
    long quota = own != null ? own : configuration.getCache().getDefaultLayerMaxBytes();
    return Math.max(0, quota);
  }

  /**
   * Called after a tile of {@code ownerId} was written: queues an eviction when the layer or the
   * whole cache is now over its quota. Cheap (inventory counters only).
   */
  public void afterWrite(String ownerId) {
    Layer layer = layerStore.getLayers().get(ownerId);
    if (layer != null) {
      long quota = quotaFor(layer);
      if (quota > 0 && inventory.bytes(ownerId) > quota) {
        queue(ownerId);
      }
    }
    long max = configuration.getCache().getMaxBytes();
    if (max > 0 && inventory.totalBytes() > max) {
      queue(GLOBAL);
    }
  }

  /** A changed policy may have lowered the layer's quota: check it now, not at the next sweep. */
  @EventListener
  void onLayerChanged(LayerChangedEvent event) {
    if (event.kind() == LayerChangedEvent.Kind.UPDATED_METADATA) {
      afterWrite(event.layerName());
    }
  }

  /** Background safety net: catches quotas lowered at runtime and free space running out. */
  @Scheduled(
      initialDelayString = "${xyz.cache.checkSeconds:300}000",
      fixedDelayString = "${xyz.cache.checkSeconds:300}000")
  public void checkAll() {
    for (Layer layer : layerStore.getLayers().values()) {
      long quota = quotaFor(layer);
      if (quota > 0 && inventory.bytes(layer.effectiveId()) > quota) {
        queue(layer.effectiveId());
      }
    }
    long max = configuration.getCache().getMaxBytes();
    if ((max > 0 && inventory.totalBytes() > max) || freeSpaceShortfall() > 0) {
      queue(GLOBAL);
    }
  }

  private void queue(String key) {
    if (queued.add(key)) {
      worker.submit(
          () -> {
            queued.remove(key);
            try {
              if (key.equals(GLOBAL)) {
                evictGlobal();
              } else {
                evictLayer(key);
              }
            } catch (Exception e) {
              LOGGER.warn("Cache eviction for {} failed.", key.equals(GLOBAL) ? "*" : key, e);
            }
          });
    }
  }

  /** Brings one layer down to the low-water mark of its quota. Returns the bytes freed. */
  public long evictLayer(String layerId) throws IOException {
    Layer layer = layerStore.getLayers().get(layerId);
    if (layer == null) return 0;
    long quota = quotaFor(layer);
    if (quota <= 0) return 0;
    long excess = inventory.bytes(layerId) - lowWater(quota);
    if (inventory.bytes(layerId) <= quota || excess <= 0) return 0;
    LOGGER.info(
        "Layer {} uses {} bytes, over its quota of {}: evicting {} bytes.",
        layerId,
        inventory.bytes(layerId),
        quota,
        excess);
    return evict(List.of(layer), excess);
  }

  /** Brings the whole cache under {@code xyz.cache.maxBytes} and above the free-space floor. */
  public long evictGlobal() throws IOException {
    long needed = 0;
    long max = configuration.getCache().getMaxBytes();
    if (max > 0 && inventory.totalBytes() > max) {
      needed = inventory.totalBytes() - lowWater(max);
    }
    needed = Math.max(needed, freeSpaceShortfall());
    if (needed <= 0) return 0;
    List<Layer> layers =
        layerStore.getLayers().values().stream().filter(TileFiles::isEvictable).toList();
    LOGGER.info("Evicting {} bytes of least recently used tiles across all layers.", needed);
    return evict(layers, needed);
  }

  /**
   * Bytes to free so that free space is back above {@code minFreeDiskBytes} plus a 10% margin; 0
   * when that mode is off or there is room.
   */
  long freeSpaceShortfall() {
    if (!configuration.getCache().isEvictForFreeSpace()) return 0;
    long floor = configuration.getMinFreeDiskBytes();
    try {
      long free = FileOps.usableSpace(baseDir());
      if (free >= floor) return 0;
      return floor + floor / 10 - free;
    } catch (IOException e) {
      return 0;
    }
  }

  private long lowWater(long quota) {
    int pct = Math.clamp(configuration.getCache().getLowWaterPercent(), 1, 100);
    return quota / 100 * pct;
  }

  /**
   * Deletes the least recently used tiles of {@code layers} until {@code needed} bytes are gone.
   */
  private long evict(List<Layer> layers, long needed) throws IOException {
    // Pass 1: bytes per minute of last use, oldest first.
    TreeMap<Long, Long> histogram = new TreeMap<>();
    for (Layer layer : layers) {
      TileFiles.walk(
          layerDir(layer),
          f -> {
            histogram.merge(f.recencyMillis() / BUCKET_MILLIS, f.size(), Long::sum);
            return true;
          });
    }
    long cutoffBucket = Long.MIN_VALUE;
    long covered = 0;
    for (Map.Entry<Long, Long> e : histogram.entrySet()) {
      cutoffBucket = e.getKey();
      covered += e.getValue();
      if (covered >= needed) break;
    }
    if (cutoffBucket == Long.MIN_VALUE) return 0;

    // Pass 2: delete everything older than the cut-off bucket, and from it until enough is gone.
    long boundary = cutoffBucket;
    long[] freed = {0};
    for (Layer layer : layers) {
      String ownerId = layer.effectiveId();
      Path layerDir = layerDir(layer);
      long[] mine = {0, 0};
      TileFiles.walk(
          layerDir,
          f -> {
            long bucket = f.recencyMillis() / BUCKET_MILLIS;
            if (bucket > boundary || (bucket == boundary && freed[0] >= needed)) return true;
            try {
              Files.delete(f.path());
            } catch (IOException e) {
              return true; // gone already, or in use: skip it
            }
            freed[0] += f.size();
            mine[0]++;
            mine[1] += f.size();
            TileFiles.pruneEmptyDirs(f.path().getParent(), layerDir);
            return true;
          });
      if (mine[0] > 0) {
        inventory.recordWrite(ownerId, -mine[0], -mine[1]);
        evictedCounter(ownerId).increment(mine[0]);
        LOGGER.info("Evicted {} tile(s), {} bytes, from layer {}.", mine[0], mine[1], ownerId);
      }
    }
    return freed[0];
  }

  private Counter evictedCounter(String layerId) {
    return Counter.builder(EVICTED_COUNTER)
        .description("Cached tiles deleted to keep the disk cache within its quotas.")
        .tag("layer", layerId)
        .register(meterRegistry);
  }

  private Path baseDir() {
    return Paths.get(configuration.getBaseTileDirectory());
  }

  private Path layerDir(Layer layer) {
    return baseDir().resolve(layer.effectiveId());
  }
}
