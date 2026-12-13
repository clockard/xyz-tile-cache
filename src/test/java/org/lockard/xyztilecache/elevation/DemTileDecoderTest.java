package org.lockard.xyztilecache.elevation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.data.Offset.offset;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.zip.GZIPOutputStream;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

class DemTileDecoderTest {

  @Test
  void decodesPngGrid() throws IOException {
    byte[] png = DemTestTiles.png(4, DemEncoding.TERRARIUM, (c, r) -> c * 10 + r);
    DemGrid grid = DemTileDecoder.decode(png, DemEncoding.TERRARIUM);
    assertThat(grid.size()).isEqualTo(4);
    assertThat((double) grid.at(3, 2)).isCloseTo(32.0, offset(0.01));
    // Clamped outside the grid.
    assertThat((double) grid.at(9, -1)).isCloseTo(30.0, offset(0.01));
  }

  @Test
  void decodesGzippedTiles() throws IOException {
    byte[] png = DemTestTiles.flat(2, DemEncoding.MAPBOX, 100);
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    try (GZIPOutputStream gz = new GZIPOutputStream(bos)) {
      gz.write(png);
    }
    DemGrid grid = DemTileDecoder.decode(bos.toByteArray(), DemEncoding.MAPBOX);
    assertThat((double) grid.at(0, 0)).isCloseTo(100.0, offset(0.05));
  }

  @Test
  void rejectsJpegAndGarbage() throws IOException {
    BufferedImage img = new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB);
    ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
    ImageIO.write(img, "jpg", jpeg);
    assertThatThrownBy(() -> DemTileDecoder.decode(jpeg.toByteArray(), DemEncoding.TERRARIUM))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("JPEG");
    assertThatThrownBy(() -> DemTileDecoder.decode(new byte[] {1, 2, 3}, DemEncoding.TERRARIUM))
        .isInstanceOf(IOException.class);
  }

  @Test
  void rejectsNonSquareTiles() throws IOException {
    BufferedImage img = new BufferedImage(2, 3, BufferedImage.TYPE_INT_RGB);
    ByteArrayOutputStream png = new ByteArrayOutputStream();
    ImageIO.write(img, "png", png);
    assertThatThrownBy(() -> DemTileDecoder.decode(png.toByteArray(), DemEncoding.TERRARIUM))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("square");
  }

  @Test
  void gridRejectsWrongLength() {
    assertThatThrownBy(() -> new DemGrid(2, new float[3]))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
