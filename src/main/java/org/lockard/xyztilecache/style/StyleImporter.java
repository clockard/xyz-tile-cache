package org.lockard.xyztilecache.style;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.model.TileFormat;
import org.lockard.xyztilecache.model.TileSourceInfo;
import org.lockard.xyztilecache.pmtiles.PmtilesHeader;
import org.lockard.xyztilecache.pmtiles.PmtilesTileType;
import org.lockard.xyztilecache.pmtiles.RemotePmtilesReader;
import org.lockard.xyztilecache.pmtilessource.PmtilesSourceUrls;
import org.lockard.xyztilecache.service.HttpFetcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Fetches a MapLibre style and writes it, its glyphs, sprites and GeoJSON/image data, and a {@link
 * StyleManifest} describing its tile sources into a directory. Tile sources are not fetched here:
 * they are cached on demand under {@code sources/} through the normal tile pipeline.
 *
 * <p>Sources on excluded hosts, {@code video} sources and tile URLs with unsupported placeholders
 * are dropped (with their style layers) and reported as warnings; {@code mapbox://} is rejected.
 * {@code pmtiles://} sources are cached like PMTILES layers, under {@code sources/{dir}/}.
 */
@Component
public class StyleImporter {

  private static final Logger LOGGER = LoggerFactory.getLogger(StyleImporter.class);
  private static final String DEFAULT_SPRITE = "default";

  private final XyzConfiguration configuration;
  private final StyleFiles files;
  private final HttpFetcher http;
  private final ObjectMapper mapper;
  private final PmtilesSourceUrls sourceUrls;
  private final StyleSourceRules rules;
  private final StyleAssets assets;

  public StyleImporter(
      XyzConfiguration configuration,
      StyleFiles files,
      HttpFetcher http,
      ObjectMapper mapper,
      PmtilesSourceUrls sourceUrls,
      StyleSourceRules rules,
      StyleAssets assets) {
    this.configuration = configuration;
    this.files = files;
    this.http = http;
    this.mapper = mapper;
    this.sourceUrls = sourceUrls;
    this.rules = rules;
    this.assets = assets;
  }

  /** A tile source to record in the manifest ({@code type} as in {@link StyleSource}). */
  private record PlannedSource(
      String sourceName,
      String template,
      String attribution,
      int maxZoom,
      TileSourceInfo info,
      String type) {}

  /**
   * Lists the sources of the style at {@code styleUrl} without importing anything: what each is,
   * how many style layers draw from it, and whether the import would drop it anyway (excluded host,
   * unsupported type or tile URL). TileJSON documents are not fetched, so this is one request.
   */
  public StylePreview preview(String styleUrl) throws IOException {
    if (!StyleSourceRules.isHttp(styleUrl)) {
      throw new IllegalArgumentException("Style URL must be an http(s) URL.");
    }
    ObjectNode style = readObject(http.getOk(styleUrl), styleUrl);
    if (style.path("version").asInt(0) != 8) {
      throw new IllegalArgumentException("Not a MapLibre style (version 8 expected): " + styleUrl);
    }
    Map<String, Integer> layerCounts = new HashMap<>();
    List<StylePreview.StyleLayerInfo> styleLayers = new ArrayList<>();
    for (JsonNode l : style.path("layers")) {
      String source = l.path("source").asString(null);
      if (source != null) layerCounts.merge(source, 1, Integer::sum);
      styleLayers.add(
          new StylePreview.StyleLayerInfo(
              l.path("id").asString(""),
              l.path("type").asString(""),
              source,
              l.path("source-layer").asString(null)));
    }
    List<StylePreview.Source> sources = new ArrayList<>();
    JsonNode sourcesNode = style.path("sources");
    for (String name : sourcesNode.propertyNames()) {
      JsonNode src = sourcesNode.get(name);
      String type = src.path("type").asString("");
      String url = src.path("url").asString(null);
      if (url == null && src.path("tiles").isArray() && !src.path("tiles").isEmpty()) {
        url = src.path("tiles").get(0).asString(null);
      }
      if (url == null && src.path("data").isString()) {
        url = src.path("data").asString();
      }
      String resolved =
          url == null || url.contains("://") ? url : StyleSourceRules.resolve(styleUrl, url);
      String reason = unavailableReason(type, resolved, src);
      sources.add(
          new StylePreview.Source(
              name, type, resolved, layerCounts.getOrDefault(name, 0), reason == null, reason));
    }
    return new StylePreview(style.path("name").asString(null), sources, styleLayers);
  }

  /** Why the import would drop a source whatever the layer says, or null when it would not. */
  private String unavailableReason(String type, String url, JsonNode src) {
    switch (type) {
      case "vector", "raster", "raster-dem" -> {
        if (url == null) return "no url or tiles";
        if (url.startsWith("mapbox://")) return "mapbox:// is not supported";
        String location = url.startsWith("pmtiles://") ? url.substring("pmtiles://".length()) : url;
        if (rules.isExcluded(location)) return "host is excluded by xyz.styles.excludedSourceHosts";
        boolean viaTileJson = src.path("url").isString() && !url.startsWith("pmtiles://");
        if (!viaTileJson && !url.startsWith("pmtiles://")) {
          Optional<String> problem = StyleSourceRules.templateProblem(url);
          if (problem.isPresent()) return problem.get();
        }
        return null;
      }
      case "geojson", "image" -> {
        return null;
      }
      default -> {
        return "source type '" + type + "' is not supported";
      }
    }
  }

  /**
   * Fetches the style and its named variants and writes them, their assets and the manifest into
   * {@code root}. Variants go to {@code styles/{name}/}; a variant tile source with the same URL as
   * one already planned shares its {@code sources/} directory, and a variant whose glyphs or
   * sprites are the default style's uses the default style's copies.
   */
  StyleManifest importInto(StyleLayer layer, Path root) throws IOException {
    if (configuration.isOffline()) {
      throw new IllegalStateException("Styles cannot be imported in offline mode.");
    }
    String styleUrl = StyleSourceRules.checkedStyleUrl(layer.urlTemplate());
    List<String> warnings = new ArrayList<>();
    Shared shared = new Shared(new LinkedHashMap<>(), new HashSet<>(), warnings);

    Imported base = importStyle(layer, styleUrl, "", shared);
    Map<String, Imported> variants = new LinkedHashMap<>();
    for (var e : layer.styles().entrySet()) {
      String variantUrl =
          StyleSourceRules.checkedStyleUrl(StyleSourceRules.resolve(styleUrl, e.getValue()));
      variants.put(e.getKey(), importStyle(layer, variantUrl, e.getKey() + "-", shared));
    }

    // Font stacks of variants that use the default style's glyphs are stored with its glyphs.
    List<String> baseStacks = new ArrayList<>(base.fontstacks());
    for (Imported v : variants.values()) {
      if (Objects.equals(v.glyphsUrl(), base.glyphsUrl())) {
        v.fontstacks().stream().filter(f -> !baseStacks.contains(f)).forEach(baseStacks::add);
      }
    }

    write(root, base, baseStacks, warnings);
    Map<String, StyleManifest> variantManifests = new LinkedHashMap<>();
    for (var e : variants.entrySet()) {
      Imported v = e.getValue();
      Path variantRoot = StyleFiles.variantIn(root, e.getKey());
      for (var d : v.dataFiles().entrySet()) {
        StyleFiles.write(StyleFiles.dataIn(root, d.getKey()), d.getValue());
      }
      boolean sharedGlyphs = Objects.equals(v.glyphsUrl(), base.glyphsUrl());
      boolean sharedSprites =
          v.sprites().equals(base.sprites()) && v.spriteArray() == base.spriteArray();
      writeVariant(variantRoot, v, sharedGlyphs, sharedSprites, warnings, v.fontstacks());
      variantManifests.put(e.getKey(), v.manifest(v.fontstacks(), null, null));
    }
    StyleManifest manifest =
        new StyleManifest(
            base.tileSources(),
            base.sourceData(),
            base.glyphsUrl(),
            baseStacks,
            base.sprites(),
            base.spriteArray(),
            warnings,
            Instant.now().toString(),
            variantManifests);
    files.writeManifest(root, manifest);

    String id = layer.effectiveId();
    warnings.forEach(w -> LOGGER.warn("Style layer '{}': {}", id, w));
    LOGGER.info(
        "Imported style for layer '{}' from {}: {} tile source(s), {} font stack(s), {} sprite(s),"
            + " {} variant(s).",
        id,
        styleUrl,
        manifest.allSources().size(),
        baseStacks.size(),
        base.sprites().size(),
        variants.size());
    return manifest;
  }

  /** State shared by the default style and its variants during one import. */
  private record Shared(
      Map<String, StyleSource> byTemplate, Set<String> usedDirs, List<String> warnings) {}

  /** One fetched style document, before anything is written. */
  private record Imported(
      ObjectNode style,
      Map<String, StyleSource> tileSources,
      Map<String, String> sourceData,
      Map<String, byte[]> dataFiles,
      String glyphsUrl,
      List<String> fontstacks,
      Map<String, String> sprites,
      boolean spriteArray) {

    StyleManifest manifest(List<String> stacks, List<String> warnings, String importedAt) {
      return new StyleManifest(
          tileSources, sourceData, glyphsUrl, stacks, sprites, spriteArray, warnings, importedAt);
    }
  }

  /**
   * Fetches one style document and plans its sources and assets.
   *
   * @param dataPrefix prefix for the names of its data files (variants share {@code data/})
   */
  private Imported importStyle(StyleLayer layer, String styleUrl, String dataPrefix, Shared shared)
      throws IOException {
    ObjectNode style = readObject(http.getOk(styleUrl), styleUrl);
    if (style.path("version").asInt(0) != 8) {
      throw new IllegalArgumentException("Not a MapLibre style (version 8 expected): " + styleUrl);
    }
    List<String> warnings = shared.warnings();

    // ── Sources ────────────────────────────────────────────────────────────
    Map<String, StyleSource> tileSources = new LinkedHashMap<>();
    Map<String, byte[]> dataFiles = new LinkedHashMap<>();
    Map<String, String> sourceData = new LinkedHashMap<>();
    Set<String> dropped = new HashSet<>();
    JsonNode sources = style.path("sources");
    if (sources instanceof ObjectNode sourcesObj) {
      for (String name : new ArrayList<>(sourcesObj.propertyNames())) {
        if (!(sourcesObj.get(name) instanceof ObjectNode src)) {
          dropped.add(name);
          continue;
        }
        if (layer.excludedSources().contains(name)) {
          dropped.add(name); // left out by the layer's own settings: not a warning
          continue;
        }
        String type = src.path("type").asString("");
        switch (type) {
          case "vector", "raster", "raster-dem" -> {
            Optional<PlannedSource> planned = planTileSource(name, src, styleUrl, warnings);
            if (planned.isEmpty()) {
              dropped.add(name);
            } else {
              PlannedSource p = planned.get();
              // The same tiles under another name, or in another variant: one cached copy.
              StyleSource source =
                  shared
                      .byTemplate()
                      .computeIfAbsent(
                          p.template(),
                          t ->
                              new StyleSource(
                                  uniqueDir(name, shared.usedDirs()),
                                  p.template(),
                                  p.attribution(),
                                  p.maxZoom(),
                                  p.info(),
                                  p.type()));
              tileSources.put(name, source);
            }
          }
          case "geojson" -> {
            JsonNode data = src.path("data");
            if (data.isString()) {
              String file = fileName(dataPrefix + name, "geojson");
              if (fetchData(
                  StyleSourceRules.resolve(styleUrl, data.asString()),
                  file,
                  dataFiles,
                  name,
                  warnings)) {
                sourceData.put(name, file);
              } else {
                dropped.add(name);
              }
            }
          }
          case "image" -> {
            String url = src.path("url").asString(null);
            String file = url == null ? null : fileName(dataPrefix + name, imageExtension(url));
            if (file != null
                && fetchData(
                    StyleSourceRules.resolve(styleUrl, url), file, dataFiles, name, warnings)) {
              sourceData.put(name, file);
            } else {
              dropped.add(name);
            }
          }
          default -> {
            warnings.add("Dropped source '" + name + "': type '" + type + "' is not supported.");
            dropped.add(name);
          }
        }
      }
      dropSources(style, sourcesObj, dropped);
    }

    // ── Glyphs ─────────────────────────────────────────────────────────────
    String glyphsUrl = style.path("glyphs").asString(null);
    if (glyphsUrl != null) glyphsUrl = StyleSourceRules.resolve(styleUrl, glyphsUrl);
    List<String> fontstacks = new ArrayList<>();
    for (String stack : StyleRewriter.fontstacks(style)) {
      if (StyleFiles.isSafeFontstack(stack)) {
        fontstacks.add(stack);
      } else {
        warnings.add("Skipped font stack with unsupported characters: " + stack);
      }
    }

    // ── Sprites ────────────────────────────────────────────────────────────
    Map<String, String> sprites = new LinkedHashMap<>();
    JsonNode sprite = style.path("sprite");
    boolean spriteArray = sprite.isArray();
    if (sprite.isString()) {
      sprites.put(DEFAULT_SPRITE, StyleSourceRules.resolve(styleUrl, sprite.asString()));
    } else if (spriteArray) {
      for (JsonNode entry : sprite) {
        String sid = entry.path("id").asString(null);
        String surl = entry.path("url").asString(null);
        if (!StyleFiles.isSafeSpriteId(sid) || surl == null) {
          throw new IllegalArgumentException("Unsupported sprite id: " + sid);
        }
        sprites.put(sid, StyleSourceRules.resolve(styleUrl, surl));
      }
    }
    return new Imported(
        style, tileSources, sourceData, dataFiles, glyphsUrl, fontstacks, sprites, spriteArray);
  }

  /** Writes the default style, its data, sprites and (prefetched) glyphs into {@code root}. */
  private void write(Path root, Imported style, List<String> fontstacks, List<String> warnings)
      throws IOException {
    for (var e : style.dataFiles().entrySet()) {
      StyleFiles.write(StyleFiles.dataIn(root, e.getKey()), e.getValue());
    }
    writeVariant(root, style, false, false, warnings, fontstacks);
  }

  /**
   * A {@code pmtiles://} source becomes a cached PMTiles sub-source: like a PMTILES layer, its
   * tiles come from archives in its directory (bbox extracts from preloads), then its cached tiles,
   * then the remote archive. The archive header supplies the tile format and zoom range.
   */
  private Optional<PlannedSource> planPmtilesSource(
      String name, ObjectNode src, String archiveUrl, List<String> warnings) throws IOException {
    if (rules.isExcluded(archiveUrl)) {
      warnings.add("Dropped source '" + name + "': host is excluded (" + archiveUrl + ").");
      return Optional.empty();
    }
    if (!StyleSourceRules.isHttp(archiveUrl)) {
      warnings.add("Dropped source '" + name + "': only http(s) PMTiles archives are supported.");
      return Optional.empty();
    }
    // Only the header is read here.
    Optional<PmtilesHeader> maybeHeader =
        new RemotePmtilesReader(
                () -> sourceUrls.resolve(archiveUrl),
                http.client(),
                http.userAgent(),
                Math.max(5, configuration.getTileTimeoutSeconds()))
            .header();
    PmtilesHeader header =
        maybeHeader.orElseThrow(
            () ->
                new HttpFetcher.FetchException(
                    "Could not read PMTiles archive of source '" + name + "': " + archiveUrl,
                    -1,
                    null));
    PmtilesTileType tileType = PmtilesTileType.fromHeaderValue(header.tileType());
    Integer tileSize = src.path("tileSize").isNumber() ? src.path("tileSize").asInt() : null;
    TileSourceInfo info =
        TileSourceInfo.orNull(
            header.minZoom() > 0 ? header.minZoom() : null,
            tileSize,
            src.path("encoding").asString(null),
            null,
            List.of(header.minLon(), header.minLat(), header.maxLon(), header.maxLat()),
            null,
            tileType.extension(),
            null);
    return Optional.of(
        new PlannedSource(
            name,
            archiveUrl,
            src.path("attribution").asString(null),
            header.maxZoom() > 0 ? header.maxZoom() : 15,
            info,
            StyleSource.PMTILES));
  }

  /** Path-safe, unique directory name for a source under {@code sources/}. */
  static String uniqueDir(String sourceName, Set<String> used) {
    String base = sourceName.replaceAll("[^A-Za-z0-9._-]", "-");
    if (base.isEmpty() || !Character.isLetterOrDigit(base.charAt(0))) base = "s" + base;
    base = truncate(base, 60);
    String dir = base;
    for (int i = 2; !used.add(dir); i++) dir = base + "-" + i;
    return dir;
  }

  private Optional<PlannedSource> planTileSource(
      String name, ObjectNode src, String styleUrl, List<String> warnings) throws IOException {
    boolean vectorSource = "vector".equals(src.path("type").asString(""));
    String url = src.path("url").asString(null);
    JsonNode tileJson = null;
    String template;
    if (url != null) {
      if (url.startsWith("mapbox://")) {
        throw new IllegalArgumentException(
            "Source '" + name + "' uses mapbox://, which is not supported.");
      }
      if (url.startsWith("pmtiles://")) {
        return planPmtilesSource(
            name,
            src,
            StyleSourceRules.resolve(styleUrl, url.substring("pmtiles://".length())),
            warnings);
      } else {
        String tileJsonUrl = StyleSourceRules.resolve(styleUrl, url);
        if (rules.isExcluded(tileJsonUrl)) {
          warnings.add("Dropped source '" + name + "': host is excluded (" + tileJsonUrl + ").");
          return Optional.empty();
        }
        tileJson = readObject(http.getOk(tileJsonUrl), tileJsonUrl);
        JsonNode tiles = tileJson.path("tiles");
        if (!tiles.isArray() || tiles.isEmpty()) {
          warnings.add("Dropped source '" + name + "': TileJSON has no tiles.");
          return Optional.empty();
        }
        template = StyleSourceRules.resolve(tileJsonUrl, tiles.get(0).asString());
      }
    } else {
      JsonNode tiles = src.path("tiles");
      if (!tiles.isArray() || tiles.isEmpty()) {
        warnings.add("Dropped source '" + name + "': no url or tiles.");
        return Optional.empty();
      }
      template = StyleSourceRules.resolve(styleUrl, tiles.get(0).asString());
    }

    if (rules.isExcluded(template)) {
      warnings.add("Dropped source '" + name + "': host is excluded (" + template + ").");
      return Optional.empty();
    }
    Optional<String> problem = StyleSourceRules.templateProblem(template);
    if (problem.isPresent()) {
      warnings.add("Dropped source '" + name + "': " + problem.get() + ".");
      return Optional.empty();
    }
    if (template.contains("key=") || template.contains("access_token=")) {
      warnings.add(
          "Source '"
              + name
              + "' URL carries an API key, which is stored with the layer; check the provider's"
              + " terms allow caching.");
    }

    // TileJSON values win over the style source's own (MapLibre does the same).
    JsonNode meta = tileJson != null ? tileJson : src;
    Integer minZoom = intOrNull(meta, "minzoom", src);
    Integer maxZoom = intOrNull(meta, "maxzoom", src);
    String attribution = textOrNull(meta, "attribution", src);
    String scheme = textOrNull(meta, "scheme", src);
    String encoding = textOrNull(src, "encoding", meta);
    Integer tileSize = src.path("tileSize").isNumber() ? src.path("tileSize").asInt() : null;
    List<Double> bounds =
        doubles(meta.path("bounds").isArray() ? meta.path("bounds") : src.path("bounds"));
    List<Map<String, Object>> vectorLayers =
        tileJson != null && tileJson.path("vector_layers").isArray()
            ? mapper.convertValue(tileJson.path("vector_layers"), new TypeReference<>() {})
            : null;
    TileSourceInfo info =
        TileSourceInfo.orNull(
            minZoom != null && minZoom > 0 ? minZoom : null,
            tileSize,
            encoding,
            "tms".equalsIgnoreCase(scheme) ? "tms" : null,
            bounds,
            vectorLayers,
            // Vector tiles must be stored and served as MVT even when the URL has no .pbf suffix.
            vectorSource && !"pbf".equals(TileFormat.extensionOfUrl(template)) ? "pbf" : null,
            null);
    int max = maxZoom != null && maxZoom > 0 ? maxZoom : 22;
    return Optional.of(new PlannedSource(name, template, attribution, max, info, null));
  }

  private static void dropSources(ObjectNode style, ObjectNode sources, Set<String> dropped) {
    if (dropped.isEmpty()) return;
    dropped.forEach(sources::remove);
    JsonNode layers = style.path("layers");
    if (layers.isArray()) {
      var kept = style.putArray("layers");
      for (JsonNode layer : (Iterable<JsonNode>) layers::iterator) {
        if (!dropped.contains(layer.path("source").asString(""))) kept.add(layer);
      }
    }
  }

  private boolean fetchData(
      String url, String file, Map<String, byte[]> out, String sourceName, List<String> warnings) {
    if (!StyleFiles.isSafeDataFile(file)) {
      warnings.add("Dropped source '" + sourceName + "': unsupported data file name.");
      return false;
    }
    try {
      out.put(file, http.getOk(url));
      return true;
    } catch (HttpFetcher.FetchException e) {
      warnings.add("Dropped source '" + sourceName + "': " + e.getMessage());
      return false;
    }
  }

  private ObjectNode readObject(byte[] body, String url) throws IOException {
    try {
      JsonNode node = mapper.readTree(body);
      if (node instanceof ObjectNode obj) return obj;
    } catch (JacksonException e) {
      throw new IllegalArgumentException("Not valid JSON: " + url, e);
    }
    throw new IllegalArgumentException("Expected a JSON object: " + url);
  }

  private static String fileName(String sourceName, String ext) {
    String safe = sourceName.replaceAll("[^A-Za-z0-9_-]", "-");
    if (safe.isEmpty() || !Character.isLetterOrDigit(safe.charAt(0))) safe = "s" + safe;
    return truncate(safe, 60) + "." + ext;
  }

  private static String imageExtension(String url) {
    String path = url.toLowerCase(Locale.ROOT).replaceAll("[?#].*$", "");
    for (String ext : List.of("png", "jpg", "jpeg", "webp", "gif")) {
      if (path.endsWith("." + ext)) return ext;
    }
    return "png";
  }

  private static Integer intOrNull(JsonNode primary, String field, JsonNode fallback) {
    if (primary.path(field).isNumber()) return primary.path(field).asInt();
    if (fallback.path(field).isNumber()) return fallback.path(field).asInt();
    return null;
  }

  private static String textOrNull(JsonNode primary, String field, JsonNode fallback) {
    if (primary.path(field).isString()) return primary.path(field).asString();
    if (fallback.path(field).isString()) return fallback.path(field).asString();
    return null;
  }

  private static List<Double> doubles(JsonNode arr) {
    if (!arr.isArray() || arr.size() != 4) return null;
    List<Double> out = new ArrayList<>();
    for (JsonNode n : arr) {
      if (!n.isNumber()) return null;
      out.add(n.asDouble());
    }
    return Collections.unmodifiableList(out);
  }

  private static String truncate(String s, int max) {
    return s.length() <= max ? s : s.substring(0, max);
  }

  /** Writes a style document plus whatever glyphs and sprites it does not share. */
  private void writeVariant(
      Path root,
      Imported style,
      boolean sharedGlyphs,
      boolean sharedSprites,
      List<String> warnings,
      List<String> fontstacks)
      throws IOException {
    if (!sharedSprites) {
      for (var e : style.sprites().entrySet()) {
        assets.downloadSprite(root, e.getKey(), e.getValue(), warnings);
      }
    }
    if (!sharedGlyphs
        && style.glyphsUrl() != null
        && configuration.getStyles().isPrefetchGlyphs()) {
      for (String stack : fontstacks) {
        assets.downloadGlyphs(root, style.glyphsUrl(), stack, warnings);
      }
    }
    try {
      StyleFiles.write(
          root.resolve(StyleFiles.STYLE_JSON),
          mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(style.style()));
    } catch (JacksonException e) {
      throw new IOException(e.getMessage(), e);
    }
  }
}
