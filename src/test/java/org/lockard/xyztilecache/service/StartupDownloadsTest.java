package org.lockard.xyztilecache.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.TestLayers;
import org.lockard.xyztilecache.cache.TileStorage;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.PmtilesLayer;
import org.lockard.xyztilecache.model.TileLayerId;
import org.lockard.xyztilecache.pmtilessource.PmtilesDownloader;
import org.lockard.xyztilecache.store.LayerStore;

/** Init downloads of PMTiles layers go through the downloader's queue. */
class StartupDownloadsTest {

  @TempDir java.nio.file.Path base;

  /** H8: none is skipped because the downloader is busy; each is queued, in layer order. */
  @Test
  void everyPmtilesInitDownloadIsQueued() throws Exception {
    XyzConfiguration config = new XyzConfiguration();
    config.setBaseTileDirectory(base.toString());
    Map<String, Layer> layers = new LinkedHashMap<>();
    for (String id : List.of("a", "b", "c")) {
      layers.put(id, pmtiles(id));
    }
    LayerStore store = mock(LayerStore.class);
    when(store.getLayers()).thenReturn(layers);

    List<String> queued = new CopyOnWriteArrayList<>();
    PmtilesDownloader downloader = mock(PmtilesDownloader.class);
    when(downloader.enqueue(any(), any(), any(), anyInt(), any(), any()))
        .thenAnswer(
            inv -> {
              PmtilesLayer layer = inv.getArgument(4);
              queued.add(
                  layer.effectiveId() + " " + inv.getArgument(1) + " z" + inv.getArgument(3));
              // Never finishes: the next one must be queued all the same.
              return new CompletableFuture<Path>();
            });

    StartupDownloads app =
        new StartupDownloads(
            config,
            new TileStorage(
                config,
                org.mockito.Mockito.mock(org.lockard.xyztilecache.store.TileInventoryStore.class),
                org.mockito.Mockito.mock(
                    org.lockard.xyztilecache.cache.CacheEvictionService.class)),
            store,
            mock(PreloadService.class),
            downloader,
            event -> {});
    app.initializeLayerDownloads();

    assertThat(queued)
        .containsExactly("a init-world-a-z2 z2", "b init-world-b-z2 z2", "c init-world-c-z2 z2");
  }

  @Test
  void anExtractAlreadyOnDiskIsNotDownloadedAgain() throws Exception {
    XyzConfiguration config = new XyzConfiguration();
    config.setBaseTileDirectory(base.toString());
    TileStorage storage =
        new TileStorage(
            config,
            org.mockito.Mockito.mock(org.lockard.xyztilecache.store.TileInventoryStore.class),
            org.mockito.Mockito.mock(org.lockard.xyztilecache.cache.CacheEvictionService.class));
    LayerStore store = mock(LayerStore.class);
    when(store.getLayers()).thenReturn(Map.of("a", pmtiles("a")));
    Path extract = PmtilesDownloader.extractPath(storage, TileLayerId.of("a"), "init-world-a-z2");
    Files.createDirectories(extract.getParent());
    Files.write(extract, new byte[] {1});
    PmtilesDownloader downloader = mock(PmtilesDownloader.class);

    new StartupDownloads(
            config, storage, store, mock(PreloadService.class), downloader, event -> {})
        .initializeLayerDownloads();

    verifyNoInteractions(downloader);
  }

  private static PmtilesLayer pmtiles(String id) {
    return TestLayers.pmtilesLayer(
        id, id, "https://example.invalid/" + id + ".pmtiles", null, 10, 2, 0, null, null);
  }
}
