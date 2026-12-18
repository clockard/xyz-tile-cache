package org.lockard.xyztilecache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.PmtilesLayer;
import org.lockard.xyztilecache.service.PmtilesDownloader;
import org.lockard.xyztilecache.service.PreloadService;
import org.lockard.xyztilecache.store.LayerStore;

/** PmtilesDownloader runs one extract at a time, so init downloads must not overlap. */
class StartupInitDownloadsTest {

  @TempDir java.nio.file.Path base;

  @Test
  void pmtilesInitDownloadsRunOneAfterAnother() throws Exception {
    XyzConfiguration config = new XyzConfiguration();
    config.setBaseTileDirectory(base.toString());
    Map<String, Layer> layers = new LinkedHashMap<>();
    for (String id : List.of("a", "b", "c")) {
      layers.put(id, pmtiles(id));
    }
    LayerStore store = mock(LayerStore.class);
    when(store.getLayers()).thenReturn(layers);

    AtomicBoolean busy = new AtomicBoolean();
    List<String> started = new CopyOnWriteArrayList<>();
    PmtilesDownloader downloader = mock(PmtilesDownloader.class);
    when(downloader.startDownload(any(), any()))
        .thenAnswer(
            inv -> {
              Layer layer = inv.getArgument(1);
              if (!busy.compareAndSet(false, true)) {
                throw new IllegalStateException("A PMTiles download is already in progress");
              }
              started.add(layer.effectiveId());
              return CompletableFuture.runAsync(
                  () -> busy.set(false),
                  CompletableFuture.delayedExecutor(50, TimeUnit.MILLISECONDS));
            });

    XyzTileCacheApplication app =
        new XyzTileCacheApplication(config, store, null, mock(PreloadService.class), downloader);
    app.initializeLayerDownloads();

    long deadline = System.currentTimeMillis() + 5_000;
    while (started.size() < 3 && System.currentTimeMillis() < deadline) {
      Thread.sleep(20);
    }
    assertThat(started).containsExactly("a", "b", "c");
  }

  private static PmtilesLayer pmtiles(String id) {
    return TestLayers.pmtilesLayer(
        id, id, "https://example.invalid/" + id + ".pmtiles", null, 10, 2, 0, null, null);
  }
}
