package org.lockard.xyztilecache.service;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.lockard.xyztilecache.model.StyleManifest;
import org.lockard.xyztilecache.model.StyleSource;
import org.lockard.xyztilecache.model.TileFormat;
import org.lockard.xyztilecache.model.TileSourceInfo;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Turns a stored upstream style into the document this cache serves: every tile source points at
 * the cache's own tile endpoint, and glyphs, sprites and GeoJSON/image data at the cache's copies.
 * Pure functions only, so the mapping is unit-testable without Spring.
 */
public final class StyleRewriter {

  private StyleRewriter() {}

  /**
   * Where the served style's URLs point.
   *
   * @param baseUrl scheme, host and context path of the cache, without a trailing slash
   * @param query parameters appended to every URL (e.g. the renderer's token); may be empty
   */
  public record Target(String baseUrl, Map<String, String> query) {
    public Target {
      query = query == null ? Map.of() : Map.copyOf(query);
    }
  }

  /** Source keys that describe where tiles come from; replaced by the cache's own. */
  private static final Set<String> TILE_LOCATION_KEYS =
      Set.of("url", "tiles", "scheme", "minzoom", "maxzoom", "bounds");

  /**
   * Expression operators that take no or only string arguments. An all-string array starting with
   * one of these (e.g. {@code ["get", "font"]}, {@code ["zoom"]}) is an expression, not a font
   * stack.
   */
  private static final Set<String> STRING_ARG_OPERATORS =
      Set.of(
          "get",
          "has",
          "var",
          "image",
          "to-string",
          "string",
          "literal",
          "global-state",
          "config",
          "feature-state",
          "downcase",
          "upcase",
          "concat",
          "typeof",
          "zoom",
          "geometry-type",
          "id",
          "properties",
          "line-progress",
          "accumulated",
          "heatmap-density",
          "pitch",
          "distance-from-center",
          "elevation");

  /**
   * @param upstream stored upstream style (not modified)
   * @param layerId the STYLE layer the style belongs to
   * @param manifest what the import recorded about the style's sources and assets
   */
  public static ObjectNode rewrite(
      ObjectNode upstream, String layerId, StyleManifest manifest, Target target) {
    return rewrite(upstream, layerId, manifest, target, Set.of());
  }

  /**
   * As {@link #rewrite(ObjectNode, String, StyleManifest, Target)}, leaving out the style layers
   * whose ids are in {@code excludedLayers}.
   */
  public static ObjectNode rewrite(
      ObjectNode upstream,
      String layerId,
      StyleManifest manifest,
      Target target,
      Set<String> excludedLayers) {
    return rewrite(upstream, layerId, manifest, target, excludedLayers, "", "");
  }

  /**
   * As {@link #rewrite(ObjectNode, String, StyleManifest, Target, Set)}, with the glyphs and
   * sprites under {@code /layers/{id}{fontsPath}/fonts} and {@code /layers/{id}{spritePath}/sprite}
   * ({@code ""} for the layer's own, {@code /styles/{name}} for a variant's own copies).
   */
  public static ObjectNode rewrite(
      ObjectNode upstream,
      String layerId,
      StyleManifest manifest,
      Target target,
      Set<String> excludedLayers,
      String fontsPath,
      String spritePath) {
    ObjectNode out = upstream.deepCopy();
    if (!excludedLayers.isEmpty() && out.path("layers").isArray()) {
      ArrayNode kept = out.putArray("layers");
      for (JsonNode l : upstream.path("layers")) {
        if (!excludedLayers.contains(l.path("id").asString(""))) kept.add(l.deepCopy());
      }
    }
    String layerBase = target.baseUrl() + "/layers/" + layerId;

    JsonNode sources = out.path("sources");
    if (sources instanceof ObjectNode sourcesObj) {
      for (String name : new ArrayList<>(sourcesObj.propertyNames())) {
        if (!(sourcesObj.get(name) instanceof ObjectNode src)) continue;
        StyleSource tileSource = manifest.sources().get(name);
        String dataFile = manifest.sourceData().get(name);
        if (tileSource != null) {
          rewriteTileSource(src, tileSource, layerBase, target);
        } else if (dataFile != null) {
          String url = withQuery(layerBase + "/data/" + dataFile, target.query());
          if ("image".equals(src.path("type").asString(""))) {
            src.put("url", url);
          } else {
            src.put("data", url);
          }
        }
      }
    }

    if (manifest.glyphsUrl() != null) {
      out.put(
          "glyphs",
          withQuery(layerBase + fontsPath + "/fonts/{fontstack}/{range}.pbf", target.query()));
    }

    if (!manifest.sprites().isEmpty()) {
      if (manifest.spriteArray()) {
        ArrayNode arr = out.putArray("sprite");
        // Keep the upstream order: the first sprite is the default namespace.
        JsonNode original = upstream.path("sprite");
        for (JsonNode entry : original) {
          String id = entry.path("id").asString(null);
          if (id == null || !manifest.sprites().containsKey(id)) continue;
          ObjectNode e = arr.addObject();
          e.put("id", id);
          e.put("url", withQuery(layerBase + spritePath + "/sprite/" + id, target.query()));
        }
      } else {
        out.put("sprite", withQuery(layerBase + spritePath + "/sprite/default", target.query()));
      }
    }
    return out;
  }

