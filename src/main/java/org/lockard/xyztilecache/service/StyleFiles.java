package org.lockard.xyztilecache.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.LayerChangedEvent;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.model.StyleManifest;
import org.lockard.xyztilecache.store.LayerStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Files of a STYLE layer, all inside its directory {@code {baseTileDirectory}/{layerId}/}:
 *
 * <pre>
 * style.json                          upstream style (excluded sources dropped)
 * style-manifest.json                 {@link StyleManifest}
 * fonts/{fontstack}/{range}.pbf       glyphs
 * sprite/{spriteId}[@2x].{json,png}   sprites
 * data/{file}                         GeoJSON / image sources
 * sources/{dir}/{z}/{x}/{y}.{ext}     cached sub-source tiles
 * </pre>
 *
 * Every name that comes from a request or a style is validated here before it becomes a path. The
 * static {@code *In(root, ...)} variants address a staging directory during an import.
 */
@Component
public class StyleFiles {

  private static final Logger LOGGER = LoggerFactory.getLogger(StyleFiles.class);

  public static final String STYLE_JSON = "style.json";
  public static final String MANIFEST_JSON = "style-manifest.json";
  public static final String FONTS = "fonts";
  public static final String SPRITE = "sprite";
  public static final String DATA = "data";
  public static final String SOURCES = "sources";

  /** Named variants: {@code styles/{name}/style.json} plus any fonts or sprites of their own. */
  public static final String STYLES = "styles";

  /** Font stacks are comma-separated font names; they become one directory name. */
  static final Pattern SAFE_FONTSTACK = Pattern.compile("[A-Za-z0-9][A-Za-z0-9 ,_.+-]{0,255}");

