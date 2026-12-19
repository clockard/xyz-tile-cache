package org.lockard.xyztilecache.export;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.lockard.xyztilecache.XyzUtil;
import org.lockard.xyztilecache.cache.TileFiles;
import org.lockard.xyztilecache.cache.TileLayerResolver;
import org.lockard.xyztilecache.cache.TileStorage;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.BoundingBox;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.model.TileFormat;
import org.lockard.xyztilecache.pmtilessource.PmtilesManager;
import org.lockard.xyztilecache.service.LayerAccessService;
import org.lockard.xyztilecache.store.InstanceRegistry;
import org.lockard.xyztilecache.store.LayerStore;
import org.lockard.xyztilecache.store.TileInventoryStore;
import org.lockard.xyztilecache.style.ProtomapsFlavors;
import org.lockard.xyztilecache.style.StyleAssets;
import org.lockard.xyztilecache.style.StyleFiles;
import org.lockard.xyztilecache.style.StyleManifest;
import org.lockard.xyztilecache.tools.ExternalTool;
import org.lockard.xyztilecache.tools.PmtilesCli;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Writes the zip package format ({@link ZipPackageReader} reads it back): each layer as {@code
 * <layerId>/layer.json} plus its files: cached tiles as {@code <layerId>/<z>/<x>/<y>.<ext>},
 * PMTiles archives as {@code <layerId>/<name>.pmtiles}, a STYLE layer's style, assets and
 * sub-source tiles under their own names. Non-layer content comes from {@link PackageSection}s.
 */
@Service
public class ZipPackageWriter {