  /** Points a tile source at the layer's cached copy, with the zoom range the import recorded. */
  private static void rewriteTileSource(
      ObjectNode src, StyleSource source, String layerBase, Target target) {
    TILE_LOCATION_KEYS.forEach(src::remove);
    TileSourceInfo info = source.sourceInfo();
    String ext =
        info != null && info.format() != null
            ? info.format()
            : TileFormat.extensionOfUrl(source.urlTemplate());
    src.putArray("tiles")
        .add(
            withQuery(
                layerBase + "/sources/" + source.dir() + "/{z}/{x}/{y}." + ext, target.query()));
    if (info != null && info.minZoom() != null) src.put("minzoom", info.minZoom());
    src.put("maxzoom", source.maxZoom());
    if (info != null && info.bounds() != null && info.bounds().size() == 4) {
      ArrayNode bounds = src.putArray("bounds");
      info.bounds().forEach(bounds::add);
    }
    if (!src.has("attribution") && source.attribution() != null) {
      src.put("attribution", source.attribution());
    }
  }

  /** Appends {@code query} to {@code url}; template braces in the URL are left untouched. */
  public static String withQuery(String url, Map<String, String> query) {
    if (query.isEmpty()) return url;
    String q =
        query.entrySet().stream()
            .map(
                e ->
                    URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)
                        + "="
                        + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
            .collect(Collectors.joining("&"));
    return url + (url.contains("?") ? "&" : "?") + q;
  }

  /** Every font stack the style's {@code text-font} properties can resolve to. */
  public static List<String> fontstacks(JsonNode style) {
    Set<String> stacks = new LinkedHashSet<>();
    for (JsonNode layer : style.path("layers")) {
      JsonNode textFont = layer.path("layout").path("text-font");
      if (!textFont.isMissingNode()) {
        collectFontstacks(textFont, stacks);
      }
    }
    return List.copyOf(stacks);
  }

  private static void collectFontstacks(JsonNode node, Set<String> out) {
    if (node.isArray()) {
      if (node.isEmpty()) return;
      boolean allStrings = true;
      for (JsonNode n : node) allStrings &= n.isString();
      String first = node.get(0).isString() ? node.get(0).asString() : null;
      if (allStrings && !STRING_ARG_OPERATORS.contains(first)) {
        List<String> fonts = new ArrayList<>();
        node.forEach(n -> fonts.add(n.asString()));
        out.add(String.join(",", fonts));
        return;
      }
      for (Iterator<JsonNode> it = node.iterator(); it.hasNext(); ) {
        collectFontstacks(it.next(), out);
      }
    } else if (node.isObject()) {
      // Legacy function syntax: {"stops": [[zoom, ["Font A", "Font B"]], ...]}
      node.values().forEach(v -> collectFontstacks(v, out));
    }
  }
}
