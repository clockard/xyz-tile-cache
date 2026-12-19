package org.lockard.xyztilecache.service;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.lockard.xyztilecache.XyzUtil;
import org.lockard.xyztilecache.cache.TileStorage;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.handler.TileService;
import org.lockard.xyztilecache.model.BoundingBox;
import org.lockard.xyztilecache.model.JobStatus;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.PmtilesLayer;
import org.lockard.xyztilecache.model.Preload;
import org.lockard.xyztilecache.model.PreloadFinishedEvent;
import org.lockard.xyztilecache.model.PreloadProgress;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.pmtilessource.PmtilesDownloader;
import org.lockard.xyztilecache.store.InstanceRegistry;
import org.lockard.xyztilecache.store.LayerStore;
import org.lockard.xyztilecache.store.PreloadStore;
import org.lockard.xyztilecache.style.StyleFiles;
import org.lockard.xyztilecache.tools.PmtilesCli;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class PreloadService {

  private static final Logger LOGGER = LoggerFactory.getLogger(PreloadService.class);

  static final String INFLIGHT_GAUGE = "xyz_preload_inflight";

  /** The message of a PENDING preload whose PMTiles extracts are queued behind another one. */
  public static final String WAITING_FOR_DOWNLOAD = "Waiting for another PMTiles download.";

  private final LayerStore layerStore;
  private final TileService tiles;
  private final TileStorage storage;
  private final PreloadStore preloadStore;
  private final PmtilesDownloader pmtilesDownloader;
  private final MeterRegistry meterRegistry;
  private final XyzConfiguration configuration;
  private final StyleFiles styleFiles;
  private final InstanceRegistry instances;

  private final ExecutorService xyzExecutor = Executors.newVirtualThreadPerTaskExecutor();

  private ApplicationEventPublisher eventPublisher;
  private final AtomicInteger inflightXyzPreloads = new AtomicInteger();

  /**
   * Live tile counters for in-flight raster preloads, keyed by preload id. Counters stay in memory
   * while a job runs — persisting every tile would rewrite {@code preloads.json} thousands of times
   * — and are copied onto the {@link Preload} every sync tick ({@link #syncJobs}) and when it
   * reaches a terminal status.
   */
  private final ConcurrentHashMap<String, ProgressCounter> progressById = new ConcurrentHashMap<>();

  /**
   * The jobs this instance is running, keyed by preload id. Present from submit until every half of
   * the job has reported, so {@link #cancel(String)} can tell a live job from one that already
   * finished.
   */
  private final ConcurrentHashMap<String, JobTracker> running = new ConcurrentHashMap<>();

  public PreloadService(
      LayerStore layerStore,
      TileService tiles,
      TileStorage storage,
      PreloadStore preloadStore,
      PmtilesDownloader pmtilesDownloader,
      MeterRegistry meterRegistry,
      XyzConfiguration configuration,
      StyleFiles styleFiles,
      InstanceRegistry instances) {
    this.styleFiles = styleFiles;
    this.instances = instances;
    this.layerStore = layerStore;
    this.tiles = tiles;
    this.storage = storage;
    this.preloadStore = preloadStore;
    this.pmtilesDownloader = pmtilesDownloader;
    this.meterRegistry = meterRegistry;
    this.configuration = configuration;
  }

  /** Optional so unit tests can build the service without a context. */
  @Autowired(required = false)
  void setEventPublisher(ApplicationEventPublisher eventPublisher) {
    this.eventPublisher = eventPublisher;
  }

  @PostConstruct
  void registerMetrics() {
    Gauge.builder(INFLIGHT_GAUGE, inflightXyzPreloads, AtomicInteger::get)
        .description("Number of in-flight xyz preload jobs.")
        .register(meterRegistry);
  }

  @PreDestroy
  void shutdown() {
    xyzExecutor.shutdown();
  }

  public Preload submit(
      String name,
      BoundingBox boundingBox,
      int maxZoom,
      Set<String> layers,
      List<String> allowedUsers,
      List<String> allowedGroups)
      throws IOException {
    Set<String> validLayers =
        layers == null
            ? Set.of()
            : layers.stream()
                .filter(layerStore.getLayers()::containsKey)
                .collect(Collectors.toSet());

    if (validLayers.isEmpty()) {
      throw new IllegalArgumentException("No valid layers selected.");
    }
    List<String> forbidden =
        validLayers.stream()
            .filter(id -> !layerStore.getLayers().get(id).effectivePolicy().isPreloadAllowed())
            .sorted()
            .toList();
    if (!forbidden.isEmpty()) {
      throw new IllegalArgumentException(
          "Preloading is not allowed for layer(s) "
              + String.join(", ", forbidden)
              + ": their source's terms forbid bulk downloads (policy.preloadAllowed: false).");
    }

    // One PMTiles extract per archive: a PMTILES layer's, and those of a STYLE layer's PMTiles
    // sources (extracted into {layerId}/sources/{dir}/ like a PMTILES layer's archives).
    List<PmtilesLayer> extracts = pmtilesTargets(validLayers);

    Set<String> rasterLayers =
        validLayers.stream()
            .filter(l -> layerStore.getLayers().get(l).sourceType() != Layer.SourceType.PMTILES)
            .collect(Collectors.toSet());

    for (PmtilesLayer extract : extracts) {
      if (extract.urlTemplate() == null || extract.urlTemplate().isBlank()) {
        throw new IllegalArgumentException(
            "PMTiles layer '" + extract.effectiveId() + "' has no urlTemplate configured");
      }
    }
    if (!extracts.isEmpty()) {
      // Fail fast on input the pmtiles extract would reject; validating here (before the preload
      // is persisted) keeps a doomed download from ever showing up as RUNNING.
      PmtilesCli.requireValidBoundingBox(boundingBox);
      PmtilesCli.requireValidMaxZoom(maxZoom);
    }

    Preload preload = new Preload();
    preload.setId(UUID.randomUUID().toString());
    preload.setName(displayName(name, boundingBox, maxZoom));
    // A copy: the job's max zoom is set on it, and the caller's object stays as it was.
    BoundingBox jobBox = new BoundingBox();
    jobBox.setWest(boundingBox.getWest());
    jobBox.setSouth(boundingBox.getSouth());
    jobBox.setEast(boundingBox.getEast());
    jobBox.setNorth(boundingBox.getNorth());
    jobBox.setMaxZoom(maxZoom);
    preload.setBoundingBox(jobBox);
    preload.setMaxZoom(maxZoom);
    preload.setLayers(List.copyOf(validLayers));
    preload.setCreatedAt(Instant.now());
    preload.setInstanceId(instances.id());
    preload.setAllowedUsers(
        allowedUsers == null ? new ArrayList<>() : new ArrayList<>(allowedUsers));
    preload.setAllowedGroups(
        allowedGroups == null ? new ArrayList<>() : new ArrayList<>(allowedGroups));

    preloadStore.addPreload(preload);

    // A job has one part per extract plus one for its raster layers; it is only finished when
    // all of them are. Nothing below can refuse: once stored, the preload runs.
    JobTracker tracker =
        new JobTracker(preload, (rasterLayers.isEmpty() ? 0 : 1) + extracts.size());
    AtomicBoolean cancelled = tracker.cancelled;
    running.put(preload.getId(), tracker);

    if (!rasterLayers.isEmpty()) {
      // Register the counter before submitting so a status poll between submit and the first tile
      // fetch already reports a total rather than "unknown".
      progressById.put(preload.getId(), new ProgressCounter());
      submitXyz(preload, rasterLayers, jobBox, tracker, cancelled);
    }
    for (PmtilesLayer extract : extracts) {
      pmtilesDownloader
          .enqueue(
              preload.getId(), preload.getName(), jobBox, maxZoom, extract, tracker::partStarted)
          .whenComplete((file, error) -> tracker.partFinished(errorMessage(error)));
    }
    if (!extracts.isEmpty()) {
      tracker.waitingForDownload();
    }
    return preload;
  }

  /**
   * Stops a running preload: the raster pass abandons its remaining tiles, a PMTiles extract still
   * waiting is dropped and a running one is killed, its partial output removed. Tiles already
   * fetched are kept — cancelling stops further work, it does not undo it.
   *
   * @return true if the preload was still running
   */
  public boolean cancel(String preloadId) {
    if (preloadId == null) {
      return false;
    }
    // Every part must be told: they run independently and any may still be working.
    JobTracker job = running.get(preloadId);
    if (job != null) {
      job.cancelled.set(true);
    }
    boolean vectorCancelled = pmtilesDownloader.cancel(preloadId);
    boolean cancelled = job != null || vectorCancelled;
    if (cancelled) {
      LOGGER.info("Cancelling preload '{}'", preloadId);
    }
    return cancelled;
  }

  /** Synchronous xyz preload used by startup bounding-box initialization. */
  public void preloadXyzTiles(Set<String> layerNames, BoundingBox bbox) {
    Set<String> validLayers =
        layerNames.stream()
            .filter(layerStore.getLayers()::containsKey)
            .filter(
                id -> {
                  boolean allowed =
                      layerStore.getLayers().get(id).effectivePolicy().isPreloadAllowed();
                  if (!allowed) {
                    LOGGER.warn(
                        "Skipping startup preload of layer '{}': policy.preloadAllowed is false.",
                        id);
                  }
                  return allowed;
                })
            .collect(Collectors.toSet());
    if (validLayers.isEmpty()) return;
    // Startup preloads have no preload record, so there is nothing to cancel them through.
    runXyzPreload(validLayers, bbox, null, new AtomicBoolean());
  }

  /**
   * Tile progress for a preload: live counters while it runs here, otherwise the counts last
   * persisted (by the instance running it every sync tick, and when it finished). Null when there
   * is nothing to count — a vector-only preload, or one created before counters existed.
   */
  public PreloadProgress progressFor(Preload preload) {
    ProgressCounter counter = progressById.get(preload.getId());
    if (counter != null) {
      return counter.snapshot();
    }
    if (preload.getTotalTiles() <= 0) {
      return null;
    }
    return PreloadProgress.of(
        preload.getTotalTiles(), preload.getCompletedTiles(), preload.getFailedTiles());
  }

  /**
   * Nothing resumes a preload when the instance running it stops, so a job still marked
   * PENDING/RUNNING in {@code preloads.json} whose instance is gone is dead and would otherwise
   * poll as RUNNING forever. The job of an instance that is still running is left alone. Runs at
   * startup and on every sync tick, so the jobs of an instance that died for good are closed too.
   */
  @EventListener(ApplicationReadyEvent.class)
  public void failInterruptedPreloads() {
    for (Preload listed : preloadStore.listPreloads()) {
      if (!isInterrupted(listed)) {
        continue;
      }
      try {
        // Decided again on the stored record: the copy in memory may be a tick old, and the job
        // may have finished since.
        preloadStore.change(
            listed.getId(),
            stored -> {
              if (isInterrupted(stored)) {
                LOGGER.info(
                    "Marking preload '{}' FAILED: the instance running it stopped", stored.getId());
                stored.markStatus(JobStatus.FAILED, "Interrupted by a server restart.");
              }
            });
      } catch (IOException e) {
        LOGGER.warn("Failed to mark preload '{}' FAILED: {}", listed.getId(), e.getMessage());
      } catch (java.util.NoSuchElementException e) {
        LOGGER.debug("Preload '{}' no longer present", listed.getId());
      }
    }
  }

  private boolean isInterrupted(Preload preload) {
    return (preload.getStatus() == JobStatus.PENDING || preload.getStatus() == JobStatus.RUNNING)
        && !instances.isAlive(preload.getInstanceId());
  }

  /**
   * What the other instances need from this one, and this one from them, every sync tick: jobs of
   * dead instances are failed, a job of this instance whose record another instance deleted is
   * cancelled, and the tile counts of the running jobs are written to {@code preloads.json} so
   * every instance can report progress.
   */
  @Scheduled(fixedDelayString = "${xyz.layerSyncSeconds:10}000")
  void syncJobs() {
    preloadStore.refresh();
    failInterruptedPreloads();
    for (JobTracker job : List.copyOf(running.values())) {
      String id = job.preload.getId();
      if (preloadStore.findById(id).isEmpty()) {
        LOGGER.info("Preload '{}' was deleted on another instance", id);
        cancel(id);
        continue;
      }
      ProgressCounter counter = progressById.get(id);
      if (counter != null && counter.changedSinceLastRead()) {
        copyProgress(job.preload, counter);
        persist(job.preload);
      }
    }
  }

  private void submitXyz(
      Preload preload,
      Set<String> layers,
      BoundingBox bbox,
      JobTracker tracker,
      AtomicBoolean cancelled) {
    xyzExecutor.submit(() -> runXyzPreload(preload, layers, bbox, tracker, cancelled));
  }

  private static boolean servesZoom(Layer layer, int zoom) {
    return zoom >= layer.effectiveMinZoom() && zoom <= layer.maxZoom();
  }

  /**
   * What a preload fetches for a layer. A STYLE layer has nothing of its own to fetch (its tiles
   * are rendered on demand): preloading it fills its cached sub-sources, which is what the renderer
   * reads, also offline.
   */
  private List<Layer> preloadTargets(Layer layer) {
    if (!(layer instanceof StyleLayer style)) {
      return List.of(layer);
    }
    return styleFiles
        .manifest(style.effectiveId())
        .map(m -> m.tileLayers(style, false))
        .orElse(List.of());
  }

  /** Where the PMTiles extracts of a preload are (or will be) stored; empty when it has none. */
  public List<Path> pmtilesExtractPaths(Preload preload) {
    return pmtilesTargets(preload.getLayers()).stream()
        .map(t -> PmtilesDownloader.extractPath(storage, t.effectiveId(), preload.getName()))
        .toList();
  }

  /**
   * The PMTiles archives a preload of {@code layerIds} extracts from: PMTILES layers themselves,
   * and a STYLE layer's PMTiles sources.
   */
  private List<PmtilesLayer> pmtilesTargets(Collection<String> layerIds) {
    Map<String, PmtilesLayer> targets = new LinkedHashMap<>();
    for (String id : layerIds) {
      Layer layer = layerStore.getLayers().get(id);
      if (layer instanceof PmtilesLayer pmtiles) {
        targets.putIfAbsent(pmtiles.effectiveId(), pmtiles);
      } else if (layer instanceof StyleLayer style) {
        styleFiles
            .manifest(style.effectiveId())
            .map(m -> m.tileLayers(style, true))
            .orElse(List.of())
            .forEach(l -> targets.putIfAbsent(l.effectiveId(), (PmtilesLayer) l));
      }
    }
    return List.copyOf(targets.values());
  }

  /**
   * Runs the raster part of a preload and reports its outcome to {@code tracker}, which owns the
   * status: a job that also has PMTiles extracts is DONE only once those have finished too.
   */
  private void runXyzPreload(
      Preload preload,
      Set<String> layers,
      BoundingBox bbox,
      JobTracker tracker,
      AtomicBoolean cancelled) {
    ProgressCounter counter = progressById.get(preload.getId());
    tracker.partStarted();
    String error = null;
    try {
      runXyzPreload(layers, bbox, counter, cancelled);
      if (cancelled.get()) {
        error = "Preload cancelled.";
      }
    } catch (RuntimeException e) {
      LOGGER.error("Raster preload pass failed for preload {}", preload.getId(), e);
      error = errorMessage(e);
    } finally {
      copyProgress(preload, counter);
      progressById.remove(preload.getId());
      tracker.partFinished(error);
    }
  }

  private void updateStatus(Preload preload, JobStatus status, String errorMessage) {
    if (preload == null) return;
    preload.markStatus(status, errorMessage);
    persist(preload);
  }

  private void copyProgress(Preload preload, ProgressCounter counter) {
    if (counter == null) return;
    PreloadProgress snapshot = counter.snapshot();
    preload.setTotalTiles(snapshot.totalTiles());
    preload.setCompletedTiles(snapshot.completedTiles());
    preload.setFailedTiles(snapshot.failedTiles());
  }

  private void persist(Preload preload) {
    try {
      preloadStore.update(preload);
    } catch (IOException e) {
      LOGGER.warn(
          "Failed to persist preload '{}' status {}: {}",
          preload.getId(),
          preload.getStatus(),
          e.getMessage());
    } catch (java.util.NoSuchElementException e) {
      LOGGER.debug("Preload '{}' no longer present; skipping status update", preload.getId());
    }
  }

  private void runXyzPreload(
      Set<String> layers, BoundingBox bbox, ProgressCounter counter, AtomicBoolean cancelled) {
    inflightXyzPreloads.incrementAndGet();
    int concurrency = Math.max(1, configuration.getPreloadConcurrency());
    Semaphore permits = new Semaphore(concurrency);
    try {
      // Iterate ranges lazily: materializing per-tile collections grows ~4^maxZoom and can
      // exhaust the heap for large bboxes. The semaphore bounds in-flight fetches so a preload
      // is parallel without hammering the source.
      List<XyzUtil.TileRange> ranges = XyzUtil.calculateBboxRanges(bbox);
      List<Layer> targets =
          layers.stream()
              .map(layerStore.getLayers()::get)
              .filter(l -> l != null && l.sourceType() != Layer.SourceType.PMTILES)
              .flatMap(l -> preloadTargets(l).stream())
              .toList();
      if (counter != null) {
        long total = 0;
        for (Layer layer : targets) {
          total +=
              ranges.stream()
                  .filter(r -> servesZoom(layer, r.zoom()))
                  .mapToLong(XyzUtil.TileRange::count)
                  .sum();
        }
        counter.setTotal(total);
      }
      // A cancel stops the enumeration here and is re-checked inside each queued task, so at most
      // the fetches already in flight (bounded by the semaphore) run past the cancel.
      enumerate:
      for (Layer layer : targets) {
        String layerId = layer.effectiveId();
        for (XyzUtil.TileRange range : ranges) {
          // The tile endpoints never serve zooms outside the layer's range; fetching them would
          // only produce upstream 404s.
          if (!servesZoom(layer, range.zoom())) continue;
          for (int x = range.xMin(); x <= range.xMax(); x++) {
            for (int y = range.yMin(); y <= range.yMax(); y++) {
              if (cancelled.get()) break enumerate;
              int tileX = x;
              int tileY = y;
              permits.acquire();
              xyzExecutor.submit(
                  () -> {
                    try {
                      if (cancelled.get()) return;
                      tiles.fetchForPreload(layer, range.zoom(), tileX, tileY);
                      if (counter != null) counter.recordCompleted();
                    } catch (Exception e) {
                      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                      if (counter != null) counter.recordFailed();
                      LOGGER.error(
                          "Error pre-loading tile {}/{}/{} of layer {}.",
                          range.zoom(),
                          tileX,
                          tileY,
                          layerId,
                          e.getCause() != null ? e.getCause() : e);
                    } finally {
                      permits.release();
                    }
                  });
            }
          }
        }
      }
      // Drain: once all permits are reacquirable, every submitted fetch has finished.
      permits.acquire(concurrency);
      permits.release(concurrency);
      if (cancelled.get()) {
        LOGGER.info("Cancelled xyz preload for layers {}.", layers);
      } else {
        LOGGER.info("Finished xyz preload for layers {}.", layers);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Preload interrupted", e);
    } finally {
      inflightXyzPreloads.decrementAndGet();
    }
  }

  private static String errorMessage(Throwable throwable) {
    if (throwable == null) {
      return null;
    }
    Throwable cause =
        throwable instanceof CompletionException && throwable.getCause() != null
            ? throwable.getCause()
            : throwable;
    String message = cause.getMessage();
    return message == null || message.isBlank() ? cause.toString() : message;
  }

  /**
   * Counts down the parts of one preload — a raster pass and one PMTiles extract per archive — so
   * that the job only reaches a terminal status once every part has reported. The first error wins;
   * the whole job fails if any part does.
   */
  private final class JobTracker {
    private final Preload preload;
    private final AtomicInteger remaining;
    private final AtomicReference<String> firstError = new AtomicReference<>();
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private boolean started;
    private boolean finished;

    JobTracker(Preload preload, int parts) {
      this.preload = preload;
      this.remaining = new AtomicInteger(parts);
    }

    /** A part began work: the job is running, whatever it was waiting for before. */
    synchronized void partStarted() {
      started = true;
      if (!finished) {
        updateStatus(preload, JobStatus.RUNNING, null);
      }
    }

    /** Says why a job whose every part is a queued extract has not started yet. */
    synchronized void waitingForDownload() {
      if (!started && !finished) {
        updateStatus(preload, JobStatus.PENDING, WAITING_FOR_DOWNLOAD);
      }
    }

    synchronized void partFinished(String error) {
      if (error != null) {
        firstError.compareAndSet(null, error);
      }
      if (remaining.decrementAndGet() > 0) {
        // Other parts are still working: keep whatever this one recorded (tile counts) on disk,
        // but leave the job RUNNING.
        persist(preload);
        return;
      }
      finished = true;
      running.remove(preload.getId());
      String failure = firstError.get();
      updateStatus(preload, failure == null ? JobStatus.DONE : JobStatus.FAILED, failure);
      if (eventPublisher != null) {
        eventPublisher.publishEvent(new PreloadFinishedEvent(preload));
      }
    }
  }

  /** Mutable tile tally for one in-flight raster preload. */
  private static final class ProgressCounter {
    private final AtomicLong total = new AtomicLong();
    private final AtomicLong completed = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private volatile PreloadProgress lastRead;

    /** Whether the counts differ from those at the previous call. */
    boolean changedSinceLastRead() {
      PreloadProgress now = snapshot();
      boolean changed = !now.equals(lastRead);
      lastRead = now;
      return changed;
    }

    void setTotal(long value) {
      total.set(value);
    }

    void recordCompleted() {
      completed.incrementAndGet();
    }

    void recordFailed() {
      failed.incrementAndGet();
    }

    PreloadProgress snapshot() {
      return PreloadProgress.of(total.get(), completed.get(), failed.get());
    }
  }

  private static String displayName(String requested, BoundingBox bbox, int maxZoom) {
    if (requested != null && !requested.isBlank()) {
      return requested.trim();
    }
    return String.format(
        Locale.US,
        "bbox_%.4f_%.4f_%.4f_%.4f_z%d",
        bbox.getWest(),
        bbox.getSouth(),
        bbox.getEast(),
        bbox.getNorth(),
        maxZoom);
  }
}
