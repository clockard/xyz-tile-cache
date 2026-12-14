package org.lockard.xyztilecache.sync;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.lockard.xyztilecache.cache.TileWriter;
import org.lockard.xyztilecache.cache.UpstreamThrottle;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.config.XyzConfiguration.SyncSource;
import org.lockard.xyztilecache.model.BoundingBox;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.LayerChangedEvent;
import org.lockard.xyztilecache.store.LayerStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Pulls layers and tiles from other instances ({@code xyz.sync.sources}): the layer definitions
 * from their {@code /layers}, then per layer the tiles changed since the last pull ({@code
 * /sync/manifest}), fetched in batches ({@code /sync/tiles}) and written with their original
 * modification times.
 *
 * <p>Built for intermittent links: a pull that dies part way resumes cheaply, because tiles already
 * here with the same or a newer time are skipped, and a layer's cursor only advances once all its
 * tiles are in. Nothing local is ever deleted. Runs on a schedule per source and on request ({@code
 * POST /sync/run}), one pull per source at a time.
 */
@Service
public class SyncService {

  private static final Logger LOGGER = LoggerFactory.getLogger(SyncService.class);

  /** Where a source stands; returned by {@code GET /sync/status}. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record SourceStatus(
      String name,
      String url,
      String state,
      Instant lastRunAt,
      Instant lastSuccessAt,
      long tilesPulled,
      long bytesPulled,
      Map<String, String> layers,
      String error) {}

  private final XyzConfiguration configuration;
  private final LayerStore layerStore;
  private final TileWriter tileWriter;
  private final SyncCursorStore cursors;
  private final ObjectMapper mapper;
  private final ApplicationEventPublisher events;
  private final ObjectProvider<TaskScheduler> scheduler;
  private final UpstreamThrottle identity;
  private final HttpClient client =
      HttpClient.newBuilder()
          .followRedirects(HttpClient.Redirect.NORMAL)
          .connectTimeout(Duration.ofSeconds(10))
          .build();
  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
  private final Map<String, Run> runs = new ConcurrentHashMap<>();

  public SyncService(
      XyzConfiguration configuration,
      LayerStore layerStore,
      TileWriter tileWriter,
      SyncCursorStore cursors,
      ObjectMapper mapper,
      ApplicationEventPublisher events,
      ObjectProvider<TaskScheduler> scheduler,
      UpstreamThrottle identity) {
    this.configuration = configuration;
    this.layerStore = layerStore;
    this.tileWriter = tileWriter;
    this.cursors = cursors;
    this.mapper = mapper;
    this.events = events;
    this.scheduler = scheduler;
    this.identity = identity;
  }

  @PostConstruct
  void schedule() {
    for (SyncSource source : configuration.getSync().getSources()) {
      if (source.getName() == null || source.getName().isBlank() || source.getUrl() == null) {
        LOGGER.warn("Ignoring xyz.sync source without a name or url: {}", source.getUrl());
        continue;
      }
      runs.put(source.getName(), new Run(source));
      if (source.getSchedule().isBlank()) continue;
      TaskScheduler s = scheduler.getIfAvailable();
      if (s == null) {
        LOGGER.warn("No task scheduler: sync source '{}' runs only on request.", source.getName());
        continue;
      }
      s.schedule(() -> start(source.getName()), new CronTrigger(source.getSchedule()));
      LOGGER.info("Sync source '{}' scheduled: {}", source.getName(), source.getSchedule());
    }
  }

  @PreDestroy
  void shutdown() {
    executor.shutdownNow();
  }

  public List<SourceStatus> status() {
    return runs.values().stream().map(Run::status).toList();
  }

  /**
   * Starts a pull of {@code name} (all sources when null) unless one is already running.
   *
   * @throws NoSuchElementException for an unknown source
   */
  public List<SourceStatus> runNow(String name) {
    if (name != null && !runs.containsKey(name)) {
      throw new NoSuchElementException("No sync source '" + name + "'");
    }
    for (String n : name == null ? List.copyOf(runs.keySet()) : List.of(name)) {
      start(n);
    }
    return status();
  }

  private void start(String name) {
    Run run = runs.get(name);
    if (run == null || !run.begin()) return;
    executor.submit(
        () -> {
          try {
            pull(run);
          } catch (Exception e) {
            run.finish("FAILED", e.getMessage());
            LOGGER.warn("Sync from '{}' failed: {}", name, e.getMessage(), e);
          }
        });
  }

