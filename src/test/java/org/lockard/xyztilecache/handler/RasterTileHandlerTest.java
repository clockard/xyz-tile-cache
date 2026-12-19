package org.lockard.xyztilecache.handler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.benmanes.caffeine.cache.LoadingCache;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;
import org.lockard.xyztilecache.TestLayers;
import org.lockard.xyztilecache.cache.CachedTile;
import org.lockard.xyztilecache.cache.TileNotFoundException;
import org.lockard.xyztilecache.cache.TileSourceException;
import org.lockard.xyztilecache.model.Tile;
import org.lockard.xyztilecache.model.TileFileLayer;
import org.lockard.xyztilecache.model.TileLayerId;
import org.lockard.xyztilecache.model.TileResult;

class RasterTileHandlerTest {

  // ── toResult ──────────────────────────────────────────────────────────────

  private static TileFileLayer layerWithUrl(String url) {
    return TestLayers.xyzLayer(
        "v",
        "v",
        url,
        null,
        22,
        0,
        0,
        java.util.List.of(),
        java.util.List.of(),
        java.util.Map.of(),
        null);
  }

  @Test
  void toResult_gzipBytes_areGzipMvt() {
    byte[] gz = {0x1f, (byte) 0x8b, 8, 0, 0};
    TileResult r = RasterTileHandler.toResult(layerWithUrl("http://x/{z}/{x}/{y}.pbf"), gz);
    assertThat(r.contentType()).isEqualTo("application/x-protobuf");
    assertThat(r.gzipped()).isTrue();
  }

  @Test
  void toResult_rawMvtOnVectorLayer_isUncompressedMvt() {
    byte[] mvt = {0x1a, (byte) 0xec, 0x35, 0x78};
    TileResult r = RasterTileHandler.toResult(layerWithUrl("http://x/{z}/{x}/{y}.pbf"), mvt);
    assertThat(r.contentType()).isEqualTo("application/x-protobuf");
    assertThat(r.gzipped()).isFalse();
  }

