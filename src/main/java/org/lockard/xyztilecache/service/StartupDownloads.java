package org.lockard.xyztilecache.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import org.lockard.xyztilecache.cache.TileStorage;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.BoundingBox;
import org.lockard.xyztilecache.model.InitDownloadFinishedEvent;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.PmtilesLayer;
import org.lockard.xyztilecache.pmtilessource.PmtilesDownloader;
import org.lockard.xyztilecache.store.LayerStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Downloads started when the application is ready: background preloads of the configured {@code
 * xyz.boundingBoxes}, and each layer's {@code initZoom} world download.
 */
@Component
public class StartupDownloads {

  private static final Logger LOGGER = LoggerFactory.getLogger(StartupDownloads.class);

  private final XyzConfiguration configuration;
  private final TileStorage storage;
  private final LayerStore layerStore;
  private final PreloadService preloadService;
  private final PmtilesDownloader pmtilesDownloader;
  private ApplicationEventPublisher eventPublisher;

  /** Optional so tests can build the application without a context. */
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setEventPublisher(ApplicationEventPublisher eventPublisher) {
    this.eventPublisher = eventPublisher;
  }

  private void initDownloadFinished(Layer layer, int zoom, Instant dataTime) {
    if (eventPublisher != null) {
      eventPublisher.publishEvent(new InitDownloadFinishedEvent(layer, zoom, dataTime));
    }
  }

  public StartupDownloads(
      final XyzConfiguration configuration,
      final TileStorage storage,
      final LayerStore layerStore,
      final PreloadService preloadService,
      final PmtilesDownloader pmtilesDownloader) {
    this.configuration = configuration;
    this.storage = storage;
    this.layerStore = layerStore;
    this.preloadService = preloadService;
    this.pmtilesDownloader = pmtilesDownloader;
  }

  // ── Lifecycle / events ────────────────────────────────────────────────────

  @EventListener(ApplicationReadyEvent.class)
  public void initialize() {
    if (layerStore.getLayers().isEmpty()) {
      LOGGER.warn("No layers are configured. No tiles will be returned");
      return;
    }
    LOGGER.info(
        "The following layers are configured: {}",
        String.join(",", layerStore.getLayers().keySet()));
    initializeBoundingBoxes();
    initializeLayerDownloads();
  }

  // ── Bounding-box preload ──────────────────────────────────────────────────

  void initializeBoundingBoxes() {
    if (configuration.getBoundingBoxes().isEmpty()) {
      return;
    }
    LOGGER.info("Initializing bounding boxes...");
    for (BoundingBox bbox : configuration.getBoundingBoxes()) {
      for (String layer : layerStore.getLayers().keySet()) {
        Thread.ofVirtual()
            .name("bbox-init-" + layer)
            .start(() -> preloadService.preloadXyzTiles(Collections.singleton(layer), bbox));
      }
    }
  }

  // ── Per-layer init downloads ──────────────────────────────────────────────

  void initializeLayerDownloads() {
    List<Layer> initLayers =
        layerStore.getLayers().values().stream().filter(l -> l.initZoom() > 0).toList();
    if (initLayers.isEmpty()) {
      return;
    }
    LOGGER.info("Starting init downloads for {} layer(s)...", initLayers.size());
    for (Layer layer : initLayers) {
      String layerId = layer.effectiveId();
      if (layer instanceof PmtilesLayer pmtiles) {
        initPmtilesLayerDownload(pmtiles);
      } else {
        BoundingBox world = worldBbox(layer.initZoom());
        Thread.ofVirtual()
            .name("init-xyz-" + layerId)
            .start(
                () -> {
                  preloadService.preloadXyzTiles(Collections.singleton(layerId), world);
                  initDownloadFinished(layer, layer.initZoom(), Instant.now());
                });
      }
    }
  }

  /** Queues the world extract of a remote PMTiles layer, unless it is already there. */
  private void initPmtilesLayerDownload(PmtilesLayer layer) {
    String layerId = layer.effectiveId();
    if (layer.urlTemplate() == null || layer.urlTemplate().isBlank()) {
      LOGGER.warn(
          "Layer '{}' has initZoom > 0 but no urlTemplate; skipping init download", layerId);
      return;
    }
    if (!layer.isRemote()) {
      LOGGER.info(
          "Layer '{}' has local urlTemplate; skipping init download (file already present)",
          layerId);
      return;
    }
    int zoom = layer.initZoom();
    String name = "init-world-" + layerId + "-z" + zoom;
    Path outputPath = PmtilesDownloader.extractPath(storage, layerId, name);
    if (Files.exists(outputPath)) {
      LOGGER.info(
          "Init file already exists for PMTiles layer '{}' at zoom {}; skipping download",
          layerId,
          zoom);
      try {
        initDownloadFinished(layer, zoom, Files.getLastModifiedTime(outputPath).toInstant());
      } catch (IOException e) {
        LOGGER.warn("Cannot read {}: {}", outputPath, e.getMessage());
      }
      return;
    }
    LOGGER.info("Queueing init download for PMTiles layer '{}' up to zoom {}", layerId, zoom);
    // Waits its turn behind any other extract; nothing is skipped because the downloader is busy.
    pmtilesDownloader
        .enqueue("init-" + layerId, name, worldBbox(zoom), zoom, layer, null)
        .whenComplete(
            (file, error) -> {
              if (error != null) {
                LOGGER.error("Init download failed for PMTiles layer '{}'", layerId, error);
              } else if (Files.exists(file)) {
                initDownloadFinished(layer, zoom, Instant.now());
              }
            });
  }

  private static BoundingBox worldBbox(int maxZoom) {
    BoundingBox bbox = new BoundingBox();
    bbox.setWest(-180);
    bbox.setSouth(-85.051129);
    bbox.setEast(180);
    bbox.setNorth(85.051129);
    bbox.setMaxZoom(maxZoom);
    return bbox;
  }
}
