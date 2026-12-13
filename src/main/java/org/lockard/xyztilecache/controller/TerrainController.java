package org.lockard.xyztilecache.controller;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.lockard.xyztilecache.XyzUtil;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.elevation.TerrainService;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.service.LayerAccessService;
import org.lockard.xyztilecache.store.LayerStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Cesium terrain for DEM layers: {@code CesiumTerrainProvider.fromUrl("/layers/{id}/terrain/")}
 * reads {@code layer.json}, then fetches quantized-mesh tiles in the TMS scheme of a 1x1 Web
 * Mercator grid.
 */
@RestController
@ConditionalOnProperty(
    prefix = "xyz.elevation",
    name = "enabled",
    havingValue = "true",
    matchIfMissing = true)
class TerrainController {

  private static final Logger LOGGER = LoggerFactory.getLogger(TerrainController.class);
  private static final MediaType QUANTIZED_MESH =
      MediaType.parseMediaType("application/vnd.quantized-mesh");

  private final LayerStore layerStore;
  private final LayerAccessService access;
  private final TerrainService terrain;
  private final XyzConfiguration configuration;

  TerrainController(
      LayerStore layerStore,
      LayerAccessService access,
      TerrainService terrain,
      XyzConfiguration configuration) {
    this.layerStore = layerStore;
    this.access = access;
    this.terrain = terrain;
    this.configuration = configuration;
  }

  @GetMapping(
      value = "/layers/{id}/terrain/layer.json",
      produces = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> layerJson(@PathVariable("id") String id) {
    Layer layer = layerStore.getLayers().get(id);
    ResponseEntity<?> denied = check(layer);
    if (denied != null) {
      return denied;
    }
    int maxZoom = TerrainService.maxZoom(layer);
    List<List<Map<String, Integer>>> available = new ArrayList<>();
    for (int z = 0; z <= maxZoom; z++) {
      int last = (1 << z) - 1;
      available.add(List.of(Map.of("startX", 0, "startY", 0, "endX", last, "endY", last)));
    }
    Map<String, Object> doc = new LinkedHashMap<>();
    doc.put("tilejson", "2.1.0");
    doc.put("name", layer.name() != null ? layer.name() : id);
    if (layer.attribution() != null && !layer.attribution().isBlank()) {
      doc.put("attribution", layer.attribution());
    }
    doc.put("version", TerrainService.VERSION);
    doc.put("format", "quantized-mesh-1.0");
    doc.put("scheme", "tms");
    doc.put("projection", "EPSG:3857");
    doc.put("tiles", List.of("{z}/{x}/{y}.terrain?v={version}"));
    doc.put("minzoom", 0);
    doc.put("maxzoom", maxZoom);
    doc.put("bounds", List.of(-180.0, -XyzUtil.MAX_MERCATOR_LAT, 180.0, XyzUtil.MAX_MERCATOR_LAT));
    doc.put("extensions", List.of("octvertexnormals"));
    doc.put("available", available);
    return ResponseEntity.ok(doc);
  }

  @GetMapping("/layers/{id}/terrain/{z}/{x}/{y}.terrain")
  ResponseEntity<?> tile(
      @PathVariable("id") String id,
      @PathVariable("z") int z,
      @PathVariable("x") int x,
      @PathVariable("y") int tmsY,
      @RequestHeader(value = HttpHeaders.ACCEPT, required = false) String accept) {
    Layer layer = layerStore.getLayers().get(id);
    ResponseEntity<?> denied = check(layer);
    if (denied != null) {
      return denied;
    }
    int n = 1 << Math.clamp(z, 0, 30);
    if (z < 0 || z > TerrainService.maxZoom(layer) || x < 0 || tmsY < 0 || x >= n || tmsY >= n) {
      return ResponseEntity.notFound().build();
    }
    boolean normals = accept != null && accept.contains("octvertexnormals");
    byte[] body;
    try {
      body = terrain.gzippedTile(layer, z, x, n - 1 - tmsY, normals);
    } catch (IOException e) {
      LOGGER.warn("Terrain tile {}/{}/{} of {} failed: {}", z, x, tmsY, id, e.getMessage());
      return ResponseEntity.status(HttpStatus.BAD_GATEWAY).build();
    }
    return ResponseEntity.ok()
        .contentType(
            normals
                ? MediaType.parseMediaType(
                    "application/vnd.quantized-mesh;extensions=octvertexnormals")
                : QUANTIZED_MESH)
        .header(HttpHeaders.CONTENT_ENCODING, "gzip")
        .header(HttpHeaders.VARY, HttpHeaders.ACCEPT)
        .cacheControl(
            CacheControl.maxAge(configuration.getDefaultCacheMaxAgeSeconds(), TimeUnit.SECONDS))
        .body(body);
  }

  /** 404 for unknown or non-DEM layers, 401/403 when the caller may not read it; else null. */
  private ResponseEntity<?> check(Layer layer) {
    if (layer == null || layer.demEncoding().isEmpty()) {
      return ResponseEntity.notFound().build();
    }
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    if (!access.canRead(layer, auth)) {
      if (auth == null || !auth.isAuthenticated() || "anonymousUser".equals(auth.getPrincipal())) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
      }
      return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }
    return null;
  }
}
