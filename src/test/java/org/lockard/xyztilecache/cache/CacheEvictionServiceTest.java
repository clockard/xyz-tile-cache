package org.lockard.xyztilecache.cache;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.TestLayers;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.LayerChangedEvent;
import org.lockard.xyztilecache.model.LayerPolicy;
import org.lockard.xyztilecache.model.XyzLayer;
import org.lockard.xyztilecache.store.LayerStore;
import org.lockard.xyztilecache.store.TileInventoryStore;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

class CacheEvictionServiceTest {

  @TempDir Path base;

  private XyzConfiguration configuration;
  private LayerStore layerStore;
  private TileInventoryStore inventory;
  private CacheEvictionService eviction;

  @BeforeEach
  void setUp() throws Exception {
    configuration = new XyzConfiguration();
    configuration.setBaseTileDirectory(base.toString());
    org.lockard.xyztilecache.TestLayers.install(
        configuration,
        List.of(
            TestLayers.xyz("a", "https://a.example/{z}/{x}/{y}.png"),
            withQuota("b", 0L),
            TestLayers.local("up")));
    JsonMapper mapper =
        JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES).build();
    layerStore = new LayerStore(configuration, mapper, event -> {});
    layerStore.init();
    inventory = new TileInventoryStore(configuration, mapper);
    inventory.init();
    eviction =
        new CacheEvictionService(configuration, layerStore, inventory, new SimpleMeterRegistry());
  }

  @AfterEach
  void tearDown() throws Exception {
    eviction.shutdown();
    inventory.close();
    layerStore.close();
  }

  private static XyzLayer withQuota(String id, Long bytes) {
    return new XyzLayer(
        id,
        id,
        "https://" + id + ".example/{z}/{x}/{y}.png",
        null,
        22,
        0,
        0,
        List.of(),
        List.of(),
        Map.of(),
        null,
        null,
        new LayerPolicy(null, null, null, bytes));
  }

  private Path write(String layer, String rel, int size, Duration age) throws IOException {
    Path file = base.resolve(layer).resolve(rel);
    Files.createDirectories(file.getParent());
    Files.write(file, new byte[size]);
    FileTime t = FileTime.fromMillis(System.currentTimeMillis() - age.toMillis());
    Files.getFileAttributeView(file, BasicFileAttributeView.class).setTimes(t, t, null);
    inventory.recordWrite(layer, 1, size);
    return file;
  }

  @Test
  void globalCapEvictsOldestAcrossLayersOnly() throws Exception {
    configuration.getCache().setMaxBytes(1000);
    Path oldA = write("a", "3/0/0.png", 400, Duration.ofHours(5));
    Path oldB = write("b", "3/0/0.png", 400, Duration.ofHours(4));
    Path newA = write("a", "3/1/0.png", 400, Duration.ofHours(1));
    Path upload = write("up", "3/0/0.png", 400, Duration.ofDays(9));
    // Not tiles: never touched even though they are old.
    Path archive = write("a", "world.pmtiles", 10, Duration.ofDays(9));

    // 1610 bytes; low water 900 → needs 710: the two oldest tiles of a and b (800 bytes).
    assertThat(eviction.evictGlobal()).isEqualTo(800);
    assertThat(oldA).doesNotExist();
    assertThat(oldB).doesNotExist();
    assertThat(newA).exists();
    assertThat(upload).exists();
    assertThat(archive).exists();
    assertThat(inventory.bytes("a")).isEqualTo(410);
    assertThat(inventory.bytes("b")).isZero();
    // Emptied directories are pruned up to the layer directory.
    assertThat(base.resolve("b/3")).doesNotExist();
    assertThat(base.resolve("b")).exists();
  }

  @Test
  void nothingToDoUnderTheCapOrWithoutAQuota() throws Exception {
    write("a", "1/0/0.png", 100, Duration.ofHours(1));
    assertThat(eviction.evictGlobal()).isZero();
    assertThat(eviction.evictLayer("a")).isZero(); // no quota
    assertThat(eviction.evictLayer("b")).isZero(); // quota 0 = unlimited
    assertThat(eviction.evictLayer("missing")).isZero();
    assertThat(eviction.freeSpaceShortfall()).isZero(); // mode off
  }

  @Test
  void defaultLayerQuotaAppliesToLayersWithoutTheirOwn() throws Exception {
    configuration.getCache().setDefaultLayerMaxBytes(500);
    assertThat(eviction.quotaFor(layerStore.getLayers().get("a"))).isEqualTo(500);
    // An explicit 0 means unlimited, even with a default.
    assertThat(eviction.quotaFor(layerStore.getLayers().get("b"))).isZero();
    assertThat(eviction.quotaFor(layerStore.getLayers().get("up"))).isZero();

    write("a", "2/0/0.png", 300, Duration.ofHours(3));
    Path keep = write("a", "2/1/0.png", 300, Duration.ofHours(2));
    assertThat(eviction.evictLayer("a")).isEqualTo(300);
    assertThat(keep).exists();
  }

  @Test
  void freeSpaceModeAsksForTheShortfallPlusAMargin() throws Exception {
    configuration.getCache().setEvictForFreeSpace(true);
    configuration.setMinFreeDiskBytes(1);
    assertThat(eviction.freeSpaceShortfall()).isZero(); // there is room
    configuration.setMinFreeDiskBytes(Long.MAX_VALUE / 2);
    assertThat(eviction.freeSpaceShortfall()).isPositive();
  }

  @Test
  void backgroundCheckAndPolicyChangesQueueWork() throws Exception {
    configuration.getCache().setDefaultLayerMaxBytes(100);
    Path old = write("a", "4/0/0.png", 200, Duration.ofHours(3));
    eviction.checkAll();
    long deadline = System.currentTimeMillis() + 5000;
    while (Files.exists(old) && System.currentTimeMillis() < deadline) {
      Thread.sleep(20);
    }
    assertThat(old).doesNotExist();

    Path again = write("a", "4/1/0.png", 200, Duration.ofHours(3));
    eviction.onLayerChanged(new LayerChangedEvent("a", LayerChangedEvent.Kind.UPDATED_METADATA));
    deadline = System.currentTimeMillis() + 5000;
    while (Files.exists(again) && System.currentTimeMillis() < deadline) {
      Thread.sleep(20);
    }
    assertThat(again).doesNotExist();
  }
}
