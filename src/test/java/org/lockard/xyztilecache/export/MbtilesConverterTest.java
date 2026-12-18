package org.lockard.xyztilecache.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.pmtiles.PmtilesReader;
import org.lockard.xyztilecache.pmtiles.PmtilesTileType;

class MbtilesConverterTest {

  @TempDir Path dir;

  private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 1, 2, 3};

  @Test
  void convertsTilesFlippingTmsRowsAndKeepsMetadata() throws Exception {
    Path mbtiles = dir.resolve("in.mbtiles");
    try (MbtilesWriter w = new MbtilesWriter(mbtiles)) {
      w.addTile(1, 0, 0, PNG);
      w.addTile(2, 3, 1, PNG);
      w.finish(Map.of("format", "png", "name", "Test", "bounds", "-10,-10,10,10"));
    }
    Path out = dir.resolve("out.pmtiles");
    new MbtilesConverter().convert(mbtiles, out);

    try (PmtilesReader r = new PmtilesReader(out)) {
      assertThat(r.tileType()).isEqualTo(PmtilesTileType.PNG);
      assertThat(r.getHeader().maxZoom()).isEqualTo(2);
      assertThat(r.getTile(1, 0, 0)).isPresent();
      assertThat(r.getTile(2, 3, 1)).isPresent();
      assertThat(new String(r.metadata())).contains("\"name\":\"Test\"");
    }
  }

  @Test
  void aDatabaseWithoutTilesIsRejected() throws Exception {
    Path notMbtiles = dir.resolve("other.db");
    try (var c = java.sql.DriverManager.getConnection("jdbc:sqlite:" + notMbtiles)) {
      c.createStatement().execute("CREATE TABLE other (x INTEGER)");
    }
    assertThatThrownBy(() -> new MbtilesConverter().convert(notMbtiles, dir.resolve("o.pmtiles")))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("no such table");
    assertThat(Files.exists(dir.resolve("o.pmtiles"))).isFalse();
  }
}