  /** Runs a pull on the calling thread (tests, and the executor). */
  void pull(Run run) throws IOException, InterruptedException {
    SyncSource source = run.source;
    List<Layer> remote;
    try {
      remote = remoteLayers(source);
    } catch (IOException e) {
      // No link right now: not an error worth more than a status.
      run.finish("UNREACHABLE", e.getMessage());
      LOGGER.info("Sync source '{}' unreachable: {}", source.getName(), e.getMessage());
      return;
    }
    String firstError = null;
    for (Layer layer : remote) {
      String id = layer.effectiveId();
      if (!source.getLayers().isEmpty() && !source.getLayers().contains(id)) continue;
      if (!SyncSupport.isSyncable(layer)) {
        run.layer(id, "skipped: " + layer.sourceType() + " layers are not synced");
        continue;
      }
      try {
        if (!ensureLocalLayer(source, layer, run)) continue;
        pullLayer(source, id, run);
      } catch (IOException | RuntimeException e) {
        run.layer(id, "failed: " + e.getMessage());
        if (firstError == null) firstError = id + ": " + e.getMessage();
        LOGGER.warn("Sync of layer '{}' from '{}' failed.", id, source.getName(), e);
      }
    }
    run.finish(firstError == null ? "OK" : "FAILED", firstError);
  }

  /** Creates or updates the local layer as configured; false when the layer must be skipped. */
  private boolean ensureLocalLayer(SyncSource source, Layer remote, Run run) throws IOException {
    String id = remote.effectiveId();
    Layer local = layerStore.getLayers().get(id);
    if (local == null) {
      if (!source.isCreateLayers()) {
        run.layer(id, "skipped: not here (createLayers is false)");
        return false;
      }
      layerStore.addLayer(remote);
      LOGGER.info("Sync '{}': created layer '{}'.", source.getName(), id);
      return true;
    }
    boolean sameSource =
        local.sourceType() == remote.sourceType()
            && Objects.equals(local.urlTemplate(), remote.urlTemplate());
    if (!local.equals(remote) && source.isUpdateLayers()) {
      layerStore.updateLayer(id, remote);
      if (!sameSource) {
        // Its tiles were dropped with the old source: start over.
        cursors.save(source.getName(), id, 0);
      }
      return true;
    }
    if (!sameSource) {
      run.layer(id, "skipped: a local layer with this id has a different source");
      return false;
    }
    return true;
  }