  @Test
  void toResult_webpOnImageLayer_isSniffed() {
    byte[] webp = {'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'E', 'B', 'P'};
    TileResult r = RasterTileHandler.toResult(layerWithUrl("http://x/{z}/{x}/{y}.webp"), webp);
    assertThat(r.contentType()).isEqualTo("image/webp");
    assertThat(r.gzipped()).isFalse();
  }

  // ── detectContentType ─────────────────────────────────────────────────────

  @Test
  void detectContentType_pngMagic_returnsPng() {
    byte[] png = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'};
    assertThat(RasterTileHandler.detectContentType(png)).isEqualTo("image/png");
  }

  @Test
  void detectContentType_jpegMagic_returnsJpeg() {
    byte[] jpeg = {(byte) 0xff, (byte) 0xd8, (byte) 0xff, (byte) 0xe0, 0, 0x10};
    assertThat(RasterTileHandler.detectContentType(jpeg)).isEqualTo("image/jpeg");
  }

  @Test
  void detectContentType_gif87aMagic_returnsGif() {
    byte[] gif = {'G', 'I', 'F', '8', '7', 'a'};
    assertThat(RasterTileHandler.detectContentType(gif)).isEqualTo("image/gif");
  }

  @Test
  void detectContentType_gif89aMagic_returnsGif() {
    byte[] gif = {'G', 'I', 'F', '8', '9', 'a'};
    assertThat(RasterTileHandler.detectContentType(gif)).isEqualTo("image/gif");
  }

  @Test
  void detectContentType_webpMagic_returnsWebp() {
    byte[] webp = {'R', 'I', 'F', 'F', 0x10, 0, 0, 0, 'W', 'E', 'B', 'P', 'V', 'P'};
    assertThat(RasterTileHandler.detectContentType(webp)).isEqualTo("image/webp");
  }

  @Test
  void detectContentType_unrecognized_returnsPngFallback() {
    byte[] junk = {0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0a, 0x0b, 0x0c};
    assertThat(RasterTileHandler.detectContentType(junk)).isEqualTo("image/png");
  }

  @Test
  void detectContentType_empty_returnsPngFallback() {
    assertThat(RasterTileHandler.detectContentType(new byte[0])).isEqualTo("image/png");
  }

  @Test
  void detectContentType_tooShortForJpeg_fallsThrough() {
    // Only two bytes — JPEG check requires 3
    byte[] data = {(byte) 0xff, (byte) 0xd8};
    assertThat(RasterTileHandler.detectContentType(data)).isEqualTo("image/png");
  }

  @Test
  void detectContentType_jpegSecondByteWrong_fallsThrough() {
    byte[] data = {(byte) 0xff, 0x00, (byte) 0xff};
    assertThat(RasterTileHandler.detectContentType(data)).isEqualTo("image/png");
  }

  @Test
  void detectContentType_jpegThirdByteWrong_fallsThrough() {
    byte[] data = {(byte) 0xff, (byte) 0xd8, 0x00};
    assertThat(RasterTileHandler.detectContentType(data)).isEqualTo("image/png");
  }

  @Test
  void detectContentType_gifTooShort_fallsThrough() {
    byte[] data = {'G', 'I', 'F', '8', '9'};
    assertThat(RasterTileHandler.detectContentType(data)).isEqualTo("image/png");
  }

  @Test
  void detectContentType_gifWrongFourthByte_fallsThrough() {
    byte[] data = {'G', 'I', 'F', 'X', '9', 'a'};
    assertThat(RasterTileHandler.detectContentType(data)).isEqualTo("image/png");
  }

  @Test
  void detectContentType_gifWrongFifthByte_fallsThrough() {
    byte[] data = {'G', 'I', 'F', '8', '8', 'a'};
    assertThat(RasterTileHandler.detectContentType(data)).isEqualTo("image/png");
  }

  @Test
  void detectContentType_gifWrongTrailingByte_fallsThrough() {
    byte[] data = {'G', 'I', 'F', '8', '9', 'b'};
    assertThat(RasterTileHandler.detectContentType(data)).isEqualTo("image/png");
  }

  @Test
  void detectContentType_webpTooShort_fallsThrough() {
    byte[] data = {'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'E', 'B'};
    assertThat(RasterTileHandler.detectContentType(data)).isEqualTo("image/png");
  }

  @Test
  void detectContentType_riffButNotWebp_fallsThrough() {
    byte[] data = {'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'A', 'V', 'E'};
    assertThat(RasterTileHandler.detectContentType(data)).isEqualTo("image/png");
  }

  // ── sourceTypes / getTile ─────────────────────────────────────────────────

  @Test
  void getTile_cacheHit_returnsTileWithDetectedContentType() throws Exception {
    @SuppressWarnings("unchecked")
    LoadingCache<Tile, CachedTile> cache = mock(LoadingCache.class);
    byte[] jpegBytes = {(byte) 0xff, (byte) 0xd8, (byte) 0xff, 0x00};
    TileFileLayer layer = testLayer();
    when(cache.get(new Tile(TileLayerId.of("test"), 1, 2, 3)))
        .thenReturn(new CachedTile(jpegBytes, false));

    RasterTileHandler handler =
        new RasterTileHandler(
            cache,
            org.mockito.Mockito.mock(org.lockard.xyztilecache.cache.TileAccessRecorder.class));
    Optional<TileResult> result = handler.getTile(layer, 3, 1, 2);

    assertThat(result).isPresent();
    assertThat(result.get().contentType()).isEqualTo("image/jpeg");
    assertThat(result.get().data()).isEqualTo(jpegBytes);
  }

  @Test
  void getTile_staleTile_isServedOnceAndLeavesTheCache() throws Exception {
    LoadingCache<Tile, CachedTile> cache =
        com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
            .build(t -> new CachedTile(new byte[] {1, 2}, true));
    RasterTileHandler handler =
        new RasterTileHandler(
            cache,
            org.mockito.Mockito.mock(org.lockard.xyztilecache.cache.TileAccessRecorder.class));

    Optional<TileResult> result = handler.getTile(testLayer(), 3, 1, 2);

    assertThat(result).get().extracting(TileResult::data).isEqualTo(new byte[] {1, 2});
    assertThat(cache.asMap()).isEmpty();
  }

  @Test
  void getTile_freshTile_staysInTheCache() throws Exception {
    LoadingCache<Tile, CachedTile> cache =
        com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
            .build(t -> new CachedTile(new byte[] {1, 2}, false));
    RasterTileHandler handler =
        new RasterTileHandler(
            cache,
            org.mockito.Mockito.mock(org.lockard.xyztilecache.cache.TileAccessRecorder.class));

    handler.getTile(testLayer(), 3, 1, 2);

    assertThat(cache.asMap()).hasSize(1);
  }

  @Test
  void getTile_sourceFailure_isRethrownNotTurnedIntoNotFound() throws Exception {
    @SuppressWarnings("unchecked")
    LoadingCache<Tile, CachedTile> cache = mock(LoadingCache.class);
    TileFileLayer layer = testLayer();
    TileSourceException cause = new TileSourceException("HTTP 500", null);
    when(cache.get(new Tile(TileLayerId.of("test"), 1, 2, 3)))
        .thenThrow(new CompletionException(cause));

    RasterTileHandler handler =
        new RasterTileHandler(
            cache,
            org.mockito.Mockito.mock(org.lockard.xyztilecache.cache.TileAccessRecorder.class));

    assertThatThrownBy(() -> handler.getTile(layer, 3, 1, 2)).isSameAs(cause);
  }

  @Test
  void getTile_noSuchTile_propagates() throws Exception {
    @SuppressWarnings("unchecked")
    LoadingCache<Tile, CachedTile> cache = mock(LoadingCache.class);
    TileFileLayer layer = testLayer();
    when(cache.get(new Tile(TileLayerId.of("test"), 1, 2, 3)))
        .thenThrow(new TileNotFoundException("404"));

    RasterTileHandler handler =
        new RasterTileHandler(
            cache,
            org.mockito.Mockito.mock(org.lockard.xyztilecache.cache.TileAccessRecorder.class));

    assertThatThrownBy(() -> handler.getTile(layer, 3, 1, 2))
        .isInstanceOf(TileNotFoundException.class);
  }

  private static TileFileLayer testLayer() {
    return TestLayers.xyzLayer(
        "test",
        "test",
        "http://example.com/{z}/{x}/{y}.png",
        null,
        22,
        0,
        0,
        java.util.List.of(),
        java.util.List.of(),
        java.util.Map.of(),
        null);
  }
}
