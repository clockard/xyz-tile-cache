package org.lockard.xyztilecache.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.NoSuchElementException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.LayerProps;
import org.lockard.xyztilecache.TestLayers;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.Layer;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

class LayerStoreTest {

  @TempDir Path tempDir;

  private final ObjectMapper objectMapper =
      JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES).build();
  private XyzConfiguration configuration;
  private LayerStore layerStore;

  @BeforeEach
  void setUp() {
    configuration = new XyzConfiguration();
    configuration.setBaseTileDirectory(tempDir.toString());
    configuration.setLayers(List.of(layerProperties("base")));
  }

  @AfterEach
  void tearDown() throws Exception {
    if (layerStore != null) {
      layerStore.close();
    }
  }

  private Layer layer(String name) {
    LayerProps l = new LayerProps();
    l.setName(name);
    l.setUrlTemplate("https://example.com/{z}/{x}/{y}.png");
    return l.toLayer();
  }

  private LayerProps layerProperties(String name) {
    LayerProps l = new LayerProps();
    l.setName(name);
    l.setUrlTemplate("https://example.com/{z}/{x}/{y}.png");
    return l;
  }

  private LayerStore storeAndInit() throws Exception {
    // Use a no-op event publisher — unit tests don't need Spring's event bus
    layerStore = new LayerStore(configuration, objectMapper, event -> {});
    layerStore.init();
    return layerStore;
  }

  @Test
  void firstRun_createsLayersJsonFile() throws Exception {
    storeAndInit();
    assertThat(tempDir.resolve("layers.json")).exists();
  }

  @Test
  void firstRun_createsLockFile() throws Exception {
    storeAndInit();
    assertThat(tempDir.resolve("layers.lock")).exists();
  }

  @Test
  void subsequentRun_loadsLayersFromJsonInsteadOfConfig() throws Exception {
    storeAndInit(); // writes "base" to JSON

    layerStore.close(); // release lock so store2 can open it
    layerStore = null;

    XyzConfiguration config2 = new XyzConfiguration();
    config2.setBaseTileDirectory(tempDir.toString());
    LayerStore store2 = new LayerStore(config2, objectMapper, event -> {});
    store2.init();
    layerStore = store2; // ensure tearDown closes it

    assertThat(store2.getLayers()).containsKey("base");
  }

  @Test
  void addLayer_appearsInStoreAndJson() throws Exception {
    storeAndInit();
    layerStore.addLayer(layer("new-layer"));

    assertThat(layerStore.getLayers()).containsKey("new-layer");
    assertThat(tempDir.resolve("layers.json")).content().contains("new-layer");
  }

  @Test
  void changingWmsParametersIsASourceChange() throws Exception {
    List<org.lockard.xyztilecache.model.LayerChangedEvent> events =
        new java.util.concurrent.CopyOnWriteArrayList<>();
    layerStore =
        new LayerStore(
            configuration,
            objectMapper,
            e -> events.add((org.lockard.xyztilecache.model.LayerChangedEvent) e));
    layerStore.init();
    layerStore.addLayer(wms("roads"));
    LayerProps changed = wmsProperties("rivers");
    layerStore.updateLayer("wms", changed.toLayer());
    LayerProps renamed = wmsProperties("rivers");
    renamed.setAttribution("© someone");
    layerStore.updateLayer("wms", renamed.toLayer());

    assertThat(events)
        .extracting(org.lockard.xyztilecache.model.LayerChangedEvent::kind)
        .containsSubsequence(
            org.lockard.xyztilecache.model.LayerChangedEvent.Kind.UPDATED_SOURCE,
            org.lockard.xyztilecache.model.LayerChangedEvent.Kind.UPDATED_METADATA);
  }

  private static Layer wms(String wmsLayers) {
    return wmsProperties(wmsLayers).toLayer();
  }

  private static LayerProps wmsProperties(String wmsLayers) {
    LayerProps l = new LayerProps();
    l.setName("wms");
    l.setSourceType(Layer.SourceType.WMS);
    l.setUrlTemplate("https://example.com/wms");
    l.setWmsLayers(wmsLayers);
    return l;
  }

  @Test
  void addLayer_throwsForDuplicateName() throws Exception {
    storeAndInit();
    assertThatThrownBy(() -> layerStore.addLayer(layer("base")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("already exists");
  }

  @Test
  void addLayer_throwsForBlankName() throws Exception {
    storeAndInit();
    LayerProps bad = new LayerProps();
    bad.setName("");
    bad.setUrlTemplate("https://example.com/{z}/{x}/{y}.png");
    assertThatThrownBy(() -> layerStore.addLayer(bad.toLayer()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void updateLayer_replacesInStoreAndJson() throws Exception {
    storeAndInit();
    LayerProps updated = layerProperties("base");
    updated.setMaxZoom(10);
    layerStore.updateLayer("base", updated.toLayer());

    assertThat(layerStore.getLayers().get("base").maxZoom()).isEqualTo(10);
    assertThat(tempDir.resolve("layers.json")).content().contains("base");
  }

  @Test
  void updateLayer_throwsForUnknownName() throws Exception {
    storeAndInit();
    assertThatThrownBy(() -> layerStore.updateLayer("missing", layer("missing")))
        .isInstanceOf(NoSuchElementException.class);
  }

  @Test
  void removeLayer_removesFromStore() throws Exception {
    storeAndInit();
    layerStore.removeLayer("base");
    assertThat(layerStore.getLayers()).doesNotContainKey("base");
  }

  @Test
  void removeLayer_throwsForUnknownName() throws Exception {
    storeAndInit();
    assertThatThrownBy(() -> layerStore.removeLayer("missing"))
        .isInstanceOf(NoSuchElementException.class);
  }

  @Test
  void syncLayers_noopWhenFileUnchanged() throws Exception {
    storeAndInit();
    int sizeBefore = layerStore.getLayers().size();
    // File has not changed — syncLayers should return immediately with no side effects
    layerStore.syncLayers();
    assertThat(layerStore.getLayers()).hasSize(sizeBefore);
  }

  @Test
  void syncLayers_noEventPublishedWhenLayerIsUnchanged() throws Exception {
    var eventCount = new java.util.concurrent.atomic.AtomicInteger();
    layerStore = new LayerStore(configuration, objectMapper, e -> eventCount.incrementAndGet());
    layerStore.init();

    // Write the same layer list back — no meaningful change
    objectMapper
        .writerWithDefaultPrettyPrinter()
        .writeValue(tempDir.resolve("layers.json").toFile(), List.of(layer("base")));
    Files.setLastModifiedTime(
        tempDir.resolve("layers.json"),
        java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 1000));

    layerStore.syncLayers();
    assertThat(eventCount.get()).isZero();
  }

  @Test
  void syncLayers_picksUpExternallyWrittenChange() throws Exception {
    storeAndInit();
    assertThat(layerStore.getLayers()).doesNotContainKey("new-layer");

    // Simulate another instance writing a new layer to the file
    objectMapper
        .writerWithDefaultPrettyPrinter()
        .writeValue(
            tempDir.resolve("layers.json").toFile(), List.of(layer("base"), layer("new-layer")));
    // Force a future mtime so the change is detected regardless of filesystem resolution
    Files.setLastModifiedTime(
        tempDir.resolve("layers.json"),
        java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 1000));

    layerStore.syncLayers();
    assertThat(layerStore.getLayers()).containsKey("new-layer");
  }

  @Test
  void syncLayers_reportsEveryDifferenceAsARemoteEvent() throws Exception {
    List<org.lockard.xyztilecache.model.LayerChangedEvent> events =
        new java.util.concurrent.CopyOnWriteArrayList<>();
    layerStore =
        new LayerStore(
            configuration,
            objectMapper,
            e -> events.add((org.lockard.xyztilecache.model.LayerChangedEvent) e));
    layerStore.init();
    layerStore.addLayer(TestLayers.xyz("renamed", "http://a.example/{z}/{x}/{y}.png"));
    layerStore.addLayer(TestLayers.xyz("resourced", "http://a.example/{z}/{x}/{y}.png"));
    layerStore.addLayer(TestLayers.xyz("untouched", "http://a.example/{z}/{x}/{y}.png"));
    events.clear();

    // Another instance: "base" removed, one layer renamed, one given another URL, one added.
    objectMapper
        .writerWithDefaultPrettyPrinter()
        .writeValue(
            tempDir.resolve("layers.json").toFile(),
            List.of(
                TestLayers.xyzLayer(
                    "renamed",
                    "Another name",
                    "http://a.example/{z}/{x}/{y}.png",
                    null,
                    22,
                    0,
                    0,
                    List.of(),
                    List.of(),
                    java.util.Map.of(),
                    null),
                TestLayers.xyz("resourced", "http://b.example/{z}/{x}/{y}.png"),
                TestLayers.xyz("untouched", "http://a.example/{z}/{x}/{y}.png"),
                TestLayers.xyz("added", "http://a.example/{z}/{x}/{y}.png")));
    Files.setLastModifiedTime(
        tempDir.resolve("layers.json"),
        java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 1000));

    layerStore.syncLayers();

    assertThat(events).allMatch(org.lockard.xyztilecache.model.LayerChangedEvent::remote);
    assertThat(events)
        .extracting(e -> e.layerId() + " " + e.kind())
        .containsExactlyInAnyOrder(
            "base REMOVED", "renamed UPDATED_METADATA", "resourced UPDATED_SOURCE", "added ADDED");
    assertThat(events)
        .filteredOn(e -> e.layerId().equals("resourced"))
        .singleElement()
        .satisfies(
            e -> {
              assertThat(e.before().urlTemplate()).startsWith("http://a.example");
              assertThat(e.after().urlTemplate()).startsWith("http://b.example");
              assertThat(e.filesObsolete()).isFalse();
            });
  }

  @Test
  void contentChanged_reachesAnotherInstanceOnce_andNotTheOneThatAnnouncedIt() throws Exception {
    List<String> seenByA = new java.util.concurrent.CopyOnWriteArrayList<>();
    List<String> seenByB = new java.util.concurrent.CopyOnWriteArrayList<>();
    layerStore = new LayerStore(configuration, objectMapper, e -> seenByA.add(describe(e)));
    layerStore.init();
    LayerStore b = new LayerStore(configuration, objectMapper, e -> seenByB.add(describe(e)));
    b.init();
    try {
      layerStore.contentChanged("base");
      layerStore.contentChanged("no-such-layer");
      assertThat(seenByA).containsExactly("base CONTENT_CHANGED local");

      layerStore.syncLayers();
      b.syncLayers();
      b.syncLayers();
      assertThat(seenByA).containsExactly("base CONTENT_CHANGED local");
      assertThat(seenByB).containsExactly("base CONTENT_CHANGED remote");

      layerStore.contentChanged("base");
      b.syncLayers();
      assertThat(seenByB).hasSize(2);

      // An instance that starts afterwards opens what is there: nothing to announce.
      List<String> seenByC = new java.util.concurrent.CopyOnWriteArrayList<>();
      LayerStore c = new LayerStore(configuration, objectMapper, e -> seenByC.add(describe(e)));
      c.init();
      try {
        c.syncLayers();
        assertThat(seenByC).isEmpty();
      } finally {
        c.close();
      }
    } finally {
      b.close();
    }
  }

  private static String describe(Object event) {
    var e = (org.lockard.xyztilecache.model.LayerChangedEvent) event;
    return e.layerId() + " " + e.kind() + (e.remote() ? " remote" : " local");
  }

  @Test
  void addLayer_throwsForBlankUrlTemplate() throws Exception {
    storeAndInit();
    LayerProps bad = new LayerProps();
    bad.setName("valid-name");
    bad.setUrlTemplate("");
    assertThatThrownBy(() -> layerStore.addLayer(bad.toLayer()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void addLayer_throwsForNullUrlTemplate() throws Exception {
    storeAndInit();
    LayerProps bad = new LayerProps();
    bad.setName("valid-name");
    assertThatThrownBy(() -> layerStore.addLayer(bad.toLayer()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void close_isIdempotent() throws Exception {
    storeAndInit();
    layerStore.close(); // first close — channel open
    layerStore.close(); // second close — channel already closed, must not throw
    layerStore = null; // prevent tearDown from closing a third time
  }

  @Test
  void addLayer_acceptsLocalSourceWithoutUrlTemplate() throws Exception {
    storeAndInit();
    LayerProps local = new LayerProps();
    local.setName("local-orthophoto");
    local.setSourceType(Layer.SourceType.LOCAL);
    layerStore.addLayer(local.toLayer());
    assertThat(layerStore.getLayers()).containsKey("local-orthophoto");
    assertThat(layerStore.getLayers().get("local-orthophoto").sourceType())
        .isEqualTo(Layer.SourceType.LOCAL);
  }

  @Test
  void writtenJsonDoesNotContainRuntimeStats() throws Exception {
    storeAndInit();
    String json = Files.readString(tempDir.resolve("layers.json"));
    assertThat(json).doesNotContain("cachedTiles").doesNotContain("tilesServed");
  }
}