  private static final Logger LOGGER = LoggerFactory.getLogger(ZipPackageWriter.class);
  private static final Pattern SAFE_LAYER_ID = LayerStore.SAFE_LAYER_ID;
  private static final Pattern TILE_TAIL =
      Pattern.compile("\\d+/\\d+/\\d+\\.(" + TileFormat.FILE_EXTENSION_PATTERN + ")");
  private static final Pattern SAFE_PMTILES_NAME =
      Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}\\.pmtiles");

  private final XyzConfiguration configuration;
  private final TileStorage storage;
  private final PmtilesManager pmtilesManager;
  private final LayerStore layerStore;
  private final ObjectMapper objectMapper;
  private final LayerAccessService layerAccessService;
  private final TileInventoryStore inventory;
  private final StyleFiles styleFiles;
  private final TileLayerResolver resolver;
  private final StyleAssets styleAssets;
  private final ProtomapsFlavors flavors;
  private final InstanceRegistry instances;

  public ZipPackageWriter(
      XyzConfiguration configuration,
      TileStorage storage,
      PmtilesManager pmtilesManager,
      LayerStore layerStore,
      ObjectMapper objectMapper,
      LayerAccessService layerAccessService,
      TileInventoryStore inventory,
      StyleFiles styleFiles,
      StyleAssets styleAssets,
      ProtomapsFlavors flavors,
      InstanceRegistry instances,
      TileLayerResolver resolver) {
    this.instances = instances;
    this.resolver = resolver;
    this.styleFiles = styleFiles;
    this.styleAssets = styleAssets;
    this.flavors = flavors;
    this.configuration = configuration;
    this.storage = storage;
    this.pmtilesManager = pmtilesManager;
    this.layerStore = layerStore;
    this.objectMapper = objectMapper;
    this.layerAccessService = layerAccessService;
    this.inventory = inventory;
  }

  /**
   * Writes a zip of {@code layers} (with a {@code bbox}, only the tiles in it, PMTiles archives
   * cropped by {@code pmtiles extract}) plus {@code extras}.
   */
  public void write(
      List<Layer> layers,
      BoundingBox bbox,
      Integer minZoom,
      Integer maxZoom,
      List<PackageSection.Export> extras,
      OutputStream out)
      throws IOException {
    try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(out))) {
      for (Layer layer : layers) {
        String layerId = layer.effectiveId();
        Path layerDir = storage.layerDir(layerId).toAbsolutePath().normalize();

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

        if (layer instanceof StyleLayer style) {
          addStyleLayer(zos, style, layerDir, bbox, minZoom, maxZoom);
        } else {
          addTileLayer(zos, layer, layerDir, layerId, bbox, minZoom, maxZoom);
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
    for (Layer tileLayer : resolver.tileLayers(layer)) {
      String dir = tileLayer.tileLayerId().sub();
      Path sourceDir = sourcesDir.resolve(dir);
      if (Files.isDirectory(sourceDir)) {
        String entryDir = layerId + "/" + StyleFiles.SOURCES + "/" + dir;
        addTileLayer(zos, tileLayer, sourceDir, entryDir, bbox, minZoom, maxZoom);
      }
    }
  }

  /**
   * One tile layer's files from {@code dir}, as {@code entryDir/...}: a PMTiles layer's archives
   * (cropped to the bbox) and cached tiles, else its cached tiles; with a bbox, only those in it
   * within the layer's zoom range and the requested one.
   */
  private void addTileLayer(
      ZipOutputStream zos,
      Layer tileLayer,
      Path dir,
      String entryDir,
      BoundingBox bbox,
      Integer minZoom,
      Integer maxZoom)
      throws IOException {
    if (tileLayer.sourceType() == Layer.SourceType.PMTILES) {
      addPmtilesLayer(zos, entryDir, dir, bbox, minZoom, maxZoom, tileLayer);
      return;
    }
    int end = bbox == null ? 0 : Math.min(tileLayer.maxZoom(), bbox.maxZoom());
    if (maxZoom != null) end = Math.min(end, maxZoom);
    int start = Math.max(tileLayer.effectiveMinZoom(), minZoom != null ? Math.max(0, minZoom) : 0);
    addTiles(zos, dir, entryDir + "/", null, bbox, start, end);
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
      styleAssets.completeGlyphs(layerDir, manifest.get());
      for (var e : manifest.get().variants().entrySet()) {
        StyleManifest v = e.getValue();
        if (v.glyphsUrl() != null && !v.glyphsUrl().equals(manifest.get().glyphsUrl())) {
          styleAssets.completeGlyphs(StyleFiles.variantIn(layerDir, e.getKey()), v);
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
      styleAssets.completeGlyphs(layerDir, flavors.manifest());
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
      String entryDir,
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
        writeEntry(zos, entryDir + "/" + p.getFileName().toString(), p);
      }
      addTiles(
          zos,
          layerDir,
          entryDir + "/",
          "." + pmtilesManager.cachedTileExtension(layer.tileLayerId()),
          null,
          0,
          0);
    } else {
      int effectiveMax = Math.min(layer.maxZoom(), bbox.maxZoom());
      if (maxZoom != null) effectiveMax = Math.min(effectiveMax, maxZoom);
      int start = minZoom != null ? Math.max(0, minZoom) : 0;

      for (Path pmtilesPath : pmtilesFiles) {
        extractAndAddPmtiles(zos, entryDir, pmtilesPath, bbox, start, effectiveMax);
      }

      // Individually cached tiles use the archive's own extension, which is .pbf only when the
      // archive holds vector tiles.
      addTiles(
          zos,
          layerDir,
          entryDir + "/",
          "." + pmtilesManager.cachedTileExtension(layer.tileLayerId()),
          bbox,
          start,
          effectiveMax);
    }
  }

  private void extractAndAddPmtiles(
      ZipOutputStream zos,
      String entryDir,
      Path pmtilesPath,
      BoundingBox bbox,
      int minZoom,
      int maxZoom)
      throws IOException {
    // Next to the export itself, not in the system temp dir (often a small tmpfs).
    Path staging = ExportService.stagingDir(configuration, instances);
    Path tmpDir = Files.createTempDirectory(staging, "pmtiles-extract-");
    Path tmpFile = tmpDir.resolve(pmtilesPath.getFileName());
    try {
      ExternalTool.Result result =
          ExternalTool.run(
              PmtilesCli.extract(
                  configuration.getPmtilesCommand(),
                  pmtilesPath.toAbsolutePath().toString(),
                  tmpFile,
                  bbox,
                  minZoom,
                  maxZoom),
              "pmtiles extract",
              p -> {},
              ExternalTool.TAIL_LINES);
      if (result.ok() && Files.exists(tmpFile)) {
        writeEntry(zos, entryDir + "/" + pmtilesPath.getFileName().toString(), tmpFile);
      } else {
        LOGGER.warn(
            "pmtiles extract for '{}' failed (exit {}): {}",
            pmtilesPath.getFileName(),
            result.exit(),
            result.text());
      }
    } catch (ExternalTool.ToolUnavailableException e) {
      LOGGER.warn(
          "Could not start pmtiles extract for '{}': {}",
          pmtilesPath.getFileName(),
          e.getMessage());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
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

  /**
   * Adds the cached tiles under {@code tileDir} as {@code entryPrefix + z/x/y.ext}: all of them, or
   * with a {@code bbox} those in it at zooms {@code startZ}..{@code endZ}.
   *
   * @param ext only tiles with this extension (e.g. {@code .pbf}); null for any tile format
   */
  private void addTiles(
      ZipOutputStream zos,
      Path tileDir,
      String entryPrefix,
      String ext,
      BoundingBox bbox,
      int startZ,
      int endZ)
      throws IOException {
    Map<Integer, XyzUtil.TileRange> ranges = new HashMap<>();
    TileFiles.walk(
        tileDir,
        f -> {
          if (ext != null && !f.path().getFileName().toString().endsWith(ext)) return true;
          if (bbox != null) {
            if (f.z() < startZ || f.z() > endZ) return true;
            XyzUtil.TileRange r =
                ranges.computeIfAbsent(f.z(), z -> XyzUtil.calculateTileRange(bbox, z));
            if (f.x() < r.xMin() || f.x() > r.xMax() || f.y() < r.yMin() || f.y() > r.yMax()) {
              return true;
            }
          }
          String rel = tileDir.relativize(f.path()).toString().replace('\\', '/');
          writeEntry(zos, entryPrefix + rel, f.path());
          return true;
        });
  }

  private static void writeEntry(ZipOutputStream zos, String entryName, Path file)
      throws IOException {
    zos.putNextEntry(new ZipEntry(entryName));
    Files.copy(file, zos);
    zos.closeEntry();
  }
}
