package org.lockard.xyztilecache.geocoder;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.lockard.xyztilecache.XyzUtil;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.handler.TileSourceHandler;
import org.lockard.xyztilecache.handler.TileSourceHandlerRegistry;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.Preload;
import org.lockard.xyztilecache.service.PreloadService;
import org.lockard.xyztilecache.service.TileJsonService;
import org.lockard.xyztilecache.store.LayerStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Names from a vector layer's tiles. Over a remote PMTiles layer while online, the area's tiles
 * first come as one PMTiles extract (a preload, listed under Downloads) rather than tile by tile;
 * otherwise they are read through the layer's cache.
 */
@Component
public class VectorTilesConnector implements SourceConnector {

  private static final Logger LOGGER = LoggerFactory.getLogger(VectorTilesConnector.class);

  private final LayerStore layerStore;
  private final TileSourceHandlerRegistry handlers;
  private final TileJsonService tileJson;
  private final XyzConfiguration configuration;
  private final ObjectProvider<PreloadService> preloads;
  private ObjectProvider<org.lockard.xyztilecache.service.PmtilesDownloader> downloader;

  /** To warn when another PMTiles download is running (optional for unit tests). */
  @org.springframework.beans.factory.annotation.Autowired
  void setDownloader(
      ObjectProvider<org.lockard.xyztilecache.service.PmtilesDownloader> downloader) {
    this.downloader = downloader;
  }

  public VectorTilesConnector(
      LayerStore layerStore,
      TileSourceHandlerRegistry handlers,
      TileJsonService tileJson,
      XyzConfiguration configuration,
      ObjectProvider<PreloadService> preloads) {
    this.layerStore = layerStore;
    this.handlers = handlers;
    this.tileJson = tileJson;
    this.configuration = configuration;
    this.preloads = preloads;
  }

  @Override
  public GeocoderArea.Source id() {
    return GeocoderArea.Source.VECTOR_TILES;
  }

  @Override
  public String label() {
    return "Names in cached vector tiles";
  }

  @Override
  public List<String> inputs() {
    return List.of("layer", "bbox");
  }

  @Override
  public boolean readsPreloadedTiles() {
    return true;
  }

  /**
   * Fails unless the area names a vector layer that may be read in bulk, at a zoom it has, within
   * the tile budget.
   */
  @Override
  public void validate(GeocoderArea area) {
    if (area.bbox() == null) {
      throw new IllegalArgumentException("bbox is required for VECTOR_TILES areas.");
    }
    if (area.vectorLayerId() == null) {
      throw new IllegalArgumentException("vectorLayerId is required for VECTOR_TILES areas.");
    }
    Layer layer = layerStore.getLayers().get(area.vectorLayerId());
    if (layer == null) {
      throw new IllegalArgumentException("vectorLayerId: no layer '" + area.vectorLayerId() + "'.");
    }
    if (!tileJson.isVector(layer)) {
      throw new IllegalArgumentException(
          "Layer '" + area.vectorLayerId() + "' is not a vector layer.");
    }
    if (!configuration.isOffline() && !layer.effectivePolicy().isPreloadAllowed()) {
      throw new IllegalArgumentException(
          "Layer '"
              + area.vectorLayerId()
              + "' may not be read in bulk (policy.preloadAllowed: false).");
    }
    int zoom = harvestZoom(area, layer);
    if (zoom < 0 || zoom > layer.maxZoom()) {
      throw new IllegalArgumentException(
          "vectorMaxZoom must be between 0 and the layer's max zoom (" + layer.maxZoom() + ").");
    }
    long tiles = XyzUtil.calculateTileRange(VectorTileReader.box(area.bbox()), zoom).count();
    long max = configuration.getGeocoder().getMaxVectorTiles();
    if (tiles > max) {
      throw new IllegalArgumentException(
          "The area covers %d tiles at zoom %d, more than xyz.geocoder.maxVectorTiles (%d): use a smaller bbox or a lower vectorMaxZoom."
              .formatted(tiles, zoom, max));
    }
  }

