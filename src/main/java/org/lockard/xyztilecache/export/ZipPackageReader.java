package org.lockard.xyztilecache.export;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.lockard.xyztilecache.cache.TileStorage;
import org.lockard.xyztilecache.config.LayerConfig;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.ImportSummary;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.model.TileFormat;
import org.lockard.xyztilecache.service.LayerAccessService;
import org.lockard.xyztilecache.store.LayerStore;
import org.lockard.xyztilecache.store.TileInventoryStore;
import org.lockard.xyztilecache.style.ProtomapsFlavors;
import org.lockard.xyztilecache.style.StyleAssets;
import org.lockard.xyztilecache.style.StyleFiles;
import org.lockard.xyztilecache.style.StyleSource;
import org.lockard.xyztilecache.tools.FileOps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Imports a zip package (the format {@link ZipPackageWriter} writes) into the cache: new layers are
 * registered, files are written with path checks, a size budget and the free-space floor.
 */
@Service
public class ZipPackageReader {

  private static final Logger LOGGER = LoggerFactory.getLogger(ZipPackageReader.class);
  private static final Pattern SAFE_LAYER_ID = LayerStore.SAFE_LAYER_ID;
  private static final Pattern TILE_TAIL =
      Pattern.compile("\\d+/\\d+/\\d+\\.(" + TileFormat.FILE_EXTENSION_PATTERN + ")");
  private static final Pattern SAFE_PMTILES_NAME =
      Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}\\.pmtiles");

  private final XyzConfiguration configuration;
  private final TileStorage storage;
  private final LayerStore layerStore;
  private final ObjectMapper objectMapper;
  private final LayerAccessService layerAccessService;
  private final TileInventoryStore inventory;
  private final StyleFiles styleFiles;
  private final StyleAssets styleAssets;

  /** Non-layer package content (geocoder areas, ...). */
  private final List<PackageSection> packageSections;

  public ZipPackageReader(
      XyzConfiguration configuration,
      TileStorage storage,
      LayerStore layerStore,
      ObjectMapper objectMapper,
      LayerAccessService layerAccessService,
      TileInventoryStore inventory,
      StyleFiles styleFiles,
      StyleAssets styleAssets,
      List<PackageSection> packageSections) {
    this.packageSections = List.copyOf(packageSections);
    this.styleFiles = styleFiles;
    this.styleAssets = styleAssets;
    this.configuration = configuration;
    this.storage = storage;
    this.layerStore = layerStore;
    this.objectMapper = objectMapper;
    this.layerAccessService = layerAccessService;
    this.inventory = inventory;
  }

  private PackageSection sectionFor(String entryName) {
    for (PackageSection section : packageSections) {
      if (entryName.startsWith(section.directory() + "/")) return section;
    }
    return null;
  }

  /**
   * Streams one zip entry to disk with two guardrails against a malicious or oversized archive: the
   * total decompressed bytes across all entries are capped by {@code budget} (decremented in
   * place), and writing stops if free disk space drops below {@code minFreeDiskBytes}. On any abort
   * the partially written target is deleted so a rejected import leaves no half-file behind.
   */
  private long copyEntry(InputStream in, Path target, Path baseDir, long[] budget)
      throws IOException {
    long freeBytes = FileOps.usableSpace(baseDir);
    if (freeBytes < configuration.getMinFreeDiskBytes()) {
      throw new IOException("Insufficient free disk space to import; aborting.");
    }
    byte[] buffer = new byte[8192];
    long written = 0L;
    try (OutputStream out = Files.newOutputStream(target)) {
      int read;
      while ((read = in.read(buffer)) != -1) {
        if (read > budget[0]) {
          throw new IOException(
              "Import exceeds maximum decompressed size of "
                  + configuration.getMaxImportBytes()
                  + " bytes.");
        }
        budget[0] -= read;
        out.write(buffer, 0, read);
        written += read;
      }
    } catch (IOException e) {
      try {
        Files.deleteIfExists(target);
      } catch (IOException suppressed) {
        e.addSuppressed(suppressed);
      }
      throw e;
    }
    return written;
  }

  /**
   * Ingests a zip in the same shape produced by {@link ZipPackageWriter}. Entries under a {@link
   * PackageSection}'s directory go to that section; every other entry belongs to the layer named by
   * its top-level directory: {@code layer.json} is registered with the {@link LayerStore} only if
   * no layer with that id exists; tile files and STYLE / PMTiles flavor files overwrite existing
   * ones; PMTiles archives are added unless present. Path traversal attempts and layers the caller
   * cannot read are rejected.
   */
  public ImportSummary importZip(InputStream in, Authentication auth) throws IOException {
    Path baseDir = storage.baseDir().toAbsolutePath().normalize();
    Files.createDirectories(baseDir);
    try (ZipInputStream zis = new ZipInputStream(in)) {
      Import run = new Import(zis, baseDir, auth);
      boolean completed = false;
      try {
        ZipEntry entry;
        while ((entry = zis.getNextEntry()) != null) {
          if (!entry.isDirectory()) run.entry(entry.getName());
        }
        run.finishSections();
        completed = true;
      } finally {
        run.close(completed);
      }
      return run.summary();
    }
  }

  /** One import: its zip stream, what it has written so far, and the decisions it has made. */
  private final class Import {
    private final ZipInputStream zis;
    private final Path baseDir;
    private final Authentication auth;
    private final long[] budget = {configuration.getMaxImportBytes()};

    private final List<String> added = new ArrayList<>();
    private final List<String> skipped = new ArrayList<>();
    private long tilesWritten;
    private long pmtilesImported;
    private final Map<String, Boolean> layerAccess = new HashMap<>();

    /**
     * Imports write thousands of files; written tiles and bytes are accumulated per layer and
     * reported once at the end rather than touching the inventory per tile. Reported in {@link
     * #close} because an aborted import (size cap, denied layer) still leaves the files it already
     * wrote on disk.
     */
    private final Map<String, long[]> written = new HashMap<>();

    /** Layers that received files: announced once each when the import ends. */
    private final Set<String> layersTouched = new HashSet<>();

    /**
     * Per STYLE layer, decided at its first style entry: may this package write the style's own
     * files? Deciding per entry would flip to "no" as soon as the package's manifest lands, and
     * skip the entries after it (style.json sorts after style-manifest.json).
     */
    private final Map<String, Boolean> styleWritable = new HashMap<>();

    private final Map<PackageSection, PackageSection.ImportSession> sessions =
        new LinkedHashMap<>();
    private final List<String> sectionsImported = new ArrayList<>();

    Import(ZipInputStream zis, Path baseDir, Authentication auth) {
      this.zis = zis;
      this.baseDir = baseDir;
      this.auth = auth;
    }

    private long copy(Path target) throws IOException {
      return copyEntry(zis, target, baseDir, budget);
    }

    /** Checks an entry's name and hands it to its section or layer. */
    void entry(String name) throws IOException {
      if (name.startsWith("/") || name.contains("..") || name.contains("\\")) {
        throw new IllegalArgumentException("Illegal entry name: " + name);
      }
      PackageSection section = sectionFor(name);
      if (section != null) {
        sessions
            .computeIfAbsent(section, sec -> sec.beginImport(auth))
            .entry(name.substring(section.directory().length() + 1), this::copy);
        return;
      }

      int slash = name.indexOf('/');
      if (slash <= 0) {
        return; // ignore stray top-level files
      }
      String layerId = name.substring(0, slash);
      if (!SAFE_LAYER_ID.matcher(layerId).matches()) {
        throw new IllegalArgumentException("Invalid layer id in entry: " + layerId);
      }
      Path layerDir = baseDir.resolve(layerId).normalize();
      if (!layerDir.startsWith(baseDir)) {
        throw new IllegalArgumentException("Entry escapes base directory: " + name);
      }
      Path target = baseDir.resolve(name).normalize();
      if (!target.startsWith(layerDir)) {
        throw new IllegalArgumentException("Entry escapes layer directory: " + name);
      }
      if (!layerAccess.computeIfAbsent(layerId, id -> checkLayerAccess(id, auth))) {
        throw new AccessDeniedException("Access denied to layer: " + layerId);
      }

      String tail = name.substring(slash + 1);
      Layer layer = layerStore.getLayers().get(layerId);
      if ("layer.json".equals(tail)) {
        handleLayerJson(zis, layerId, added, skipped);
      } else if (layer instanceof StyleLayer && styleEntryPath(layerDir, tail) != null) {
        styleEntry(layerId, layerDir, tail);
      } else if (layer != null
          && layer.sourceType() == Layer.SourceType.PMTILES
          && flavorEntryPath(layerDir, tail) != null) {
        flavorEntry(layerId, flavorEntryPath(layerDir, tail));
      } else if (TILE_TAIL.matcher(tail).matches()) {
        tileEntry(layerId, target);
      } else if (tail.endsWith(".pmtiles")) {
        pmtilesEntry(name, layerId, layerDir, tail);
      }
    }

    private void styleEntry(String layerId, Path layerDir, String tail) throws IOException {
      boolean writable =
          styleWritable.computeIfAbsent(
              layerId, id -> added.contains(id) || styleFiles.manifest(id).isEmpty());
      long bytes = importStyleEntry(zis, layerId, layerDir, tail, writable, budget, baseDir);
      layersTouched.add(layerId);
      if (bytes >= 0) {
        // An archive holds many tiles in one file: bytes only, like PMTILES layers.
        boolean tile = tail.startsWith(StyleFiles.SOURCES + "/") && !tail.endsWith(".pmtiles");
        accumulate(layerId, tile ? 1 : 0, bytes);
        if (tile) tilesWritten++;
        if (tail.endsWith(".pmtiles")) pmtilesImported++;
      }
    }

    private void flavorEntry(String layerId, Path target) throws IOException {
      Files.createDirectories(target.getParent());
      long previous = TileInventoryStore.sizeOrMissing(target);
      long bytes = copy(target);
      accumulate(layerId, 0, bytes - Math.max(previous, 0));
      layersTouched.add(layerId);
    }

    private void tileEntry(String layerId, Path target) throws IOException {
      Files.createDirectories(target.getParent());
      long previous = TileInventoryStore.sizeOrMissing(target);
      long bytes = copy(target);
      accumulate(layerId, previous < 0 ? 1 : 0, bytes - Math.max(previous, 0));
      layersTouched.add(layerId);
      tilesWritten++;
    }

    private void pmtilesEntry(String name, String layerId, Path layerDir, String tail)
        throws IOException {
      if (!SAFE_PMTILES_NAME.matcher(tail).matches()) {
        LOGGER.warn("Skipping PMTiles entry with unsafe filename: {}", name);
        return;
      }
      Files.createDirectories(layerDir);
      Path target = layerDir.resolve(tail).normalize();
      if (!target.startsWith(layerDir)) {
        LOGGER.warn("Skipping PMTiles entry that escapes layer directory: {}", name);
        return;
      }
      if (target.toFile().exists()) {
        LOGGER.warn("Skipping PMTiles entry {} because it already exists", name);
        return;
      }
      long bytes = copy(target);
      // A pmtiles archive is one file holding many tiles: its bytes count toward the layer's
      // disk usage, but it is not a tile in the count.
      accumulate(layerId, 0, bytes);
      layersTouched.add(layerId);
      pmtilesImported++;
    }

    private void accumulate(String layerId, long tiles, long bytes) {
      long[] delta = written.computeIfAbsent(layerId, id -> new long[2]);
      delta[0] += tiles;
      delta[1] += bytes;
    }

    void finishSections() throws IOException {
      for (PackageSection.ImportSession session : sessions.values()) {
        sectionsImported.addAll(session.finish());
      }
    }

    /** Reports what was written, also after a failure half-way; aborts sections on failure. */
    void close(boolean completed) {
      if (!completed) {
        sessions.values().forEach(PackageSection.ImportSession::abort);
      }
      written.forEach((id, delta) -> inventory.recordWrite(id, delta[0], delta[1]));
      // Tiles, archives, styles and markers may have arrived, also in an import that failed
      // half-way: memory copies of the old files go and archives are opened, on every instance.
      layersTouched.forEach(layerStore::contentChanged);
    }

    ImportSummary summary() {
      return new ImportSummary(added, skipped, tilesWritten, pmtilesImported, sectionsImported);
    }
  }

  private static final Pattern STYLE_SOURCE_TILE =
      Pattern.compile(
          "sources/([^/]+)/\\d+/\\d+/\\d+\\.(" + TileFormat.FILE_EXTENSION_PATTERN + ")");

  /**
   * Where a file of a STYLE layer's package goes, or null when {@code tail} is not one: the style
   * document and manifest, glyphs, sprites, data, or a sub-source tile. Every name is validated
   * like the live endpoints validate it.
   */
  private static Path styleEntryPath(Path layerDir, String tail) {
    try {
      if (tail.equals(StyleFiles.STYLE_JSON) || tail.equals(StyleFiles.MANIFEST_JSON)) {
        return layerDir.resolve(tail);
      }
      String[] parts = tail.split("/");
      // A named variant: its document plus any glyphs and sprites of its own.
      if (parts.length >= 3 && parts[0].equals(StyleFiles.STYLES)) {
        Path variantRoot = StyleFiles.variantIn(layerDir, parts[1]);
        String rest = tail.substring(parts[0].length() + parts[1].length() + 2);
        return rest.equals(StyleFiles.STYLE_JSON)
            ? variantRoot.resolve(rest)
            : assetPath(variantRoot, rest);
      }
      Path asset = assetPath(layerDir, tail);
      if (asset != null) return asset;
      if (parts.length == 2 && parts[0].equals(StyleFiles.DATA)) {
        return StyleFiles.dataIn(layerDir, parts[1]);
      }
      var m = STYLE_SOURCE_TILE.matcher(tail);
      if (m.matches() && StyleSource.SAFE_DIR.matcher(m.group(1)).matches()) {
        return layerDir.resolve(tail);
      }
      // A PMTiles source's archive (e.g. a preload's bbox extract).
      if (parts.length == 3
          && parts[0].equals(StyleFiles.SOURCES)
          && StyleSource.SAFE_DIR.matcher(parts[1]).matches()
          && SAFE_PMTILES_NAME.matcher(parts[2]).matches()) {
        return layerDir.resolve(tail);
      }
    } catch (IllegalArgumentException e) {
      return null;
    }
    return null;
  }

  /**
   * A glyph ({@code fonts/{stack}/{range}.pbf}) or sprite ({@code sprite/{id}[@2x].{json,png}})
   * under {@code root}, validated like the live endpoints validate it; null for anything else.
   */
  private static Path assetPath(Path root, String rel) {
    String[] parts = rel.split("/");
    if (parts.length == 3 && parts[0].equals(StyleFiles.FONTS) && parts[2].endsWith(".pbf")) {
      return StyleFiles.fontIn(root, parts[1], parts[2].substring(0, parts[2].length() - 4));
    }
    if (parts.length == 2 && parts[0].equals(StyleFiles.SPRITE)) {
      int dot = parts[1].lastIndexOf('.');
      if (dot <= 0) return null;
      String base = parts[1].substring(0, dot);
      String ratio = base.endsWith("@2x") ? "@2x" : "";
      return StyleFiles.spriteIn(
          root,
          base.substring(0, base.length() - ratio.length()),
          ratio,
          parts[1].substring(dot + 1));
    }
    return null;
  }

  /** A PMTiles layer's flavor file: a glyph or the detection marker; null for anything else. */
  private static Path flavorEntryPath(Path layerDir, String tail) {
    if (tail.equals(ProtomapsFlavors.MARKER)) return layerDir.resolve(tail);
    if (!tail.startsWith(StyleFiles.FONTS + "/")) return null;
    try {
      return assetPath(layerDir, tail);
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  /**
   * Writes one STYLE layer file. Source tiles are always written (like other tiles); the style's
   * own files only when {@code styleWritable} (the layer was created by this import or had no style
   * when the import reached it), so importing a package never replaces the style of an existing
   * layer. Returns the bytes written, or -1 when skipped.
   */
  private long importStyleEntry(
      ZipInputStream zis,
      String layerId,
      Path layerDir,
      String tail,
      boolean styleWritable,
      long[] budget,
      Path baseDir)
      throws IOException {
    Path target = styleEntryPath(layerDir, tail);
    boolean sourceFile = tail.startsWith(StyleFiles.SOURCES + "/");
    if (!sourceFile && !styleWritable) {
      return -1;
    }
    Files.createDirectories(target.getParent());
    long previous = TileInventoryStore.sizeOrMissing(target);
    long bytes = copyEntry(zis, target, baseDir, budget);
    if (tail.equals(StyleFiles.MANIFEST_JSON)) styleFiles.invalidate(layerId);
    return sourceFile ? bytes - Math.max(previous, 0) : bytes;
  }

  private boolean checkLayerAccess(String layerId, Authentication auth) {
    return layerStore
        .getLayer(layerId)
        .map(l -> layerAccessService.canRead(l, auth))
        .orElse(layerAccessService.isAdmin(auth));
  }

  private void handleLayerJson(
      ZipInputStream zis, String layerId, List<String> added, List<String> skipped)
      throws IOException {
    Map<String, Object> props;
    try {
      props = objectMapper.readValue(zis.readAllBytes(), new TypeReference<>() {});
    } catch (JacksonException e) {
      throw new IOException(e.getMessage(), e);
    }
    Object id = props.get("id");
    if (id == null || id.toString().isBlank() || !layerId.equals(id.toString())) {
      props.put("id", layerId);
      Object name = props.get("name");
      if (name == null || name.toString().isBlank()) {
        props.put("name", layerId);
      }
    }
    Layer layer = LayerConfig.parse(List.of(props), objectMapper).getFirst();
    if (layerStore.getLayer(layerId).isPresent()) {
      skipped.add(layerId);
      return;
    }
    try {
      layerStore.addLayer(layer);
      added.add(layerId);
    } catch (IllegalArgumentException e) {
      LOGGER.warn("Skipped layer '{}' on import: {}", layerId, e.getMessage());
      skipped.add(layerId);
    }
  }
}
