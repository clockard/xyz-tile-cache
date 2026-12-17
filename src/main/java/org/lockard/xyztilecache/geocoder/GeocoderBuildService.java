package org.lockard.xyztilecache.geocoder;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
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
import org.lockard.xyztilecache.cache.UpstreamThrottle;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.geocoder.GeocoderArea.GeoBox;
import org.lockard.xyztilecache.geocoder.GeocoderArea.Source;
import org.lockard.xyztilecache.geocoder.GeocoderArea.Status;
import org.lockard.xyztilecache.model.BoundingBox;
import org.lockard.xyztilecache.model.GeocodeOptions;
import org.lockard.xyztilecache.model.InitDownloadFinishedEvent;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.Preload;
import org.lockard.xyztilecache.model.PreloadFinishedEvent;
import org.lockard.xyztilecache.service.PreloadService;
import org.lockard.xyztilecache.store.PreloadStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

/**
 * Creates geocoder areas and builds their gazetteers in the background, one build at a time (a
 * build holds a large extract's admin polygons and streets in memory). A failed rebuild keeps the
 * previous index serving.
 */
@Service
public class GeocoderBuildService {

  private static final Logger LOGGER = LoggerFactory.getLogger(GeocoderBuildService.class);

  static final String PBF_FILE = "source.osm.pbf";
  static final String XML_FILE = "source.osm";

  private final XyzConfiguration configuration;
  private final GeocoderAreaStore store;
  private final GeocoderService geocoder;
  private final UpstreamThrottle throttle;
  private final ObjectProvider<VectorTileGazetteerBuilder> vectorBuilder;
  private ObjectProvider<PreloadService> preloads;
  private ObjectProvider<PreloadStore> preloadStore;

  /** The preload machinery that downloads PMTiles extracts (optional for unit tests). */
  @org.springframework.beans.factory.annotation.Autowired
  void setPreloads(
      ObjectProvider<PreloadService> preloads, ObjectProvider<PreloadStore> preloadStore) {
    this.preloads = preloads;
    this.preloadStore = preloadStore;
  }

