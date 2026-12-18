package org.lockard.xyztilecache.pmtilessource;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.Preload;
import org.lockard.xyztilecache.service.PreloadService;
import org.lockard.xyztilecache.store.LayerStore;
import org.lockard.xyztilecache.store.TileInventoryStore;
import org.lockard.xyztilecache.style.StyleSource;
import org.lockard.xyztilecache.tools.ExternalTool;
import org.lockard.xyztilecache.tools.PmtilesCli;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class PmtilesDownloader {

  private static final Logger LOGGER = LoggerFactory.getLogger(PmtilesDownloader.class);

  private final XyzConfiguration xyzConfig;
  private final LayerStore layerStore;
  private final TileInventoryStore inventory;
  private final PmtilesSourceUrls sourceUrls;

  private final AtomicBoolean downloadInProgress = new AtomicBoolean(false);

  /**
   * Extracts run on their own thread: they block for as long as the download takes, which on the
   * common pool (one or two threads in a small container) would stall everything else using it.
   */
  private final ExecutorService executor =
      Executors.newSingleThreadExecutor(
          Thread.ofPlatform().name("pmtiles-extract").daemon().factory());

  /** The download currently running, so a delete can kill its external process. */
  private final AtomicReference<RunningDownload> running = new AtomicReference<>();

  public PmtilesDownloader(
      XyzConfiguration xyzConfig,
      LayerStore layerStore,
      TileInventoryStore inventory,
      PmtilesSourceUrls sourceUrls) {
    this.sourceUrls = sourceUrls;
    this.xyzConfig = xyzConfig;
    this.layerStore = layerStore;
    this.inventory = inventory;
  }

  @PreDestroy
  void shutdown() {
    RunningDownload current = running.get();
    if (current != null) {
      current.cancel();
    }
    executor.shutdownNow();
  }

  public boolean isDownloadInProgress() {
    return downloadInProgress.get();
  }

  /**
   * Kills the extract for {@code preloadId} if it is the one currently running. The process is
   * destroyed, its partial output deleted by the normal failure path, and the download reported as
   * cancelled rather than as a process failure.
   *
   * @return true if a download for that preload was running
   */
  public boolean cancelDownload(String preloadId) {
    RunningDownload current = running.get();
    if (current == null || !current.matches(preloadId)) {
      return false;
    }
    LOGGER.info("Cancelling pmtiles extract for preload '{}'", preloadId);
    current.cancel();
    return true;
  }

  public static String outputFilename(String preloadName) {
    return preloadName.replaceAll("[^a-zA-Z0-9_\\-.]", "_") + ".pmtiles";
  }

  /**
   * Starts extracting {@code layer}'s archive for {@code preload}'s bbox. The outcome is reported
   * only through the returned future, which completes exceptionally on failure; the caller ({@link
   * PreloadService}) owns the preload's status.
   */
  public CompletableFuture<Void> startDownload(Preload preload, Layer layer) {
    if (!downloadInProgress.compareAndSet(false, true)) {
      throw new IllegalStateException("A PMTiles download is already in progress");
    }
    // Registered before the async body starts so a cancel arriving in that window is not lost:
    // the process is killed as soon as it is attached.
    RunningDownload current = new RunningDownload(preload.getId());
    running.set(current);
    return CompletableFuture.runAsync(
        () -> {
          try {
            doDownload(preload, layer, current);
          } catch (RuntimeException e) {
            LOGGER.error("PMTiles download failed for preload '{}'", preload.getId(), e);
            throw e;
          } finally {
            running.compareAndSet(current, null);
            downloadInProgress.set(false);
          }
        },
        executor);
  }

  /** Runs the extract, throwing {@link DownloadFailedException} if it does not produce a file. */
  private void doDownload(Preload preload, Layer layer, RunningDownload current) {
    String layerId = layer.effectiveId();
    Path downloadDir =
        Path.of(xyzConfig.getBaseTileDirectory(), layerId).toAbsolutePath().normalize();
    Path outputPath = downloadDir.resolve(outputFilename(preload.getName())).normalize();
    if (!outputPath.startsWith(downloadDir)) {
      throw new DownloadFailedException(
          "PMTiles filename escapes download directory: " + outputPath);
    }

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
              buildProcess(preload, layer, outputPath),
              "pmtiles extract",
              current::attach,
              ExternalTool.TAIL_LINES);
      if (!result.ok()) {
        Files.deleteIfExists(outputPath);
        discardArchive(layerId, previousSize);
        // A killed process exits non-zero; report why it really stopped.
        if (current.isCancelled()) {
          throw new DownloadFailedException("PMTiles download cancelled.");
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
        throw new DownloadFailedException("PMTiles download cancelled.");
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
      inventory.recordWrite(
          StyleSource.ownerId(layerId), 0, archiveSize - Math.max(previousSize, 0));
    } else {
      discardArchive(layerId, previousSize);
    }
    // The new archive is opened, on every instance.
    layerStore.contentChanged(StyleSource.ownerId(layerId));
  }

  /** Removes a deleted archive's bytes from the layer total, if it had been counted. */
  private void discardArchive(String layerId, long previousSize) {
    if (previousSize > 0) {
      inventory.recordWrite(StyleSource.ownerId(layerId), 0, -previousSize);
    }
  }

  /**
   * A download in flight, with the handle needed to stop it. {@code cancelled} and {@code process}
   * are written in opposite orders by {@link #cancel()} and {@link #attach(Process)}, so whichever
   * happens second sees the other's write and the process is never left running after a cancel.
   */
  private static final class RunningDownload {
    private final String preloadId;
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private volatile Process process;

    RunningDownload(String preloadId) {
      this.preloadId = preloadId;
    }

    boolean matches(String id) {
      return preloadId != null && preloadId.equals(id);
    }

    /** Publishes the started process, killing it immediately if a cancel already arrived. */
    void attach(Process started) {
      process = started;
      if (cancelled.get()) {
        started.destroyForcibly();
      }
    }

    void cancel() {
      cancelled.set(true);
      Process current = process;
      if (current != null) {
        current.destroyForcibly();
      }
    }

    boolean isCancelled() {
      return cancelled.get();
    }
  }

  /** A download that failed for a reported reason, as opposed to an unexpected bug. */
  static class DownloadFailedException extends RuntimeException {
    DownloadFailedException(String message) {
      super(message);
    }
  }

  protected ProcessBuilder buildProcess(Preload preload, Layer layer, Path outputPath) {
    // The preload's maxZoom reflects the whole (possibly mixed) job; the raster pass honors it
    // as-is. The vector extract must not be asked for zoom levels beyond the vector layer's own
    // maxZoom, so cap independently here rather than clamping the shared job zoom on the client.
    int maxZoom = Math.min(PmtilesCli.requireValidMaxZoom(preload.getMaxZoom()), layer.maxZoom());
    return PmtilesCli.extract(
        sourceUrls.resolve(layer.urlTemplate()), outputPath, preload.getBoundingBox(), 0, maxZoom);
  }
}
