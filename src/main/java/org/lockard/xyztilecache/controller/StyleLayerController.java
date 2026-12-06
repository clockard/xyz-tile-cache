package org.lockard.xyztilecache.controller;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import org.lockard.xyztilecache.cache.UpstreamUnavailableException;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.handler.RasterTileHandler;
import org.lockard.xyztilecache.handler.StyledTileService;
import org.lockard.xyztilecache.handler.TileNotFoundException;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.model.StyleManifest;
import org.lockard.xyztilecache.model.StyleSource;
import org.lockard.xyztilecache.model.TileResult;
import org.lockard.xyztilecache.security.RenderTokenAuthFilter;
import org.lockard.xyztilecache.service.HttpFetcher;
import org.lockard.xyztilecache.service.LayerAccessService;
import org.lockard.xyztilecache.service.PmtilesManager;
import org.lockard.xyztilecache.service.ProtomapsFlavors;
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
 * The files behind a STYLE layer: the style (or a named variant, {@code ?style=}) rewritten to
 * point at this cache, its cached sub-source tiles, glyphs, sprites and GeoJSON/image data, plus an
 * admin refresh. A PMTiles basemap layer gets the same style, glyph and sprite endpoints for its
 * Protomaps flavors. Every read follows the layer's own ACL. The renderer reads these with its
 * service token.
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
  private final ProtomapsFlavors flavors;
  private final StyledTileService styledTiles;

  StyleLayerController(
      LayerStore layerStore,
      LayerAccessService accessService,
      StyleFiles files,
      StyleLayerService service,
      RasterTileHandler rasterTileHandler,
      PmtilesManager pmtilesManager,
      XyzConfiguration configuration,
      ObjectMapper mapper,
      ProtomapsFlavors flavors,
      StyledTileService styledTiles) {
    this.flavors = flavors;
    this.styledTiles = styledTiles;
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

  /**
   * A readable layer with styled assets and the manifest of the requested style: a STYLE layer's
   * own style or variant, or the Protomaps flavors of a PMTiles basemap layer.
   *
   * @param root directory the style's own fonts and sprites are stored under
   */
  private record Styled(Layer layer, StyleManifest manifest, Path root, ResponseEntity<?> error) {}

  private ResponseEntity<?> denied(Layer layer) {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    if (accessService.canRead(layer, auth)) return null;
    boolean anonymous =
        auth == null || !auth.isAuthenticated() || "anonymousUser".equals(auth.getPrincipal());
    return ResponseEntity.status(anonymous ? HttpStatus.UNAUTHORIZED : HttpStatus.FORBIDDEN)
        .build();
  }

  private Resolved resolve(String id) {
    if (!(layerStore.getLayers().get(id) instanceof StyleLayer layer)) {
      return new Resolved(null, null, ResponseEntity.notFound().build());
    }
    ResponseEntity<?> denied = denied(layer);
    if (denied != null) return new Resolved(null, null, denied);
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
   * @param style {@code null}/{@code "default"} for a STYLE layer's own style or a variant name;
   *     ignored for PMTiles layers, whose flavors share one set of fonts and sprites
   */
  private Styled resolveStyled(String id, String style) {
    Layer layer = layerStore.getLayers().get(id);
    if (layer instanceof StyleLayer) {
      Resolved r = resolve(id);
      if (r.error() != null) return new Styled(null, null, null, r.error());
      Optional<StyleManifest> variant = r.manifest().variant(style);
      if (variant.isEmpty()) {
        return new Styled(
            null,
            null,
            null,
            ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body("Layer '" + id + "' has no imported style '" + style + "'."));
      }
      return new Styled(layer, variant.get(), files.styleRoot(id, style), null);
    }
    if (layer == null || style != null || flavors.flavors(layer).isEmpty()) {
      return new Styled(null, null, null, ResponseEntity.notFound().build());
    }
    ResponseEntity<?> denied = denied(layer);
    if (denied != null) return new Styled(null, null, null, denied);
    try {
      return new Styled(layer, flavors.manifest(), files.layerDir(id), null);
    } catch (IOException e) {
      LOGGER.error("Bundled Protomaps styles are unreadable.", e);
      return new Styled(null, null, null, ResponseEntity.internalServerError().build());
    }
  }

  /** The styles tiles of any layer can be requested in with {@code ?style=}. */
  @GetMapping(value = "/styles", produces = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> styles(@PathVariable("id") String id) {
    Layer layer = layerStore.getLayers().get(id);
    if (layer == null) return ResponseEntity.notFound().build();
    ResponseEntity<?> denied = denied(layer);
    if (denied != null) return denied;
    return ResponseEntity.ok(
        Map.of(
            "default",
            StyledTileService.defaultStyle(layer),
            "styles",
            styledTiles.styleNames(layer)));
  }

  /**
   * The style with every URL pointing at this cache. {@code internal=true} uses {@code
   * xyz.render.internalBaseUrl} (how the renderer reaches the cache) instead of the request's own
   * base URL.
   */
  @GetMapping(value = "/style.json", produces = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> styleJson(
      @PathVariable("id") String id,
      @RequestParam(name = "internal", defaultValue = "false") boolean internal,
      @RequestParam(name = "style", required = false) String style) {
    if (style != null && (style.isBlank() || style.equals(StyleManifest.DEFAULT_STYLE))) {
      style = null;
    }
    if (style != null && !StyleLayer.isValidStyleName(style)) {
      return ResponseEntity.badRequest().body("Invalid style name.");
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

    Layer any = layerStore.getLayers().get(id);
    if (any != null && !(any instanceof StyleLayer)) {
      return flavorStyle(any, style, internal, query);
    }
    Styled r = resolveStyled(id, style);
    if (r.error() != null) return r.error();
    StyleLayer layer = (StyleLayer) r.layer();
    ObjectNode upstream;
    try {
      JsonNode node = mapper.readTree(r.root().resolve(StyleFiles.STYLE_JSON).toFile());
      if (!(node instanceof ObjectNode obj)) throw new IOException("style.json is not an object");
      upstream = obj;
    } catch (IOException | JacksonException e) {
      LOGGER.error("Failed to read stored style '{}' of layer '{}'.", style, id, e);
      return ResponseEntity.internalServerError().body("Stored style is unreadable.");
    }
    StyleManifest root = files.manifest(id).orElse(r.manifest());
    String own = style == null ? "" : "/" + StyleFiles.STYLES + "/" + style;
    boolean sharedGlyphs = java.util.Objects.equals(r.manifest().glyphsUrl(), root.glyphsUrl());
    boolean sharedSprites =
        r.manifest().sprites().equals(root.sprites())
            && r.manifest().spriteArray() == root.spriteArray();
    ObjectNode served =
        StyleRewriter.rewrite(
            upstream,
            id,
            r.manifest(),
            new StyleRewriter.Target(baseUrl(internal), query),
            new java.util.HashSet<>(layer.excludedLayers()),
            sharedGlyphs ? "" : own,
            sharedSprites ? "" : own);
    return ResponseEntity.ok()
        .header(HttpHeaders.CACHE_CONTROL, visibility(layer) + ", no-cache")
        .body(served);
  }

  /** A Protomaps flavor of a PMTiles basemap layer, drawn from the layer's own vector tiles. */
  private ResponseEntity<?> flavorStyle(
      Layer layer, String style, boolean internal, Map<String, String> query) {
    List<String> available = flavors.flavors(layer);
    if (style == null || !available.contains(style)) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND)
          .body(
              available.isEmpty()
                  ? "Layer '" + layer.effectiveId() + "' has no predefined styles."
                  : "Unknown style. Available: " + String.join(", ", available) + ".");
    }
    ResponseEntity<?> denied = denied(layer);
    if (denied != null) return denied;
    try {
      return ResponseEntity.ok()
          .header(HttpHeaders.CACHE_CONTROL, visibility(layer) + ", no-cache")
          .body(flavors.style(layer, style, baseUrl(internal), query));
    } catch (IOException e) {
      LOGGER.error("Bundled Protomaps style '{}' is unreadable.", style, e);
      return ResponseEntity.internalServerError().build();
    }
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

  @GetMapping({"/fonts/{fontstack}/{range}.pbf", "/styles/{style}/fonts/{fontstack}/{range}.pbf"})
  ResponseEntity<?> glyphs(
      @PathVariable("id") String id,
      @PathVariable(name = "style", required = false) String style,
      @PathVariable("fontstack") String fontstack,
      @PathVariable("range") String range) {
    if (!StyleFiles.isSafeFontstack(fontstack) || !StyleFiles.isValidRange(range)) {
      return ResponseEntity.badRequest().build();
    }
    if (style != null && !StyleLayer.isValidStyleName(style)) {
      return ResponseEntity.badRequest().build();
    }
    Styled r = resolveStyled(id, style);
    if (r.error() != null) return r.error();
    try {
      return asset(r.layer(), PROTOBUF, service.glyphs(r.root(), r.manifest(), fontstack, range));
    } catch (HttpFetcher.FetchException e) {
      LOGGER.debug(
          "Glyphs {} {} for layer '{}' unavailable: {}", fontstack, range, id, e.getMessage());
      return ResponseEntity.status(HttpStatus.BAD_GATEWAY).build();
    } catch (IOException e) {
      LOGGER.warn("Failed to serve glyphs {} {} for layer '{}'.", fontstack, range, id, e);
      return ResponseEntity.internalServerError().build();
    }
  }

  /**
   * {@code name} is {@code {spriteId}} or {@code {spriteId}@2x}; {@code ext} json or png. A sprite
   * missing on disk is fetched (online) and stored on first use.
   */
  @GetMapping({"/sprite/{name}.{ext}", "/styles/{style}/sprite/{name}.{ext}"})
  ResponseEntity<?> sprite(
      @PathVariable("id") String id,
      @PathVariable(name = "style", required = false) String style,
      @PathVariable("name") String name,
      @PathVariable("ext") String ext) {
    String ratio = name.endsWith("@2x") ? "@2x" : "";
    String spriteId = name.substring(0, name.length() - ratio.length());
    if (!StyleFiles.isSafeSpriteId(spriteId) || !(ext.equals("json") || ext.equals("png"))) {
      return ResponseEntity.badRequest().build();
    }
    if (style != null && !StyleLayer.isValidStyleName(style)) {
      return ResponseEntity.badRequest().build();
    }
    Styled r = resolveStyled(id, style);
    if (r.error() != null) return r.error();
    MediaType type = ext.equals("json") ? MediaType.APPLICATION_JSON : MediaType.IMAGE_PNG;
    try {
      Optional<byte[]> data =
          r.layer() instanceof StyleLayer
              ? service.sprite(r.root(), r.manifest(), spriteId, ratio, ext)
              : flavors.bundledSprite(spriteId, ratio, ext);
      return data.<ResponseEntity<?>>map(d -> asset(r.layer(), type, d))
          .orElseGet(() -> ResponseEntity.notFound().build());
    } catch (HttpFetcher.FetchException e) {
      LOGGER.debug("Sprite {} for layer '{}' unavailable: {}", name, id, e.getMessage());
      return ResponseEntity.status(HttpStatus.BAD_GATEWAY).build();
    } catch (IOException e) {
      LOGGER.warn("Failed to serve sprite {} for layer '{}'.", name, id, e);
      return ResponseEntity.internalServerError().build();
    }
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

  private ResponseEntity<?> file(Layer layer, Path path, MediaType type) {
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

  private static ResponseEntity<?> asset(Layer layer, MediaType type, byte[] data) {
    return ResponseEntity.ok()
        .contentType(type)
        .header(HttpHeaders.CACHE_CONTROL, visibility(layer) + ", max-age=" + ASSET_MAX_AGE_SECONDS)
        .body(data);
  }

  private static String visibility(Layer layer) {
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
