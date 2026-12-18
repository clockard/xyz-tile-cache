package org.lockard.xyztilecache.geocoder;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.geocoder.GeocoderArea.GeoBox;
import org.lockard.xyztilecache.geocoder.GeocoderArea.Source;
import org.lockard.xyztilecache.geocoder.GeocoderArea.Status;
import org.lockard.xyztilecache.model.BoundingBox;
import org.lockard.xyztilecache.model.GeocodeOptions;
import org.lockard.xyztilecache.model.JobStatus;
import org.lockard.xyztilecache.model.Preload;
import org.lockard.xyztilecache.model.PreloadFinishedEvent;
import org.lockard.xyztilecache.store.InstanceRegistry;
import org.lockard.xyztilecache.store.PreloadStore;
import org.lockard.xyztilecache.tools.FileOps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Creates geocoder areas and builds their gazetteers in the background, one build at a time (a
 * build holds a large extract's admin polygons and streets in memory). Source-specific work is the
 * {@link SourceConnector}s'; the pipeline after it is {@link GazetteerPipeline}'s. A failed rebuild
 * keeps the previous index serving.
 */
@Service
public class GeocoderBuildService {

  private static final Logger LOGGER = LoggerFactory.getLogger(GeocoderBuildService.class);

  private final XyzConfiguration configuration;
  private final GeocoderAreaStore store;
  private final GeocoderService geocoder;
  private final GeocoderSources sources;
  private final GazetteerPipeline pipeline;
  private final OsmExtractFiles files;
  private final InstanceRegistry instances;
  private ObjectProvider<PreloadStore> preloadStore;

  /** Where preloads are recorded, to catch one that finished before its area was stored. */
  @org.springframework.beans.factory.annotation.Autowired
  void setPreloadStore(ObjectProvider<PreloadStore> preloadStore) {
    this.preloadStore = preloadStore;
  }

  private final ExecutorService executor =
      Executors.newSingleThreadExecutor(
          Thread.ofPlatform().name("geocoder-build").daemon().factory());
  private final Map<String, Job> jobs = new ConcurrentHashMap<>();

  /** Where a build is: phase and step counts (total 0 = unknown). */
  public record Progress(String phase, long done, long total) {}

  /** One queued or running build. */
  static final class Job implements BuildProgress {
    volatile String phase = "queued";
    volatile long done;
    volatile long total;
    volatile boolean cancelled;
    volatile Process process;

    @Override
    public void update(String phase, long done, long total) {
      this.phase = phase;
      this.done = done;
      this.total = total;
    }

    @Override
    public boolean cancelled() {
      return cancelled;
    }

    @Override
    public void attach(Process p) {
      process = p;
      if (cancelled) p.destroyForcibly();
    }

    void cancel() {
      cancelled = true;
      Process p = process;
      if (p != null) p.destroyForcibly();
    }
  }

  public GeocoderBuildService(
      XyzConfiguration configuration,
      GeocoderAreaStore store,
      GeocoderService geocoder,
      GeocoderSources sources,
      GazetteerPipeline pipeline,
      OsmExtractFiles files,
      InstanceRegistry instances) {
    this.instances = instances;
    this.configuration = configuration;
    this.store = store;
    this.geocoder = geocoder;
    this.sources = sources;
    this.pipeline = pipeline;
    this.files = files;
  }

  @PreDestroy
  void shutdown() {
    jobs.values().forEach(Job::cancel);
    executor.shutdownNow();
  }

  /**
   * Builds that were queued, running or waiting on a preload when their instance stopped will never
   * finish: mark them failed, and clear their scratch files. The build of an instance that is still
   * running is left alone, with its files. At startup the scratch files of every area that nothing
   * is working on are cleared as well.
   */
  @EventListener(ApplicationReadyEvent.class)
  public void recoverInterrupted() {
    store.refresh();
    for (GeocoderArea a : store.list()) {
      if (failIfInterrupted(a) || !a.inProgress()) {
        cleanScratch(a.id());
      }
    }
  }

  /**
   * Every sync tick: the builds of instances that died since are failed, and a build of this
   * instance whose area another instance deleted is stopped.
   */
  @Scheduled(fixedDelayString = "${xyz.layerSyncSeconds:10}000")
  void syncJobs() {
    store.refresh();
    for (GeocoderArea a : store.list()) {
      if (failIfInterrupted(a)) {
        cleanScratch(a.id());
      }
    }
    jobs.forEach(
        (id, job) -> {
          if (store.find(id).isEmpty() && !job.cancelled) {
            LOGGER.info("Geocoder area '{}' was deleted on another instance.", id);
            job.cancel();
          }
        });
  }

  private boolean interrupted(GeocoderArea a) {
    return a.inProgress() && !instances.isAlive(a.instanceId()) && !jobs.containsKey(a.id());
  }

  /** Marks the area's build failed if its instance is gone; true if it was (or the area is). */
  private boolean failIfInterrupted(GeocoderArea listed) {
    if (!interrupted(listed)) {
      return false;
    }
    String id = listed.id();
    try {
      // Decided again on the stored record: the copy in memory may be a tick old.
      store.update(
          id,
          stored ->
              !interrupted(stored)
                  ? stored
                  : stored
                      .withStatus(
                          geocoder.currentIndexDir(id).isPresent() ? Status.READY : Status.FAILED,
                          "Build interrupted by a restart; build again.")
                      .withPreload(null));
      return store.find(id).map(a -> !a.inProgress()).orElse(true);
    } catch (IOException | NoSuchElementException e) {
      LOGGER.warn("Could not mark geocoder area {} failed: {}", id, e.getMessage());
      return false;
    }
  }

  private void cleanScratch(String id) {
    Path dir = geocoder.areaDir(id);
    if (!Files.isDirectory(dir) || jobs.containsKey(id)) return;
    Optional<Path> current = geocoder.currentIndexDir(id);
    try (Stream<Path> children = Files.list(dir)) {
      for (Path child : children.toList()) {
        String name = child.getFileName().toString();
        boolean staleIndex =
            name.startsWith("index-") && current.map(c -> !c.equals(child)).orElse(true);
        if (name.startsWith("work-")
            || name.startsWith("import-")
            || name.endsWith(".tmp")
            || staleIndex) {
          FileOps.deleteTree(child);
        }
      }
    } catch (IOException e) {
      LOGGER.warn("Could not clean geocoder area {}: {}", id, e.getMessage());
    }
  }

  // ── Areas ───────────────────────────────────────────────────────────────

  /** What a client may set on an area; null fields are left as they are on update. */
  public record AreaRequest(
      String id,
      String name,
      GeoBox bbox,
      Source source,
      String pbfUrl,
      String vectorLayerId,
      Integer vectorMaxZoom,
      List<String> allowedUsers,
      List<String> allowedGroups,
      Boolean build) {}

  /**
   * Creates an area. It starts building (after any download its source starts) unless {@code build}
   * is false or its source waits for input, like an upload.
   *
   * @throws IllegalArgumentException for an invalid request or a taken id
   */
  public GeocoderArea create(AreaRequest r) throws IOException {
    String id = r.id() == null || r.id().isBlank() ? uniqueId(r.name()) : r.id().trim();
    if (!GeocoderArea.SAFE_ID.matcher(id).matches()) {
      throw new IllegalArgumentException(
          "id must be 1-64 letters, digits, '.', '_' or '-', starting with a letter or digit.");
    }
    String name = r.name() == null || r.name().isBlank() ? id : r.name().trim();
    GeocoderArea area = validate(toArea(id, r));
    SourceConnector connector = sources.get(area.source());
    if (!connector.buildsOnCreate() || Boolean.FALSE.equals(r.build())) {
      store.add(area);
      LOGGER.info("Created geocoder area '{}' ({}).", id, area.source());
      return area;
    }
    Optional<String> download = connector.startDownload(area);
    if (download.isPresent()) {
      return awaitPreload(area, download.get());
    }
    store.add(area);
    LOGGER.info("Created geocoder area '{}' ({}).", id, area.source());
    return build(id);
  }

  /** What creating the area {@code r} describes would do, or why it cannot be created. */
  public record Preview(
      Source source, String action, String description, List<String> warnings, String error) {}

  /** Validates {@code r} as {@link #create} would and describes it, without creating anything. */
  public Preview preview(AreaRequest r) {
    String id = r.id() == null || r.id().isBlank() ? "preview" : r.id().trim();
    GeocoderArea area = toArea(id, r);
    try {
      SourceConnector connector = sources.get(area.source());
      validate(area);
      SourceConnector.Description d = connector.describe(area);
      return new Preview(area.source(), d.action(), d.text(), d.warnings(), null);
    } catch (IllegalArgumentException e) {
      return new Preview(area.source(), null, null, List.of(), e.getMessage());
    }
  }

  /** Changes name, ACL or source settings. Takes effect for queries now, for data on next build. */
  public GeocoderArea update(String id, AreaRequest r) throws IOException {
    GeocoderArea current = store.find(id).orElseThrow(() -> notFound(id));
    GeocoderArea changed =
        validate(
            GeocoderArea.pending(
                id,
                r.name() == null || r.name().isBlank() ? current.name() : r.name().trim(),
                r.bbox() == null ? current.bbox() : r.bbox(),
                r.source() == null ? current.source() : r.source(),
                r.pbfUrl() == null ? current.pbfUrl() : blankToNull(r.pbfUrl()),
                r.vectorLayerId() == null
                    ? current.vectorLayerId()
                    : blankToNull(r.vectorLayerId()),
                r.vectorMaxZoom() == null ? current.vectorMaxZoom() : r.vectorMaxZoom(),
                r.allowedUsers() == null ? current.allowedUsers() : r.allowedUsers(),
                r.allowedGroups() == null ? current.allowedGroups() : r.allowedGroups()));
    return store.update(id, stored -> stored.withSettingsOf(changed));
  }

  /** Stops any build and deletes the area with its index and extract. */
  public void delete(String id) throws IOException {
    store.find(id).orElseThrow(() -> notFound(id));
    Job job = jobs.get(id);
    if (job != null) job.cancel();
    store.remove(id);
    geocoder.drop(id);
    LOGGER.info("Deleted geocoder area '{}'.", id);
  }

  public Optional<Progress> progress(String id) {
    Job job = jobs.get(id);
    return job == null
        ? Optional.empty()
        : Optional.of(new Progress(job.phase, job.done, job.total));
  }

  /** Whether a build of the area is queued or running. */
  public boolean isBuilding(String id) {
    return jobs.containsKey(id);
  }

  /** Common checks, then the source's own. */
  GeocoderArea validate(GeocoderArea a) {
    if (a.bbox() != null) a.bbox().validated();
    sources.get(a.source()).validate(a);
    return a;
  }

  private String uniqueId(String name) {
    String base =
        name == null
            ? ""
            : name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
    if (base.isEmpty()) base = "area";
    if (base.length() > 56) base = base.substring(0, 56);
    String id = base;
    for (int i = 2; store.find(id).isPresent(); i++) id = base + "-" + i;
    return id;
  }

  private static String blankToNull(String s) {
    return s == null || s.isBlank() ? null : s.trim();
  }

  private static NoSuchElementException notFound(String id) {
    return new NoSuchElementException("Geocoder area '" + id + "' not found.");
  }

  /**
   * Stores an area that waits for a preload to fetch its data, and catches a preload that already
   * finished before the area was stored.
   */
  private GeocoderArea awaitPreload(GeocoderArea area, String preloadId) throws IOException {
    GeocoderArea waiting = area.withPreload(preloadId).withInstance(instances.id());
    store.add(waiting);
    LOGGER.info("Geocoder area '{}' waits for preload {}.", area.id(), preloadId);
    PreloadStore preloadsOnDisk = preloadStore == null ? null : preloadStore.getIfAvailable();
    if (preloadsOnDisk != null) {
      preloadsOnDisk
          .findById(preloadId)
          .filter(p -> p.getStatus() == JobStatus.DONE || p.getStatus() == JobStatus.FAILED)
          .ifPresent(p -> onPreloadFinished(new PreloadFinishedEvent(p)));
    }
    return store.find(area.id()).orElse(waiting);
  }

  // ── Preloads ────────────────────────────────────────────────────────────

  /**
   * The area a preload's {@code geocode} block asks for, validated before the preload starts.
   *
   * @throws IllegalArgumentException for an invalid block, or when the geocoder is disabled
   */
  public AreaRequest preloadArea(
      GeocodeOptions options,
      String preloadName,
      BoundingBox bbox,
      int maxZoom,
      java.util.Collection<String> preloadLayers,
      List<String> allowedUsers,
      List<String> allowedGroups) {
    if (!configuration.getGeocoder().isEnabled()) {
      throw new IllegalArgumentException(
          "geocode: the geocoder is disabled (xyz.geocoder.enabled).");
    }
    if (bbox == null)
      throw new IllegalArgumentException("geocode: the preload needs a boundingBox.");
    Source source;
    try {
      source =
          Source.valueOf(options.getSource() == null ? "VECTOR_TILES" : options.getSource().trim());
    } catch (IllegalArgumentException e) {
      source = null;
    }
    List<String> usable =
        sources.all().stream()
            .filter(SourceConnector::buildsOnCreate)
            .map(c -> c.id().name())
            .sorted()
            .toList();
    if (source == null || !usable.contains(source.name())) {
      throw new IllegalArgumentException(
          "geocode.source must be one of " + String.join(", ", usable) + ".");
    }
    boolean tiles = sources.get(source).readsPreloadedTiles();
    if (tiles && (options.getLayerId() == null || !preloadLayers.contains(options.getLayerId()))) {
      throw new IllegalArgumentException("geocode.layerId must be one of the preloaded layers.");
    }
    Integer zoom = options.getVectorMaxZoom();
    if (tiles && zoom == null) {
      zoom = Math.min(maxZoom, VectorTileReader.DEFAULT_ZOOM);
    }
    AreaRequest request =
        new AreaRequest(
            null,
            preloadName,
            new GeoBox(bbox.getWest(), bbox.getSouth(), bbox.getEast(), bbox.getNorth()),
            source,
            options.getPbfUrl(),
            tiles ? options.getLayerId() : null,
            tiles ? zoom : null,
            allowedUsers,
            allowedGroups,
            null);
    validate(toArea("preview", request));
    return request;
  }

  /**
   * Creates the area for a submitted preload. An area that reads tiles waits for the preload to
   * fetch them ({@link #onPreloadFinished}); other sources build right away.
   */
  public GeocoderArea createForPreload(String preloadId, AreaRequest request) throws IOException {
    String id = uniqueId(request.name());
    GeocoderArea area = validate(toArea(id, request));
    if (sources.get(area.source()).readsPreloadedTiles()) {
      return awaitPreload(area, preloadId);
    }
    store.add(area);
    return build(id);
  }

  private static GeocoderArea toArea(String id, AreaRequest r) {
    return GeocoderArea.pending(
        id,
        r.name() == null || r.name().isBlank() ? id : r.name().trim(),
        r.bbox(),
        r.source(),
        blankToNull(r.pbfUrl()),
        blankToNull(r.vectorLayerId()),
        r.vectorMaxZoom(),
        r.allowedUsers(),
        r.allowedGroups());
  }

  /** Builds the areas waiting on a finished preload (or fails them if it failed). */
  @EventListener
  public void onPreloadFinished(PreloadFinishedEvent event) {
    Preload preload = event.preload();
    for (GeocoderArea a : store.list()) {
      if (!preload.getId().equals(a.preloadId()) || a.status() != Status.PENDING) continue;
      try {
        if (preload.getStatus() == JobStatus.DONE) {
          build(a.id());
        } else {
          String why = preload.getErrorMessage() == null ? "failed" : preload.getErrorMessage();
          store.update(
              a.id(),
              x -> x.withStatus(Status.FAILED, "Preload did not finish: " + why).withPreload(null));
        }
      } catch (IOException | RuntimeException e) {
        LOGGER.warn("Could not start geocoder area {} after preload: {}", a.id(), e.getMessage());
      }
    }
  }

  // ── Building ────────────────────────────────────────────────────────────

  /**
   * Queues a build.
   *
   * @throws NoSuchElementException if there is no such area
   * @throws IllegalStateException if it is already building, or an upload area has no extract
   */
  public GeocoderArea build(String id) throws IOException {
    GeocoderArea area = store.find(id).orElseThrow(() -> notFound(id));
    sources.get(area.source()).checkBuildable(area);
    if (area.inProgress()
        && !instances.id().equals(area.instanceId())
        && instances.isAlive(area.instanceId())) {
      throw new IllegalStateException(
          "Geocoder area '" + id + "' is already building on another instance.");
    }
    Job job = new Job();
    if (jobs.putIfAbsent(id, job) != null) {
      throw new IllegalStateException("Geocoder area '" + id + "' is already building.");
    }
    try {
      area =
          store.update(
              id,
              a ->
                  a.withStatus(Status.PENDING, null)
                      .withPreload(null)
                      .withInstance(instances.id()));
      executor.submit(() -> run(id, job));
    } catch (RuntimeException | IOException e) {
      jobs.remove(id, job);
      throw e;
    }
    return area;
  }

  private void run(String id, Job job) {
    Path work = null;
    Path indexDir = null;
    try {
      if (job.cancelled) return;
      GeocoderArea area = store.update(id, a -> a.withStatus(Status.BUILDING, null));
      Path dir = geocoder.areaDir(id);
      work = dir.resolve("work-" + System.currentTimeMillis());
      Files.createDirectories(work);
      indexDir = geocoder.newIndexDir(id);
      Instant started = Instant.now();
      BuildResult result;
      GeocoderIndex.Writer writer = GeocoderIndex.writer(indexDir);
      try {
        FeatureReader reader = sources.get(area.source()).open(area, work, job);
        result = pipeline.run(reader, writer, job);
        job.update("writing index", 0, 0);
        writer.close();
      } catch (Exception e) {
        writer.abort();
        throw e;
      }
      if (job.cancelled || store.find(id).isEmpty()) {
        FileOps.deleteTree(indexDir);
        return;
      }
      geocoder.activate(id, indexDir);
      indexDir = null; // now the area's index
      GeoBox extent = extent(result);
      store.update(
          id,
          a -> {
            GeocoderArea built = a.built(result.count(), Instant.now());
            return a.bbox() == null && extent != null ? built.withBbox(extent) : built;
          });
      LOGGER.info(
          "Built geocoder area '{}': {} places in {} s.",
          id,
          result.count(),
          Duration.between(started, Instant.now()).toSeconds());
    } catch (Exception e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      if (job.cancelled || store.find(id).isEmpty()) {
        LOGGER.info("Geocoder build of '{}' stopped.", id);
      } else {
        LOGGER.warn("Geocoder build of '{}' failed: {}", id, e.getMessage(), e);
        String message = e.getMessage() == null ? e.toString() : e.getMessage();
        boolean hasIndex = geocoder.currentIndexDir(id).isPresent();
        try {
          store.update(
              id,
              a ->
                  a.withStatus(
                      hasIndex ? Status.READY : Status.FAILED,
                      hasIndex
                          ? "Rebuild failed (still serving the previous index): " + message
                          : message));
        } catch (IOException | NoSuchElementException ex) {
          LOGGER.warn("Could not record failed build of '{}': {}", id, ex.getMessage());
        }
      }
    } finally {
      jobs.remove(id, job);
      for (Path p : new Path[] {work, indexDir}) {
        if (p == null) continue;
        try {
          FileOps.deleteTree(p);
        } catch (IOException e) {
          LOGGER.debug("Could not delete {}: {}", p, e.getMessage());
        }
      }
      if (store.find(id).isEmpty()) geocoder.drop(id);
    }
  }

  private static GeoBox extent(BuildResult result) {
    double[] e = result.extent();
    if (e == null) return null;
    // A margin so points on the edge are inside, and a single point is still a box.
    double pad = 0.001;
    return new GeoBox(
        Math.max(-180, e[0] - pad),
        Math.max(-90, e[1] - pad),
        Math.min(180, e[2] + pad),
        Math.min(90, e[3] + pad));
  }

  // ── Uploads ───────────────────────────────────────────────────────────

  /**
   * Stores an uploaded extract and starts a build.
   *
   * @throws IllegalArgumentException if the upload is not an OSM PBF or XML file
   * @throws IllegalStateException if the area is building
   */
  public GeocoderArea upload(String id, InputStream in) throws IOException {
    GeocoderArea area = store.find(id).orElseThrow(() -> notFound(id));
    if (jobs.containsKey(id)) {
      throw new IllegalStateException(
          "Geocoder area '" + id + "' is building; try again when it is done.");
    }
    files.receive(id, in);
    // An uploaded extract makes it an upload area.
    if (area.source() != Source.PBF_UPLOAD) {
      store.update(id, GeocoderArea::asUpload);
    }
    return build(id);
  }
}
