package org.lockard.xyztilecache.cache;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.TestLayers;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.LayerChangedEvent;
import org.lockard.xyztilecache.model.Tile;
import org.lockard.xyztilecache.model.TileLayerId;
import org.lockard.xyztilecache.store.LayerStore;
import org.lockard.xyztilecache.store.TileInventoryStore;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

class TileWriterTest {

  @TempDir Path tempDir;

  private XyzConfiguration configuration;
  private LayerStore layerStore;
  private TileInventoryStore inventory;
  private Layer layer;

  @BeforeEach
  void setUp() throws Exception {
    layer =
        TestLayers.xyzLayer(
            "test",
            "test",
            "https://example.com/{z}/{x}/{y}.png",
            null,
            22,
            0,
            0,
            List.of(),
            List.of(),
            java.util.Map.of(),
            null);

    configuration = new XyzConfiguration();
    configuration.setBaseTileDirectory(tempDir.toString());
    org.lockard.xyztilecache.TestLayers.install(configuration, List.of(layer));

    layerStore =
        new LayerStore(
            configuration,
            JsonMapper.builder()
                .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .build(),
            event -> {});
    layerStore.init();
    inventory =
        new TileInventoryStore(
            configuration,
            JsonMapper.builder()
                .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .build());
    inventory.init();
  }

  private org.lockard.xyztilecache.model.TileFileLayer files() {
    return (org.lockard.xyztilecache.model.TileFileLayer) layer;
  }

  private TileWriter newWriter() {
    TileStorage storage =
        new TileStorage(
            configuration,
            inventory,
            org.mockito.Mockito.mock(org.lockard.xyztilecache.cache.CacheEvictionService.class));
    return new TileWriter(
        storage,
        layerStore,
        inventory,
        new TileLayerResolver(
            layerStore,
            new org.lockard.xyztilecache.style.StyleFiles(
                storage, tools.jackson.databind.json.JsonMapper.builder().build())));
  }

  @AfterEach
  void tearDown() throws Exception {
    if (inventory != null) {
      inventory.close();
    }
    if (layerStore != null) {
      layerStore.close();
    }
  }

  @Test
  void toPath_constructsLayerZXYPath() {
    TileWriter writer = newWriter();
    Tile tile = new Tile(TileLayerId.of("test"), 1, 2, 3);
    assertThat(writer.toPath(tile, files()))
        .isEqualTo(tempDir.resolve(Path.of("test", "3", "1", "2.png")));
  }

  @Test
  void storeTile_writesBytesToDisk() throws IOException {
    TileWriter writer = newWriter();
    Tile tile = new Tile(TileLayerId.of("test"), 1, 2, 3);
    byte[] data = {10, 20, 30};

    writer.storeTile(tile, files(), data);

    assertThat(writer.toPath(tile, files())).exists();
    assertThat(Files.readAllBytes(writer.toPath(tile, files()))).isEqualTo(data);
  }

  @Test
  void storeTile_updatesLayerStats() {
    TileWriter writer = newWriter();
    Tile tile = new Tile(TileLayerId.of("test"), 1, 2, 3);
    byte[] data = {10, 20, 30};

    writer.storeTile(tile, files(), data);

    assertThat(inventory.tiles(layer.effectiveId())).isEqualTo(1);
    assertThat(inventory.bytes(layer.effectiveId())).isEqualTo(data.length);
  }

  @Test
  void storeTile_overwritingExistingTileDoesNotIncrementCount() {
    TileWriter writer = newWriter();
    Tile tile = new Tile(TileLayerId.of("test"), 1, 2, 3);

    writer.storeTile(tile, files(), new byte[] {10, 20, 30});
    writer.storeTile(tile, files(), new byte[] {10, 20, 30, 40, 50});

    assertThat(inventory.tiles(layer.effectiveId())).isEqualTo(1);
    assertThat(inventory.bytes(layer.effectiveId())).isEqualTo(5);
  }

