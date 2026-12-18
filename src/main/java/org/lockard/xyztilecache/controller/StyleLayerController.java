package org.lockard.xyztilecache.controller;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.handler.RasterTileHandler;
import org.lockard.xyztilecache.handler.StyledTileService;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.model.StyleManifest;
import org.lockard.xyztilecache.model.StyleSource;
import org.lockard.xyztilecache.model.TileResult;
import org.lockard.xyztilecache.security.RenderTokenAuthFilter;
import org.lockard.xyztilecache.service.LayerAccessService;
import org.lockard.xyztilecache.service.PmtilesManager;
import org.lockard.xyztilecache.service.ProtomapsFlavors;
import org.lockard.xyztilecache.service.StyleFiles;
import org.lockard.xyztilecache.service.StyleLayerService;
import org.lockard.xyztilecache.service.StyleRewriter;
import org.lockard.xyztilecache.store.LayerStore;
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
import org.springframework.web.server.ResponseStatusException;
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

  /** A readable STYLE layer and its manifest. */
  private record Resolved(StyleLayer layer, StyleManifest manifest) {}

  /**
   * A readable layer with styled assets and the manifest of the requested style: a STYLE layer's
   * own style or variant, or the Protomaps flavors of a PMTiles basemap layer.
   *
   * @param root directory the style's own fonts and sprites are stored under
   */
  private record Styled(Layer layer, StyleManifest manifest, Path root) {}

  private Layer readable(String id) {
    Layer layer = layerStore.getLayers().get(id);
    if (layer == null) throw new NoSuchElementException();
    accessService.requireRead(layer);
    return layer;
  }

  private Resolved resolve(String id) {
    if (!(layerStore.getLayers().get(id) instanceof StyleLayer layer)) {
      throw new NoSuchElementException();
    }
    accessService.requireRead(layer);
    StyleManifest manifest =
        files
            .manifest(id)
            .orElseThrow(
                () ->
                    new ResponseStatusException(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "The style for layer '" + id + "' has not been imported yet."));
    return new Resolved(layer, manifest);
  }

  /**
   * @param style {@code null}/{@code "default"} for a STYLE layer's own style or a variant name;
   *     ignored for PMTiles layers, whose flavors share one set of fonts and sprites
   */
  private Styled resolveStyled(String id, String style) throws IOException {
    Layer layer = layerStore.getLayers().get(id);
    if (layer instanceof StyleLayer) {
      Resolved r = resolve(id);
      StyleManifest variant =
          r.manifest()
              .variant(style)
              .orElseThrow(
                  () ->
                      new NoSuchElementException(
                          "Layer '" + id + "' has no imported style '" + style + "'."));
      return new Styled(layer, variant, files.styleRoot(id, style));
    }
    if (layer == null || style != null || flavors.flavors(layer).isEmpty()) {
      throw new NoSuchElementException();
    }
    accessService.requireRead(layer);
    return new Styled(layer, flavors.manifest(), files.layerDir(id));
  }

  /** The styles tiles of any layer can be requested in with {@code ?style=}. */
  @GetMapping(value = "/styles", produces = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> styles(@PathVariable("id") String id) {
    Layer layer = readable(id);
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
      @RequestParam(name = "style", required = false) String style)
      throws IOException {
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
    StyleLayer layer = (StyleLayer) r.layer();
    ObjectNode upstream;
    try {
      JsonNode node = mapper.readTree(r.root().resolve(StyleFiles.STYLE_JSON).toFile());
      if (!(node instanceof ObjectNode obj)) throw new IOException("style.json is not an object");
      upstream = obj;
    } catch (JacksonException e) {
      throw new IOException("Stored style '" + style + "' of layer '" + id + "' is unreadable", e);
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
      Layer layer, String style, boolean internal, Map<String, String> query) throws IOException {
    List<String> available = flavors.flavors(layer);
    if (style == null || !available.contains(style)) {
      throw new NoSuchElementException(
          available.isEmpty()
              ? "Layer '" + layer.effectiveId() + "' has no predefined styles."
              : "Unknown style. Available: " + String.join(", ", available) + ".");
    }
    accessService.requireRead(layer);
    return ResponseEntity.ok()
        .header(HttpHeaders.CACHE_CONTROL, visibility(layer) + ", no-cache")
        .body(flavors.style(layer, style, baseUrl(internal), query));
  }

  /** A cached sub-source tile, fetched from upstream on a miss like any XYZ tile. */
  @GetMapping("/sources/{source}/{z}/{x}/{y}.{ext}")
  ResponseEntity<?> sourceTile(
      @PathVariable("id") String id,
      @PathVariable("source") String source,
      @PathVariable("z") int z,
      @PathVariable("x") int x,
      @PathVariable("y") int y)
      throws IOException {
    if (z < 0 || z > MAX_ZOOM || x < 0 || y < 0 || x >= (1L << z) || y >= (1L << z)) {
      return ResponseEntity.notFound().build();
    }
    Resolved r = resolve(id);
    Optional<StyleSource> src = r.manifest().sourceByDir(source);
    if (src.isEmpty()) return ResponseEntity.notFound().build();
    StyleSource styleSource = src.get();
    var tileLayer = styleSource.toTileLayer(r.layer());
    Integer minZoom = styleSource.sourceInfo() != null ? styleSource.sourceInfo().minZoom() : null;
    if (z > styleSource.maxZoom() || (minZoom != null && z < minZoom)) {
      return ResponseEntity.notFound().build();
    }
    // PMTiles sources: local archives in the source's directory, cached tiles, then the remote
    // archive (PmtilesManager). XYZ sources: the XYZ tile cache.
    Optional<TileResult> result =
        styleSource.isPmtiles()
            ? pmtilesManager.getTile(tileLayer.effectiveId(), z, x, y)
            : rasterTileHandler.getTile(tileLayer, z, x, y);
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
      @PathVariable("range") String range)
      throws IOException {
    if (!StyleFiles.isSafeFontstack(fontstack) || !StyleFiles.isValidRange(range)) {
      return ResponseEntity.badRequest().build();
    }
    if (style != null && !StyleLayer.isValidStyleName(style)) {
      return ResponseEntity.badRequest().build();
    }
    Styled r = resolveStyled(id, style);
    return asset(r.layer(), PROTOBUF, service.glyphs(r.root(), r.manifest(), fontstack, range));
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
      @PathVariable("ext") String ext)
      throws IOException {
    String ratio = name.endsWith("@2x") ? "@2x" : "";
    String spriteId = name.substring(0, name.length() - ratio.length());
    if (!StyleFiles.isSafeSpriteId(spriteId) || !(ext.equals("json") || ext.equals("png"))) {
      return ResponseEntity.badRequest().build();
    }
    if (style != null && !StyleLayer.isValidStyleName(style)) {
      return ResponseEntity.badRequest().build();
    }
    Styled r = resolveStyled(id, style);
    MediaType type = ext.equals("json") ? MediaType.APPLICATION_JSON : MediaType.IMAGE_PNG;
    Optional<byte[]> data =
        r.layer() instanceof StyleLayer
            ? service.sprite(r.root(), r.manifest(), spriteId, ratio, ext)
            : flavors.bundledSprite(spriteId, ratio, ext);
    return data.<ResponseEntity<?>>map(d -> asset(r.layer(), type, d))
        .orElseGet(() -> ResponseEntity.notFound().build());
  }

  @GetMapping("/data/{file:.+}")
  ResponseEntity<?> data(@PathVariable("id") String id, @PathVariable("file") String file)
      throws IOException {
    if (!StyleFiles.isSafeDataFile(file)) {
      return ResponseEntity.badRequest().build();
    }
    Resolved r = resolve(id);
    return file(r.layer(), files.data(id, file), dataType(file));
  }

  /** Re-imports the style from its URL (admin). Cached tiles of unchanged sources are kept. */
  @PostMapping("/refresh")
  ResponseEntity<?> refresh(@PathVariable("id") String id) throws IOException {
    return ResponseEntity.ok(service.refresh(id));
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

  private ResponseEntity<?> file(Layer layer, Path path, MediaType type) throws IOException {
    if (!Files.isRegularFile(path)) {
      return ResponseEntity.notFound().build();
    }
    return asset(layer, type, Files.readAllBytes(path));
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
