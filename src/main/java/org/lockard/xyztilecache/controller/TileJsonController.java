package org.lockard.xyztilecache.controller;

import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.security.ApiTokenAuthFilter;
import org.lockard.xyztilecache.service.LayerAccessService;
import org.lockard.xyztilecache.service.TileJsonService;
import org.lockard.xyztilecache.store.LayerStore;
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
    String base = ServletUriComponentsBuilder.fromCurrentContextPath().build().toUriString();
    java.util.Map<String, Object> doc = tileJsonService.build(layer, base);
    String keyQuery = ApiTokenAuthFilter.keyQuery(request);
    if (!keyQuery.isEmpty() && doc.get("tiles") instanceof java.util.List<?> tiles) {
      doc.put("tiles", tiles.stream().map(t -> t + keyQuery).toList());
    }
    return ResponseEntity.ok(doc);
  }
}
