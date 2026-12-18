package org.lockard.xyztilecache.geotiff;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.data.Offset.offset;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.elevation.DemEncoding;
import org.lockard.xyztilecache.elevation.DemGrid;
import org.lockard.xyztilecache.elevation.DemTileDecoder;

class DemRasterCutterTest {

  @TempDir Path dir;

  @Test
  void cutsTilesAndSkipsEmptyOnes() throws IOException {
    int size = 4;
    int width = size * 2;
    int height = size;
    ByteBuffer buf = ByteBuffer.allocate(width * height * 4).order(ByteOrder.BIG_ENDIAN);
    for (int r = 0; r < height; r++) {
      for (int c = 0; c < width; c++) {
        // Left tile all NoData; right tile a ramp with one NaN pixel.
        float v = c < size ? DemRasterCutter.NODATA : 100 + c + r * 10;
        if (c == width - 1 && r == 0) v = Float.NaN;
        buf.putFloat(v);
      }
    }
    Path raster = Files.write(dir.resolve("r.bil"), buf.array());

    DemRasterCutter.LevelResult res =
        DemRasterCutter.cut(
            raster,
            width,
            height,
            ByteOrder.BIG_ENDIAN,
            size,
            5,
            10,
            20,
            dir.resolve("out"),
            DemEncoding.TERRARIUM);

    assertThat(res.tiles()).isEqualTo(1);
    assertThat(dir.resolve("out/5/10/20.png")).doesNotExist();
    Path tile = dir.resolve("out/5/11/20.png");
    assertThat(res.bytes()).isEqualTo(Files.size(tile));
    DemGrid grid = DemTileDecoder.decode(Files.readAllBytes(tile), DemEncoding.TERRARIUM);
    assertThat((double) grid.at(1, 2)).isCloseTo(100 + 5 + 20, offset(0.01));
    assertThat(grid.at(3, 0)).isNaN();
  }

  @Test
  void rejectsMisalignedOrShortRasters() throws IOException {
    Path raster = Files.write(dir.resolve("s.bil"), new byte[16]);
    assertThatThrownBy(
            () ->
                DemRasterCutter.cut(
                    raster, 3, 4, ByteOrder.LITTLE_ENDIAN, 4, 0, 0, 0, dir, DemEncoding.MAPBOX))
        .hasMessageContaining("whole number");
    assertThatThrownBy(
            () ->
                DemRasterCutter.cut(
                    raster, 4, 4, ByteOrder.LITTLE_ENDIAN, 4, 0, 0, 0, dir, DemEncoding.MAPBOX))
        .hasMessageContaining("shorter");
  }

  @Test
  void readsEnviByteOrder() throws IOException {
    Path big = Files.writeString(dir.resolve("b.hdr"), "ENVI\nbyte order = 1\n");
    Path little = Files.writeString(dir.resolve("l.hdr"), "ENVI\nByte Order = 0\n");
    Path none = Files.writeString(dir.resolve("n.hdr"), "ENVI\n");
    assertThat(DemRasterCutter.enviByteOrder(big)).isEqualTo(ByteOrder.BIG_ENDIAN);
    assertThat(DemRasterCutter.enviByteOrder(little)).isEqualTo(ByteOrder.LITTLE_ENDIAN);
    assertThat(DemRasterCutter.enviByteOrder(none)).isEqualTo(ByteOrder.nativeOrder());
  }
}
