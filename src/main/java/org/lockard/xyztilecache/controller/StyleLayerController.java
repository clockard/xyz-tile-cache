package org.lockard.xyztilecache.controller;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import org.lockard.xyztilecache.cache.TileNotFoundException;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.handler.TileService;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.security.RenderTokenAuthFilter;
import org.lockard.xyztilecache.service.LayerAccessService;
import org.lockard.xyztilecache.store.LayerStore;
import org.lockard.xyztilecache.style.ProtomapsFlavors;
import org.lockard.xyztilecache.style.StyleAssets;
import org.lockard.xyztilecache.style.StyleFiles;
import org.lockard.xyztilecache.style.StyleLayerService;
import org.lockard.xyztilecache.style.StyleManifest;
import org.lockard.xyztilecache.style.StyleRewriter;
import org.lockard.xyztilecache.style.StyleSource;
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

  private final LayerStore layerStore;
  private final LayerAccessService accessService;
  private final StyleFiles files;
  private final StyleLayerService service;
  private final StyleAssets assets;
  private final XyzConfiguration configuration;
  private final ProtomapsFlavors flavors;
  private final TileService tiles;
  private final TileResponses responses;

  StyleLayerController(
      LayerStore layerStore,
      LayerAccessService accessService,
      StyleFiles files,
      StyleLayerService service,
      StyleAssets assets,
      XyzConfiguration configuration,
      ProtomapsFlavors flavors,
      TileService tiles,
      TileResponses responses) {
    this.responses = responses;
    this.flavors = flavors;
    this.tiles = tiles;
    this.layerStore = layerStore;
    this.accessService = accessService;
    this.files = files;
    this.service = service;
    this.assets = assets;
    this.configuration = configuration;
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
   * @param style as requested: the layer's own style ({@code null}, {@code "default"}) or a variant
   *     name; ignored for PMTiles layers, whose flavors share one set of fonts and sprites
   */
  private Styled resolveStyled(String id, String style) throws IOException {
    Layer layer = layerStore.getLayers().get(id);
    if (layer instanceof StyleLayer) {
      String name = TileService.requestedStyle(layer, style);
      Resolved r = resolve(id);
      StyleManifest variant =
          r.manifest()
              .variant(name)
              .orElseThrow(
                  () ->
                      new NoSuchElementException(
                          "Layer '" + id + "' has no imported style '" + name + "'."));
      return new Styled(layer, variant, files.styleRoot(id, name));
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
        Map.of("default", TileService.defaultStyle(layer), "styles", tiles.styleNames(layer)));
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
    Layer any = layerStore.getLayers().get(id);
    if (any == null) throw new NoSuchElementException();
    style = TileService.requestedStyle(any, style);
    if (style != null && !StyleLayer.isValidStyleName(style)) {
      throw new IllegalArgumentException("Invalid style name.");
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

    if (!(any instanceof StyleLayer)) {
      return flavorStyle(any, style, internal, query);
    }
    Styled r = resolveStyled(id, style);
    StyleLayer layer = (StyleLayer) r.layer();
    ObjectNode served =
        assets.servedStyle(
            layer,
            style,
            r.manifest(),
            r.root(),
            new StyleRewriter.Target(baseUrl(internal), query));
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

  /**
   * A cached sub-source tile, fetched from upstream on a miss like any XYZ tile. The sub-source is
   * an XYZ or PMTiles layer of its own (see {@link StyleSource#toTileLayer}), carrying the STYLE
   * layer's ACL and expiration, and is answered like {@code /tilesZYX}.
   */
  @GetMapping("/sources/{source}/{z}/{x}/{y}.{ext}")
  ResponseEntity<byte[]> sourceTile(
      @PathVariable("id") String id,
      @PathVariable("source") String source,
      @PathVariable("z") int z,
      @PathVariable("x") int x,
      @PathVariable("y") int y)
      throws IOException {
    if (TileResponses.isOutsideGrid(z, x, y)) {
      throw new TileNotFoundException();
    }
    Resolved r = resolve(id);
    StyleSource styleSource =
        r.manifest()
            .sourceByDir(source)
            .orElseThrow(() -> new NoSuchElementException("No source '" + source + "'."));
    Integer minZoom = styleSource.sourceInfo() != null ? styleSource.sourceInfo().minZoom() : null;
    if (z > styleSource.maxZoom() || (minZoom != null && z < minZoom)) {
      throw new TileNotFoundException();
    }
    Layer tileLayer = styleSource.toTileLayer(r.layer());
    return responses.respond(tileLayer, tiles.getTile(tileLayer, z, x, y), false);
  }

  @GetMapping({"/fonts/{fontstack}/{range}.pbf", "/styles/{style}/fonts/{fontstack}/{range}.pbf"})
  ResponseEntity<?> glyphs(
      @PathVariable("id") String id,
      @PathVariable(name = "style", required = false) String style,
      @PathVariable("fontstack") String fontstack,
      @PathVariable("range") String range)
      throws IOException {
    if (!StyleFiles.isSafeFontstack(fontstack) || !StyleFiles.isValidRange(range)) {
      throw new IllegalArgumentException("Invalid font stack or range.");
    }
    if (style != null && !StyleLayer.isValidStyleName(style)) {
      throw new IllegalArgumentException("Invalid style name.");
    }
    Styled r = resolveStyled(id, style);
    return asset(r.layer(), PROTOBUF, assets.glyphs(r.root(), r.manifest(), fontstack, range));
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
      throw new IllegalArgumentException("Invalid sprite name.");
    }
    if (style != null && !StyleLayer.isValidStyleName(style)) {
      throw new IllegalArgumentException("Invalid style name.");
    }
    Styled r = resolveStyled(id, style);
    MediaType type = ext.equals("json") ? MediaType.APPLICATION_JSON : MediaType.IMAGE_PNG;
    Optional<byte[]> data =
        r.layer() instanceof StyleLayer
            ? assets.sprite(r.root(), r.manifest(), spriteId, ratio, ext)
            : flavors.bundledSprite(spriteId, ratio, ext);
    return asset(
        r.layer(),
        type,
        data.orElseThrow(() -> new NoSuchElementException("Sprite '" + name + "' not found.")));
  }

  @GetMapping("/data/{file:.+}")
  ResponseEntity<?> data(@PathVariable("id") String id, @PathVariable("file") String file)
      throws IOException {
    if (!StyleFiles.isSafeDataFile(file)) {
      throw new IllegalArgumentException("Invalid data file name.");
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
      throw new NoSuchElementException("File '" + path.getFileName() + "' not found.");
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
