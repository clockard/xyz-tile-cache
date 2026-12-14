package org.lockard.xyztilecache.pmtiles;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.model.TileResult;

class PmtilesWriterTest {

  @TempDir Path dir;

  private static final double[] WORLD = {-180, -85, 180, 85};

  @Test
  void zxyInvertsTileId() {
    for (int z = 0; z <= 12; z += 3) {
      int n = 1 << z;
      for (int x = 0; x < n; x += Math.max(1, n / 7)) {
        for (int y = 0; y < n; y += Math.max(1, n / 5)) {
          assertThat(PmtilesReader.zxy(PmtilesReader.tileId(z, x, y))).containsExactly(z, x, y);
        }
      }
    }
  }

  @Test
  void roundTripsTilesWithDedupAndRunLengths() throws Exception {
    Path out = dir.resolve("small.pmtiles");
    byte[] ocean = "ocean".getBytes(StandardCharsets.UTF_8);
    try (PmtilesWriter w = new PmtilesWriter(out, PmtilesTileType.PNG, 1)) {
      // Out of order, a repeated position (first wins) and shared content.
      w.addTile(2, 3, 1, "c".getBytes(StandardCharsets.UTF_8));
      w.addTile(0, 0, 0, "root".getBytes(StandardCharsets.UTF_8));
      for (int x = 0; x < 2; x++) {
        for (int y = 0; y < 2; y++) {
          w.addTile(1, x, y, ocean);
        }
      }
      w.addTile(2, 3, 1, "ignored".getBytes(StandardCharsets.UTF_8));
      w.finish("{\"name\":\"t\"}".getBytes(StandardCharsets.UTF_8), WORLD);
    }

    try (PmtilesReader r = new PmtilesReader(out)) {
      PmtilesHeader h = r.getHeader();
      assertThat(h.clustered()).isTrue();
      assertThat(h.minZoom()).isZero();
      assertThat(h.maxZoom()).isEqualTo(2);
      assertThat(r.tileType()).isEqualTo(PmtilesTileType.PNG);
      assertThat(text(r.getTile(0, 0, 0))).isEqualTo("root");
      assertThat(text(r.getTile(1, 1, 0))).isEqualTo("ocean");
      assertThat(text(r.getTile(2, 3, 1))).isEqualTo("c");
      assertThat(r.getTile(2, 0, 0)).isEmpty();
      assertThat(new String(r.metadata(), StandardCharsets.UTF_8)).contains("\"name\":\"t\"");
      // 6 positions, the four ocean tiles stored once: 3 distinct contents.
      ByteBuffer raw =
          ByteBuffer.wrap(Files.readAllBytes(out)).order(java.nio.ByteOrder.LITTLE_ENDIAN);
      assertThat(raw.getLong(72)).isEqualTo(6); // addressed tiles
      assertThat(raw.getLong(88)).isEqualTo(3); // tile contents
      List<String> seen = new ArrayList<>();
      r.forEachTile((z, x, y) -> z == 1, (z, x, y, d) -> seen.add(z + "/" + x + "/" + y));
      assertThat(seen).hasSize(4);
    }
  }

  @Test
  void largeArchivesGetLeafDirectories() throws Exception {
    Path out = dir.resolve("large.pmtiles");
    int z = 8;
    java.util.Random random = new java.util.Random(42);
    try (PmtilesWriter w = new PmtilesWriter(out, PmtilesTileType.MVT, 2)) {
      for (int x = 0; x < 256; x++) {
        for (int y = 0; y < 256; y++) {
          // Irregular lengths, so the directory does not gzip down to a 16 KiB root.
          String pad = "#".repeat(random.nextInt(300));
          w.addTile(z, x, y, ("t" + x + "," + y + pad).getBytes(StandardCharsets.UTF_8));
        }
      }
      w.finish("{}".getBytes(StandardCharsets.UTF_8), WORLD);
    }
    try (PmtilesReader r = new PmtilesReader(out)) {
      assertThat(r.getHeader().leafDirsLength()).isPositive();
      assertThat(r.getHeader().tileCompression()).isEqualTo(2);
      assertThat(text(r.getTile(z, 200, 17))).startsWith("t200,17");
      assertThat(text(r.getTile(z, 0, 255))).startsWith("t0,255");
      int[] count = {0};
      r.forEachTile((zz, x, y) -> true, (zz, x, y, d) -> count[0]++);
      assertThat(count[0]).isEqualTo(65536);
    }
  }

  private static String text(java.util.Optional<TileResult> tile) {
    return new String(tile.orElseThrow().data(), StandardCharsets.UTF_8);
  }
}
