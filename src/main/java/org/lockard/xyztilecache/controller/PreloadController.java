package org.lockard.xyztilecache.controller;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.geocoder.GeocoderBuildService;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.Preload;
import org.lockard.xyztilecache.model.PreloadCreateRequest;
import org.lockard.xyztilecache.model.PreloadInfo;
import org.lockard.xyztilecache.service.LayerAccessService;
import org.lockard.xyztilecache.service.PmtilesDownloader;
import org.lockard.xyztilecache.service.PreloadService;
import org.lockard.xyztilecache.store.LayerStore;
import org.lockard.xyztilecache.store.PreloadStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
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
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/preloads")
public class PreloadController {

  private static final Logger LOGGER = LoggerFactory.getLogger(PreloadController.class);

  private final PreloadService preloadService;
  private final PreloadStore preloadStore;
  private final XyzConfiguration xyzConfiguration;
  private final LayerAccessService layerAccessService;
  private final LayerStore layerStore;
  private final ObjectProvider<GeocoderBuildService> geocoderBuilds;

  public PreloadController(
      PreloadService preloadService,
      PreloadStore preloadStore,
      XyzConfiguration xyzConfiguration,
      LayerAccessService layerAccessService,
      LayerStore layerStore,
      ObjectProvider<GeocoderBuildService> geocoderBuilds) {
    this.geocoderBuilds = geocoderBuilds;
    this.preloadService = preloadService;
    this.preloadStore = preloadStore;
    this.xyzConfiguration = xyzConfiguration;
    this.layerAccessService = layerAccessService;
    this.layerStore = layerStore;
  }

  @GetMapping
  public ResponseEntity<List<PreloadInfo>> list() {
    HttpHeaders headers = new HttpHeaders();
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    List<PreloadInfo> infos = new ArrayList<>();
    for (Preload p : preloadStore.listPreloads()) {
      if (layerAccessService.canViewPreload(p, auth)) {
        infos.add(toInfo(p));
      }
    }
    return new ResponseEntity<>(infos, headers, HttpStatus.OK);
  }

  /**
   * Status for a single preload. Unreadable preloads are reported as 404 rather than 403 so the
   * endpoint does not disclose the existence of preloads restricted to other users.
   */
  @GetMapping("/{id}")
  public ResponseEntity<PreloadInfo> get(@PathVariable("id") String id) {
    HttpHeaders headers = new HttpHeaders();
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    return preloadStore
        .findById(id)
        .filter(p -> layerAccessService.canViewPreload(p, auth))
        .map(p -> new ResponseEntity<>(toInfo(p), headers, HttpStatus.OK))
        .orElseGet(() -> new ResponseEntity<>(headers, HttpStatus.NOT_FOUND));
  }

  @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<?> create(@RequestBody PreloadCreateRequest request) {
    if (request.getBoundingBox() == null) {
      return ResponseEntity.badRequest().body("boundingBox is required");
    }
    try {
      // Validate the geocode block before any tiles are fetched.
      GeocoderBuildService.AreaRequest geocodeArea = null;
      GeocoderBuildService builds = geocoderBuilds.getIfAvailable();
      if (request.getGeocode() != null) {
        if (builds == null) {
          return ResponseEntity.badRequest().body("geocode: the geocoder is not available.");
        }
        geocodeArea =
            builds.preloadArea(
                request.getGeocode(),
                request.getName(),
                request.getBoundingBox(),
                request.getMaxZoom(),
                request.getLayers(),
                request.getAllowedUsers(),
                request.getAllowedGroups());
      }
      Preload preload =
          preloadService.submit(
              request.getName(),
              request.getBoundingBox(),
              request.getMaxZoom(),
              request.getLayers(),
              request.getAllowedUsers(),
              request.getAllowedGroups());
      if (preload == null) {
        return ResponseEntity.badRequest().body("No valid layers selected.");
      }
      if (geocodeArea != null) {
        try {
          builds.createForPreload(preload.getId(), geocodeArea);
        } catch (IOException | RuntimeException e) {
          // The tiles are still worth fetching; the area can be created again by hand.
          LOGGER.warn("Preload {}: geocoder area not created: {}", preload.getId(), e.getMessage());
        }
      }
      return ResponseEntity.status(HttpStatus.ACCEPTED).body(toInfo(preload));
    } catch (IllegalArgumentException e) {
      return ResponseEntity.badRequest().body(e.getMessage());
    } catch (IllegalStateException e) {
      return ResponseEntity.status(HttpStatus.CONFLICT).body(e.getMessage());
    } catch (IOException e) {
      LOGGER.error("Failed to persist preload", e);
      return ResponseEntity.internalServerError().body("Failed to persist preload.");
    }
  }

  @DeleteMapping("/{id}")
  public ResponseEntity<?> delete(@PathVariable("id") String id) {
    // Stop the work before dropping the record: otherwise the job keeps fetching tiles (and keeps
    // an extract process running) long after the caller was told the preload was gone.
    preloadService.cancel(id);
    try {
      preloadStore.removePreload(id);
    } catch (NoSuchElementException e) {
      return ResponseEntity.notFound().build();
    } catch (IOException e) {
      LOGGER.error("Failed to remove preload '{}'.", id, e);
      return ResponseEntity.internalServerError().body("Failed to remove preload.");
    }
    return ResponseEntity.noContent().build();
  }

  private PreloadInfo toInfo(Preload p) {
    Layer pmtilesLayer =
        p.getLayers().stream()
            .map(layerStore.getLayers()::get)
            .filter(Objects::nonNull)
            .filter(l -> l.sourceType() == Layer.SourceType.PMTILES)
            .findFirst()
            .orElse(null);

    String pmtilesFilename =
        pmtilesLayer != null ? PmtilesDownloader.outputFilename(p.getName()) : null;
    Long sizeBytes = null;
    if (pmtilesFilename != null) {
      Path path =
          Path.of(
              xyzConfiguration.getBaseTileDirectory(), pmtilesLayer.effectiveId(), pmtilesFilename);
      if (Files.exists(path)) {
        try {
          sizeBytes = Files.size(path);
        } catch (IOException e) {
          LOGGER.debug("Could not size {}", path, e);
        }
      }
    }
    return new PreloadInfo(
        p.getId(),
        p.getName(),
        p.getBoundingBox(),
        p.getMaxZoom(),
        p.getLayers(),
        pmtilesFilename,
        p.getCreatedAt(),
        sizeBytes,
        p.getAllowedUsers(),
        p.getAllowedGroups(),
        p.getStatus(),
        p.getErrorMessage(),
        p.getStartedAt(),
        p.getFinishedAt(),
        preloadService.progressFor(p));
  }
}
