package org.lockard.xyztilecache.controller;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import org.lockard.xyztilecache.cache.UpstreamUnavailableException;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.handler.RasterTileHandler;
import org.lockard.xyztilecache.handler.TileNotFoundException;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.model.StyleManifest;
import org.lockard.xyztilecache.model.StyleSource;
import org.lockard.xyztilecache.model.TileResult;
import org.lockard.xyztilecache.security.RenderTokenAuthFilter;
import org.lockard.xyztilecache.service.HttpFetcher;
import org.lockard.xyztilecache.service.LayerAccessService;
import org.lockard.xyztilecache.service.PmtilesManager;
import org.lockard.xyztilecache.service.StyleFiles;
import org.lockard.xyztilecache.service.StyleLayerService;
import org.lockard.xyztilecache.service.StyleRewriter;
import org.lockard.xyztilecache.store.LayerStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The files behind a STYLE layer: the style rewritten to point at this cache, its cached sub-source
 * tiles, glyphs, sprites and GeoJSON/image data, plus an admin refresh. Every read follows the
 * STYLE layer's own ACL. The renderer reads these with its service token.
 */
@RestController
@RequestMapping("/layers/{id}")
class StyleLayerController {

  private static final Logger LOGGER = LoggerFactory.getLogger(StyleLayerController.class);
  private static final MediaType PROTOBUF = MediaType.parseMediaType("application/x-protobuf");
  private static final long ASSET_MAX_AGE_SECONDS = 86_400L;
  private static final int MAX_ZOOM = 30;
  private static final int COMPRESSION_GZIP = 2;

  private final LayerStore layerStore;
  private final LayerAccessService accessService;
  private final StyleFiles files;
  private final StyleLayerService service;
  private final RasterTileHandler rasterTileHandler;
  private final PmtilesManager pmtilesManager;
  private final XyzConfiguration configuration;
  private final ObjectMapper mapper;

  StyleLayerController(
      LayerStore layerStore,
      LayerAccessService accessService,
      StyleFiles files,
      StyleLayerService service,
      RasterTileHandler rasterTileHandler,
      PmtilesManager pmtilesManager,
      XyzConfiguration configuration,
      ObjectMapper mapper) {
    this.pmtilesManager = pmtilesManager;
    this.layerStore = layerStore;
    this.accessService = accessService;
    this.files = files;
    this.service = service;
    this.rasterTileHandler = rasterTileHandler;
    this.configuration = configuration;
    this.mapper = mapper;
  }

  /** A readable STYLE layer and its manifest, or the response to send instead. */
  private record Resolved(StyleLayer layer, StyleManifest manifest, ResponseEntity<?> error) {}

  private Resolved resolve(String id) {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    if (!(layerStore.getLayers().get(id) instanceof StyleLayer layer)) {
      return new Resolved(null, null, ResponseEntity.notFound().build());
    }
    if (!accessService.canRead(layer, auth)) {
      boolean anonymous =
          auth == null || !auth.isAuthenticated() || "anonymousUser".equals(auth.getPrincipal());
      return new Resolved(
          null,
          null,
          ResponseEntity.status(anonymous ? HttpStatus.UNAUTHORIZED : HttpStatus.FORBIDDEN)
              .build());
    }
    Optional<StyleManifest> manifest = files.manifest(id);
    if (manifest.isEmpty()) {
      return new Resolved(
          null,
          null,
          ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
              .body("The style for layer '" + id + "' has not been imported yet."));
    }
    return new Resolved(layer, manifest.get(), null);
  }

