package org.lockard.xyztilecache.pmtilessource;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.lockard.xyztilecache.cache.TileStorage;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.BoundingBox;
import org.lockard.xyztilecache.model.PmtilesLayer;
import org.lockard.xyztilecache.model.TileLayerId;
import org.lockard.xyztilecache.store.LayerStore;
import org.lockard.xyztilecache.store.TileInventoryStore;
import org.lockard.xyztilecache.tools.ExternalTool;
import org.lockard.xyztilecache.tools.PmtilesCli;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Extracts areas of remote PMTiles archives with {@code pmtiles extract}, one at a time: {@link
 * #enqueue} never refuses, an extract waits its turn behind the ones asked for earlier. The queue
 * is this instance's; another instance on the same directory runs its own (they write different
 * files).
 */
@Service
public class PmtilesDownloader {

  private static final Logger LOGGER = LoggerFactory.getLogger(PmtilesDownloader.class);

  private static final String CANCELLED = "PMTiles download cancelled.";

  private final TileStorage storage;
  private final LayerStore layerStore;
  private final TileInventoryStore inventory;
  private final PmtilesSourceUrls sourceUrls;
  private final XyzConfiguration configuration;

  /**
   * The queue. One thread, because an extract is a long download; its own, because on the common
   * pool (one or two threads in a small container) it would stall everything else using it.
   */
  private final ExecutorService executor =
      Executors.newSingleThreadExecutor(
          Thread.ofPlatform().name("pmtiles-extract").daemon().factory());

  /** The extracts waiting or running, so a cancel can find them. */
  private final Set<Extract> extracts = ConcurrentHashMap.newKeySet();

  public PmtilesDownloader(
      TileStorage storage,
      LayerStore layerStore,
      TileInventoryStore inventory,
      PmtilesSourceUrls sourceUrls,
      XyzConfiguration configuration) {
    this.configuration = configuration;
    this.storage = storage;
    this.sourceUrls = sourceUrls;
    this.layerStore = layerStore;
    this.inventory = inventory;
  }

  @PreDestroy
  void shutdown() {
    extracts.forEach(Extract::cancel);
    executor.shutdownNow();
  }

  /**
   * Where the extract called {@code name} of a PMTiles layer (or STYLE sub-source) is stored. The
   * one rule: the downloader writes there, and everything that reports on an extract asks here.
   */
  public static Path extractPath(TileStorage storage, TileLayerId tileLayerId, String name) {
    Path dir = storage.layerDir(tileLayerId).toAbsolutePath().normalize();
    Path file = dir.resolve(name.replaceAll("[^a-zA-Z0-9_\\-.]", "_") + ".pmtiles").normalize();
    if (!file.startsWith(dir)) {
      throw new IllegalArgumentException("Not a valid extract name: " + name);
    }
    return file;
  }

  /**
   * Queues an extract of {@code layer}'s archive over {@code bbox}, to the lower of {@code maxZoom}
   * and the layer's own. The outcome is reported only through the returned future: the extract's
   * file, or a failure (also when cancelled).
   *
   * @param jobId what {@link #cancel} names; one job may queue several extracts
   * @param name names the file, see {@link #extractPath}
   * @param onStart run when the extract's turn comes; null for none
   */
  public CompletableFuture<Path> enqueue(
      String jobId,
      String name,
      BoundingBox bbox,
      int maxZoom,
      PmtilesLayer layer,
      Runnable onStart) {
    Extract extract = new Extract(jobId);
    extracts.add(extract);
    executor.execute(
        () -> {
          if (!extract.start()) {
            return; // cancelled while it waited; its future is already settled
          }
          try {
            if (onStart != null) {
              onStart.run();
            }
            extract.result.complete(doDownload(name, bbox, maxZoom, layer, extract));
          } catch (RuntimeException e) {
            LOGGER.error("PMTiles download failed for job '{}'", jobId, e);
            extract.result.completeExceptionally(e);
          } finally {
            extracts.remove(extract);
          }
        });
    return extract.result;
  }

  /**
   * Stops the extracts of {@code jobId}: a waiting one leaves the queue, the running one is killed
   * and its partial output deleted. Either way its future fails as cancelled.
   *
   * @return true if the job had an extract waiting or running
   */
  public boolean cancel(String jobId) {
    boolean found = false;
    for (Extract extract : extracts) {
      if (extract.jobId.equals(jobId)) {
        LOGGER.info("Cancelling pmtiles extract for job '{}'", jobId);
        if (extract.cancel()) {
          extracts.remove(extract);
        }
        found = true;
      }
    }
    return found;
  }

