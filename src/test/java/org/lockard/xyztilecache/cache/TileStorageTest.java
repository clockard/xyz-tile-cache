package org.lockard.xyztilecache.cache;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.TileLayerId;
import org.lockard.xyztilecache.store.TileInventoryStore;
import tools.jackson.databind.json.JsonMapper;

class TileStorageTest {

  @TempDir Path base;
  private XyzConfiguration config;
  private TileInventoryStore inventory;
  private TileStorage storage;

  @BeforeEach
  void setUp() throws Exception {
    config = new XyzConfiguration();
    config.setBaseTileDirectory(base.toString());
    config.setMinFreeDiskBytes(0);
    inventory = new TileInventoryStore(config, JsonMapper.builder().build());
    inventory.init();
    storage =
        new TileStorage(
            config,
            inventory,
            org.mockito.Mockito.mock(org.lockard.xyztilecache.cache.CacheEvictionService.class));
  }

  @AfterEach
  void tearDown() throws Exception {
    inventory.close();
  }

  @Test
  void layoutIsLayerZxy() {
    assertThat(storage.tileFile(TileLayerId.parse("roads"), 3, 1, 2, "jpg"))
        .isEqualTo(base.resolve("roads/3/1/2.jpg"));
    assertThat(storage.tileFile(TileLayerId.parse("style/sources/s"), 0, 0, 0, "pbf"))
        .isEqualTo(base.resolve("style/sources/s/0/0/0.pbf"));
  }

  @Test
  void findsTheTileUnderItsExtensionElsePng() throws Exception {
    assertThat(storage.findTile(TileLayerId.parse("roads"), 3, 1, 2, "jpg")).isEmpty();
    Path png = base.resolve("roads/3/1/2.png");
    Files.createDirectories(png.getParent());
    Files.write(png, new byte[] {1});
    assertThat(storage.findTile(TileLayerId.parse("roads"), 3, 1, 2, "jpg")).contains(png);
    Path jpg = base.resolve("roads/3/1/2.jpg");
    Files.write(jpg, new byte[] {2});
    assertThat(storage.findTile(TileLayerId.parse("roads"), 3, 1, 2, "jpg")).contains(jpg);
  }

  @Test
  void writesCountTowardTheOwningLayerAndRewritesReplace() {
    Path file = storage.tileFile(TileLayerId.parse("style/sources/s"), 1, 0, 0, "pbf");
    assertThat(storage.write(TileLayerId.parse("style/sources/s"), file, new byte[] {1, 2, 3}))
        .isTrue();
    assertThat(storage.write(TileLayerId.parse("style/sources/s"), file, new byte[] {1})).isTrue();
    assertThat(inventory.tiles("style")).isEqualTo(1);
    assertThat(inventory.bytes("style")).isEqualTo(1);
  }

  @Test
  void refusesToWriteBelowTheFreeSpaceFloor() {
    config.setMinFreeDiskBytes(Long.MAX_VALUE);
    Path file = storage.tileFile(TileLayerId.parse("roads"), 0, 0, 0, "png");
    assertThat(storage.write(TileLayerId.parse("roads"), file, new byte[] {1})).isFalse();
    assertThat(file).doesNotExist();
  }
}