  /**
   * The style with every URL pointing at this cache. {@code internal=true} uses {@code
   * xyz.render.internalBaseUrl} (how the renderer reaches the cache) instead of the request's own
   * base URL.
   */
  @GetMapping(value = "/style.json", produces = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> styleJson(
      @PathVariable("id") String id,
      @RequestParam(name = "internal", defaultValue = "false") boolean internal) {
    Resolved r = resolve(id);
    if (r.error() != null) return r.error();
    ObjectNode upstream;
    try {
      JsonNode node = mapper.readTree(files.styleDocument(id).toFile());
      if (!(node instanceof ObjectNode obj)) throw new IOException("style.json is not an object");
      upstream = obj;
    } catch (IOException | JacksonException e) {
      LOGGER.error("Failed to read stored style of layer '{}'.", id, e);
      return ResponseEntity.internalServerError().body("Stored style is unreadable.");
    }
    // The renderer cannot send headers: hand its token back on every URL so the tile, glyph and
    // sprite requests it makes are authorized too. Only the renderer (already holding the token)
    // ever receives it.
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    String token = configuration.getRender().getServiceToken();
    Map<String, String> query =
        accessService.isRenderer(auth) && token != null && !token.isBlank()
            ? Map.of(RenderTokenAuthFilter.PARAM, token)
            : Map.of();
    ObjectNode served =
        StyleRewriter.rewrite(
            upstream,
            id,
            r.manifest(),
            new StyleRewriter.Target(baseUrl(internal), query),
            new java.util.HashSet<>(r.layer().excludedLayers()));
    return ResponseEntity.ok()
        .header(HttpHeaders.CACHE_CONTROL, visibility(r.layer()) + ", no-cache")
        .body(served);
  }

  /** A cached sub-source tile, fetched from upstream on a miss like any XYZ tile. */
  @GetMapping("/sources/{source}/{z}/{x}/{y}.{ext}")
  ResponseEntity<?> sourceTile(
      @PathVariable("id") String id,
      @PathVariable("source") String source,
      @PathVariable("z") int z,
      @PathVariable("x") int x,
      @PathVariable("y") int y) {
    if (z < 0 || z > MAX_ZOOM || x < 0 || y < 0 || x >= (1L << z) || y >= (1L << z)) {
      return ResponseEntity.notFound().build();
    }
    Resolved r = resolve(id);
    if (r.error() != null) return r.error();
    Optional<StyleSource> src = r.manifest().sourceByDir(source);
    if (src.isEmpty()) return ResponseEntity.notFound().build();
    StyleSource styleSource = src.get();
    var tileLayer = styleSource.toTileLayer(r.layer());
    Integer minZoom = styleSource.sourceInfo() != null ? styleSource.sourceInfo().minZoom() : null;
    if (z > styleSource.maxZoom() || (minZoom != null && z < minZoom)) {
      return ResponseEntity.notFound().build();
    }
    Optional<TileResult> result;
    try {
      // PMTiles sources: local archives in the source's directory, cached tiles, then the remote
      // archive (PmtilesManager). XYZ sources: the XYZ tile cache.
      result =
          styleSource.isPmtiles()
              ? pmtilesManager.getTile(tileLayer.effectiveId(), z, x, y)
              : rasterTileHandler.getTile(tileLayer, z, x, y);
    } catch (UpstreamUnavailableException e) {
      return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
    } catch (TileNotFoundException e) {
      return ResponseEntity.notFound().build();
    } catch (IOException e) {
      LOGGER.warn(
          "Error reading source tile {}/{}/{}/{}/{}: {}", id, source, z, x, y, e.getMessage());
      return ResponseEntity.internalServerError().build();
    }
    if (result.isEmpty()) return ResponseEntity.noContent().build();
    TileResult tile = result.get();
    HttpHeaders headers = new HttpHeaders();
    headers.add(HttpHeaders.CONTENT_TYPE, tile.contentType());
    headers.add(
        HttpHeaders.CACHE_CONTROL,
        visibility(r.layer()) + ", max-age=" + configuration.getDefaultCacheMaxAgeSeconds());
    if (tile.tileCompression() == COMPRESSION_GZIP) {
      headers.add(HttpHeaders.CONTENT_ENCODING, "gzip");
    }
    return new ResponseEntity<>(tile.data(), headers, HttpStatus.OK);
  }

  @GetMapping("/fonts/{fontstack}/{range}.pbf")
  ResponseEntity<?> glyphs(
      @PathVariable("id") String id,
      @PathVariable("fontstack") String fontstack,
      @PathVariable("range") String range) {
    if (!StyleFiles.isSafeFontstack(fontstack) || !StyleFiles.isValidRange(range)) {
      return ResponseEntity.badRequest().build();
    }
    Resolved r = resolve(id);
    if (r.error() != null) return r.error();
    try {
      return asset(r.layer(), PROTOBUF, service.glyphs(id, r.manifest(), fontstack, range));
    } catch (HttpFetcher.FetchException e) {
      LOGGER.debug(
          "Glyphs {} {} for layer '{}' unavailable: {}", fontstack, range, id, e.getMessage());
      return ResponseEntity.status(HttpStatus.BAD_GATEWAY).build();
    } catch (IOException e) {
      LOGGER.warn("Failed to serve glyphs {} {} for layer '{}'.", fontstack, range, id, e);
      return ResponseEntity.internalServerError().build();
    }
  }

  /** {@code name} is {@code {spriteId}} or {@code {spriteId}@2x}; {@code ext} json or png. */
  @GetMapping("/sprite/{name}.{ext}")
  ResponseEntity<?> sprite(
      @PathVariable("id") String id,
      @PathVariable("name") String name,
      @PathVariable("ext") String ext) {
    String ratio = name.endsWith("@2x") ? "@2x" : "";
    String spriteId = name.substring(0, name.length() - ratio.length());
    if (!StyleFiles.isSafeSpriteId(spriteId) || !(ext.equals("json") || ext.equals("png"))) {
      return ResponseEntity.badRequest().build();
    }
    Resolved r = resolve(id);
    if (r.error() != null) return r.error();
    MediaType type = ext.equals("json") ? MediaType.APPLICATION_JSON : MediaType.IMAGE_PNG;
    return file(r.layer(), files.sprite(id, spriteId, ratio, ext), type);
  }

  @GetMapping("/data/{file:.+}")
  ResponseEntity<?> data(@PathVariable("id") String id, @PathVariable("file") String file) {
    if (!StyleFiles.isSafeDataFile(file)) {
      return ResponseEntity.badRequest().build();
    }
    Resolved r = resolve(id);
    if (r.error() != null) return r.error();
    return file(r.layer(), files.data(id, file), dataType(file));
  }

  /** Re-imports the style from its URL (admin). Cached tiles of unchanged sources are kept. */
  @PostMapping("/refresh")
  ResponseEntity<?> refresh(@PathVariable("id") String id) {
    try {
      return ResponseEntity.ok(service.refresh(id));
    } catch (NoSuchElementException e) {
      return ResponseEntity.notFound().build();
    } catch (IllegalArgumentException | IllegalStateException e) {
      return ResponseEntity.badRequest().body(e.getMessage());
    } catch (HttpFetcher.FetchException e) {
      return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(e.getMessage());
    } catch (IOException e) {
      LOGGER.error("Failed to refresh style layer '{}'.", id, e);
      return ResponseEntity.internalServerError().body("Failed to refresh style.");
    }
  }

  // ── Helpers ───────────────────────────────────────────────────────────────

  private String baseUrl(boolean internal) {
    String configured = configuration.getRender().getInternalBaseUrl();
    if (internal && configured != null && !configured.isBlank()) {
      return configured.endsWith("/")
          ? configured.substring(0, configured.length() - 1)
          : configured;
    }
    return ServletUriComponentsBuilder.fromCurrentContextPath().build().toUriString();
  }

  private ResponseEntity<?> file(StyleLayer layer, Path path, MediaType type) {
    if (!Files.isRegularFile(path)) {
      return ResponseEntity.notFound().build();
    }
    try {
      return asset(layer, type, Files.readAllBytes(path));
    } catch (IOException e) {
      LOGGER.warn("Failed to read style asset {}.", path, e);
      return ResponseEntity.internalServerError().build();
    }
  }

  private static ResponseEntity<?> asset(StyleLayer layer, MediaType type, byte[] data) {
    return ResponseEntity.ok()
        .contentType(type)
        .header(HttpHeaders.CACHE_CONTROL, visibility(layer) + ", max-age=" + ASSET_MAX_AGE_SECONDS)
        .body(data);
  }

  private static String visibility(StyleLayer layer) {
    return layer.isPublic() ? "public" : "private";
  }

  private static MediaType dataType(String file) {
    String ext = file.substring(file.lastIndexOf('.') + 1);
    return switch (ext) {
      case "geojson", "json" -> MediaType.parseMediaType("application/geo+json");
      case "jpg", "jpeg" -> MediaType.IMAGE_JPEG;
      case "gif" -> MediaType.IMAGE_GIF;
      case "webp" -> MediaType.parseMediaType("image/webp");
      default -> MediaType.IMAGE_PNG;
    };
  }
}
