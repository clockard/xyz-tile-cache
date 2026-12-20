package org.lockard.xyztilecache.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.File;
import java.nio.file.Files;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.TestLayers;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.LocalLayer;
import org.lockard.xyztilecache.model.Tile;
import org.lockard.xyztilecache.model.TileLayerId;
import org.lockard.xyztilecache.store.LayerStore;
import org.mockito.Mockito;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

class TileLoaderTest {

  @TempDir File tempDir;

  private XyzConfiguration configuration;
  private LayerStore layerStore;
  private TileWriter tileWriter;
  private TileLoader loader;

  @BeforeEach
  void setUp() throws Exception {
    configuration = new XyzConfiguration();
    configuration.setBaseTileDirectory(tempDir.getAbsolutePath());
    configuration.setTileTimeoutSeconds(1);
    org.lockard.xyztilecache.TestLayers.install(configuration, List.of(localLayer()));

    layerStore =
        new LayerStore(
            configuration,
            JsonMapper.builder()
                .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .build(),
            event -> {});
    layerStore.init();

    tileWriter = Mockito.mock(TileWriter.class);
    UpstreamThrottle throttle = new UpstreamThrottle(configuration);
    TileStorage storage =
        new TileStorage(
            configuration,
            org.mockito.Mockito.mock(org.lockard.xyztilecache.store.TileInventoryStore.class),
            org.mockito.Mockito.mock(org.lockard.xyztilecache.cache.CacheEvictionService.class));
    loader =
        new TileLoader(
            configuration,
            tileWriter,
            new LayerRuntimeRegistry(),
            new SimpleMeterRegistry(),
            new TileLayerResolver(
                layerStore,
                new org.lockard.xyztilecache.style.StyleFiles(
                    storage, tools.jackson.databind.json.JsonMapper.builder().build())),
            throttle,
            new org.lockard.xyztilecache.service.HttpFetcher(configuration, throttle),
            storage);
  }

  @AfterEach
  void tearDown() throws Exception {
    if (layerStore != null) {
      layerStore.close();
    }
  }

  private static LocalLayer localLayer() {
    return TestLayers.localLayer(
        "local-layer", "local-layer", null, 22, 0, 0, List.of(), List.of());
  }

  @Test
  void load_returnsBytesFromDiskForLocalLayer() throws Exception {
    Tile tile = new Tile(TileLayerId.of("local-layer"), 1, 2, 3);
    File file =
        new File(
            tempDir,
            "local-layer" + File.separator + "3" + File.separator + "1" + File.separator + "2.png");
    file.getParentFile().mkdirs();
    Files.write(file.toPath(), new byte[] {9, 9, 9});

    CachedTile loaded = loader.load(tile);
    assertThat(loaded.data()).isEqualTo(new byte[] {9, 9, 9});
    assertThat(loaded.stale()).isFalse();
    Mockito.verifyNoInteractions(tileWriter);
  }

  @Test
  void load_throwsWithoutHttpFetchWhenLocalLayerMissesTile() {
    Tile tile = new Tile(TileLayerId.of("local-layer"), 1, 2, 99);
    assertThatThrownBy(() -> loader.load(tile))
        .isInstanceOf(TileNotFoundException.class)
        .hasMessageContaining("LOCAL");
    Mockito.verifyNoInteractions(tileWriter);
  }
}
