package org.lockard.xyztilecache.controller;

import java.io.IOException;
import java.util.NoSuchElementException;
import java.util.Optional;
import org.lockard.xyztilecache.cache.TileNotFoundException;
import org.lockard.xyztilecache.handler.TileService;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.TileResult;
import org.lockard.xyztilecache.service.LayerAccessService;
import org.lockard.xyztilecache.store.LayerStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class TileController {

  private static final Logger LOGGER = LoggerFactory.getLogger(TileController.class);

  private final LayerStore layerStore;
  private final LayerAccessService layerAccessService;
  private final TileService tiles;
  private final TileResponses responses;

  TileController(
      LayerStore layerStore,
      LayerAccessService layerAccessService,
      TileService tiles,
      TileResponses responses) {
    this.tiles = tiles;
    this.layerStore = layerStore;
    this.layerAccessService = layerAccessService;
    this.responses = responses;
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
    if (TileResponses.isOutsideGrid(z, x, y)) {
      throw new TileNotFoundException();
    }
    Layer layer =
        layerStore
            .getLayer(layerName)
            .orElseThrow(() -> new NoSuchElementException("Layer " + layerName + " not found."));

    layerAccessService.requireRead(layer);

    if (style != null && (style.isBlank() || style.equals(TileService.defaultStyle(layer)))) {
      style = null;
    }
    boolean styled = style != null;
    // A rendered PMTiles style overzooms the archive's deepest tiles, as MapLibre does.
    int maxZoom =
        styled && layer.sourceType() == Layer.SourceType.PMTILES
            ? Math.max(layer.maxZoom(), TileService.MAX_RENDER_ZOOM)
            : layer.maxZoom();
    if (z > maxZoom || z < layer.effectiveMinZoom()) {
      // Out-of-range zooms never reach the source: upstream 404s would feed the circuit breaker.
      LOGGER.debug(
          "Zoom {} outside {}..{} for layer {}", z, layer.effectiveMinZoom(), maxZoom, layerName);
      throw new TileNotFoundException();
    }

    if (styled) {
      return responses.respond(layer, tiles.getTile(layer, style, ext, z, x, y), true);
    }
    Optional<TileResult> result = tiles.getTile(layer, z, x, y);
    return responses.respond(layer, result, layer.sourceType() == Layer.SourceType.STYLE);
  }
}
