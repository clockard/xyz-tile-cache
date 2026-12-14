package org.lockard.xyztilecache.controller;

import java.io.IOException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import org.lockard.xyztilecache.cache.CachePurgeService;
import org.lockard.xyztilecache.model.BoundingBox;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.service.HttpFetcher;
import org.lockard.xyztilecache.service.LayerAccessService;
import org.lockard.xyztilecache.service.StyleLayerService;
import org.lockard.xyztilecache.store.LayerAlreadyExistsException;
import org.lockard.xyztilecache.store.LayerStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/layers")
class LayerController {

  private static final Logger LOGGER = LoggerFactory.getLogger(LayerController.class);

  private final LayerStore layerStore;
  private final LayerAccessService layerAccessService;
  private final StyleLayerService styleLayerService;
  private final CachePurgeService purgeService;

  LayerController(
      LayerStore layerStore,
      LayerAccessService layerAccessService,
      StyleLayerService styleLayerService,
      CachePurgeService purgeService) {
    this.layerStore = layerStore;
    this.layerAccessService = layerAccessService;
    this.styleLayerService = styleLayerService;
    this.purgeService = purgeService;
  }

  /**
   * Deletes the layer's cached tiles (admin): all of them, or those in {@code bbox} ({@code
   * west,south,east,north}) and the zoom range. Answers 202 with a job to poll.
   */
  @DeleteMapping("/{id}/tiles")
  ResponseEntity<?> purgeTiles(
      @PathVariable("id") String id,
      @RequestParam(value = "bbox", required = false) String bbox,
      @RequestParam(value = "minZoom", required = false) Integer minZoom,
      @RequestParam(value = "maxZoom", required = false) Integer maxZoom) {
    Layer layer = layerStore.getLayers().get(id);
    if (layer == null) {
      return ResponseEntity.notFound().build();
    }
    try {
      CachePurgeService.PurgeJob job =
          purgeService.submit(layer, parseBbox(bbox), minZoom, maxZoom);
      return ResponseEntity.accepted().body(job);
    } catch (IllegalArgumentException e) {
      return ResponseEntity.badRequest().body(e.getMessage());
    }
  }

  /** Purge jobs of a layer, newest first (admin). */
  @GetMapping("/{id}/tiles/purges")
  ResponseEntity<?> purges(@PathVariable("id") String id) {
    if (!layerAccessService.isAdmin(SecurityContextHolder.getContext().getAuthentication())) {
      return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }
    return ResponseEntity.ok(
        purgeService.list().stream().filter(j -> j.layerId().equals(id)).toList());
  }

  /** One purge job (admin). */
  @GetMapping("/{id}/tiles/purges/{jobId}")
  ResponseEntity<?> purge(@PathVariable("id") String id, @PathVariable("jobId") String jobId) {
    if (!layerAccessService.isAdmin(SecurityContextHolder.getContext().getAuthentication())) {
      return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }
    return purgeService
        .get(jobId)
        .filter(j -> j.layerId().equals(id))
        .<ResponseEntity<?>>map(ResponseEntity::ok)
        .orElseGet(() -> ResponseEntity.notFound().build());
  }

  /** {@code west,south,east,north} in degrees; null when absent. */
  static BoundingBox parseBbox(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    String[] parts = value.split(",");
    if (parts.length != 4) {
      throw new IllegalArgumentException("bbox must be west,south,east,north");
    }
    double[] v = new double[4];
    try {
      for (int i = 0; i < 4; i++) {
        v[i] = Double.parseDouble(parts[i].trim());
      }
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("bbox must be four numbers: west,south,east,north");
    }
    if (v[0] < -180 || v[2] > 180 || v[1] < -90 || v[3] > 90 || v[0] >= v[2] || v[1] >= v[3]) {
      throw new IllegalArgumentException("bbox is out of range or empty");
    }
    BoundingBox bbox = new BoundingBox();
    bbox.setWest(v[0]);
    bbox.setSouth(v[1]);
    bbox.setEast(v[2]);
    bbox.setNorth(v[3]);
    return bbox;
  }

  @GetMapping
  ResponseEntity<Collection<Layer>> list() {
    HttpHeaders headers = new HttpHeaders();
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    List<Layer> visible =
        layerStore.getLayers().values().stream()
            .filter(l -> layerAccessService.canRead(l, auth))
            .toList();
    return new ResponseEntity<>(visible, headers, HttpStatus.OK);
  }

  @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> add(@RequestBody Layer layer) {
    try {
      if (layer instanceof StyleLayer style) {
        // Imports the style first; the layer is only created when that succeeds.
        styleLayerService.create(style);
      } else {
        layerStore.addLayer(layer);
      }
    } catch (LayerAlreadyExistsException e) {
      return ResponseEntity.status(HttpStatus.CONFLICT).body(e.getMessage());
    } catch (IllegalArgumentException | IllegalStateException e) {
      return ResponseEntity.badRequest().body(e.getMessage());
    } catch (HttpFetcher.FetchException e) {
      return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(e.getMessage());
    } catch (IOException e) {
      LOGGER.error("Failed to persist layer '{}'.", layer.effectiveId(), e);
      return ResponseEntity.internalServerError().body("Failed to persist layer.");
    }
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(layerStore.getLayers().get(layer.effectiveId()));
  }

  /**
   * Lists the sources of a MapLibre style before a STYLE layer is created from it, so the caller
   * can choose which to exclude. POST (admin) because it makes the server fetch a URL.
   */
  @PostMapping(value = "/style-preview", consumes = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> stylePreview(@RequestBody Map<String, String> body) {
    try {
      return ResponseEntity.ok(styleLayerService.preview(body.get("url")));
    } catch (IllegalArgumentException e) {
      return ResponseEntity.badRequest().body(e.getMessage());
    } catch (HttpFetcher.FetchException e) {
      return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(e.getMessage());
    } catch (IOException e) {
      LOGGER.error("Failed to preview style.", e);
      return ResponseEntity.internalServerError().body("Failed to read the style.");
    }
  }

  @PutMapping(value = "/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> update(@PathVariable("id") String id, @RequestBody Layer layer) {
    try {
      if (layer instanceof StyleLayer style) {
        styleLayerService.update(id, style);
      } else {
        layerStore.updateLayer(id, layer);
      }
    } catch (IllegalArgumentException | IllegalStateException e) {
      return ResponseEntity.badRequest().body(e.getMessage());
    } catch (NoSuchElementException e) {
      return ResponseEntity.notFound().build();
    } catch (HttpFetcher.FetchException e) {
      return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(e.getMessage());
    } catch (IOException e) {
      LOGGER.error("Failed to persist update for layer '{}'.", id, e);
      return ResponseEntity.internalServerError().body("Failed to persist layer.");
    }
    return ResponseEntity.ok(layerStore.getLayers().get(id));
  }

  @DeleteMapping("/{id}")
  ResponseEntity<?> delete(@PathVariable("id") String id) {
    try {
      layerStore.removeLayer(id);
    } catch (NoSuchElementException e) {
      return ResponseEntity.notFound().build();
    } catch (IOException e) {
      LOGGER.error("Failed to persist removal of layer '{}'.", id, e);
      return ResponseEntity.internalServerError().body("Failed to persist layer removal.");
    }
    return ResponseEntity.noContent().build();
  }
}