  static final Pattern GLYPH_RANGE = Pattern.compile("(\\d{1,5})-(\\d{1,5})");
  static final Pattern SAFE_SPRITE_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
  static final Pattern SAFE_DATA_FILE =
      Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}\\.(geojson|json|png|jpg|jpeg|webp|gif)");

  private final XyzConfiguration configuration;
  private final ObjectMapper mapper;
  private final Map<String, Optional<StyleManifest>> manifests = new ConcurrentHashMap<>();

  public StyleFiles(XyzConfiguration configuration, ObjectMapper mapper) {
    this.configuration = configuration;
    this.mapper = mapper;
  }

  // ── Validation ────────────────────────────────────────────────────────────

  public static boolean isSafeFontstack(String stack) {
    return stack != null && SAFE_FONTSTACK.matcher(stack).matches() && !stack.contains("..");
  }

  /** A glyph range as MapLibre requests it: {@code start-end}, 256 code points, aligned. */
  public static boolean isValidRange(String range) {
    var m = range == null ? null : GLYPH_RANGE.matcher(range);
    if (m == null || !m.matches()) return false;
    int start = Integer.parseInt(m.group(1));
    int end = Integer.parseInt(m.group(2));
    return start % 256 == 0 && end == start + 255 && end <= 65535;
  }

  public static boolean isSafeSpriteId(String id) {
    return id != null && SAFE_SPRITE_ID.matcher(id).matches();
  }

  public static boolean isSafeDataFile(String name) {
    return name != null && SAFE_DATA_FILE.matcher(name).matches();
  }

  private static void require(boolean ok, String what) {
    if (!ok) {
      throw new IllegalArgumentException("Invalid " + what + ".");
    }
  }

  /**
   * {@code candidate}, normalized, when it lies inside {@code root}; otherwise an {@link
   * IllegalArgumentException}. Every path built from request values goes through this, on top of
   * the per-name checks, so no name can ever reach outside the directory it belongs to.
   */
  static Path inside(Path root, Path candidate) {
    Path base = root.toAbsolutePath().normalize();
    Path path = candidate.toAbsolutePath().normalize();
    if (!path.startsWith(base) || path.equals(base)) {
      throw new IllegalArgumentException("Path escapes " + base + ".");
    }
    return path;
  }

  // ── Paths (relative to a layer directory or a staging root) ────────────────

  public static Path fontIn(Path root, String fontstack, String range) {
    require(isSafeFontstack(fontstack), "font stack");
    require(isValidRange(range), "glyph range");
    return inside(root, root.resolve(FONTS).resolve(fontstack).resolve(range + ".pbf"));
  }

  /** {@code ratioSuffix} is "" or "@2x"; {@code ext} is json or png. */
  public static Path spriteIn(Path root, String spriteId, String ratioSuffix, String ext) {
    require(isSafeSpriteId(spriteId), "sprite id");
    require(ratioSuffix.isEmpty() || ratioSuffix.equals("@2x"), "sprite ratio");
    require(ext.equals("json") || ext.equals("png"), "sprite extension");
    return inside(root, root.resolve(SPRITE).resolve(spriteId + ratioSuffix + "." + ext));
  }

  /** Where variant {@code name}'s document and own assets live under {@code root}. */
  public static Path variantIn(Path root, String name) {
    require(StyleLayer.isValidStyleName(name) && !name.equals("default"), "style name");
    return inside(root, root.resolve(STYLES).resolve(name));
  }

  public static Path dataIn(Path root, String fileName) {
    require(isSafeDataFile(fileName), "data file name");
    return inside(root, root.resolve(DATA).resolve(fileName));
  }

  /** The layer's directory; {@link IllegalArgumentException} for anything but a valid layer id. */
  public Path layerDir(String layerId) {
    require(layerId != null && LayerStore.SAFE_LAYER_ID.matcher(layerId).matches(), "layer id");
    Path base = Paths.get(configuration.getBaseTileDirectory());
    return inside(base, base.resolve(layerId));
  }

  public Path styleDocument(String layerId) {
    return layerDir(layerId).resolve(STYLE_JSON);
  }

  /**
   * The directory a style's document, fonts and sprites are under: the layer's own for the default
   * style ({@code null} or {@code "default"}), {@code styles/{name}} for a variant.
   */
  public Path styleRoot(String layerId, String style) {
    Path dir = layerDir(layerId);
    return style == null || style.equals(StyleManifest.DEFAULT_STYLE) ? dir : variantIn(dir, style);
  }

  public Path font(String layerId, String fontstack, String range) {
    return fontIn(layerDir(layerId), fontstack, range);
  }

  public Path sprite(String layerId, String spriteId, String ratioSuffix, String ext) {
    return spriteIn(layerDir(layerId), spriteId, ratioSuffix, ext);
  }

  public Path data(String layerId, String fileName) {
    return dataIn(layerDir(layerId), fileName);
  }

  // ── Manifest ──────────────────────────────────────────────────────────────

  /** The layer's manifest, or empty when the style has not been imported (yet). Cached. */
  public Optional<StyleManifest> manifest(String layerId) {
    return manifests.computeIfAbsent(layerId, this::readManifest);
  }

  public void invalidate(String layerId) {
    manifests.remove(layerId);
  }

  private Optional<StyleManifest> readManifest(String layerId) {
    Path file = layerDir(layerId).resolve(MANIFEST_JSON);
    if (!Files.isRegularFile(file)) return Optional.empty();
    try {
      return Optional.of(mapper.readValue(file.toFile(), StyleManifest.class));
    } catch (JacksonException e) {
      LOGGER.warn("Unreadable style manifest for layer '{}': {}", layerId, e.getMessage());
      return Optional.empty();
    }
  }

  public void writeManifest(Path root, StyleManifest manifest) throws IOException {
    try {
      write(
          root.resolve(MANIFEST_JSON),
          mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(manifest));
    } catch (JacksonException e) {
      throw new IOException(e.getMessage(), e);
    }
  }

  @EventListener
  void onLayerChanged(LayerChangedEvent event) {
    invalidate(event.layerName());
  }

  // ── File helpers ──────────────────────────────────────────────────────────

  public static void write(Path target, byte[] bytes) throws IOException {
    Files.createDirectories(target.getParent());
    // Unique temp name: concurrent first requests for the same glyph range may both write it.
    Path tmp = Files.createTempFile(target.getParent(), ".", ".tmp");
    Files.write(tmp, bytes);
    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }

  public static void deleteRecursively(Path dir) throws IOException {
    if (!Files.exists(dir)) return;
    try (Stream<Path> paths = Files.walk(dir)) {
      for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  /**
   * Moves every entry of {@code staging} into {@code target} (replacing same-named entries), then
   * removes {@code staging}.
   */
  public static void moveContents(Path staging, Path target) throws IOException {
    Files.createDirectories(target);
    try (Stream<Path> entries = Files.list(staging)) {
      for (Path entry : entries.toList()) {
        Path dest = target.resolve(entry.getFileName().toString());
        deleteRecursively(dest);
        Files.move(entry, dest, StandardCopyOption.ATOMIC_MOVE);
      }
    }
    deleteRecursively(staging);
  }
}
