package org.lockard.xyztilecache.cache;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.TestLayers;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.Tile;
import org.lockard.xyztilecache.model.TileLayerId;
import org.lockard.xyztilecache.model.XyzLayer;

class DiskTileReaderTest {

  @TempDir File tempDir;

  private XyzConfiguration configuration;
  private DiskTileReader loader;

  @BeforeEach
  void setUp() throws Exception {
    configuration = new XyzConfiguration();
    configuration.setBaseTileDirectory(tempDir.getAbsolutePath());
    org.lockard.xyztilecache.TestLayers.install(configuration, List.of(layer(0)));
    loader =
        new DiskTileReader(
            configuration,
            new TileStorage(
                configuration,
                org.mockito.Mockito.mock(org.lockard.xyztilecache.store.TileInventoryStore.class),
                org.mockito.Mockito.mock(
                    org.lockard.xyztilecache.cache.CacheEvictionService.class)));
  }

  private static XyzLayer layer(int expirationMinutes) {
    return TestLayers.xyzLayer(
        "test",
        "test",
        "https://example.com/{z}/{x}/{y}.png",
        null,
        22,
        0,
        expirationMinutes,
        List.of(),
        List.of(),
        Map.of(),
        null);
  }

  private XyzLayer current = layer(0);

  /** Uses the "test" layer with the given expiration and returns its 3/1/2 tile key. */
  private Tile tile(int expirationMinutes) {
    current = layer(expirationMinutes);
    return new Tile(TileLayerId.of("test"), 1, 2, 3);
  }

  private File fileOf(Tile tile) {
    File file = loader.toFile(tile, current).toFile();
    file.getParentFile().mkdirs();
    return file;
  }

  @Test
  void toFile_constructsCorrectPath() {
    Tile tile = tile(0);
    assertThat(loader.toFile(tile, current).toString())
        .endsWith(
            File.separator
                + "test"
                + File.separator
                + "3"
                + File.separator
                + "1"
                + File.separator
                + "2.png");
  }

  @Test
  void load_returnsBytesFromExistingFile() throws Exception {
    Tile tile = tile(0);
    byte[] expected = {1, 2, 3};
    Files.write(fileOf(tile).toPath(), expected);

    DiskTileReader.DiskTile loaded = loader.load(tile, current).orElseThrow();
    assertThat(loaded.data()).isEqualTo(expected);
    assertThat(loaded.expired()).isFalse();
  }

  @Test
  void load_marksAnExpiredTile() throws Exception {
    Tile tile = tile(1);
    File file = fileOf(tile);
    Files.write(file.toPath(), new byte[] {1});
    file.setLastModified(System.currentTimeMillis() - 2 * 60_000L);

    DiskTileReader.DiskTile loaded = loader.load(tile, current).orElseThrow();
    assertThat(loaded.expired()).isTrue();
    assertThat(loaded.data()).isEqualTo(new byte[] {1});
  }

  @Test
  void load_nothingExpiresOffline() throws Exception {
    Tile tile = tile(1);
    File file = fileOf(tile);
    Files.write(file.toPath(), new byte[] {1});
    file.setLastModified(System.currentTimeMillis() - 2 * 60_000L);
    configuration.setOffline(true);

    assertThat(loader.load(tile, current).orElseThrow().expired()).isFalse();
  }

  @Test
  void load_doesNotExpireWhenWithinExpirationWindow() throws Exception {
    Tile tile = tile(60);
    byte[] expected = {4, 5, 6};
    Files.write(fileOf(tile).toPath(), expected);

    assertThat(loader.load(tile, current).orElseThrow().expired()).isFalse();
  }

  @Test
  void load_isEmptyWhenFileMissing() throws Exception {
    Tile tile = tile(60);
    assertThat(loader.load(tile, current)).isEmpty();
  }

  @Test
  void load_skipsExpirationCheckWhenExpirationIsZero() throws Exception {
    Tile tile = tile(0);
    File file = fileOf(tile);
    Files.write(file.toPath(), new byte[] {7, 8, 9});
    file.setLastModified(0L);

    assertThat(loader.load(tile, current).orElseThrow().expired()).isFalse();
  }
}
