package org.lockard.xyztilecache.export;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;
import org.lockard.xyztilecache.XyzUtil;
import org.lockard.xyztilecache.cache.TileFiles;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.BoundingBox;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.model.XyzLayer;
import org.lockard.xyztilecache.pmtiles.PmtilesReader;
import org.lockard.xyztilecache.pmtiles.PmtilesTileType;
import org.lockard.xyztilecache.pmtiles.PmtilesWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Writes one layer's tiles — its cached {@code z/x/y} tiles, and for a PMTILES layer the tiles of
 * its archives — into a single MBTiles or PMTiles file that QGIS, QField, ATAK, OsmAnd or a mobile
 * SDK can open directly. Vector tiles (MVT) are stored gzipped, as both formats expect.
 */
@Service
public class TileArchiveExporter {

  private static final Logger LOGGER = LoggerFactory.getLogger(TileArchiveExporter.class);
  private static final double[] WORLD = {-180, -85.0511287798066, 180, 85.0511287798066};

  /** Package formats of {@code POST /export}. */
  public enum Format {
    ZIP("zip"),
    MBTILES("mbtiles"),
    PMTILES("pmtiles");

    private final String extension;

    Format(String extension) {
      this.extension = extension;
    }

    public String extension() {
      return extension;
    }

    /** Null or blank means ZIP. */
    public static Format parse(String value) {
      if (value == null || value.isBlank()) return ZIP;
      try {
        return valueOf(value.trim().toUpperCase(Locale.ROOT));
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException("format must be zip, mbtiles or pmtiles");
      }
    }
  }

  private final XyzConfiguration configuration;
  private final JsonMapper mapper = JsonMapper.builder().build();

  public TileArchiveExporter(XyzConfiguration configuration) {
    this.configuration = configuration;
  }

  /**
   * Fails for layers whose tiles cannot go into one archive: STYLE layers are drawn on demand from
   * several sources (export them as a zip).
   */
  public static void requireExportable(Layer layer, Format format) {
    if (format != Format.ZIP && layer instanceof StyleLayer) {
      throw new IllegalArgumentException(
          "Layer "
              + layer.effectiveId()
              + " is a STYLE layer, drawn on demand from several sources: export it as a zip.");
    }
  }

  /** Writes {@code layer}'s tiles within the bbox and zoom range to {@code out}. */
  public long write(
      Layer layer, BoundingBox bbox, Integer minZoom, Integer maxZoom, Format format, Path out)
      throws IOException {
    requireExportable(layer, format);
    int start = minZoom != null ? Math.max(0, minZoom) : 0;
    int end = layer.maxZoom();
    if (bbox != null) end = Math.min(end, bbox.getMaxZoom());
    if (maxZoom != null) end = Math.min(end, maxZoom);
    int lastZoom = end;
    Map<Integer, XyzUtil.TileRange> ranges = new java.util.HashMap<>();
    PmtilesReader.TileFilter filter =
        (z, x, y) -> {
          if (z < start || z > lastZoom) return false;
          if (bbox == null) return true;
          XyzUtil.TileRange r = ranges.computeIfAbsent(z, k -> XyzUtil.calculateTileRange(bbox, k));
          return x >= r.xMin() && x <= r.xMax() && y >= r.yMin() && y <= r.yMax();
        };

    Path layerDir = Paths.get(configuration.getBaseTileDirectory()).resolve(layer.effectiveId());
    List<Path> archives = archives(layer, layerDir);
    Sink sink = new Sink(format, out);
    try {
      // Archives first: when a position is in both, the archive's tile wins (first one kept).
      for (Path archive : archives) {
        try (PmtilesReader reader = new PmtilesReader(archive)) {
          PmtilesTileType type = reader.tileType();
          boolean gzipped = reader.getHeader().tileCompression() == 2;
          sink.metadataFrom(reader);
          reader.forEachTile(filter, (z, x, y, data) -> sink.add(z, x, y, data, type, gzipped));
        }
      }
      TileFiles.walk(
          layerDir,
          f -> {
            if (!filter.accept(f.z(), f.x(), f.y())) return true;
            byte[] data = Files.readAllBytes(f.path());
            sink.add(f.z(), f.x(), f.y(), data, sniff(layer, data), isGzip(data));
            return true;
          });
      sink.finish(layer, bbox);
      LOGGER.info(
          "Exported {} tile(s) of layer {} as {}.", sink.count, layer.effectiveId(), format);
      return sink.count;
    } finally {
      sink.close();
    }
  }

  private static List<Path> archives(Layer layer, Path layerDir) throws IOException {
    if (layer.sourceType() != Layer.SourceType.PMTILES || !Files.isDirectory(layerDir)) {
      return List.of();
    }
    try (Stream<Path> files = Files.list(layerDir)) {
      return files.filter(p -> p.getFileName().toString().endsWith(".pmtiles")).sorted().toList();
    }
  }

  /** What a cached tile is, from its bytes (the file extension can be a png fallback). */
  static PmtilesTileType sniff(Layer layer, byte[] data) {
    if (isGzip(data) || layer.isVectorTiles()) return PmtilesTileType.MVT;
    if (data.length >= 3
        && (data[0] & 0xff) == 0xff
        && (data[1] & 0xff) == 0xd8
        && (data[2] & 0xff) == 0xff) {
      return PmtilesTileType.JPEG;
    }
    if (data.length >= 12 && data[0] == 'R' && data[1] == 'I' && data[8] == 'W' && data[9] == 'E') {
      return PmtilesTileType.WEBP;
    }
    if (data.length >= 4 && (data[0] & 0xff) == 0x89 && data[1] == 'P' && data[2] == 'N') {
      return PmtilesTileType.PNG;
    }
    if (layer instanceof XyzLayer xyz && "pbf".equals(xyz.tileFileExtension())) {
      return PmtilesTileType.MVT;
    }
    return PmtilesTileType.UNKNOWN;
  }

