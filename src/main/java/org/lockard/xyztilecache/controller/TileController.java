package org.lockard.xyztilecache.controller;

import java.io.IOException;
import java.util.Optional;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.handler.StyledTileService;
import org.lockard.xyztilecache.handler.TileSourceHandlerRegistry;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.TileResult;
import org.lockard.xyztilecache.service.LayerAccessService;
import org.lockard.xyztilecache.store.LayerStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class TileController {

  private static final Logger LOGGER = LoggerFactory.getLogger(TileController.class);
  private static final int COMPRESSION_GZIP = 2;
  private static final long IMMUTABLE_MAX_AGE_SECONDS = 31_536_000L;
  private static final int MAX_SUPPORTED_ZOOM = 30;

  private final LayerStore layerStore;
  private final LayerAccessService layerAccessService;
  private final TileSourceHandlerRegistry handlerRegistry;
  private final XyzConfiguration configuration;
  private final StyledTileService styledTiles;

  TileController(
      LayerStore layerStore,
      LayerAccessService layerAccessService,
      TileSourceHandlerRegistry handlerRegistry,
      XyzConfiguration configuration,
      StyledTileService styledTiles) {
    this.styledTiles = styledTiles;
    this.layerStore = layerStore;
    this.layerAccessService = layerAccessService;
    this.handlerRegistry = handlerRegistry;
    this.configuration = configuration;
  }

  @GetMapping("/tilesZYX/{layer}/{z}/{y}/{x}.{ext}")
  ResponseEntity<byte[]> tilesZYX(
      @PathVariable("layer") String layerName,
      @PathVariable("z") int z,
      @PathVariable("y") int y,
      @PathVariable("x") int x,
      @PathVariable("ext") String ext,
      @RequestParam(name = "style", required = false) String style)
      throws IOException {
    return serveTile(layerName, z, x, y, ext, style);
  }

  @GetMapping("/tilesZXY/{layer}/{z}/{x}/{y}.{ext}")
  ResponseEntity<byte[]> tilesZXY(
      @PathVariable("layer") String layerName,
      @PathVariable("z") int z,
      @PathVariable("x") int x,
      @PathVariable("y") int y,
      @PathVariable("ext") String ext,
      @RequestParam(name = "style", required = false) String style)
      throws IOException {
    return tilesZYX(layerName, z, y, x, ext, style);
  }

  /**
   * @param style {@code ?style=}: a STYLE layer's variant or a PMTiles basemap flavor, rendered on
   *     demand; absent (or the layer's default, {@code default}/{@code vector}) serves the layer's
   *     own tiles
   */
  private ResponseEntity<byte[]> serveTile(
      String layerName, int z, int x, int y, String ext, String style) throws IOException {
    // Reject out-of-range coordinates before they reach the handlers: garbage requests must not
    // generate upstream fetches (whose failures would feed the layer's circuit breaker).
    if (z < 0 || z > MAX_SUPPORTED_ZOOM || x < 0 || y < 0 || x >= (1L << z) || y >= (1L << z)) {
      return ResponseEntity.notFound().build();
    }
    Layer layer = layerStore.getLayers().get(layerName);
    if (layer == null) {
      return ResponseEntity.badRequest()
          .body(("Layer " + layerName + " not configured").getBytes());
    }

    layerAccessService.requireRead(layer);

    if (style != null && (style.isBlank() || style.equals(StyledTileService.defaultStyle(layer)))) {
      style = null;
    }
    boolean styled = style != null;
    // A rendered PMTiles style overzooms the archive's deepest tiles, as MapLibre does.
    int maxZoom =
        styled && layer.sourceType() == Layer.SourceType.PMTILES
            ? Math.max(layer.maxZoom(), StyledTileService.MAX_RENDER_ZOOM)
            : layer.maxZoom();
    if (z > maxZoom || z < layer.effectiveMinZoom()) {
      // Out-of-range zooms never reach the source: upstream 404s would feed the circuit breaker.
      LOGGER.debug(
          "Zoom {} outside {}..{} for layer {}", z, layer.effectiveMinZoom(), maxZoom, layerName);
      return ResponseEntity.notFound().build();
    }

    if (styled) {
      return respond(layer, styledTiles.getTile(layer, style, ext, z, x, y), true);
    }

    var handler = handlerRegistry.getHandler(layer.sourceType());
    if (handler.isEmpty()) {
      return ResponseEntity.badRequest()
          .body(("No handler for layer type " + layer.sourceType()).getBytes());
    }
    Optional<TileResult> result = handler.get().getTile(layer, z, x, y);
    return respond(layer, result, layer.sourceType() == Layer.SourceType.STYLE);
  }

  private ResponseEntity<byte[]> respond(
      Layer layer, Optional<TileResult> result, boolean rendered) {
    if (result.isEmpty()) {
      return ResponseEntity.noContent().build();
    }

    layerStore.getRuntimeState(layer.effectiveId()).incrementTilesServed();
    TileResult tile = result.get();
    HttpHeaders headers = new HttpHeaders();
    headers.add("Content-Type", tile.contentType());
    headers.add(HttpHeaders.CACHE_CONTROL, cacheControlFor(layer, rendered));
    if (tile.tileCompression() == COMPRESSION_GZIP) {
      headers.add("Content-Encoding", "gzip");
    }
    return new ResponseEntity<>(tile.data(), headers, HttpStatus.OK);
  }

  private String cacheControlFor(Layer layer, boolean rendered) {
    String visibility = layer.isPublic() ? "public" : "private";
    Layer.SourceType type = layer.sourceType();
    if (rendered) {
      // Short-lived: rendered tiles change as soon as their style or source data does.
      return visibility + ", max-age=" + Math.max(0, configuration.getRender().getMaxAgeSeconds());
    }
    int expirationMinutes = layer.tileExpirationMinutes();
    if (expirationMinutes == 0
        && (type == Layer.SourceType.LOCAL || type == Layer.SourceType.PMTILES)) {
      return visibility + ", immutable, max-age=" + IMMUTABLE_MAX_AGE_SECONDS;
    }
    long maxAge =
        expirationMinutes > 0
            ? expirationMinutes * 60L
            : configuration.getDefaultCacheMaxAgeSeconds();
    return visibility + ", max-age=" + maxAge;
  }
}
