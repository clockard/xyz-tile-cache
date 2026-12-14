package org.lockard.xyztilecache.controller;

import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.lockard.xyztilecache.XyzUtil;
import org.lockard.xyztilecache.cache.TileFiles;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.BoundingBox;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.service.LayerAccessService;
import org.lockard.xyztilecache.store.LayerStore;
import org.lockard.xyztilecache.sync.SyncService;
import org.lockard.xyztilecache.sync.SyncSupport;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Instance-to-instance sync. Serving side (any instance): {@code GET /sync/manifest} lists a
 * layer's cached tiles changed since a time, {@code POST /sync/tiles} returns a batch of them as a
 * zip; both apply the caller's layer ACL. Pulling side: {@code GET /sync/status}, {@code POST
 * /sync/run} (admin).
 */
@RestController
class SyncController {

  private final XyzConfiguration configuration;
  private final LayerStore layerStore;
  private final LayerAccessService access;
  private final SyncService syncService;

  SyncController(
      XyzConfiguration configuration,
      LayerStore layerStore,
      LayerAccessService access,
      SyncService syncService) {
    this.configuration = configuration;
    this.layerStore = layerStore;
    this.access = access;
    this.syncService = syncService;
  }

  /**
   * NDJSON, one line per tile changed after {@code since} (epoch ms): {@code
   * {"path":"z/x/y.png","size":123,"mtime":1765584000000}}. The {@value
   * SyncSupport#SERVER_TIME_HEADER} header is the {@code since} for the next pull.
   */
  @GetMapping(value = "/sync/manifest", produces = "application/x-ndjson")
  void manifest(
      @RequestParam("layer") String layerId,
      @RequestParam(value = "since", defaultValue = "0") long since,
      @RequestParam(value = "bbox", required = false) String bbox,
      @RequestParam(value = "minZoom", required = false) Integer minZoom,
      @RequestParam(value = "maxZoom", required = false) Integer maxZoom,
      HttpServletResponse response)
      throws IOException {
    Layer layer = readable(layerId, response);
    if (layer == null) return;
    BoundingBox box;
    try {
      box = LayerController.parseBbox(bbox);
    } catch (IllegalArgumentException e) {
      error(response, HttpStatus.BAD_REQUEST, e.getMessage());
      return;
    }
    int min = minZoom == null ? 0 : minZoom;
    int max = maxZoom == null ? Integer.MAX_VALUE : maxZoom;
    Map<Integer, XyzUtil.TileRange> ranges = new java.util.HashMap<>();
    long serverTime = System.currentTimeMillis();
    response.setStatus(200);
    response.setContentType("application/x-ndjson");
    response.setHeader(SyncSupport.SERVER_TIME_HEADER, String.valueOf(serverTime));
    Path layerDir = layerDir(layer);
    try (OutputStream out = new BufferedOutputStream(response.getOutputStream())) {
      TileFiles.walk(
          layerDir,
          f -> {
            if (f.z() < min || f.z() > max) return true;
            long mtime = Files.getLastModifiedTime(f.path()).toMillis();
            if (mtime <= since) return true;
            if (box != null) {
              XyzUtil.TileRange r =
                  ranges.computeIfAbsent(f.z(), z -> XyzUtil.calculateTileRange(box, z));
              if (f.x() < r.xMin() || f.x() > r.xMax() || f.y() < r.yMin() || f.y() > r.yMax()) {
                return true;
              }
            }
            String rel = layerDir.relativize(f.path()).toString().replace('\\', '/');
            if (!SyncSupport.TILE_PATH.matcher(rel).matches()) return true;
            out.write(
                ("{\"path\":\"" + rel + "\",\"size\":" + f.size() + ",\"mtime\":" + mtime + "}\n")
                    .getBytes(StandardCharsets.UTF_8));
            return true;
          });
    }
  }

  record TilesRequest(String layer, List<String> paths) {}

  /**
   * The requested tiles of one layer as a zip of {@code z/x/y.ext} entries (missing ones left out).
   */
  @PostMapping(value = "/sync/tiles", consumes = MediaType.APPLICATION_JSON_VALUE)
  void tiles(@RequestBody TilesRequest request, HttpServletResponse response) throws IOException {
    if (request == null || request.layer() == null || request.paths() == null) {
      error(response, HttpStatus.BAD_REQUEST, "layer and paths are required");
      return;
    }
    if (request.paths().size() > SyncSupport.MAX_BATCH) {
      error(response, HttpStatus.BAD_REQUEST, "at most " + SyncSupport.MAX_BATCH + " paths");
      return;
    }
    for (String p : request.paths()) {
      if (p == null || !SyncSupport.TILE_PATH.matcher(p).matches()) {
        error(response, HttpStatus.BAD_REQUEST, "invalid tile path: " + p);
        return;
      }
    }
    Layer layer = readable(request.layer(), response);
    if (layer == null) return;
    Path layerDir = layerDir(layer);
    response.setStatus(200);
    response.setContentType("application/zip");
    try (ZipOutputStream zip =
        new ZipOutputStream(new BufferedOutputStream(response.getOutputStream()))) {
      for (String p : request.paths()) {
        Path file = layerDir.resolve(p);
        if (!Files.isRegularFile(file)) continue;
        ZipEntry entry = new ZipEntry(p);
        entry.setLastModifiedTime(Files.getLastModifiedTime(file));
        zip.putNextEntry(entry);
        Files.copy(file, zip);
        zip.closeEntry();
      }
    }
  }

  /** Pull status of every configured source (admin). */
  @GetMapping("/sync/status")
  ResponseEntity<?> status() {
    if (!access.isAdmin(SecurityContextHolder.getContext().getAuthentication())) {
      return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }
    return ResponseEntity.ok(syncService.status());
  }

  /** Starts a pull now: one source, or all of them (admin; the write rule applies). */
  @PostMapping("/sync/run")
  ResponseEntity<?> run(@RequestParam(value = "source", required = false) String source) {
    try {
      return ResponseEntity.accepted().body(syncService.runNow(source));
    } catch (NoSuchElementException e) {
      return ResponseEntity.notFound().build();
    }
  }

  /** The layer, when it exists, can be synced and the caller may read it; else answers and null. */
  private Layer readable(String layerId, HttpServletResponse response) throws IOException {
    Layer layer = layerStore.getLayers().get(layerId);
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    if (layer == null || !access.canRead(layer, auth)) {
      // Same answer for missing and unreadable: do not reveal private layer ids.
      error(response, HttpStatus.NOT_FOUND, "Layer not found");
      return null;
    }
    if (!SyncSupport.isSyncable(layer)) {
      error(
          response,
          HttpStatus.BAD_REQUEST,
          "Layer " + layerId + " is a " + layer.sourceType() + " layer: use an export instead.");
      return null;
    }
    return layer;
  }

  private Path layerDir(Layer layer) {
    return Paths.get(configuration.getBaseTileDirectory()).resolve(layer.effectiveId());
  }

  private static void error(HttpServletResponse response, HttpStatus status, String message)
      throws IOException {
    response.setStatus(status.value());
    response.setContentType(MediaType.TEXT_PLAIN_VALUE);
    response.getWriter().write(message);
  }
}