  @Override
  public Description describe(GeocoderArea area) {
    Layer layer = layerStore.getLayers().get(area.vectorLayerId());
    String name = layer.name() == null ? layer.effectiveId() : layer.name();
    int zoom = harvestZoom(area, layer);
    long tiles = XyzUtil.calculateTileRange(VectorTileReader.box(area.bbox()), zoom).count();
    List<String> warnings = new java.util.ArrayList<>();
    if (downloadsAsExtract(area)) {
      var running = downloader == null ? null : downloader.getIfAvailable();
      if (running != null && running.isDownloadInProgress()) {
        warnings.add("Another PMTiles download is running; try again when it has finished.");
      }
      if (tiles > 10_000) {
        warnings.add(
            "A large area: %,d tiles at zoom %d. Zoom in to the place you want first."
                .formatted(tiles, zoom));
      }
      return new Description(
          "Download & Index",
          "Downloads the %s data for this area (to zoom %d) as one PMTiles extract, shown under Downloads like a preload, then indexes its place names."
              .formatted(name, zoom),
          warnings);
    }
    if (configuration.isOffline()) {
      warnings.add("Offline: only cached tiles are read; missing ones are skipped.");
    } else if (layer.sourceType() != Layer.SourceType.PMTILES) {
      warnings.add("Tiles not cached yet are fetched from the source one by one.");
    }
    return new Description(
        "Index",
        "Indexes the place names in %s's tiles for this area: %,d tiles at zoom %d."
            .formatted(name, tiles, zoom),
        warnings);
  }

  /** Vector layers that may be read in bulk. */
  @Override
  public List<String> layers() {
    return layerStore.getLayers().values().stream()
        .filter(tileJson::isVector)
        .filter(l -> configuration.isOffline() || l.effectivePolicy().isPreloadAllowed())
        .map(Layer::effectiveId)
        .sorted()
        .toList();
  }

  /** Whether {@code layer} holds vector tiles to read. */
  public boolean isVector(Layer layer) {
    return tileJson.isVector(layer);
  }

  /**
   * Whether the area's tiles should come as one PMTiles extract (a preload) rather than tile by
   * tile: the layer is a remote PMTiles archive and the cache is online.
   */
  public boolean downloadsAsExtract(GeocoderArea area) {
    Layer layer =
        area.vectorLayerId() == null ? null : layerStore.getLayers().get(area.vectorLayerId());
    if (layer == null
        || layer.sourceType() != Layer.SourceType.PMTILES
        || configuration.isOffline()
        || preloads.getIfAvailable() == null) {
      return false;
    }
    String url = layer.urlTemplate();
    return url != null && (url.startsWith("http://") || url.startsWith("https://"));
  }

  /** The zoom the area's tiles are read at. */
  public int harvestZoom(GeocoderArea area) {
    Layer layer = layerStore.getLayers().get(area.vectorLayerId());
    return layer == null ? VectorTileReader.DEFAULT_ZOOM : harvestZoom(area, layer);
  }

  static int harvestZoom(GeocoderArea area, Layer layer) {
    return area.vectorMaxZoom() != null
        ? area.vectorMaxZoom()
        : Math.min(VectorTileReader.DEFAULT_ZOOM, layer.maxZoom());
  }

  /**
   * Over a remote PMTiles layer: download the area as one PMTiles extract before building.
   *
   * @throws IllegalStateException if another PMTiles download is running
   */
  @Override
  public Optional<String> startDownload(GeocoderArea area) throws IOException {
    if (!downloadsAsExtract(area)) return Optional.empty();
    int zoom = harvestZoom(area);
    Preload preload =
        preloads
            .getObject()
            .submit(
                area.name(),
                VectorTileReader.box(area.bbox()),
                zoom,
                Set.of(area.vectorLayerId()),
                area.allowedUsers(),
                area.allowedGroups());
    if (preload == null) {
      throw new IllegalArgumentException(
          "Layer '" + area.vectorLayerId() + "' cannot be downloaded.");
    }
    LOGGER.info(
        "Geocoder area '{}': downloading a PMTiles extract of '{}' to zoom {} (preload {}).",
        area.id(),
        area.vectorLayerId(),
        zoom,
        preload.getId());
    return Optional.of(preload.getId());
  }

  @Override
  public FeatureReader open(GeocoderArea area, Path workDir, BuildProgress progress)
      throws IOException, InterruptedException {
    validate(area);
    Layer layer = layerStore.getLayers().get(area.vectorLayerId());
    TileSourceHandler handler =
        handlers
            .getHandler(layer.sourceType())
            .orElseThrow(() -> new IOException("No tile handler for " + layer.sourceType() + "."));
    return VectorTileReader.harvest(
        layer, handler, area.bbox(), harvestZoom(area, layer), progress);
  }
}
