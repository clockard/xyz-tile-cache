package org.lockard.xyztilecache.elevation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.data.Offset.offset;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lockard.xyztilecache.TestLayers;
import org.lockard.xyztilecache.cache.UpstreamUnavailableException;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.handler.TileNotFoundException;
import org.lockard.xyztilecache.handler.TileSourceHandler;
import org.lockard.xyztilecache.handler.TileSourceHandlerRegistry;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.LayerChangedEvent;
import org.lockard.xyztilecache.model.LocalLayer;
import org.lockard.xyztilecache.model.TileResult;

class DemTileServiceTest {

  private final TileSourceHandler handler = mock(TileSourceHandler.class);
  private final Layer dem = new LocalLayer("dem", "dem", null, 3, 0, 0, null, null, "terrarium");
  private DemTileService service;

  @BeforeEach
  void setUp() {
    when(handler.sourceTypes()).thenReturn(Set.of(Layer.SourceType.LOCAL));
    service =
        new DemTileService(new TileSourceHandlerRegistry(List.of(handler)), new XyzConfiguration());
  }

  @Test
  void decodesAndCachesTiles() throws IOException {
    byte[] png = DemTestTiles.flat(8, DemEncoding.TERRARIUM, 42.5);
    when(handler.getTile(dem, 1, 0, 1))
        .thenReturn(Optional.of(new TileResult(png, false, "image/png")));
    assertThat(service.grid(dem, 1, 0, 1))
        .get()
        .satisfies(g -> assertThat((double) g.at(3, 3)).isCloseTo(42.5, offset(0.01)));
    service.grid(dem, 1, 0, 1);
    verify(handler, times(1)).getTile(dem, 1, 0, 1);

    service.onLayerChanged(new LayerChangedEvent("dem", LayerChangedEvent.Kind.UPDATED_METADATA));
    service.grid(dem, 1, 0, 1);
    verify(handler, times(1)).getTile(dem, 1, 0, 1);

    service.onLayerChanged(new LayerChangedEvent("dem"));
    service.grid(dem, 1, 0, 1);
    verify(handler, times(2)).getTile(dem, 1, 0, 1);
  }

  @Test
  void missingTilesAreEmpty() throws IOException {
    when(handler.getTile(any(), anyInt(), anyInt(), anyInt())).thenReturn(Optional.empty());
    assertThat(service.grid(dem, 2, 1, 1)).isEmpty();
    when(handler.getTile(dem, 2, 2, 2))
        .thenThrow(new TileNotFoundException(new RuntimeException()));
    assertThat(service.grid(dem, 2, 2, 2)).isEmpty();
    when(handler.getTile(dem, 2, 3, 3))
        .thenReturn(Optional.of(new TileResult(new byte[0], false, "")));
    assertThat(service.grid(dem, 2, 3, 3)).isEmpty();
    // Outside the tile grid: no source call.
    assertThat(service.grid(dem, 1, 2, 0)).isEmpty();
    assertThat(service.grid(dem, 1, 0, -1)).isEmpty();
  }

  @Test
  void transientFailuresOfOnlineLayersAreErrorsNotHoles() throws IOException {
    Layer online =
        new org.lockard.xyztilecache.model.XyzLayer(
            "on",
            "on",
            "https://h/{z}/{x}/{y}.png",
            null,
            5,
            0,
            0,
            null,
            null,
            null,
            null,
            new org.lockard.xyztilecache.model.TileSourceInfo(
                null, null, "terrarium", null, null, null));
    when(handler.sourceTypes()).thenReturn(Set.of(Layer.SourceType.LOCAL, Layer.SourceType.XYZ));
    service =
        new DemTileService(new TileSourceHandlerRegistry(List.of(handler)), new XyzConfiguration());
    when(handler.getTile(online, 1, 0, 0))
        .thenThrow(new TileNotFoundException(new IOException("timed out")));
    assertThatThrownBy(() -> service.grid(online, 1, 0, 0)).isInstanceOf(IOException.class);
    when(handler.getTile(online, 1, 1, 0))
        .thenThrow(
            new TileNotFoundException(
                new org.lockard.xyztilecache.cache.UpstreamTileNotFoundException("404")));
    assertThat(service.grid(online, 1, 1, 0)).isEmpty();

    XyzConfiguration offline = new XyzConfiguration();
    offline.setOffline(true);
    DemTileService offlineService =
        new DemTileService(new TileSourceHandlerRegistry(List.of(handler)), offline);
    assertThat(offlineService.grid(online, 1, 0, 0)).isEmpty();
  }

  @Test
  void upstreamFailuresPropagate() throws IOException {
    when(handler.getTile(dem, 0, 0, 0)).thenThrow(new UpstreamUnavailableException("down"));
    assertThatThrownBy(() -> service.grid(dem, 0, 0, 0))
        .isInstanceOf(UpstreamUnavailableException.class);
    when(handler.getTile(dem, 1, 1, 1))
        .thenReturn(Optional.of(new TileResult(new byte[] {9, 9, 9}, false, "image/png")));
    assertThatThrownBy(() -> service.grid(dem, 1, 1, 1)).isInstanceOf(IOException.class);
  }

  @Test
  void rejectsNonDemLayers() {
    assertThatThrownBy(() -> service.grid(TestLayers.local("img"), 0, 0, 0))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