  private final HttpClient http;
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
      UpstreamThrottle throttle,
      ObjectProvider<VectorTileGazetteerBuilder> vectorBuilder) {
    this.configuration = configuration;
    this.store = store;
    this.geocoder = geocoder;
    this.throttle = throttle;
    this.vectorBuilder = vectorBuilder;
    this.http =
        HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(30))
            .build();
  }

  @PreDestroy
  void shutdown() {
    jobs.values().forEach(Job::cancel);
    executor.shutdownNow();
  }

  /**
   * Builds that were running or waiting on a preload when the instance stopped will never finish:
   * mark them failed, and clear their scratch files.
   */
  @EventListener(ApplicationReadyEvent.class)
  public void recoverInterrupted() {
    for (GeocoderArea a : store.list()) {
      boolean interrupted =
          a.status() == Status.BUILDING || (a.status() == Status.PENDING && a.preloadId() != null);
      if (interrupted && !jobs.containsKey(a.id())) {
        try {
          store.update(
              a.id(),
              x ->
                  x.withStatus(
                          geocoder.currentIndexDir(a.id()).isPresent()
                              ? Status.READY
                              : Status.FAILED,
                          "Build interrupted by a restart; build again.")
                      .withPreload(null));
        } catch (IOException | NoSuchElementException e) {
          LOGGER.warn("Could not mark geocoder area {} failed: {}", a.id(), e.getMessage());
        }
      }
      cleanScratch(a.id());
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
          GeocoderService.deleteTree(child);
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
   * Creates an area. PBF_URL and VECTOR_TILES areas start building unless {@code build} is false;
   * PBF_UPLOAD areas wait for their extract.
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
    GeocoderArea area =
        validate(
            new GeocoderArea(
                id,
                name,
                r.bbox(),
                r.source(),
                blankToNull(r.pbfUrl()),
                blankToNull(r.vectorLayerId()),
                r.vectorMaxZoom(),
                r.allowedUsers(),
                r.allowedGroups(),
                Status.PENDING,
                null,
                0,
                null,
                null));
    boolean buildNow = area.source() != Source.PBF_UPLOAD && !Boolean.FALSE.equals(r.build());
    if (buildNow && area.source() == Source.VECTOR_TILES && downloadsAsExtract(area)) {
      return createWithExtract(area);
    }
    store.add(area);
    LOGGER.info("Created geocoder area '{}' ({}).", id, area.source());
    if (buildNow) {
      return build(id);
    }
    return area;
  }

  /** Changes name, ACL or source settings. Takes effect for queries now, for data on next build. */
  public GeocoderArea update(String id, AreaRequest r) throws IOException {
    GeocoderArea current = store.find(id).orElseThrow(() -> notFound(id));
    GeocoderArea changed =
        validate(
            new GeocoderArea(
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
                r.allowedGroups() == null ? current.allowedGroups() : r.allowedGroups(),
                current.status(),
                current.error(),
                current.featureCount(),
                current.builtAt(),
                current.preloadId()));
    return store.update(
        id,
        stored ->
            new GeocoderArea(
                id,
                changed.name(),
                changed.bbox(),
                changed.source(),
                changed.pbfUrl(),
                changed.vectorLayerId(),
                changed.vectorMaxZoom(),
                changed.allowedUsers(),
                changed.allowedGroups(),
                stored.status(),
                stored.error(),
                stored.featureCount(),
                stored.builtAt(),
                stored.preloadId()));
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

  GeocoderArea validate(GeocoderArea a) {
    if (a.source() == null) {
      throw new IllegalArgumentException("source must be PBF_URL, PBF_UPLOAD or VECTOR_TILES.");
    }
    if (a.bbox() != null) a.bbox().validated();
    switch (a.source()) {
      case PBF_URL -> {
        if (a.pbfUrl() == null) throw new IllegalArgumentException("pbfUrl is required.");
        URI uri;
        try {
          uri = URI.create(a.pbfUrl());
        } catch (IllegalArgumentException e) {
          throw new IllegalArgumentException("pbfUrl is not a valid URL.");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https") || uri.getHost() == null) {
          throw new IllegalArgumentException("pbfUrl must be an http(s) URL.");
        }
      }
      case PBF_UPLOAD -> {}
      case VECTOR_TILES -> {
        if (a.bbox() == null) {
          throw new IllegalArgumentException("bbox is required for VECTOR_TILES areas.");
        }
        VectorTileGazetteerBuilder vector = vectorBuilder.getIfAvailable();
        if (vector == null)
          throw new IllegalArgumentException("Vector-tile harvesting is not available.");
        vector.validate(a);
      }
    }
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

  private boolean downloadsAsExtract(GeocoderArea area) {
    VectorTileGazetteerBuilder vector = vectorBuilder.getIfAvailable();
    return vector != null
        && preloads != null
        && preloads.getIfAvailable() != null
        && vector.downloadsAsExtract(area);
  }

  /**
   * A VECTOR_TILES area over a remote PMTiles layer: rather than fetching its tiles one by one,
   * download the area as one PMTiles extract (a preload, listed under Downloads) and build once
   * that has finished ({@link #onPreloadFinished}).
   *
   * @throws IllegalStateException if another PMTiles download is running
   */
  private GeocoderArea createWithExtract(GeocoderArea area) throws IOException {
    GeoBox b = area.bbox();
    BoundingBox bbox = new BoundingBox();
    bbox.setWest(b.west());
    bbox.setSouth(b.south());
    bbox.setEast(b.east());
    bbox.setNorth(b.north());
    int zoom = vectorBuilder.getObject().harvestZoom(area);
    Preload preload =
        preloads
            .getObject()
            .submit(
                area.name(),
                bbox,
                zoom,
                java.util.Set.of(area.vectorLayerId()),
                area.allowedUsers(),
                area.allowedGroups());
    if (preload == null) {
      throw new IllegalArgumentException(
          "Layer '" + area.vectorLayerId() + "' cannot be downloaded.");
    }
    GeocoderArea waiting = area.withPreload(preload.getId());
    store.add(waiting);
    LOGGER.info(
        "Geocoder area '{}': downloading a PMTiles extract of '{}' to zoom {} (preload {}).",
        area.id(),
        area.vectorLayerId(),
        zoom,
        preload.getId());
    // A very fast download may have finished before the area was stored.
    PreloadStore preloadsOnDisk = preloadStore == null ? null : preloadStore.getIfAvailable();
    if (preloadsOnDisk != null) {
      preloadsOnDisk
          .findById(preload.getId())
          .filter(
              p -> p.getStatus() == Preload.Status.DONE || p.getStatus() == Preload.Status.FAILED)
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
      throw new IllegalArgumentException("geocode.source must be VECTOR_TILES or PBF_URL.");
    }
    if (source == Source.PBF_UPLOAD) {
      throw new IllegalArgumentException("geocode.source must be VECTOR_TILES or PBF_URL.");
    }
    if (source == Source.VECTOR_TILES
        && (options.getLayerId() == null || !preloadLayers.contains(options.getLayerId()))) {
      throw new IllegalArgumentException("geocode.layerId must be one of the preloaded layers.");
    }
    Integer zoom = options.getVectorMaxZoom();
    if (source == Source.VECTOR_TILES && zoom == null) {
      zoom = Math.min(maxZoom, VectorTileGazetteerBuilder.DEFAULT_ZOOM);
    }
    AreaRequest request =
        new AreaRequest(
            null,
            preloadName,
            new GeoBox(bbox.getWest(), bbox.getSouth(), bbox.getEast(), bbox.getNorth()),
            source,
            options.getPbfUrl(),
            source == Source.VECTOR_TILES ? options.getLayerId() : null,
            source == Source.VECTOR_TILES ? zoom : null,
            allowedUsers,
            allowedGroups,
            null);
    validate(toArea("preview", request));
    return request;
  }

  /**
   * Creates the area for a submitted preload. A VECTOR_TILES area waits for the preload to fetch
   * its tiles ({@link #onPreloadFinished}); a PBF_URL area builds right away.
   */
  public GeocoderArea createForPreload(String preloadId, AreaRequest request) throws IOException {
    String id = uniqueId(request.name());
    GeocoderArea area = validate(toArea(id, request));
    if (area.source() == Source.VECTOR_TILES) {
      area = area.withPreload(preloadId);
      store.add(area);
      LOGGER.info("Geocoder area '{}' waits for preload {}.", id, preloadId);
      return area;
    }
    store.add(area);
    return build(id);
  }

  private static GeocoderArea toArea(String id, AreaRequest r) {
    return new GeocoderArea(
        id,
        r.name() == null || r.name().isBlank() ? id : r.name().trim(),
        r.bbox(),
        r.source(),
        blankToNull(r.pbfUrl()),
        blankToNull(r.vectorLayerId()),
        r.vectorMaxZoom(),
        r.allowedUsers(),
        r.allowedGroups(),
        Status.PENDING,
        null,
        0,
        null,
        null);
  }

  /** Builds the areas waiting on a finished preload (or fails them if it failed). */
  @EventListener
  public void onPreloadFinished(PreloadFinishedEvent event) {
    Preload preload = event.preload();
    for (GeocoderArea a : store.list()) {
      if (!preload.getId().equals(a.preloadId()) || a.status() != Status.PENDING) continue;
      try {
        if (preload.getStatus() == Preload.Status.DONE) {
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

  // ── World-wide startup downloads ────────────────────────────────────────

  /** The whole Web Mercator world. */
  static final GeoBox WORLD = new GeoBox(-180, -85.0511, 180, 85.0511);

  /** The area made from {@code layerId}'s world-wide startup download. */
  static String worldAreaId(String layerId) {
    String id = layerId.length() > 58 ? layerId.substring(0, 58) : layerId;
    return id + "-world";
  }

  /**
   * Makes a vector layer's world-wide startup download searchable: creates {@code {layer}-world}
   * (the layer's ACL, harvested at the download's zoom), or rebuilds it when the download is newer
   * than its index. Off with {@code xyz.geocoder.indexInitDownloads=false}.
   */
  @EventListener
  public void onInitDownload(InitDownloadFinishedEvent event) {
    XyzConfiguration.Geocoder settings = configuration.getGeocoder();
    if (!settings.isEnabled() || !settings.isIndexInitDownloads()) return;
    VectorTileGazetteerBuilder vector = vectorBuilder.getIfAvailable();
    Layer layer = event.layer();
    if (vector == null || !vector.isVector(layer)) return;
    String id = worldAreaId(layer.effectiveId());
    try {
      GeocoderArea existing = store.find(id).orElse(null);
      if (existing != null) {
        boolean current =
            existing.builtAt() != null
                && !existing.builtAt().isBefore(event.dataTime())
                && Integer.valueOf(event.zoom()).equals(existing.vectorMaxZoom());
        if (current || jobs.containsKey(id)) return;
        store.update(
            id,
            a ->
                new GeocoderArea(
                    a.id(),
                    a.name(),
                    a.bbox(),
                    a.source(),
                    a.pbfUrl(),
                    a.vectorLayerId(),
                    event.zoom(),
                    a.allowedUsers(),
                    a.allowedGroups(),
                    a.status(),
                    a.error(),
                    a.featureCount(),
                    a.builtAt(),
                    a.preloadId()));
        LOGGER.info("Rebuilding geocoder area '{}' from the newer world download.", id);
      } else {
        String name = (layer.name() == null ? layer.effectiveId() : layer.name()) + " (world)";
        GeocoderArea area =
            validate(
                new GeocoderArea(
                    id,
                    name,
                    WORLD,
                    Source.VECTOR_TILES,
                    null,
                    layer.effectiveId(),
                    event.zoom(),
                    layer.allowedUsers(),
                    layer.allowedGroups(),
                    Status.PENDING,
                    null,
                    0,
                    null,
                    null));
        store.add(area);
        LOGGER.info(
            "Indexing the world download of '{}' as geocoder area '{}'.", layer.effectiveId(), id);
      }
      build(id);
    } catch (IOException | RuntimeException e) {
      LOGGER.warn(
          "Could not index the world download of '{}': {}", layer.effectiveId(), e.getMessage());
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
    if (area.source() == Source.PBF_UPLOAD && sourceFile(id).isEmpty()) {
      throw new IllegalStateException(
          "Upload an OSM extract first (POST /geocoder/areas/" + id + "/upload).");
    }
    Job job = new Job();
    if (jobs.putIfAbsent(id, job) != null) {
      throw new IllegalStateException("Geocoder area '" + id + "' is already building.");
    }
    try {
      area = store.update(id, a -> a.withStatus(Status.PENDING, null).withPreload(null));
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
        result =
            switch (area.source()) {
              case PBF_URL -> buildPbf(area, download(area, job), work, writer, job);
              case PBF_UPLOAD ->
                  buildPbf(
                      area,
                      sourceFile(id)
                          .orElseThrow(() -> new IOException("The uploaded extract is gone.")),
                      work,
                      writer,
                      job);
              case VECTOR_TILES -> vectorBuilder.getObject().build(area, writer, job);
            };
        job.update("writing index", 0, 0);
        writer.close();
      } catch (Exception e) {
        writer.abort();
        throw e;
      }
      if (job.cancelled || store.find(id).isEmpty()) {
        GeocoderService.deleteTree(indexDir);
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
          GeocoderService.deleteTree(p);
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

  private BuildResult buildPbf(
      GeocoderArea area, Path source, Path work, GeocoderIndex.Writer writer, BuildProgress job)
      throws IOException, InterruptedException {
    Path osmconf;
    String configured = configuration.getGeocoder().getOsmconf();
    if (configured != null && !configured.isBlank()) {
      osmconf = Paths.get(configured);
    } else {
      osmconf = work.resolve("osmconf.ini");
      try (InputStream in = new ClassPathResource("geocoder/osmconf.ini").getInputStream()) {
        Files.copy(in, osmconf, StandardCopyOption.REPLACE_EXISTING);
      }
    }
    PbfGazetteerBuilder builder =
        new PbfGazetteerBuilder(configuration.getGeocoder().getOgr2ogrCommand(), osmconf);
    return builder.build(source, area.bbox(), work, writer, job);
  }

  // ── Extracts ────────────────────────────────────────────────────────────

  /** The area's extract on disk, if any. */
  public Optional<Path> sourceFile(String id) {
    Path dir = geocoder.areaDir(id);
    for (String name : List.of(PBF_FILE, XML_FILE)) {
      if (Files.isRegularFile(dir.resolve(name))) return Optional.of(dir.resolve(name));
    }
    return Optional.empty();
  }

  /**
   * Downloads a PBF_URL area's extract (replacing the previous one once complete). Offline, or if
   * the download fails, the extract already on disk is used.
   */
  Path download(GeocoderArea area, Job job) throws IOException, InterruptedException {
    Optional<Path> existing = sourceFile(area.id());
    if (configuration.isOffline()) {
      return existing.orElseThrow(
          () -> new IOException("Offline mode: cannot download " + area.pbfUrl() + "."));
    }
    Path dir = geocoder.areaDir(area.id());
    Files.createDirectories(dir);
    Path tmp = dir.resolve("download.tmp");
    try {
      HttpRequest request =
          HttpRequest.newBuilder(URI.create(area.pbfUrl()))
              .GET()
              .header("User-Agent", throttle.userAgent())
              .build();
      HttpResponse<InputStream> response =
          http.send(request, HttpResponse.BodyHandlers.ofInputStream());
      try (InputStream in = response.body()) {
        if (response.statusCode() != 200) {
          throw new IOException(
              "Download of " + area.pbfUrl() + " answered HTTP " + response.statusCode() + ".");
        }
        long total = response.headers().firstValueAsLong("Content-Length").orElse(0);
        copy(in, tmp, total, job, "downloading");
      }
      return install(area.id(), tmp);
    } catch (IOException e) {
      Files.deleteIfExists(tmp);
      if (job.cancelled) throw new InterruptedException("Build cancelled.");
      if (existing.isPresent()) {
        LOGGER.warn(
            "Download of {} failed ({}); building from the previous extract.",
            area.pbfUrl(),
            e.getMessage());
        return existing.get();
      }
      throw e;
    }
  }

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
    Path dir = geocoder.areaDir(id);
    Files.createDirectories(dir);
    Path tmp = dir.resolve("upload.tmp");
    try {
      copy(in, tmp, 0, null, null);
      install(id, tmp);
    } finally {
      Files.deleteIfExists(tmp);
    }
    if (area.source() != Source.PBF_UPLOAD) {
      store.update(
          id,
          a ->
              new GeocoderArea(
                  a.id(),
                  a.name(),
                  a.bbox(),
                  Source.PBF_UPLOAD,
                  null,
                  null,
                  null,
                  a.allowedUsers(),
                  a.allowedGroups(),
                  a.status(),
                  a.error(),
                  a.featureCount(),
                  a.builtAt(),
                  a.preloadId()));
    }
    return build(id);
  }

  private void copy(InputStream in, Path target, long total, Job job, String phase)
      throws IOException {
    Path base = Paths.get(configuration.getBaseTileDirectory());
    byte[] buffer = new byte[1 << 16];
    long written = 0;
    try (OutputStream out = Files.newOutputStream(target)) {
      int read;
      while ((read = in.read(buffer)) != -1) {
        out.write(buffer, 0, read);
        written += read;
        if ((written & ((1 << 24) - 1)) < read) {
          if (Files.getFileStore(base).getUsableSpace() < configuration.getMinFreeDiskBytes()) {
            throw new IOException("Not enough free disk space for the extract.");
          }
          if (job != null) {
            if (job.cancelled) throw new IOException("Build cancelled.");
            job.update(phase, written, total);
          }
        }
      }
    }
  }

  /** Moves a verified extract into place as {@code source.osm.pbf} or {@code source.osm}. */
  private Path install(String id, Path tmp) throws IOException {
    String kind = sniff(tmp);
    Path dir = geocoder.areaDir(id);
    Path target = dir.resolve(kind.equals("pbf") ? PBF_FILE : XML_FILE);
    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
    Files.deleteIfExists(dir.resolve(kind.equals("pbf") ? XML_FILE : PBF_FILE));
    return target;
  }

  /**
   * {@code pbf} or {@code xml}, from the first bytes.
   *
   * @throws IllegalArgumentException for anything else
   */
  static String sniff(Path file) throws IOException {
    byte[] head;
    try (InputStream in = Files.newInputStream(file)) {
      head = in.readNBytes(64);
    }
    // PBF: a 4-byte big-endian BlobHeader length, then field 1 (type) = "OSMHeader".
    if (head.length > 16 && head[4] == 0x0A && head[5] == 9) {
      String type = new String(head, 6, 9, StandardCharsets.US_ASCII);
      if (type.equals("OSMHeader")) return "pbf";
    }
    String text = new String(head, StandardCharsets.UTF_8).replace("﻿", "").stripLeading();
    if (text.startsWith("<?xml") || text.startsWith("<osm")) return "xml";
    if (head.length > 2 && (head[0] & 0xff) == 0x1f && (head[1] & 0xff) == 0x8b
        || head.length > 2 && head[0] == 'B' && head[1] == 'Z' && head[2] == 'h') {
      throw new IllegalArgumentException(
          "Compressed .osm files are not supported; use an .osm.pbf extract (or uncompress it).");
    }
    throw new IllegalArgumentException("Not an OSM extract: expected an .osm.pbf or .osm file.");
  }
}