  @Test
  void storeTile_overwritingWithSmallerTileShrinksCachedSize() {
    TileWriter writer = newWriter();
    Tile tile = new Tile(TileLayerId.of("test"), 1, 2, 3);

    writer.storeTile(tile, files(), new byte[] {10, 20, 30, 40, 50});
    writer.storeTile(tile, files(), new byte[] {10, 20});

    assertThat(inventory.tiles(layer.effectiveId())).isEqualTo(1);
    assertThat(inventory.bytes(layer.effectiveId())).isEqualTo(2);
  }

  @Test
  void storeTile_writesToPreexistingDirectory() throws IOException {
    Path dir = tempDir.resolve(Path.of("test", "3", "1"));
    Files.createDirectories(dir);
    TileWriter writer = newWriter();
    Tile tile = new Tile(TileLayerId.of("test"), 1, 2, 3);
    byte[] data = {7, 8, 9};

    writer.storeTile(tile, files(), data);

    assertThat(dir.resolve("2.png")).exists();
    assertThat(Files.readAllBytes(dir.resolve("2.png"))).isEqualTo(data);
  }

  @Test
  void createLayerDirectories_createsADirectoryPerConfiguredLayer() {
    TileWriter writer = newWriter();

    writer.createLayerDirectories();

    assertThat(tempDir.resolve("test")).isDirectory();
  }

  @Test
  void createLayerDirectories_doesNotWalkExistingTiles() throws IOException {
    Path tileFile = tempDir.resolve(Path.of("test", "3", "1", "2.png"));
    Files.createDirectories(tileFile.getParent());
    Files.write(tileFile, new byte[] {1, 2, 3, 4, 5});

    TileWriter writer = newWriter();
    writer.createLayerDirectories();

    // Counting pre-existing tiles is the scanner's job, and only when the inventory needs
    // rebuilding -- startup must not pay for a pass over the cache.
    assertThat(inventory.tiles(layer.effectiveId())).isZero();
    assertThat(inventory.bytes(layer.effectiveId())).isZero();
  }

  @Test
  void storeTile_skipsWhenFreeDiskBelowMinimum() {
    // Setting minFreeDiskBytes to Long.MAX_VALUE guarantees the threshold is never met
    configuration.setMinFreeDiskBytes(Long.MAX_VALUE);
    TileWriter writer = newWriter();
    Tile tile = new Tile(TileLayerId.of("test"), 1, 2, 3);

    writer.storeTile(tile, files(), new byte[] {1, 2, 3});

    assertThat(writer.toPath(tile, files())).doesNotExist();
  }

  @Test
  void onLayerChanged_removed_deletesDirectory() throws IOException {
    Path layerDir = tempDir.resolve("ghost");
    Path tileFile = layerDir.resolve(Path.of("1", "0", "0.png"));
    Files.createDirectories(tileFile.getParent());
    Files.write(tileFile, new byte[] {1, 2, 3});

    inventory.recordWrite("ghost", 1, 3);

    TileWriter writer = newWriter();
    writer.onLayerChanged(TestLayers.removed("ghost"));

    assertThat(layerDir).doesNotExist();
    assertThat(inventory.tiles("ghost")).isZero();
    assertThat(inventory.bytes("ghost")).isZero();
  }

  @Test
  void onLayerChanged_updatedSource_deletesDirectoryAndResetsStats() throws IOException {
    Path layerDir = tempDir.resolve("test");
    Path tileFile = layerDir.resolve(Path.of("1", "0", "0.png"));
    Files.createDirectories(tileFile.getParent());
    Files.write(tileFile, new byte[] {1, 2, 3});
    inventory.recordWrite("test", 1, 3);

    TileWriter writer = newWriter();
    writer.onLayerChanged(TestLayers.sourceChanged("test"));

    assertThat(layerDir).doesNotExist();
    assertThat(inventory.tiles("test")).isZero();
    assertThat(inventory.bytes("test")).isZero();
  }

