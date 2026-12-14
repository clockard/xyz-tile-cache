package org.lockard.xyztilecache.export;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

/**
 * Writes an MBTiles 1.3 file: {@code metadata} and {@code tiles} tables, rows in TMS order (y
 * flipped). Inserts are batched in one transaction; a second tile for one position replaces the
 * first.
 */
final class MbtilesWriter implements Closeable {

  private static final int BATCH = 500;

  private final Connection connection;
  private final PreparedStatement insert;
  private int batched;
  private long count;

  MbtilesWriter(Path output) throws IOException {
    try {
      Files.deleteIfExists(output);
      connection = DriverManager.getConnection("jdbc:sqlite:" + output.toAbsolutePath());
      try (Statement s = connection.createStatement()) {
        s.execute("PRAGMA journal_mode=OFF");
        s.execute("PRAGMA synchronous=OFF");
        s.execute("CREATE TABLE metadata (name TEXT, value TEXT)");
        s.execute(
            "CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER,"
                + " tile_data BLOB)");
        s.execute("CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row)");
      }
      connection.setAutoCommit(false);
      insert =
          connection.prepareStatement(
              "INSERT OR IGNORE INTO tiles (zoom_level, tile_column, tile_row, tile_data)"
                  + " VALUES (?, ?, ?, ?)");
    } catch (SQLException e) {
      throw new IOException("Could not create MBTiles file " + output + ": " + e.getMessage(), e);
    }
  }

  /** Adds a tile at XYZ position {@code z/x/y}; stored with the TMS row. */
  void addTile(int z, int x, int y, byte[] data) throws IOException {
    try {
      insert.setInt(1, z);
      insert.setInt(2, x);
      insert.setInt(3, (1 << z) - 1 - y);
      insert.setBytes(4, data);
      insert.addBatch();
      count++;
      if (++batched >= BATCH) {
        insert.executeBatch();
        batched = 0;
      }
    } catch (SQLException e) {
      throw new IOException("Could not write MBTiles tile: " + e.getMessage(), e);
    }
  }

  long tileCount() {
    return count;
  }

  /** Writes the metadata rows and commits. */
  void finish(Map<String, String> metadata) throws IOException {
    try {
      if (batched > 0) {
        insert.executeBatch();
        batched = 0;
      }
      try (PreparedStatement m =
          connection.prepareStatement("INSERT INTO metadata (name, value) VALUES (?, ?)")) {
        for (var e : metadata.entrySet()) {
          if (e.getValue() == null) continue;
          m.setString(1, e.getKey());
          m.setString(2, e.getValue());
          m.addBatch();
        }
        m.executeBatch();
      }
      connection.commit();
    } catch (SQLException e) {
      throw new IOException("Could not finish MBTiles file: " + e.getMessage(), e);
    }
  }

  @Override
  public void close() throws IOException {
    try {
      insert.close();
      connection.close();
    } catch (SQLException e) {
      throw new IOException(e.getMessage(), e);
    }
  }
}
