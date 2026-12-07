package org.lockard.xyztilecache.service;

import com.github.benmanes.caffeine.cache.LoadingCache;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.model.StyleManifest;
import org.lockard.xyztilecache.model.StylePreview;
import org.lockard.xyztilecache.model.StyleRefreshedEvent;
import org.lockard.xyztilecache.model.StyleSource;
import org.lockard.xyztilecache.model.Tile;
import org.lockard.xyztilecache.model.TileSourceInfo;
import org.lockard.xyztilecache.model.XyzLayer;
import org.lockard.xyztilecache.pmtiles.PmtilesHeader;
import org.lockard.xyztilecache.pmtiles.PmtilesTileType;
import org.lockard.xyztilecache.pmtiles.RemotePmtilesReader;
import org.lockard.xyztilecache.store.LayerAlreadyExistsException;
import org.lockard.xyztilecache.store.LayerStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Creates, updates and refreshes STYLE layers. An import fetches the MapLibre style and writes it,
 * its glyphs, sprites and GeoJSON/image data, and a {@link StyleManifest} describing its tile
 * sources into a staging directory, which then replaces the files in the layer's own directory.
 * Tile sources are not fetched here: they are cached on demand under {@code sources/} through the
 * normal tile pipeline (see {@code TileLayerResolver}).
 *
 * <p>Sources on excluded hosts, {@code video} sources and tile URLs with unsupported placeholders
 * are dropped (with their style layers) and reported as warnings; {@code mapbox://} is rejected.
 * {@code pmtiles://} sources are cached like PMTILES layers, under {@code sources/{dir}/}.
 */
@Service
public class StyleLayerService {

  private static final Logger LOGGER = LoggerFactory.getLogger(StyleLayerService.class);

  // [^{}] rather than [^}]: linear time on unclosed input like "{{{{...", which an untrusted style
  // or TileJSON could otherwise use to stall the import (polynomial backtracking).
  static final Pattern PLACEHOLDER = Pattern.compile("\\{([^{}]*)}");
  private static final Set<String> SUPPORTED_PLACEHOLDERS = Set.of("z", "x", "y");
  private static final Pattern HOST = Pattern.compile("^[a-zA-Z][a-zA-Z0-9+.-]*://([^/:?#]+)");
  private static final int GLYPH_FETCH_CONCURRENCY = 8;
  private static final String DEFAULT_SPRITE = "default";

  private final XyzConfiguration configuration;
  private final LayerStore layerStore;
  private final StyleFiles files;
  private final HttpFetcher http;
  private final ObjectMapper mapper;
  private final LoadingCache<Tile, byte[]> tileCache;
  private final PmtilesManager pmtilesManager;
  private final ApplicationEventPublisher events;

  /**
   * One lock per layer id: create, update, refresh and the startup import all delete and move files
   * in the layer's directory, and two of them interleaving would leave it half replaced.
   */
  private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();

  public StyleLayerService(
      XyzConfiguration configuration,
      LayerStore layerStore,
      StyleFiles files,
      HttpFetcher http,
      ObjectMapper mapper,
      LoadingCache<Tile, byte[]> tileCache,
      PmtilesManager pmtilesManager,
      ApplicationEventPublisher events) {
    this.events = events;
    this.tileCache = tileCache;
    this.pmtilesManager = pmtilesManager;
    this.configuration = configuration;
    this.layerStore = layerStore;
    this.files = files;
    this.http = http;
    this.mapper = mapper;
  }

  /** A tile source to record in the manifest ({@code type} as in {@link StyleSource}). */
  private record PlannedSource(
      String sourceName,
      String template,
      String attribution,
      int maxZoom,
      TileSourceInfo info,
      String type) {}

  // ── Layer lifecycle ───────────────────────────────────────────────────────

  /**
   * Imports the style, then registers the layer. Nothing is registered or left on disk when the
   * import fails.
   */
  public StyleLayer create(StyleLayer layer) throws IOException {
    String id = layer.effectiveId();
    ReentrantLock lock = lockFor(id);
    lock.lock();
    try {
      if (layerStore.getLayer(id).isPresent()) {
        throw new LayerAlreadyExistsException("Layer '" + id + "' already exists.");
      }
      Path staging = stage(layer);
      try {
        layerStore.addLayer(layer);
        try {
          install(id, staging);
        } catch (IOException | RuntimeException e) {
          // Unregister again; removing the layer also deletes whatever install left behind.
          try {
            layerStore.removeLayer(id);
          } catch (IOException | RuntimeException suppressed) {
            e.addSuppressed(suppressed);
          }
          throw e;
        }
      } finally {
        StyleFiles.deleteRecursively(staging);
      }
      return layer;
    } finally {
      lock.unlock();
    }
  }

  /**
   * Updates a STYLE layer. A changed style URL re-imports the style and discards everything cached
   * for the old one; other changes (name, format, ACL, ...) keep all files.
   */
  public StyleLayer update(String id, StyleLayer layer) throws IOException {
    ReentrantLock lock = lockFor(id);
    lock.lock();
    try {
      return updateLocked(id, layer);
    } finally {
      lock.unlock();
    }
  }

  private StyleLayer updateLocked(String id, StyleLayer layer) throws IOException {
    Layer existing =
        layerStore
            .getLayer(id)
            .orElseThrow(() -> new NoSuchElementException("Layer '" + id + "' not found."));
    StyleLayer updated = layer.withId(id);
    if (existing instanceof StyleLayer old
        && existing.urlTemplate() != null
        && existing.urlTemplate().equals(updated.urlTemplate())) {
      layerStore.updateLayer(id, updated);
      if (!old.sameStyleAs(updated)) {
        // Same style, different sources: re-import, keeping the tiles of sources still included.
        refresh(id);
      }
      return updated;
    }
    Path staging = stage(updated);
    try {
      // A changed source wipes the layer's directory (TileWriter), then the new style moves in.
      layerStore.updateLayer(id, updated);
      install(id, staging);
    } finally {
      StyleFiles.deleteRecursively(staging);
    }
    return updated;
  }

  /**
   * Re-imports a STYLE layer's style from its URL. Cached tiles of sources whose URL did not change
   * are kept; the rest of the style's files are replaced.
   */
  public StyleManifest refresh(String id) throws IOException {
    ReentrantLock lock = lockFor(id);
    lock.lock();
    try {
      return refreshLocked(id);
    } finally {
      lock.unlock();
    }
  }

  private StyleManifest refreshLocked(String id) throws IOException {
    if (!(layerStore.getLayer(id).orElse(null) instanceof StyleLayer layer)) {
      throw new NoSuchElementException("Style layer '" + id + "' not found.");
    }
    Path staging = stage(layer);
    try {
      Path layerDir = files.layerDir(id);
      Optional<StyleManifest> old = files.manifest(id);
      StyleManifest fresh = readStagedManifest(staging);
      Map<String, String> oldTemplates = new HashMap<>();
      old.ifPresent(m -> m.allSources().forEach(s -> oldTemplates.put(s.dir(), s.urlTemplate())));
      Set<String> keep = new HashSet<>();
      for (StyleSource s : fresh.allSources()) {
        if (s.urlTemplate().equals(oldTemplates.get(s.dir()))) keep.add(s.dir());
      }
      // Replace everything except the kept sources' tiles (and archives).
      pmtilesManager.closeStyleSources(id);
      for (String name :
          List.of(
              StyleFiles.STYLE_JSON,
              StyleFiles.MANIFEST_JSON,
              StyleFiles.FONTS,
              StyleFiles.SPRITE,
              StyleFiles.DATA,
              StyleFiles.STYLES)) {
        StyleFiles.deleteRecursively(layerDir.resolve(name));
      }
      Path sourcesDir = layerDir.resolve(StyleFiles.SOURCES);
      if (Files.isDirectory(sourcesDir)) {
        try (var dirs = Files.list(sourcesDir)) {
          for (Path d : dirs.toList()) {
            if (!keep.contains(d.getFileName().toString())) StyleFiles.deleteRecursively(d);
          }
        }
      }
      StyleFiles.moveContents(staging, layerDir);
      files.invalidate(id);
      pmtilesManager.openStyleSources(layer);
      // Tiles of re-imported (changed or removed) sources must not be served from memory either.
      String prefix = id + StyleSource.SEPARATOR;
      tileCache
          .asMap()
          .keySet()
          .removeIf(
              t ->
                  t.layerId().startsWith(prefix)
                      && !keep.contains(t.layerId().substring(prefix.length())));
      // Nor tiles rendered from the old style.
      events.publishEvent(new StyleRefreshedEvent(id));
      return fresh;
    } finally {
      StyleFiles.deleteRecursively(staging);
    }
  }

  /** Imports every STYLE layer without a stored style (e.g. new YAML layers) after startup. */
  @EventListener(ApplicationReadyEvent.class)
  void importMissingOnStartup() {
    if (!configuration.getStyles().isImportOnStartup() || configuration.isOffline()) return;
    List<StyleLayer> missing =
        layerStore.getLayers().values().stream()
            .filter(l -> l instanceof StyleLayer)
            .map(l -> (StyleLayer) l)
            .filter(l -> files.manifest(l.effectiveId()).isEmpty())
            .toList();
    if (missing.isEmpty()) return;
    Thread.ofVirtual()
        .name("style-startup-import")
        .start(() -> missing.forEach(this::importExisting));
  }

  private void importExisting(StyleLayer layer) {
    String id = layer.effectiveId();
    ReentrantLock lock = lockFor(id);
    lock.lock();
    try {
      // Re-checked under the lock: the layer may have been removed, changed or imported meanwhile.
      if (!(layerStore.getLayers().get(id) instanceof StyleLayer current)
          || files.manifest(id).isPresent()) {
        return;
      }
      Path staging = stage(current);
      try {
        install(id, staging);
      } finally {
        StyleFiles.deleteRecursively(staging);
      }
    } catch (Exception e) {
      LOGGER.error("Failed to import style for layer '{}': {}", id, e.getMessage());
    } finally {
      lock.unlock();
    }
  }

  private ReentrantLock lockFor(String id) {
    return locks.computeIfAbsent(id, k -> new ReentrantLock());
  }

  /**
   * Moves a staged import into the layer's directory, replacing same-named entries, and opens the
   * style's PMTiles sources.
   */
  private void install(String id, Path staging) throws IOException {
    StyleFiles.moveContents(staging, files.layerDir(id));
    files.invalidate(id);
    if (layerStore.getLayers().get(id) instanceof StyleLayer layer) {
      pmtilesManager.openStyleSources(layer);
    }
  }

  private StyleManifest readStagedManifest(Path staging) throws IOException {
    try {
      return mapper.readValue(
          staging.resolve(StyleFiles.MANIFEST_JSON).toFile(), StyleManifest.class);
    } catch (JacksonException e) {
      throw new IOException(e.getMessage(), e);
    }
  }

  /**
   * Glyph PBF for a style layer, from disk or (online) fetched and stored on first use. A range the
   * upstream does not have is stored and served as an empty PBF, which renderers treat as "no
   * glyphs in this range" instead of failing the whole render.
   *
   * <p>Only font stacks the style's manifest lists are stored, and only while free disk space is
   * above {@code xyz.minFreeDiskBytes}: any reader can name a stack, and storing every one asked
   * for would let them fill the disk. Other stacks are passed through from upstream unstored.
   */
  public byte[] glyphs(String layerId, StyleManifest manifest, String fontstack, String range)
      throws IOException {
    return glyphs(files.layerDir(layerId), manifest, fontstack, range);
  }

  /** As {@link #glyphs(String, StyleManifest, String, String)}, stored under {@code root}. */
  public byte[] glyphs(Path root, StyleManifest manifest, String fontstack, String range)
      throws IOException {
    Path file = StyleFiles.fontIn(root, fontstack, range);
    if (Files.exists(file)) {
      return Files.readAllBytes(file);
    }
    if (configuration.isOffline() || manifest.glyphsUrl() == null) {
      return new byte[0];
    }
    HttpFetcher.Response r = http.get(glyphUrl(manifest.glyphsUrl(), fontstack, range));
    if (r.ok() || r.status() == 404) {
      byte[] body = r.ok() ? r.body() : new byte[0];
      if (manifest.fontstacks().contains(fontstack) && hasFreeDiskSpace()) {
        StyleFiles.write(file, body);
      }
      return body;
    }
    throw new HttpFetcher.FetchException(
        "Upstream returned HTTP " + r.status() + " for glyphs " + fontstack + " " + range,
        r.status(),
        null);
  }

  /**
   * A sprite file under {@code root}, or (online) fetched from the manifest's sprite URL and stored
   * on first use. Empty when the manifest has no such sprite or upstream does not have the file.
   *
   * @param ratio {@code ""} or {@code "@2x"}
   * @param ext {@code json} or {@code png}
   */
  public Optional<byte[]> sprite(
      Path root, StyleManifest manifest, String spriteId, String ratio, String ext)
      throws IOException {
    Path file = StyleFiles.spriteIn(root, spriteId, ratio, ext);
    if (Files.isRegularFile(file)) {
      return Optional.of(Files.readAllBytes(file));
    }
    String base = manifest.sprites().get(spriteId);
    if (base == null || configuration.isOffline()) {
      return Optional.empty();
    }
    HttpFetcher.Response r = http.get(spriteUrl(base, ratio + "." + ext));
    if (r.status() == 404) return Optional.empty();
    if (!r.ok()) {
      throw new HttpFetcher.FetchException(
          "Upstream returned HTTP " + r.status() + " for sprite " + spriteId + ratio,
          r.status(),
          null);
    }
    if (hasFreeDiskSpace()) StyleFiles.write(file, r.body());
    return Optional.of(r.body());
  }

  /**
   * Fetches (online) every glyph range of the manifest's font stacks that is not stored under
   * {@code root} yet, so the style's labels draw without network access, e.g. before an export for
   * an offline instance. Ranges upstream does not have are stored empty. A no-op offline or for a
   * style without glyphs.
   *
   * @return how many font stacks had ranges that could not be fetched (retried on first use)
   */
  public int completeGlyphs(Path root, StyleManifest manifest) throws IOException {
    if (configuration.isOffline() || manifest.glyphsUrl() == null) return 0;
    List<String> warnings = new ArrayList<>();
    for (String stack : manifest.fontstacks()) {
      if (StyleFiles.isSafeFontstack(stack) && hasFreeDiskSpace()) {
        downloadGlyphs(root, manifest.glyphsUrl(), stack, warnings);
      }
    }
    warnings.forEach(w -> LOGGER.warn("Glyphs under {}: {}", root, w));
    return warnings.size();
  }

  // ── Preview ───────────────────────────────────────────────────────────────

  /**
   * Lists the sources of the style at {@code styleUrl} without importing anything: what each is,
   * how many style layers draw from it, and whether the import would drop it anyway (excluded host,
   * unsupported type or tile URL). TileJSON documents are not fetched, so this is one request.
   */
  public StylePreview preview(String styleUrl) throws IOException {
    if (styleUrl == null || !styleUrl.matches("(?i)^https?://.+")) {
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
      String resolved = url == null || url.contains("://") ? url : resolve(styleUrl, url);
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
        if (isExcluded(location)) return "host is excluded by xyz.styles.excludedSourceHosts";
        boolean viaTileJson = src.path("url").isString() && !url.startsWith("pmtiles://");
        if (!viaTileJson && !url.startsWith("pmtiles://")) {
          Matcher m = PLACEHOLDER.matcher(url);
          while (m.find()) {
            if (!SUPPORTED_PLACEHOLDERS.contains(m.group(1))) {
              return "tile URL placeholder {" + m.group(1) + "} is not supported";
            }
          }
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

  // ── Import ────────────────────────────────────────────────────────────────

  /** Imports into a new staging directory under the base tile directory and returns it. */
  private Path stage(StyleLayer layer) throws IOException {
    Path base = Paths.get(configuration.getBaseTileDirectory());
    Files.createDirectories(base);
    Path staging = Files.createTempDirectory(base, ".style-import-");
    try {
      importInto(layer, staging);
      return staging;
    } catch (IOException | RuntimeException e) {
      StyleFiles.deleteRecursively(staging);
      throw e;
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
    String styleUrl = checkedStyleUrl(layer.urlTemplate());
    List<String> warnings = new ArrayList<>();
    Shared shared = new Shared(new LinkedHashMap<>(), new HashSet<>(), warnings);

    Imported base = importStyle(layer, styleUrl, "", shared);
    Map<String, Imported> variants = new LinkedHashMap<>();
    for (var e : layer.styles().entrySet()) {
      String variantUrl = checkedStyleUrl(resolve(styleUrl, e.getValue()));
      variants.put(e.getKey(), importStyle(layer, variantUrl, e.getKey() + "-", shared));
    }

    // Font stacks of variants that use the default style's glyphs are stored with its glyphs.
    List<String> baseStacks = new ArrayList<>(base.fontstacks());
    for (Imported v : variants.values()) {
      if (java.util.Objects.equals(v.glyphsUrl(), base.glyphsUrl())) {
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
      boolean sharedGlyphs = java.util.Objects.equals(v.glyphsUrl(), base.glyphsUrl());
      boolean sharedSprites =
          v.sprites().equals(base.sprites()) && v.spriteArray() == base.spriteArray();
      writeVariant(variantRoot, v, sharedGlyphs, sharedSprites, warnings);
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

  private static String checkedStyleUrl(String styleUrl) {
    if (styleUrl == null || styleUrl.isBlank()) {
      throw new IllegalArgumentException("Style URL (urlTemplate) must not be blank.");
    }
    if (styleUrl.startsWith("mapbox://")) {
      throw new IllegalArgumentException("mapbox:// styles are not supported.");
    }
    if (!styleUrl.matches("(?i)^https?://.+")) {
      throw new IllegalArgumentException("Style URL must be an http(s) URL: " + styleUrl);
    }
    return styleUrl;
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
              if (fetchData(resolve(styleUrl, data.asString()), file, dataFiles, name, warnings)) {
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
                && fetchData(resolve(styleUrl, url), file, dataFiles, name, warnings)) {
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
    if (glyphsUrl != null) glyphsUrl = resolve(styleUrl, glyphsUrl);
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
      sprites.put(DEFAULT_SPRITE, resolve(styleUrl, sprite.asString()));
    } else if (spriteArray) {
      for (JsonNode entry : sprite) {
        String sid = entry.path("id").asString(null);
        String surl = entry.path("url").asString(null);
        if (!StyleFiles.isSafeSpriteId(sid) || surl == null) {
          throw new IllegalArgumentException("Unsupported sprite id: " + sid);
        }
        sprites.put(sid, resolve(styleUrl, surl));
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

  /** Writes a variant's document plus whatever glyphs and sprites it does not share. */
  private void writeVariant(
      Path root, Imported style, boolean sharedGlyphs, boolean sharedSprites, List<String> warnings)
      throws IOException {
    writeVariant(root, style, sharedGlyphs, sharedSprites, warnings, style.fontstacks());
  }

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
        downloadSprite(root, e.getKey(), e.getValue(), warnings);
      }
    }
    if (!sharedGlyphs
        && style.glyphsUrl() != null
        && configuration.getStyles().isPrefetchGlyphs()) {
      for (String stack : fontstacks) {
        downloadGlyphs(root, style.glyphsUrl(), stack, warnings);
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

  /**
   * A {@code pmtiles://} source becomes a cached PMTiles sub-source: like a PMTILES layer, its
   * tiles come from archives in its directory (bbox extracts from preloads), then its cached tiles,
   * then the remote archive. The archive header supplies the tile format and zoom range.
   */
  private Optional<PlannedSource> planPmtilesSource(
      String name, ObjectNode src, String archiveUrl, List<String> warnings) throws IOException {
    if (isExcluded(archiveUrl)) {
      warnings.add("Dropped source '" + name + "': host is excluded (" + archiveUrl + ").");
      return Optional.empty();
    }
    if (!archiveUrl.matches("(?i)^https?://.+")) {
      warnings.add("Dropped source '" + name + "': only http(s) PMTiles archives are supported.");
      return Optional.empty();
    }
    // Only the header is read here; the client is closed once it has been.
    Optional<PmtilesHeader> maybeHeader;
    try (HttpClient client =
        HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()) {
      maybeHeader =
          new RemotePmtilesReader(
                  () -> PmtilesDownloader.resolveSourceUrl(archiveUrl),
                  client,
                  Math.max(5, configuration.getTileTimeoutSeconds()))
              .header();
    }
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
            tileType.extension());
    return Optional.of(
        new PlannedSource(
            name,
            archiveUrl,
            src.path("attribution").asString(null),
            header.maxZoom() > 0 ? header.maxZoom() : 15,
            info,
            StyleSource.PMTILES));
  }

  private boolean hasFreeDiskSpace() {
    try {
      long free =
          Files.getFileStore(Paths.get(configuration.getBaseTileDirectory())).getUsableSpace();
      if (free < configuration.getMinFreeDiskBytes()) {
        LOGGER.warn(
            "Free disk space ({} MB) is below minimum ({} MB). Glyphs will not be stored.",
            free / (1024 * 1024),
            configuration.getMinFreeDiskBytes() / (1024 * 1024));
        return false;
      }
    } catch (IOException e) {
      LOGGER.warn("Could not check disk free space — proceeding with glyph write.", e);
    }
    return true;
  }

  private static String truncate(String s, int max) {
    return s.length() <= max ? s : s.substring(0, max);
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

  private void downloadSprite(Path root, String spriteId, String baseUrl, List<String> warnings)
      throws IOException {
    for (String ratio : List.of("", "@2x")) {
      for (String ext : List.of("json", "png")) {
        HttpFetcher.Response r = http.get(spriteUrl(baseUrl, ratio + "." + ext));
        if (r.ok()) {
          StyleFiles.write(StyleFiles.spriteIn(root, spriteId, ratio, ext), r.body());
        } else if (ratio.isEmpty()) {
          warnings.add(
              "Sprite '" + spriteId + "' " + ext + " unavailable (HTTP " + r.status() + ").");
        }
      }
    }
  }

  private void downloadGlyphs(Path root, String glyphsUrl, String stack, List<String> warnings)
      throws IOException {
    Semaphore permits = new Semaphore(GLYPH_FETCH_CONCURRENCY);
    AtomicInteger failures = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>();
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int start = 0; start < 65536; start += 256) {
        String range = start + "-" + (start + 255);
        futures.add(
            executor.submit(
                () -> {
                  permits.acquire();
                  try {
                    Path file = StyleFiles.fontIn(root, stack, range);
                    if (Files.exists(file)) return null; // already stored (completeGlyphs)
                    HttpFetcher.Response r = http.get(glyphUrl(glyphsUrl, stack, range));
                    if (r.ok()) {
                      StyleFiles.write(file, r.body());
                    } else if (r.status() == 404) {
                      StyleFiles.write(file, new byte[0]);
                    } else {
                      failures.incrementAndGet();
                    }
                  } catch (HttpFetcher.FetchException e) {
                    failures.incrementAndGet();
                  } finally {
                    permits.release();
                  }
                  return null;
                }));
      }
      for (Future<?> f : futures) {
        f.get();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted downloading glyphs for " + stack, e);
    } catch (ExecutionException e) {
      throw new IOException("Failed to store glyphs for " + stack, e.getCause());
    }
    if (failures.get() > 0) {
      warnings.add(
          failures.get()
              + " glyph range(s) of '"
              + stack
              + "' could not be fetched; they are retried on first use.");
    }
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
            name, src, resolve(styleUrl, url.substring("pmtiles://".length())), warnings);
      } else {
        String tileJsonUrl = resolve(styleUrl, url);
        if (isExcluded(tileJsonUrl)) {
          warnings.add("Dropped source '" + name + "': host is excluded (" + tileJsonUrl + ").");
          return Optional.empty();
        }
        tileJson = readObject(http.getOk(tileJsonUrl), tileJsonUrl);
        JsonNode tiles = tileJson.path("tiles");
        if (!tiles.isArray() || tiles.isEmpty()) {
          warnings.add("Dropped source '" + name + "': TileJSON has no tiles.");
          return Optional.empty();
        }
        template = resolve(tileJsonUrl, tiles.get(0).asString());
      }
    } else {
      JsonNode tiles = src.path("tiles");
      if (!tiles.isArray() || tiles.isEmpty()) {
        warnings.add("Dropped source '" + name + "': no url or tiles.");
        return Optional.empty();
      }
      template = resolve(styleUrl, tiles.get(0).asString());
    }

    if (isExcluded(template)) {
      warnings.add("Dropped source '" + name + "': host is excluded (" + template + ").");
      return Optional.empty();
    }
    {
      Set<String> unsupported = new HashSet<>();
      Matcher m = PLACEHOLDER.matcher(template);
      while (m.find()) {
        if (!SUPPORTED_PLACEHOLDERS.contains(m.group(1))) unsupported.add(m.group(1));
      }
      if (!unsupported.isEmpty() || !hasXyz(template)) {
        warnings.add(
            "Dropped source '"
                + name
                + "': tile URL placeholders "
                + (unsupported.isEmpty() ? "{z}/{x}/{y} missing" : unsupported + " unsupported")
                + ".");
        return Optional.empty();
      }
      if (template.contains("key=") || template.contains("access_token=")) {
        warnings.add(
            "Source '"
                + name
                + "' URL carries an API key, which is stored with the layer; check the provider's"
                + " terms allow caching.");
      }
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
            vectorSource && !"pbf".equals(XyzLayer.extensionOf(template)) ? "pbf" : null);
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

  private boolean isExcluded(String url) {
    Matcher m = HOST.matcher(url);
    if (!m.find()) return false;
    String host = m.group(1).toLowerCase(Locale.ROOT);
    for (String excluded : configuration.getStyles().getExcludedSourceHosts()) {
      String e = excluded.toLowerCase(Locale.ROOT).trim();
      if (!e.isEmpty() && (host.equals(e) || host.endsWith("." + e))) return true;
    }
    return false;
  }

  private static boolean hasXyz(String template) {
    return template.contains("{z}") && template.contains("{x}") && template.contains("{y}");
  }

  // ── Assets ────────────────────────────────────────────────────────────────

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

  /** MapLibre's substitution: the stack is URL-encoded as one path segment. */
  static String glyphUrl(String template, String fontstack, String range) {
    String encoded = URLEncoder.encode(fontstack, StandardCharsets.UTF_8).replace("+", "%20");
    return template.replace("{fontstack}", encoded).replace("{range}", range);
  }

  /** Inserts {@code suffix} (e.g. {@code @2x.png}) before any query string. */
  static String spriteUrl(String base, String suffix) {
    int q = base.indexOf('?');
    return q < 0 ? base + suffix : base.substring(0, q) + suffix + base.substring(q);
  }

  // ── JSON / URL helpers ────────────────────────────────────────────────────

  private ObjectNode readObject(byte[] body, String url) throws IOException {
    try {
      JsonNode node = mapper.readTree(body);
      if (node instanceof ObjectNode obj) return obj;
    } catch (JacksonException e) {
      throw new IllegalArgumentException("Not valid JSON: " + url, e);
    }
    throw new IllegalArgumentException("Expected a JSON object: " + url);
  }

  /**
   * Resolves {@code ref} against {@code base}. Tile templates contain braces, which {@link URI}
   * rejects, so they are escaped for the resolution and restored afterwards.
   */
  static String resolve(String base, String ref) {
    if (ref.matches("^[a-zA-Z][a-zA-Z0-9+.-]*://.*")) return ref;
    if (ref.startsWith("?")) {
      // Query-only reference (RFC 3986 5.2.2): same path, new query. URI.resolve drops the path's
      // last segment here.
      int cut = base.indexOf('?');
      int hash = base.indexOf('#');
      if (cut < 0 || (hash >= 0 && hash < cut)) cut = hash;
      return (cut < 0 ? base : base.substring(0, cut)) + ref;
    }
    String escaped = ref.replace("{", "%7B").replace("}", "%7D");
    String resolved =
        URI.create(base.replace("{", "%7B").replace("}", "%7D")).resolve(escaped).toString();
    return resolved.replace("%7B", "{").replace("%7D", "}");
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
}