  /** Runs the extract, throwing {@link DownloadFailedException} if it does not produce a file. */
  private Path doDownload(
      String name, BoundingBox bbox, int maxZoom, PmtilesLayer layer, Extract current) {
    TileLayerId layerId = layer.tileLayerId();
    Path outputPath = extractPath(storage, layerId, name);

    try {
      Files.createDirectories(outputPath.getParent());
    } catch (IOException e) {
      throw new DownloadFailedException("Could not create download directory: " + e.getMessage());
    }

    // A re-run under the same preload name replaces an archive already counted, and every failure
    // path below deletes whatever is at outputPath. Both are byte deltas against this size.
    long previousSize = TileInventoryStore.sizeOrMissing(outputPath);

    String sourceUrl = sourceUrls.resolve(layer.urlTemplate());
    LOGGER.info("Starting pmtiles extract: source={} output={}", sourceUrl, outputPath);

    try {
      ExternalTool.Result result =
          ExternalTool.run(
              buildProcess(bbox, maxZoom, layer, outputPath),
              "pmtiles extract",
              current::attach,
              ExternalTool.TAIL_LINES);
      if (!result.ok()) {
        Files.deleteIfExists(outputPath);
        discardArchive(layerId, previousSize);
        // A killed process exits non-zero; report why it really stopped.
        if (current.isCancelled()) {
          throw new DownloadFailedException(CANCELLED);
        }
        throw new DownloadFailedException(
            "pmtiles extract failed (exit "
                + result.exit()
                + "): "
                + (result.text().isEmpty() ? "(no output)" : result.text()));
      }
    } catch (IOException | InterruptedException e) {
      try {
        Files.deleteIfExists(outputPath);
        discardArchive(layerId, previousSize);
      } catch (IOException ignored) {
      }
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      if (current.isCancelled()) {
        throw new DownloadFailedException(CANCELLED);
      }
      throw new DownloadFailedException(
          e instanceof ExternalTool.ToolUnavailableException
              ? "Could not start pmtiles extract process: " + e.getMessage()
              : "Error waiting for pmtiles extract: " + e.getMessage());
    }

    LOGGER.info("PMTiles download completed: {}", outputPath);
    // The archive holds many tiles in one file: it counts toward the layer's bytes, not its tile
    // count. A zero-exit extract that produced no file leaves nothing to count.
    long archiveSize = TileInventoryStore.sizeOrMissing(outputPath);
    if (archiveSize >= 0) {
      inventory.recordWrite(layerId.owner(), 0, archiveSize - Math.max(previousSize, 0));
    } else {
      discardArchive(layerId, previousSize);
    }
    // The new archive is opened, on every instance.
    layerStore.contentChanged(layerId.owner());
    return outputPath;
  }

  /** Removes a deleted archive's bytes from the layer total, if it had been counted. */
  private void discardArchive(TileLayerId layerId, long previousSize) {
    if (previousSize > 0) {
      inventory.recordWrite(layerId.owner(), 0, -previousSize);
    }
  }

  /**
   * One extract, waiting or running. {@link #start()} and {@link #cancel()} take turns, so a cancel
   * either keeps it from starting or finds it started; {@code cancelled} and {@code process} are
   * written in opposite orders by {@link #cancel()} and {@link #attach(Process)}, so the process is
   * never left running after a cancel.
   */
  private static final class Extract {
    private final String jobId;
    private final CompletableFuture<Path> result = new CompletableFuture<>();
    private boolean started;
    private volatile boolean cancelled;
    private volatile Process process;

    Extract(String jobId) {
      this.jobId = jobId;
    }

    /** Its turn has come; false if it was cancelled while waiting. */
    synchronized boolean start() {
      started = !cancelled;
      return started;
    }

    /** Publishes the started process, killing it immediately if a cancel already arrived. */
    void attach(Process startedProcess) {
      process = startedProcess;
      if (cancelled) {
        startedProcess.destroyForcibly();
      }
    }

    /**
     * @return true if it was still waiting, and so is finished now
     */
    synchronized boolean cancel() {
      cancelled = true;
      if (!started) {
        result.completeExceptionally(new DownloadFailedException(CANCELLED));
        return true;
      }
      Process current = process;
      if (current != null) {
        current.destroyForcibly();
      }
      return false;
    }

    boolean isCancelled() {
      return cancelled;
    }
  }

  /** A download that failed for a reported reason, as opposed to an unexpected bug. */
  static class DownloadFailedException extends RuntimeException {
    DownloadFailedException(String message) {
      super(message);
    }
  }

  ProcessBuilder buildProcess(BoundingBox bbox, int maxZoom, PmtilesLayer layer, Path outputPath) {
    // A job's maxZoom covers all its layers; the extract must not be asked for zoom levels beyond
    // this archive's own.
    int zoom = Math.min(PmtilesCli.requireValidMaxZoom(maxZoom), layer.maxZoom());
    return PmtilesCli.extract(
        configuration.getPmtilesCommand(),
        sourceUrls.resolve(layer.urlTemplate()),
        outputPath,
        bbox,
        0,
        zoom);
  }
}
