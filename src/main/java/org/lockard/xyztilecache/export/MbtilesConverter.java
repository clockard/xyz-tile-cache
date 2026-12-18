package org.lockard.xyztilecache.export;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.lockard.xyztilecache.model.TileFormat;
import org.lockard.xyztilecache.pmtiles.PmtilesHeader;
import org.lockard.xyztilecache.pmtiles.PmtilesTileType;
import org.lockard.xyztilecache.pmtiles.PmtilesWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Converts an MBTiles database into a PMTiles archive, in-process: tiles are read with SQLite (rows
 * in TMS order, flipped back to XYZ) and written with {@link PmtilesWriter}. The tile type comes
 * from the {@code format} metadata, else from the first tile's bytes; the archive metadata carries
 * the MBTiles metadata (with its {@code json} field merged in, e.g. {@code vector_layers}).
 */
@Component
public class MbtilesConverter {

  private static final Logger LOGGER = LoggerFactory.getLogger(MbtilesConverter.class);
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final double[] WORLD = {-180, -85.0511287798066, 180, 85.0511287798066};

  /**
   * Converts {@code mbtiles} into a PMTiles archive at {@code output}.
   *
   * @throws IOException if the file is not a readable MBTiles database
   */
  public void convert(Path mbtiles, Path output) throws IOException {
    LOGGER.info("Converting MBTiles to PMTiles: {} -> {}", mbtiles.getFileName(), output);
    try (Connection db =
        DriverManager.getConnection("jdbc:sqlite:file:" + mbtiles.toAbsolutePath() + "?mode=ro")) {
      Map<String, String> metadata = metadata(db);
      byte[] first = firstTile(db);
      PmtilesTileType type = tileType(metadata.get("format"), first);
      boolean gzipped = first != null && TileFormat.isGzip(first);
      try (PmtilesWriter writer =
              new PmtilesWriter(
                  output,
                  type,
                  gzipped ? PmtilesHeader.COMPRESSION_GZIP : PmtilesHeader.COMPRESSION_NONE);
          Statement s = db.createStatement();
          ResultSet rows =
              s.executeQuery("SELECT zoom_level, tile_column, tile_row, tile_data FROM tiles")) {
        while (rows.next()) {
          int z = rows.getInt(1);
          int x = rows.getInt(2);
          int y = (1 << z) - 1 - rows.getInt(3);
          writer.addTile(z, x, y, rows.getBytes(4));
        }
        writer.finish(JSON.writeValueAsBytes(archiveMetadata(metadata)), bounds(metadata));
      }
    } catch (SQLException e) {
      throw new IOException(e.getMessage(), e);
    }
  }

  private static Map<String, String> metadata(Connection db) throws SQLException {
    Map<String, String> out = new LinkedHashMap<>();
    try (Statement s = db.createStatement();
        ResultSet rows = s.executeQuery("SELECT name, value FROM metadata")) {
      while (rows.next()) {
        out.put(rows.getString(1), rows.getString(2));
      }
    }
    return out;
  }

  private static byte[] firstTile(Connection db) throws SQLException {
    try (Statement s = db.createStatement();
        ResultSet rows = s.executeQuery("SELECT tile_data FROM tiles LIMIT 1")) {
      return rows.next() ? rows.getBytes(1) : null;
    }
  }

  static PmtilesTileType tileType(String format, byte[] sample) {
    String f = format == null ? "" : format.toLowerCase(Locale.ROOT).trim();
    switch (f) {
      case "pbf", "mvt" -> {
        return PmtilesTileType.MVT;
      }
      case "png" -> {
        return PmtilesTileType.PNG;
      }
      case "jpg", "jpeg" -> {
        return PmtilesTileType.JPEG;
      }
      case "webp" -> {
        return PmtilesTileType.WEBP;
      }
      default -> {}
    }
    if (sample == null) return PmtilesTileType.UNKNOWN;
    if (TileFormat.isGzip(sample)) return PmtilesTileType.MVT;
    return TileFormat.sniffImage(sample)
        .map(
            t ->
                switch (t) {
                  case PNG -> PmtilesTileType.PNG;
                  case JPEG -> PmtilesTileType.JPEG;
                  case WEBP -> PmtilesTileType.WEBP;
                  default -> PmtilesTileType.UNKNOWN;
                })
        .orElse(PmtilesTileType.UNKNOWN);
  }

  private static ObjectNode archiveMetadata(Map<String, String> metadata) {
    ObjectNode out = JSON.createObjectNode();
    metadata.forEach(
        (k, v) -> {
          if (!k.equals("json") && v != null) out.put(k, v);
        });
    String json = metadata.get("json");
    if (json != null) {
      try {
        JsonNode extra = JSON.readTree(json);
        if (extra instanceof ObjectNode obj) out.setAll(obj);
      } catch (RuntimeException e) {
        LOGGER.debug("Ignoring unreadable MBTiles json metadata: {}", e.getMessage());
      }
    }
    return out;
  }

  private static double[] bounds(Map<String, String> metadata) {
    String b = metadata.get("bounds");
    if (b == null) return WORLD;
    String[] parts = b.split(",");
    if (parts.length != 4) return WORLD;
    try {
      double[] out = new double[4];
      for (int i = 0; i < 4; i++) out[i] = Double.parseDouble(parts[i].trim());
      return out;
    } catch (NumberFormatException e) {
      return WORLD;
    }
  }
}
