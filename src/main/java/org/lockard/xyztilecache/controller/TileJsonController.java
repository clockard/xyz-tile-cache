package org.lockard.xyztilecache.controller;

import java.util.NoSuchElementException;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.security.ApiTokenAuthFilter;
import org.lockard.xyztilecache.service.LayerAccessService;
import org.lockard.xyztilecache.service.TileJsonService;
import org.lockard.xyztilecache.store.LayerStore;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

@RestController
class TileJsonController {

  private final LayerStore layerStore;
  private final LayerAccessService layerAccessService;
  private final TileJsonService tileJsonService;

  TileJsonController(
      LayerStore layerStore,
      LayerAccessService layerAccessService,
      TileJsonService tileJsonService) {
    this.layerStore = layerStore;
    this.layerAccessService = layerAccessService;
    this.tileJsonService = tileJsonService;
  }

  @GetMapping(value = "/layers/{id}/tilejson", produces = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> tilejson(
      @PathVariable("id") String id, jakarta.servlet.http.HttpServletRequest request) {
    Layer layer =
        layerStore
            .getLayer(id)
            .orElseThrow(() -> new NoSuchElementException("Layer '" + id + "' not found."));
    layerAccessService.requireRead(layer);
    String base = ServletUriComponentsBuilder.fromCurrentContextPath().build().toUriString();
    java.util.Map<String, Object> doc = tileJsonService.build(layer, base);
    String keyQuery = ApiTokenAuthFilter.keyQuery(request);
    if (!keyQuery.isEmpty() && doc.get("tiles") instanceof java.util.List<?> tiles) {
      doc.put("tiles", tiles.stream().map(t -> t + keyQuery).toList());
    }
    return ResponseEntity.ok(doc);
  }
}