  static boolean isGzip(byte[] data) {
    return data.length >= 2 && (data[0] & 0xff) == 0x1f && (data[1] & 0xff) == 0x8b;
  }

  private static byte[] gzip(byte[] raw) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (GZIPOutputStream gz = new GZIPOutputStream(bytes)) {
      gz.write(raw);
    }
    return bytes.toByteArray();
  }

  /** Opens the writer at the first tile, once the tile type is known. */
  private final class Sink {
    private final Format format;
    private final Path out;
    private PmtilesTileType type;
    private PmtilesWriter pmtiles;
    private MbtilesWriter mbtiles;
    private long count;
    private int minZoom = Integer.MAX_VALUE;
    private int maxZoom = Integer.MIN_VALUE;
    private JsonNode vectorLayers;

    Sink(Format format, Path out) {
      this.format = format;
      this.out = out;
    }

    void metadataFrom(PmtilesReader reader) {
      if (vectorLayers != null) return;
      try {
        byte[] json = reader.metadata();
        if (json.length > 0) {
          JsonNode node = mapper.readTree(json).get("vector_layers");
          if (node != null && node.isArray()) vectorLayers = node;
        }
      } catch (IOException | RuntimeException e) {
        LOGGER.debug("No metadata in {}", reader.getLocalFile());
      }
    }

    void add(int z, int x, int y, byte[] data, PmtilesTileType tileType, boolean gzipped)
        throws IOException {
      if (type == null) {
        type = tileType;
        open();
      } else if (tileType != type && tileType != PmtilesTileType.UNKNOWN) {
        LOGGER.debug("Skipping {} tile {}/{}/{} in a {} export.", tileType, z, x, y, type);
        return;
      }
      byte[] bytes = data;
      if (type == PmtilesTileType.MVT && !gzipped) {
        bytes = gzip(data);
      }
      if (pmtiles != null) pmtiles.addTile(z, x, y, bytes);
      else mbtiles.addTile(z, x, y, bytes);
      count++;
      minZoom = Math.min(minZoom, z);
      maxZoom = Math.max(maxZoom, z);
    }

    private void open() throws IOException {
      if (format == Format.PMTILES) {
        pmtiles = new PmtilesWriter(out, type, type == PmtilesTileType.MVT ? 2 : 1);
      } else {
        mbtiles = new MbtilesWriter(out);
      }
    }

    void finish(Layer layer, BoundingBox bbox) throws IOException {
      if (type == null) {
        // Nothing cached in the area: still write a valid, empty file.
        type = layer.isVectorTiles() ? PmtilesTileType.MVT : PmtilesTileType.PNG;
        open();
      }
      double[] bounds =
          bbox == null
              ? WORLD
              : new double[] {bbox.getWest(), bbox.getSouth(), bbox.getEast(), bbox.getNorth()};
      int minZ = count == 0 ? 0 : minZoom;
      int maxZ = count == 0 ? 0 : maxZoom;
      String name = layer.name() != null ? layer.name() : layer.effectiveId();
      String formatName = type == PmtilesTileType.MVT ? "pbf" : type.extension();
      if (pmtiles != null) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("name", name);
        meta.put("description", "Exported from xyz-tile-cache layer " + layer.effectiveId());
        if (layer.attribution() != null) meta.put("attribution", layer.attribution());
        meta.put("type", "baselayer");
        meta.put("format", formatName);
        if (layer.demEncodingName() != null) meta.put("encoding", layer.demEncodingName());
        if (type == PmtilesTileType.MVT) meta.put("vector_layers", vectorLayers(layer));
        pmtiles.finish(mapper.writeValueAsBytes(meta), bounds);
      } else {
        Map<String, String> meta = new LinkedHashMap<>();
        meta.put("name", name);
        meta.put("description", "Exported from xyz-tile-cache layer " + layer.effectiveId());
        meta.put("attribution", layer.attribution());
        meta.put("type", "baselayer");
        meta.put("version", "1");
        meta.put("format", formatName);
        meta.put(
            "bounds",
            String.format(
                Locale.US, "%.6f,%.6f,%.6f,%.6f", bounds[0], bounds[1], bounds[2], bounds[3]));
        meta.put(
            "center",
            String.format(
                Locale.US,
                "%.6f,%.6f,%d",
                (bounds[0] + bounds[2]) / 2,
                (bounds[1] + bounds[3]) / 2,
                minZ));
        meta.put("minzoom", String.valueOf(minZ));
        meta.put("maxzoom", String.valueOf(maxZ));
        if (layer.demEncodingName() != null) meta.put("encoding", layer.demEncodingName());
        if (type == PmtilesTileType.MVT) {
          meta.put("json", mapper.writeValueAsString(Map.of("vector_layers", vectorLayers(layer))));
        }
        mbtiles.finish(meta);
      }
    }

    private Object vectorLayers(Layer layer) {
      if (vectorLayers != null) return vectorLayers;
      if (layer instanceof XyzLayer xyz
          && xyz.sourceInfo() != null
          && xyz.sourceInfo().vectorLayers() != null) {
        return xyz.sourceInfo().vectorLayers();
      }
      return new ArrayList<>();
    }

    void close() throws IOException {
      if (pmtiles != null) pmtiles.close();
      if (mbtiles != null) mbtiles.close();
    }
  }
}