  @Test
  void onLayerChanged_updatedAcl_keepsDirectoryAndStats() throws IOException {
    Path layerDir = tempDir.resolve("test");
    Path tileFile = layerDir.resolve(Path.of("1", "0", "0.png"));
    Files.createDirectories(tileFile.getParent());
    Files.write(tileFile, new byte[] {1, 2, 3});
    inventory.recordWrite("test", 1, 3);

    TileWriter writer = newWriter();
    writer.onLayerChanged(TestLayers.metadataChanged("test"));

    assertThat(tileFile).exists();
    assertThat(inventory.tiles("test")).isEqualTo(1);
    assertThat(inventory.bytes("test")).isEqualTo(3);
  }

  @Test
  void onLayerChanged_added_keepsDirectory() throws IOException {
    Path layerDir = tempDir.resolve("test");
    Path tileFile = layerDir.resolve(Path.of("1", "0", "0.png"));
    Files.createDirectories(tileFile.getParent());
    Files.write(tileFile, new byte[] {1, 2, 3});

    TileWriter writer = newWriter();
    writer.onLayerChanged(TestLayers.added("test"));

    assertThat(tileFile).exists();
  }

  @Test
  void onLayerChanged_pmtilesLayerGivenAnotherUrl_keepsArchivesAndDropsCachedTiles()
      throws IOException {
    Path layerDir = tempDir.resolve("arch");
    Path archive = layerDir.resolve("town.pmtiles");
    Path marker = layerDir.resolve(".protomaps-basemap");
    Path cached = layerDir.resolve(Path.of("3", "1", "2.pbf"));
    Files.createDirectories(cached.getParent());
    Files.write(archive, new byte[100]);
    Files.write(marker, new byte[0]);
    Files.write(cached, new byte[] {1, 2, 3});
    inventory.recordWrite("arch", 1, 103);

    newWriter()
        .onLayerChanged(
            LayerChangedEvent.updated(
                TestLayers.vectorPmtiles("arch", "https://a.example/world.pmtiles"),
                TestLayers.vectorPmtiles("arch", "https://b.example/world.pmtiles")));

    assertThat(archive).exists();
    assertThat(marker).exists();
    assertThat(cached).doesNotExist();
    assertThat(layerDir.resolve("3")).doesNotExist();
    assertThat(inventory.tiles("arch")).isZero();
    assertThat(inventory.bytes("arch")).isEqualTo(100);
  }

  @Test
  void onLayerChanged_typeChanged_deletesDirectory() throws IOException {
    Path layerDir = tempDir.resolve("arch");
    Path archive = layerDir.resolve("town.pmtiles");
    Files.createDirectories(layerDir);
    Files.write(archive, new byte[100]);
    inventory.recordWrite("arch", 0, 100);

    newWriter()
        .onLayerChanged(
            LayerChangedEvent.updated(
                TestLayers.vectorPmtiles("arch", "https://a.example/world.pmtiles"),
                TestLayers.xyz("arch", "https://a.example/{z}/{x}/{y}.png")));

    assertThat(layerDir).doesNotExist();
    assertThat(inventory.bytes("arch")).isZero();
  }

  @Test
  void onLayerChanged_madeByAnotherInstance_deletesNothing() throws IOException {
    Path tileFile = tempDir.resolve(Path.of("test", "1", "0", "0.png"));
    Files.createDirectories(tileFile.getParent());
    Files.write(tileFile, new byte[] {1, 2, 3});
    inventory.recordWrite("test", 1, 3);

    TileWriter writer = newWriter();
    writer.onLayerChanged(TestLayers.sourceChanged("test").remotely());
    writer.onLayerChanged(TestLayers.removed("test").remotely());

    assertThat(tileFile).exists();
    assertThat(inventory.tiles("test")).isEqualTo(1);
  }
}
