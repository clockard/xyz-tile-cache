package org.lockard.xyztilecache.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.TileSourceInfo;
import org.lockard.xyztilecache.model.XyzLayer;
import org.lockard.xyztilecache.pmtiles.PmtilesTileType;
import org.lockard.xyztilecache.service.LayerAccessService;
import org.lockard.xyztilecache.service.PmtilesManager;
import org.lockard.xyztilecache.store.LayerStore;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

@RestController
class TileJsonController {

  private static final double WEB_MERCATOR_LAT = 85.0511287798066;

  private final LayerStore layerStore;
  private final LayerAccessService layerAccessService;
  private final PmtilesManager pmtilesManager;

  TileJsonController(
      LayerStore layerStore, LayerAccessService layerAccessService, PmtilesManager pmtilesManager) {
    this.layerStore = layerStore;
    this.layerAccessService = layerAccessService;
    this.pmtilesManager = pmtilesManager;
  }

  @GetMapping(value = "/layers/{id}/tilejson", produces = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> tilejson(@PathVariable("id") String id) {
    Layer layer = layerStore.getLayers().get(id);
    if (layer == null) {
      return ResponseEntity.notFound().build();
    }
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    if (!layerAccessService.canRead(layer, auth)) {
      if (auth == null || !auth.isAuthenticated() || "anonymousUser".equals(auth.getPrincipal())) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
      }
      return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }

    // A PMTiles layer's format comes from the archive's header, not from the source type: the same
    // container holds vector or raster tiles.
    boolean pmtiles = layer.sourceType() == Layer.SourceType.PMTILES;
    PmtilesTileType pmtilesType =
        pmtiles ? pmtilesManager.tileType(id).orElse(PmtilesTileType.MVT) : PmtilesTileType.UNKNOWN;
    boolean vector = pmtiles ? pmtilesType.isVector() : layer.isVectorTiles();
    TileSourceInfo info = layer instanceof XyzLayer xyz ? xyz.sourceInfo() : null;
    String ext = pmtiles ? pmtilesType.extension() : layer.tileFileExtension();
    String base = ServletUriComponentsBuilder.fromCurrentContextPath().build().toUriString();
    String tileUrl = base + "/tilesZXY/" + id + "/{z}/{x}/{y}." + ext;

    Map<String, Object> doc = new LinkedHashMap<>();
    doc.put("tilejson", "3.0.0");
    doc.put("tiles", List.of(tileUrl));
    doc.put("name", layer.name() != null ? layer.name() : id);
    if (layer.attribution() != null && !layer.attribution().isBlank()) {
      doc.put("attribution", layer.attribution());
    }
    doc.put("scheme", "xyz");
    // Accurate zoom range matters to MapLibre clients (and the renderer): above maxzoom they
    // overzoom the last level instead of requesting tiles that do not exist.
    doc.put("minzoom", layer.effectiveMinZoom());
    doc.put("maxzoom", layer.maxZoom());
    doc.put(
        "bounds",
        info != null && info.bounds() != null && info.bounds().size() == 4
            ? info.bounds()
            : List.of(-180.0, -WEB_MERCATOR_LAT, 180.0, WEB_MERCATOR_LAT));
    doc.put("center", List.of(0.0, 0.0, 0));
    doc.put("format", ext);
    if (info != null && info.tileSize() != null) {
      doc.put("tileSize", info.tileSize());
    }
    if (info != null && info.encoding() != null) {
      // Not part of TileJSON, but some clients read it; MapLibre needs it on the style source.
      doc.put("encoding", info.encoding());
    }
    if (vector) {
      // TileJSON 3.0 requires vector_layers for vector sources. Use the upstream list when the
      // layer came from a style import; PMTiles metadata may not be readable for remote sources,
      // so otherwise emit an empty array so clients that strictly validate still accept the doc.
      doc.put(
          "vector_layers",
          info != null && info.vectorLayers() != null ? info.vectorLayers() : List.of());
    }

    HttpHeaders headers = new HttpHeaders();
    return new ResponseEntity<>(doc, headers, HttpStatus.OK);
  }
}
