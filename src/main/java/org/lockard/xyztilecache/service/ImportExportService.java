package org.lockard.xyztilecache.service;

import java.awt.Point;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.lockard.xyztilecache.XyzUtil;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.BoundingBox;
import org.lockard.xyztilecache.model.ImportSummary;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.model.StyleManifest;
import org.lockard.xyztilecache.model.StyleSource;
import org.lockard.xyztilecache.store.LayerStore;
import org.lockard.xyztilecache.store.TileInventoryStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Streams layer tiles into a zip for download and ingests an uploaded zip back into the cache. Each
 * layer is laid out as {@code <layerId>/layer.json} plus tile files. Raster layers use {@code
 * <layerId>/<z>/<x>/<y>.png}; PMTILES layers use {@code <layerId>/<name>.pmtiles} for pmtiles files
 * and {@code <layerId>/<z>/<x>/<y>.pbf} for individually cached tiles.
 */
@Service
public class ImportExportService {

  private static final Logger LOGGER = LoggerFactory.getLogger(ImportExportService.class);
  private static final Pattern SAFE_LAYER_ID = LayerStore.SAFE_LAYER_ID;
  private static final Pattern TILE_TAIL =
      Pattern.compile("\\d+/\\d+/\\d+\\.(png|jpg|jpeg|webp|gif)");
  private static final Pattern SAFE_PMTILES_NAME =
      Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}\\.pmtiles");
  private static final Pattern CACHED_TILE_TAIL = Pattern.compile("\\d+/\\d+/\\d+\\.pbf");
  private static final Pattern CACHED_ANY_TILE = Pattern.compile("\\d+/\\d+/\\d+\\.[a-z]+");
  private static final Set<String> XYZ_TILE_EXTS =
      Set.of("png", "jpg", "jpeg", "webp", "gif", "pbf");

  private final XyzConfiguration configuration;
  private final PmtilesManager pmtilesManager;
  private final LayerStore layerStore;
  private final ObjectMapper objectMapper;
  private final LayerAccessService layerAccessService;
  private final TileInventoryStore inventory;
  private final StyleFiles styleFiles;
  private final StyleLayerService styleLayerService;
  private final ProtomapsFlavors flavors;

  public ImportExportService(
      XyzConfiguration configuration,
      PmtilesManager pmtilesManager,
      LayerStore layerStore,
      ObjectMapper objectMapper,
      LayerAccessService layerAccessService,
      TileInventoryStore inventory,
      StyleFiles styleFiles,
      StyleLayerService styleLayerService,
      ProtomapsFlavors flavors) {
    this.styleFiles = styleFiles;
    this.styleLayerService = styleLayerService;
    this.flavors = flavors;
    this.configuration = configuration;
    this.pmtilesManager = pmtilesManager;
    this.layerStore = layerStore;
    this.objectMapper = objectMapper;
    this.layerAccessService = layerAccessService;
    this.inventory = inventory;
  }

  /**
   * Writes a zip containing each layer's {@code layer.json} and tile files. For raster layers, tile
   * files are {@code <layerId>/<z>/<x>/<y>.png}. For PMTILES layers, pmtiles files are included as
   * {@code <layerId>/<name>.pmtiles} and individually cached tiles as {@code
   * <layerId>/<z>/<x>/<y>.pbf}. If {@code bbox} is null, all files are included in full; if {@code
   * bbox} is non-null, the {@code pmtiles extract} CLI is used to produce a bbox-cropped pmtiles
   * file (skipped with a warning if the CLI is unavailable or fails), and cached tile selection is
   * filtered to the bbox.
   */
  public void streamExport(
      List<Layer> layers, BoundingBox bbox, Integer minZoom, Integer maxZoom, OutputStream out)
      throws IOException {
    streamExport(layers, bbox, minZoom, maxZoom, List.of(), out);
  }

  /** As {@link #streamExport(List, BoundingBox, Integer, Integer, OutputStream)}, plus extras. */
  public void streamExport(
      List<Layer> layers,
      BoundingBox bbox,
      Integer minZoom,
      Integer maxZoom,
      List<PackageSection.Export> extras,
      OutputStream out)
      throws IOException {
    Path baseDir = Paths.get(configuration.getBaseTileDirectory()).toAbsolutePath().normalize();
    try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(out))) {
      for (Layer layer : layers) {
        String layerId = layer.effectiveId();
        Path layerDir = baseDir.resolve(layerId).normalize();

        ZipEntry meta = new ZipEntry(layerId + "/layer.json");
        zos.putNextEntry(meta);
        try {
          zos.write(objectMapper.writeValueAsBytes(layer));
        } catch (JacksonException e) {
          throw new IOException(e.getMessage(), e);
        }
        zos.closeEntry();

        if (!Files.isDirectory(layerDir)) {
          continue;
        }

        if (layer.sourceType() == Layer.SourceType.PMTILES) {
          addPmtilesLayer(zos, layerId, layerDir, bbox, minZoom, maxZoom, layer);
        } else if (layer instanceof StyleLayer style) {
          addStyleLayer(zos, style, layerDir, bbox, minZoom, maxZoom);
        } else if (bbox == null) {
          addAllRasterTiles(zos, layerId, layerDir);
        } else {
          int effectiveMax = Math.min(layer.maxZoom(), bbox.getMaxZoom());
          if (maxZoom != null) {
            effectiveMax = Math.min(effectiveMax, maxZoom);
          }
          int start = minZoom != null ? Math.max(0, minZoom) : 0;
          addRasterBboxTilesFromDir(zos, layerDir, layerId + "/", bbox, start, effectiveMax);
        }
      }
      for (PackageSection.Export extra : extras) {
        extra.write(zos);
      }
    }
  }

  /**
   * A STYLE layer exports every style file (style, manifest, glyphs, sprites, data) whatever the
   * bbox or zoom, plus each sub-source's cached tiles: all of them without a bbox, else those in
   * the bbox within the source's own zoom range and the requested one.
   */
  private void addStyleLayer(
      ZipOutputStream zos,
      StyleLayer layer,
      Path layerDir,
      BoundingBox bbox,
      Integer minZoom,
      Integer maxZoom)
      throws IOException {
    String layerId = layer.effectiveId();
    Path sourcesDir = layerDir.resolve(StyleFiles.SOURCES);
    completeStyleGlyphs(layerId, layerDir);
    try (var paths = Files.walk(layerDir)) {
      for (Path p : paths.filter(Files::isRegularFile).sorted().toList()) {
        if (p.startsWith(sourcesDir) && bbox != null) continue;
        String rel = layerDir.relativize(p).toString().replace('\\', '/');
        if (rel.endsWith(".tmp") || rel.contains("/.") || rel.startsWith(".")) continue;
        writeEntry(zos, layerId + "/" + rel, p);
      }
    }
    if (bbox == null) return;
    Optional<StyleManifest> manifest = styleFiles.manifest(layerId);
    if (manifest.isEmpty()) return;
    for (StyleSource source : manifest.get().allSources()) {
      Layer tileLayer = source.toTileLayer(layer);
      Path sourceDir = sourcesDir.resolve(source.dir());
      if (!Files.isDirectory(sourceDir)) continue;
      if (source.isPmtiles()) {
        // Same as a PMTILES layer: archives cropped to the bbox, plus cached tiles in it.
        addPmtilesLayer(zos, tileLayer.effectiveId(), sourceDir, bbox, minZoom, maxZoom, tileLayer);
        continue;
      }
      int end = Math.min(tileLayer.maxZoom(), bbox.getMaxZoom());
      if (maxZoom != null) end = Math.min(end, maxZoom);
      int start =
          Math.max(tileLayer.effectiveMinZoom(), minZoom != null ? Math.max(0, minZoom) : 0);
      addRasterBboxTilesFromDir(
          zos,
          sourcesDir.resolve(source.dir()),
          layerId + "/" + StyleFiles.SOURCES + "/" + source.dir() + "/",
          bbox,
          start,
          end);
    }
  }

  /**
   * An export may be imported by an offline instance, which can only draw labels from glyphs in the
   * package: fill in (online) the ranges that were never requested here, for the default style and
   * every variant with glyphs of its own.
   */
  private void completeStyleGlyphs(String layerId, Path layerDir) {
    Optional<StyleManifest> manifest = styleFiles.manifest(layerId);
    if (manifest.isEmpty()) return;
    try {
      styleLayerService.completeGlyphs(layerDir, manifest.get());
      for (var e : manifest.get().variants().entrySet()) {
        StyleManifest v = e.getValue();
        if (v.glyphsUrl() != null && !v.glyphsUrl().equals(manifest.get().glyphsUrl())) {
          styleLayerService.completeGlyphs(StyleFiles.variantIn(layerDir, e.getKey()), v);
        }
      }
    } catch (IOException | RuntimeException e) {
      LOGGER.warn(
          "Could not complete glyphs of layer '{}' for export: {}", layerId, e.getMessage());
    }
  }

  /**
   * A PMTiles basemap layer's Protomaps flavors need their glyphs (completed online first, like a
   * STYLE layer's) and the detection marker, which keeps the flavors available on an instance that
   * has only cached tiles and cannot read the archive's metadata. Sprites are in the jar.
   */
  private void addFlavorFiles(ZipOutputStream zos, Layer layer, Path layerDir) throws IOException {
    if (flavors.flavors(layer).isEmpty()) return;
    String layerId = layer.effectiveId();
    try {
      styleLayerService.completeGlyphs(layerDir, flavors.manifest());
    } catch (IOException | RuntimeException e) {
      LOGGER.warn(
          "Could not complete glyphs of layer '{}' for export: {}", layerId, e.getMessage());
    }
    Path marker = layerDir.resolve(ProtomapsFlavors.MARKER);
    if (Files.exists(marker)) writeEntry(zos, layerId + "/" + ProtomapsFlavors.MARKER, marker);
    Path fonts = layerDir.resolve(StyleFiles.FONTS);
    if (!Files.isDirectory(fonts)) return;
    try (var paths = Files.walk(fonts)) {
      for (Path p : paths.filter(Files::isRegularFile).sorted().toList()) {
        String rel = layerDir.relativize(p).toString().replace('\\', '/');
        if (rel.endsWith(".tmp") || rel.contains("/.")) continue;
        writeEntry(zos, layerId + "/" + rel, p);
      }
    }
  }

  private void addPmtilesLayer(
      ZipOutputStream zos,
      String layerId,
      Path layerDir,
      BoundingBox bbox,
      Integer minZoom,
      Integer maxZoom,
      Layer layer)
      throws IOException {
    addFlavorFiles(zos, layer, layerDir);
    List<Path> pmtilesFiles;
    try (Stream<Path> files = Files.list(layerDir)) {
      pmtilesFiles = files.filter(p -> p.getFileName().toString().endsWith(".pmtiles")).toList();
    }

    if (bbox == null) {
      for (Path p : pmtilesFiles) {
        writeEntry(zos, layerId + "/" + p.getFileName().toString(), p);
      }
      String cachedExt = "." + pmtilesManager.cachedTileExtension(layerId);
      try (var paths = Files.walk(layerDir)) {
        paths
            .filter(Files::isRegularFile)
            .filter(p -> p.getFileName().toString().endsWith(cachedExt))
            .forEach(
                p -> {
                  String rel = layerDir.relativize(p).toString().replace('\\', '/');
                  // Only {z}/{x}/{y} tiles: the flavors' glyphs (fonts/) are .pbf too.
                  if (!CACHED_ANY_TILE.matcher(rel).matches()) return;
                  try {
                    writeEntry(zos, layerId + "/" + rel, p);
                  } catch (IOException e) {
                    throw new UncheckedIOException(e);
                  }
                });
      } catch (UncheckedIOException e) {
        throw e.getCause();
      }
    } else {
      int effectiveMax = Math.min(layer.maxZoom(), bbox.getMaxZoom());
      if (maxZoom != null) effectiveMax = Math.min(effectiveMax, maxZoom);
      int start = minZoom != null ? Math.max(0, minZoom) : 0;

      for (Path pmtilesPath : pmtilesFiles) {
        extractAndAddPmtiles(zos, layerId, pmtilesPath, bbox, start, effectiveMax);
      }

      // Individually cached tiles use the archive's own extension, which is .pbf only when the
      // archive holds vector tiles.
      addBboxTilesFromDir(
          zos,
          layerDir,
          layerId + "/",
          "." + pmtilesManager.cachedTileExtension(layerId),
          bbox,
          start,
          effectiveMax);
    }
  }

  private void extractAndAddPmtiles(
      ZipOutputStream zos,
      String layerId,
      Path pmtilesPath,
      BoundingBox bbox,
      int minZoom,
      int maxZoom)
      throws IOException {
    Path tmpDir = Files.createTempDirectory("xyz-pmtiles-export-");
    Path tmpFile = tmpDir.resolve(pmtilesPath.getFileName());
    try {
      String bboxArg =
          String.format(
              Locale.US,
              "%f,%f,%f,%f",
              bbox.getWest(),
              bbox.getSouth(),
              bbox.getEast(),
              bbox.getNorth());
      List<String> cmd = new ArrayList<>();
      cmd.add("pmtiles");
      cmd.add("extract");
      cmd.add(pmtilesPath.toAbsolutePath().toString());
      cmd.add(tmpFile.toAbsolutePath().toString());
      cmd.add("--bbox=" + bboxArg);
      cmd.add("--maxzoom=" + maxZoom);
      if (minZoom > 0) cmd.add("--minzoom=" + minZoom);

      Process proc;
      try {
        proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
      } catch (IOException e) {
        LOGGER.warn(
            "Could not start pmtiles extract for '{}': {}",
            pmtilesPath.getFileName(),
            e.getMessage());
        return;
      }
      String output = new String(proc.getInputStream().readAllBytes());
      int exit;
      try {
        exit = proc.waitFor();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        proc.destroy();
        return;
      }
      if (exit == 0 && Files.exists(tmpFile)) {
        writeEntry(zos, layerId + "/" + pmtilesPath.getFileName().toString(), tmpFile);
      } else {
        LOGGER.warn(
            "pmtiles extract for '{}' failed (exit {}): {}",
            pmtilesPath.getFileName(),
            exit,
            output.trim());
      }
    } finally {
      try {
        Files.deleteIfExists(tmpFile);
      } catch (IOException ignored) {
      }
      try {
        Files.deleteIfExists(tmpDir);
      } catch (IOException ignored) {
      }
    }
  }

  private void addAllRasterTiles(ZipOutputStream zos, String layerId, Path layerDir)
      throws IOException {
    try (var paths = Files.walk(layerDir)) {
      paths
          .filter(Files::isRegularFile)
          .filter(p -> XYZ_TILE_EXTS.contains(fileExtension(p.getFileName().toString())))
          .forEach(
              p -> {
                String rel = layerDir.relativize(p).toString().replace('\\', '/');
                try {
                  writeEntry(zos, layerId + "/" + rel, p);
                } catch (IOException e) {
                  throw new UncheckedIOException(e);
                }
              });
    } catch (UncheckedIOException e) {
      throw e.getCause();
    }
  }

  private static String fileExtension(String fileName) {
    int dot = fileName.lastIndexOf('.');
    return dot < 0 ? "" : fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
  }

  private void addRasterBboxTilesFromDir(
      ZipOutputStream zos, Path tileDir, String entryPrefix, BoundingBox bbox, int startZ, int endZ)
      throws IOException {
    for (int z = startZ; z <= endZ; z++) {
      Path zDir = tileDir.resolve(Integer.toString(z));
      if (!Files.isDirectory(zDir)) continue;
      Point ul = XyzUtil.getTileNumber(bbox.getNorth(), bbox.getWest(), z);
      int xMin = ul.x;
      int xMax = XyzUtil.getTileNumber(bbox.getNorth(), bbox.getEast(), z).x;
      int yMin = ul.y;
      int yMax = XyzUtil.getTileNumber(bbox.getSouth(), bbox.getWest(), z).y;
      List<Path> xDirs;
      try (Stream<Path> s = Files.list(zDir)) {
        xDirs = s.filter(Files::isDirectory).toList();
      }
      for (Path xDir : xDirs) {
        int x;
        try {
          x = Integer.parseInt(xDir.getFileName().toString());
        } catch (NumberFormatException e) {
          continue;
        }
        if (x < xMin || x > xMax) continue;
        List<Path> yFiles;
        try (Stream<Path> s = Files.list(xDir)) {
          yFiles =
              s.filter(Files::isRegularFile)
                  .filter(p -> XYZ_TILE_EXTS.contains(fileExtension(p.getFileName().toString())))
                  .toList();
        }
        for (Path yFile : yFiles) {
          String fname = yFile.getFileName().toString();
          int dot = fname.lastIndexOf('.');
          if (dot <= 0) continue;
          int y;
          try {
            y = Integer.parseInt(fname.substring(0, dot));
          } catch (NumberFormatException e) {
            continue;
          }
          if (y < yMin || y > yMax) continue;
          writeEntry(zos, entryPrefix + z + "/" + x + "/" + fname, yFile);
        }
      }
    }
  }

  private void addBboxTilesFromDir(
      ZipOutputStream zos,
      Path tileDir,
      String entryPrefix,
      String ext,
      BoundingBox bbox,
      int startZ,
      int endZ)
      throws IOException {
    for (int z = startZ; z <= endZ; z++) {
      Path zDir = tileDir.resolve(Integer.toString(z));
      if (!Files.isDirectory(zDir)) continue;
      Point ul = XyzUtil.getTileNumber(bbox.getNorth(), bbox.getWest(), z);
      int xMin = ul.x;
      int xMax = XyzUtil.getTileNumber(bbox.getNorth(), bbox.getEast(), z).x;
      int yMin = ul.y;
      int yMax = XyzUtil.getTileNumber(bbox.getSouth(), bbox.getWest(), z).y;
      List<Path> xDirs;
      try (Stream<Path> s = Files.list(zDir)) {
        xDirs = s.filter(Files::isDirectory).toList();
      }
      for (Path xDir : xDirs) {
        int x;
        try {
          x = Integer.parseInt(xDir.getFileName().toString());
        } catch (NumberFormatException e) {
          continue;
        }
        if (x < xMin || x > xMax) continue;
        List<Path> yFiles;
        try (Stream<Path> s = Files.list(xDir)) {
          yFiles =
              s.filter(Files::isRegularFile)
                  .filter(p -> p.getFileName().toString().endsWith(ext))
                  .toList();
        }
        for (Path yFile : yFiles) {
          String fname = yFile.getFileName().toString();
          int y;
          try {
            y = Integer.parseInt(fname.substring(0, fname.length() - ext.length()));
          } catch (NumberFormatException e) {
            continue;
          }
          if (y < yMin || y > yMax) continue;
          writeEntry(zos, entryPrefix + z + "/" + x + "/" + y + ext, yFile);
        }
      }
    }
  }

  private List<PackageSection> packageSections = List.of();

  /** Non-layer package content (geocoder areas, ...). */
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setPackageSections(List<PackageSection> sections) {
    this.packageSections = List.copyOf(sections);
  }

  private PackageSection sectionFor(String entryName) {
    for (PackageSection section : packageSections) {
      if (entryName.startsWith(section.directory() + "/")) return section;
    }
    return null;
  }

  private static void writeEntry(ZipOutputStream zos, String entryName, Path file)
      throws IOException {
    zos.putNextEntry(new ZipEntry(entryName));
    Files.copy(file, zos);
    zos.closeEntry();
  }

  /**
   * Streams one zip entry to disk with two guardrails against a malicious or oversized archive: the
   * total decompressed bytes across all entries are capped by {@code budget} (decremented in
   * place), and writing stops if free disk space drops below {@code minFreeDiskBytes}. On any abort
   * the partially written target is deleted so a rejected import leaves no half-file behind.
   */
  private long copyEntry(InputStream in, Path target, Path baseDir, long[] budget)
      throws IOException {
    long freeBytes = Files.getFileStore(baseDir).getUsableSpace();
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
   * Ingests a zip in the same shape produced by {@link #streamExport}. For each top-level layer
   * directory: {@code layer.json} is registered with the {@link LayerStore} only if no layer with
   * that id exists; raster tile files ({@code .png}) and pmtiles files ({@code .pmtiles}) overwrite
   * any existing files on disk. Path traversal attempts are rejected.
   */
  public ImportSummary importZip(InputStream in, Authentication auth) throws IOException {
    Path baseDir = Paths.get(configuration.getBaseTileDirectory()).toAbsolutePath().normalize();
    Files.createDirectories(baseDir);

    List<String> added = new ArrayList<>();
    List<String> skipped = new ArrayList<>();
    long tilesWritten = 0L;
    long pmtilesImported = 0L;
    Map<String, Boolean> layerAccess = new HashMap<>();
    long[] budget = {configuration.getMaxImportBytes()};
    // Imports write thousands of files; accumulate per layer and report once at the end rather
    // than touching the inventory per tile. Reported in a finally block because an aborted import
    // (size cap, denied layer) still leaves the files it already wrote on disk.
    Map<String, long[]> written = new HashMap<>();
    Set<String> styleLayersTouched = new HashSet<>();
    Set<String> flavorLayersTouched = new HashSet<>();
    // Per STYLE layer, decided at its first style entry: may this package write the style's own
    // files? Deciding per entry would flip to "no" as soon as the package's manifest lands, and
    // skip the entries after it (style.json sorts after style-manifest.json).
    Map<String, Boolean> styleWritable = new HashMap<>();

    Map<PackageSection, PackageSection.ImportSession> sessions = new LinkedHashMap<>();
    List<String> sectionsImported = new ArrayList<>();
    boolean completed = false;
    try (ZipInputStream zis = new ZipInputStream(in)) {
      ZipEntry entry;
      while ((entry = zis.getNextEntry()) != null) {
        if (entry.isDirectory()) {
          continue;
        }
        String name = entry.getName();
        if (name.startsWith("/") || name.contains("..") || name.contains("\\")) {
          throw new IllegalArgumentException("Illegal entry name: " + name);
        }
        PackageSection section = sectionFor(name);
        if (section != null) {
          sessions
              .computeIfAbsent(section, sec -> sec.beginImport(auth))
              .entry(
                  name.substring(section.directory().length() + 1),
                  target -> copyEntry(zis, target, baseDir, budget));
          continue;
        }

        int slash = name.indexOf('/');
        if (slash <= 0) {
          continue; // ignore stray top-level files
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
        if ("layer.json".equals(tail)) {
          handleLayerJson(zis, layerId, added, skipped);
        } else if (layerStore.getLayers().get(layerId) instanceof StyleLayer
            && styleEntryPath(layerDir, tail) != null) {
          boolean writable =
              styleWritable.computeIfAbsent(
                  layerId, id -> added.contains(id) || styleFiles.manifest(id).isEmpty());
          long bytes = importStyleEntry(zis, layerId, layerDir, tail, writable, budget, baseDir);
          styleLayersTouched.add(layerId);
          if (bytes >= 0) {
            // An archive holds many tiles in one file: bytes only, like PMTILES layers.
            boolean tile = tail.startsWith(StyleFiles.SOURCES + "/") && !tail.endsWith(".pmtiles");
            accumulate(written, layerId, tile ? 1 : 0, bytes);
            if (tile) tilesWritten++;
            if (tail.endsWith(".pmtiles")) pmtilesImported++;
          }
        } else if (layerStore.getLayers().get(layerId) instanceof Layer l
            && l.sourceType() == Layer.SourceType.PMTILES
            && flavorEntryPath(layerDir, tail) != null) {
          Path flavorTarget = flavorEntryPath(layerDir, tail);
          Files.createDirectories(flavorTarget.getParent());
          long previous = TileInventoryStore.sizeOrMissing(flavorTarget);
          long bytes = copyEntry(zis, flavorTarget, baseDir, budget);
          accumulate(written, layerId, 0, bytes - Math.max(previous, 0));
          flavorLayersTouched.add(layerId);
        } else if (TILE_TAIL.matcher(tail).matches() || CACHED_TILE_TAIL.matcher(tail).matches()) {
          Files.createDirectories(target.getParent());
          long previous = TileInventoryStore.sizeOrMissing(target);
          long bytes = copyEntry(zis, target, baseDir, budget);
          accumulate(written, layerId, previous < 0 ? 1 : 0, bytes - Math.max(previous, 0));
          tilesWritten++;
        } else if (tail.endsWith(".pmtiles")) {
          if (!SAFE_PMTILES_NAME.matcher(tail).matches()) {
            LOGGER.warn("Skipping PMTiles entry with unsafe filename: {}", name);
            continue;
          }
          Files.createDirectories(layerDir);
          Path pmtilesTarget = layerDir.resolve(tail).normalize();
          if (!pmtilesTarget.startsWith(layerDir)) {
            LOGGER.warn("Skipping PMTiles entry that escapes layer directory: {}", name);
            continue;
          }
          if (pmtilesTarget.toFile().exists()) {
            LOGGER.warn("Skipping PMTiles entry {} because it already exists", name);
            continue;
          }
          long bytes = copyEntry(zis, pmtilesTarget, baseDir, budget);
          // A pmtiles archive is one file holding many tiles: its bytes count toward the layer's
          // disk usage, but it is not a tile in the count.
          accumulate(written, layerId, 0, bytes);
          pmtilesManager.notifyFileAvailable(pmtilesTarget);
          pmtilesImported++;
        }
      }
      for (PackageSection.ImportSession session : sessions.values()) {
        sectionsImported.addAll(session.finish());
      }
      completed = true;
    } finally {
      if (!completed) {
        sessions.values().forEach(PackageSection.ImportSession::abort);
      }
      written.forEach((id, delta) -> inventory.recordBulk(id, delta[0], delta[1]));
      // A detection marker may have arrived: detect the flavors again.
      flavorLayersTouched.forEach(flavors::forget);
      // Archives and manifests may have arrived: reopen the STYLE layers' PMTiles sources.
      for (String id : styleLayersTouched) {
        if (layerStore.getLayers().get(id) instanceof StyleLayer style) {
          pmtilesManager.openStyleSources(style);
        }
      }
    }

    return new ImportSummary(added, skipped, tilesWritten, pmtilesImported, sectionsImported);
  }

  private static final Pattern STYLE_SOURCE_TILE =
      Pattern.compile("sources/([^/]+)/\\d+/\\d+/\\d+\\.(png|jpg|jpeg|webp|gif|pbf)");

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

  private static void accumulate(
      Map<String, long[]> written, String layerId, long tiles, long bytes) {
    long[] delta = written.computeIfAbsent(layerId, id -> new long[2]);
    delta[0] += tiles;
    delta[1] += bytes;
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
    org.lockard.xyztilecache.config.LayerProperties props;
    try {
      props =
          objectMapper.readValue(
              zis.readAllBytes(), org.lockard.xyztilecache.config.LayerProperties.class);
    } catch (JacksonException e) {
      throw new IOException(e.getMessage(), e);
    }
    if (props.getId() == null || props.getId().isBlank() || !layerId.equals(props.getId())) {
      props.setId(layerId);
      if (props.getName() == null || props.getName().isBlank()) {
        props.setName(layerId);
      }
    }
    Layer layer = props.toLayer();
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
