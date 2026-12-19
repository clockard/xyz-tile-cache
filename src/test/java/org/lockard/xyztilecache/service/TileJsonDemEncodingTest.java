package org.lockard.xyztilecache.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.lockard.xyztilecache.TestLayers;
import org.lockard.xyztilecache.handler.RasterTileHandler;
import org.lockard.xyztilecache.handler.TileService;
import org.lockard.xyztilecache.model.TileLayerId;
import org.lockard.xyztilecache.pmtiles.PmtilesTileType;
import org.lockard.xyztilecache.pmtilessource.PmtilesManager;
import org.lockard.xyztilecache.style.ProtomapsFlavors;
import org.lockard.xyztilecache.style.StyleTileHandler;
import org.lockard.xyztilecache.style.TileRenderer;

class TileJsonDemEncodingTest {

  private final PmtilesManager pmtiles = mock(PmtilesManager.class);
  private final TileJsonService service =
      new TileJsonService(
          new TileService(
              mock(RasterTileHandler.class),
              pmtiles,
              mock(StyleTileHandler.class),
              mock(ProtomapsFlavors.class),
              mock(TileRenderer.class)));

  @Test
  void localDemLayerAdvertisesEncoding() {
    Map<String, Object> doc =
        service.build(
            TestLayers.localLayer("dem", "dem", null, 12, 0, 0, null, null, "mapbox"), "http://h");
    assertThat(doc).containsEntry("encoding", "mapbox").containsEntry("format", "png");
  }

  @Test
  void pmtilesDemLayerAdvertisesEncodingAndArchiveFormat() {
    when(pmtiles.tileType(TileLayerId.of("pm"))).thenReturn(Optional.of(PmtilesTileType.WEBP));
    Map<String, Object> doc =
        service.build(
            TestLayers.pmtilesLayer(
                "pm", "pm", "https://h/a.pmtiles", null, 12, 0, 0, null, null, "terrarium"),
            "http://h");
    assertThat(doc).containsEntry("encoding", "terrarium").containsEntry("format", "webp");
  }

  @Test
  void imageryLayerHasNoEncoding() {
    assertThat(service.build(TestLayers.local("img"), "http://h")).doesNotContainKey("encoding");
  }
}
