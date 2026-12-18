package org.lockard.xyztilecache.model;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class TileFormatTest {

  @Test
  void extensionsAndMimeTypes() {
    assertThat(TileFormat.fromExtension("JPEG")).contains(TileFormat.JPEG);
    assertThat(TileFormat.fromExtension("mvt")).contains(TileFormat.MVT);
    assertThat(TileFormat.fromExtension("tif")).isEmpty();
    assertThat(TileFormat.fromMimeType("image/jpeg").extension()).isEqualTo("jpg");
    assertThat(TileFormat.fromMimeType("image/png; mode=8bit")).isEqualTo(TileFormat.PNG);
    assertThat(TileFormat.MVT.capabilitiesType()).isEqualTo("application/vnd.mapbox-vector-tile");
  }

  @Test
  void urlTemplatesImplyAnExtension() {
    assertThat(TileFormat.extensionOfUrl("https://h/{z}/{x}/{y}.jpeg?key=1")).isEqualTo("jpg");
    assertThat(TileFormat.extensionOfUrl("https://h/{z}/{x}/{y}.mvt")).isEqualTo("pbf");
    assertThat(TileFormat.extensionOfUrl("https://h/{z}/{x}/{y}")).isEqualTo("png");
    assertThat(TileFormat.extensionOfUrl(null)).isEqualTo("png");
  }

  @Test
  void sniffsImagesAndGzip() {
    assertThat(TileFormat.sniffImage(new byte[] {(byte) 0xff, (byte) 0xd8, (byte) 0xff}))
        .contains(TileFormat.JPEG);
    assertThat(TileFormat.sniffImage("GIF89a".getBytes())).contains(TileFormat.GIF);
    assertThat(TileFormat.sniffImage("RIFF....WEBP".getBytes())).contains(TileFormat.WEBP);
    assertThat(TileFormat.sniffImage(new byte[] {(byte) 0x89, 'P', 'N', 'G'}))
        .contains(TileFormat.PNG);
    assertThat(TileFormat.sniffImage(new byte[] {1, 2, 3})).isEmpty();
    assertThat(TileFormat.isGzip(new byte[] {0x1f, (byte) 0x8b, 8})).isTrue();
    assertThat(TileFormat.isGzip(new byte[] {0x1f})).isFalse();
  }

  @Test
  void jpegTilesCountAsCachedFiles() {
    assertThat(TileFormat.FILE_EXTENSIONS).contains("jpeg", "jpg", "pbf");
  }
}
