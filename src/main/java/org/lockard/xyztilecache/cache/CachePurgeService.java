package org.lockard.xyztilecache.cache;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import org.lockard.xyztilecache.XyzUtil;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.BoundingBox;
import org.lockard.xyztilecache.model.JobStatus;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.LayerChangedEvent;
import org.lockard.xyztilecache.store.TileInventoryStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

/**
 * Deletes a layer's cached tiles — all of them, or those in a bounding box and zoom range — so the
 * next request fetches them again. The layer definition, its style files and any PMTiles archives
 * stay. Runs in the background; jobs are kept in memory for an hour after they finish.
 */
@Service
public class CachePurgeService {

  private static final Logger LOGGER = LoggerFactory.getLogger(CachePurgeService.class);
  static final String PURGED_COUNTER = "xyz_layer_purged_tiles_total";
  private static final long RETENTION_MILLIS = 3_600_000;

  /** A purge job as reported by the API. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record PurgeJob(
      String id,
      String layerId,
      JobStatus status,
      BoundingBox boundingBox,
      Integer minZoom,
      Integer maxZoom,
      long deletedTiles,
      long deletedBytes,
      Instant createdAt,
      Instant finishedAt,
      String error) {}

  private final XyzConfiguration configuration;
  private final TileInventoryStore inventory;
  private final ApplicationEventPublisher events;
  private final MeterRegistry meterRegistry;
  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
  private final Map<String, Job> jobs = new ConcurrentHashMap<>();

  public CachePurgeService(
      XyzConfiguration configuration,
      TileInventoryStore inventory,
      ApplicationEventPublisher events,
      MeterRegistry meterRegistry) {
    this.configuration = configuration;
    this.inventory = inventory;
    this.events = events;
    this.meterRegistry = meterRegistry;
  }

  @PreDestroy
  void shutdown() {
    executor.shutdownNow();
  }

  /**
   * Starts a purge of {@code layer}'s cached tiles.
   *
   * @param bbox only tiles intersecting it; null = all
   * @throws IllegalArgumentException for layers whose tiles cannot be fetched again
   */
  public PurgeJob submit(Layer layer, BoundingBox bbox, Integer minZoom, Integer maxZoom) {
    if (!TileFiles.isEvictable(layer)) {
      throw new IllegalArgumentException(
          "Layer "
              + layer.effectiveId()
              + " holds uploaded data with no source to fetch it from again; its tiles can only"
              + " be removed with the layer.");
    }
    if (minZoom != null && maxZoom != null && minZoom > maxZoom) {
      throw new IllegalArgumentException("minZoom must not be greater than maxZoom.");
    }
    sweep();
    Job job = new Job(UUID.randomUUID().toString(), layer.effectiveId(), bbox, minZoom, maxZoom);
    jobs.put(job.id, job);
    executor.submit(() -> run(job));
    return job.snapshot();
  }

  public Optional<PurgeJob> get(String id) {
    return Optional.ofNullable(jobs.get(id)).map(Job::snapshot);
  }

  public List<PurgeJob> list() {
    sweep();
    return jobs.values().stream()
        .map(Job::snapshot)
        .sorted(Comparator.comparing(PurgeJob::createdAt).reversed())
        .toList();
  }

  private void run(Job job) {
    job.status = JobStatus.RUNNING;
    Path layerDir = Paths.get(configuration.getBaseTileDirectory()).resolve(job.layerId);
    int min = job.minZoom == null ? 0 : job.minZoom;
    int max = job.maxZoom == null ? Integer.MAX_VALUE : job.maxZoom;
    Map<Integer, XyzUtil.TileRange> ranges = new ConcurrentHashMap<>();
    try {
      TileFiles.walk(
          layerDir,
          f -> {
            if (f.z() < min || f.z() > max) return true;
            if (job.bbox != null) {
              XyzUtil.TileRange r =
                  ranges.computeIfAbsent(f.z(), z -> XyzUtil.calculateTileRange(job.bbox, z));
              if (f.x() < r.xMin() || f.x() > r.xMax() || f.y() < r.yMin() || f.y() > r.yMax()) {
                return true;
              }
            }
            try {
              Files.delete(f.path());
            } catch (IOException e) {
              return true;
            }
            job.tiles.incrementAndGet();
            job.bytes.addAndGet(f.size());
            TileFiles.pruneEmptyDirs(f.path().getParent(), layerDir);
            return true;
          });
      job.status = JobStatus.DONE;
    } catch (IOException | RuntimeException e) {
      LOGGER.error("Purge {} of layer {} failed.", job.id, job.layerId, e);
      job.error = e.getMessage();
      job.status = JobStatus.FAILED;
    } finally {
      job.finishedAt = Instant.now();
      if (job.tiles.get() > 0) {
        inventory.recordWrite(job.layerId, -job.tiles.get(), -job.bytes.get());
        Counter.builder(PURGED_COUNTER)
            .description("Cached tiles deleted by purge requests.")
            .tag("layer", job.layerId)
            .register(meterRegistry)
            .increment(job.tiles.get());
      }
      // Memory caches (tiles, decoded DEM grids, meshes, rendered tiles) must not keep serving
      // what was purged.
      events.publishEvent(new LayerChangedEvent(job.layerId, LayerChangedEvent.Kind.TILES_PURGED));
      LOGGER.info(
          "Purge {} of layer {}: {} tile(s), {} bytes deleted ({}).",
          job.id,
          job.layerId,
          job.tiles.get(),
          job.bytes.get(),
          job.status);
    }
  }

  private void sweep() {
    long cutoff = System.currentTimeMillis() - RETENTION_MILLIS;
    jobs.values().removeIf(j -> j.finishedAt != null && j.finishedAt.toEpochMilli() < cutoff);
  }

  private static final class Job {
    final String id;
    final String layerId;
    final BoundingBox bbox;
    final Integer minZoom;
    final Integer maxZoom;
    final Instant createdAt = Instant.now();
    final AtomicLong tiles = new AtomicLong();
    final AtomicLong bytes = new AtomicLong();
    volatile JobStatus status = JobStatus.PENDING;
    volatile String error;
    volatile Instant finishedAt;

    Job(String id, String layerId, BoundingBox bbox, Integer minZoom, Integer maxZoom) {
      this.id = id;
      this.layerId = layerId;
      this.bbox = bbox;
      this.minZoom = minZoom;
      this.maxZoom = maxZoom;
    }

    PurgeJob snapshot() {
      return new PurgeJob(
          id,
          layerId,
          status,
          bbox,
          minZoom,
          maxZoom,
          tiles.get(),
          bytes.get(),
          createdAt,
          finishedAt,
          error);
    }
  }
}