  private void pullLayer(SyncSource source, String layerId, Run run)
      throws IOException, InterruptedException {
    long since = cursors.since(source.getName(), layerId);
    StringBuilder q = new StringBuilder("/sync/manifest?layer=").append(enc(layerId));
    q.append("&since=").append(since);
    BoundingBox b = source.getBoundingBox();
    if (b != null) {
      q.append("&bbox=")
          .append(
              enc(
                  String.format(
                      Locale.US,
                      "%f,%f,%f,%f",
                      b.getWest(),
                      b.getSouth(),
                      b.getEast(),
                      b.getNorth())));
    }
    if (source.getMinZoom() != null) q.append("&minZoom=").append(source.getMinZoom());
    if (source.getMaxZoom() != null) q.append("&maxZoom=").append(source.getMaxZoom());

    HttpResponse<InputStream> manifest =
        client.send(
            request(source, q.toString()).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
    if (manifest.statusCode() != 200) {
      String body = new String(manifest.body().readAllBytes(), StandardCharsets.UTF_8);
      throw new IOException("manifest: HTTP " + manifest.statusCode() + " " + body.strip());
    }
    long serverTime =
        manifest
            .headers()
            .firstValue(SyncSupport.SERVER_TIME_HEADER)
            .map(Long::parseLong)
            .orElseThrow(
                () -> new IOException("manifest has no " + SyncSupport.SERVER_TIME_HEADER));

    Path layerDir = Paths.get(configuration.getBaseTileDirectory()).resolve(layerId);
    Map<String, Long> batch = new LinkedHashMap<>();
    long[] totals = {0, 0}; // tiles, bytes for this layer
    long started = System.nanoTime();
    try (BufferedReader lines =
        new BufferedReader(new InputStreamReader(manifest.body(), StandardCharsets.UTF_8))) {
      String line;
      while ((line = lines.readLine()) != null) {
        if (line.isBlank()) continue;
        JsonNode entry = mapper.readTree(line);
        String path = entry.get("path").asString();
        long mtime = entry.get("mtime").asLong();
        long size = entry.get("size").asLong();
        if (!SyncSupport.TILE_PATH.matcher(path).matches()) continue;
        if (upToDate(layerDir.resolve(path), mtime, size)) continue;
        batch.put(path, mtime);
        if (batch.size() >= Math.clamp(source.getBatchSize(), 1, SyncSupport.MAX_BATCH)) {
          fetchBatch(source, layerId, batch, totals, run, started);
          batch.clear();
        }
      }
    }
    if (!batch.isEmpty()) fetchBatch(source, layerId, batch, totals, run, started);
    cursors.save(source.getName(), layerId, serverTime);
    if (totals[0] > 0) {
      // Tiles that were already here may have been replaced: drop in-memory copies.
      events.publishEvent(new LayerChangedEvent(layerId, LayerChangedEvent.Kind.TILES_PURGED));
    }
    run.layer(layerId, totals[0] + " tile(s), " + totals[1] + " bytes");
    LOGGER.info(
        "Sync '{}' layer '{}': {} tile(s), {} bytes.",
        source.getName(),
        layerId,
        totals[0],
        totals[1]);
  }

  private static boolean upToDate(Path file, long mtime, long size) {
    try {
      return Files.size(file) == size && Files.getLastModifiedTime(file).toMillis() >= mtime;
    } catch (IOException e) {
      return false;
    }
  }

  private void fetchBatch(
      SyncSource source,
      String layerId,
      Map<String, Long> batch,
      long[] totals,
      Run run,
      long startedNanos)
      throws IOException, InterruptedException {
    byte[] body =
        mapper.writeValueAsBytes(
            Map.of("layer", layerId, "paths", new ArrayList<>(batch.keySet())));
    HttpResponse<InputStream> response =
        client.send(
            request(source, "/sync/tiles")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build(),
            HttpResponse.BodyHandlers.ofInputStream());
    if (response.statusCode() != 200) {
      String text = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
      throw new IOException("tiles: HTTP " + response.statusCode() + " " + text.strip());
    }
    try (ZipInputStream zip = new ZipInputStream(response.body())) {
      ZipEntry entry;
      while ((entry = zip.getNextEntry()) != null) {
        String path = entry.getName();
        Long mtime = batch.get(path);
        if (mtime == null || !SyncSupport.TILE_PATH.matcher(path).matches()) continue;
        byte[] data = zip.readAllBytes();
        if (!tileWriter.writeSynced(layerId, path, data, mtime)) {
          throw new IOException("disk is below xyz.minFreeDiskBytes; sync stopped");
        }
        totals[0]++;
        totals[1] += data.length;
        run.pulled(data.length);
      }
    }
    throttle(source, totals[1], startedNanos);
  }

  /** Sleeps so the layer's average rate stays under {@code maxBytesPerSecond}. */
  private static void throttle(SyncSource source, long bytes, long startedNanos)
      throws InterruptedException {
    long rate = source.getMaxBytesPerSecond();
    if (rate <= 0) return;
    long dueNanos = (long) (bytes * 1e9 / rate);
    long elapsed = System.nanoTime() - startedNanos;
    if (dueNanos > elapsed) {
      Thread.sleep(Duration.ofNanos(dueNanos - elapsed));
    }
  }

  private List<Layer> remoteLayers(SyncSource source) throws IOException, InterruptedException {
    HttpResponse<byte[]> response =
        client.send(
            request(source, "/layers").GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    if (response.statusCode() != 200) {
      throw new IOException("GET /layers answered HTTP " + response.statusCode());
    }
    return mapper.readValue(response.body(), new TypeReference<List<Layer>>() {});
  }

  private HttpRequest.Builder request(SyncSource source, String pathAndQuery) {
    String base = source.getUrl().replaceAll("/+$", "");
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create(base + pathAndQuery))
            .timeout(Duration.ofMinutes(5))
            .header("User-Agent", identity.userAgent());
    if (!source.getToken().isBlank()) {
      b.header("Authorization", "Bearer " + source.getToken().trim());
    }
    return b;
  }

  private static String enc(String s) {
    return URLEncoder.encode(s, StandardCharsets.UTF_8);
  }

  /** Mutable progress of one source. */
  static final class Run {
    final SyncSource source;
    private String state = "IDLE";
    private Instant lastRunAt;
    private Instant lastSuccessAt;
    private long tiles;
    private long bytes;
    private String error;
    private final Map<String, String> layers = new HashMap<>();

    Run(SyncSource source) {
      this.source = source;
    }

    synchronized boolean begin() {
      if ("RUNNING".equals(state)) return false;
      state = "RUNNING";
      lastRunAt = Instant.now();
      tiles = 0;
      bytes = 0;
      error = null;
      layers.clear();
      return true;
    }

    synchronized void pulled(long n) {
      tiles++;
      bytes += n;
    }

    synchronized void layer(String id, String result) {
      layers.put(id, result);
    }

    synchronized void finish(String outcome, String message) {
      state = outcome;
      error = message;
      if ("OK".equals(outcome)) lastSuccessAt = Instant.now();
    }

    synchronized SourceStatus status() {
      return new SourceStatus(
          source.getName(),
          source.getUrl(),
          state,
          lastRunAt,
          lastSuccessAt,
          tiles,
          bytes,
          new java.util.TreeMap<>(layers),
          error);
    }
  }

  /** Pulls {@code name} on the calling thread and returns its status (tests, scripts). */
  SourceStatus runBlocking(String name) throws IOException, InterruptedException {
    Run run = runs.get(name);
    if (run == null) throw new NoSuchElementException("No sync source '" + name + "'");
    if (!run.begin()) return run.status();
    try {
      pull(run);
    } catch (IOException | RuntimeException e) {
      run.finish("FAILED", e.getMessage());
      throw e;
    }
    return run.status();
  }
}
