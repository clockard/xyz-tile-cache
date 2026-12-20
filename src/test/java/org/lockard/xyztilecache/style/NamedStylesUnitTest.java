package org.lockard.xyztilecache.style;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.lockard.xyztilecache.TestLayers;
import org.lockard.xyztilecache.model.StyleLayer;
import tools.jackson.databind.json.JsonMapper;

/** Named styles (STYLE variants, PMTiles flavors) without Spring. */
class NamedStylesUnitTest {

  static StyleLayer layer(Map<String, String> styles) {
    return TestLayers.styleLayer(
        "s",
        "S",
        "https://h/style.json",
        null,
        0,
        0,
        null,
        0,
        0,
        0,
        null,
        null,
        null,
        null,
        styles);
  }

  @Test
  void styleNames_validated() {
    assertThat(StyleLayer.isValidStyleName("topo")).isTrue();
    assertThat(StyleLayer.isValidStyleName("Topo")).isFalse();
    assertThat(StyleLayer.isValidStyleName(null)).isFalse();
    assertThatThrownBy(() -> layer(Map.of("default", "?a=1")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> layer(Map.of("Bad Name", "?a=1")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> layer(Map.of("topo", " ")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(layer(null).styles()).isEmpty();
    // Kept sorted, and a change of variants means a re-import.
    assertThat(layer(Map.of("b", "?b", "a", "?a")).styles().keySet()).containsExactly("a", "b");
    assertThat(layer(Map.of("a", "?a")).sameStyleAs(layer(Map.of("a", "?a")))).isTrue();
    assertThat(layer(Map.of("a", "?a")).sameStyleAs(layer(Map.of()))).isFalse();
    assertThat(layer(Map.of("a", "?a")).withId("t").styles()).containsKey("a");
  }

  @Test
  void manifest_variantsAndAllSources() {
    StyleSource shared = new StyleSource("vec", "https://h/{z}/{x}/{y}.pbf", null, 14, null);
    StyleSource own = new StyleSource("extra", "https://e/{z}/{x}/{y}.png", null, 10, null);
    StyleManifest variant =
        new StyleManifest(Map.of("v", shared, "x", own), null, null, null, null, false, null, null);
    StyleManifest root =
        new StyleManifest(
            Map.of("vector", shared),
            null,
            null,
            null,
            null,
            false,
            null,
            "now",
            Map.of("alt", variant));
    assertThat(root.variant(null)).contains(root);
    assertThat(root.variant(null)).contains(root);
    assertThat(root.variant("alt")).contains(variant);
    assertThat(root.variant("nope")).isEmpty();
    assertThat(root.allSources()).extracting(StyleSource::dir).containsExactly("vec", "extra");
    assertThat(root.sourceByDir("extra")).contains(own);
  }

  @Test
  void formatOf_mapsRenderedExtensions() {
    assertThat(TileRenderer.formatOf("png")).isEqualTo("png");
    assertThat(TileRenderer.formatOf("WEBP")).isEqualTo("webp");
    assertThat(TileRenderer.formatOf("jpeg")).isEqualTo("jpg");
    assertThat(TileRenderer.formatOf("jpg")).isEqualTo("jpg");
    assertThat(TileRenderer.formatOf("mvt")).isNull();
    assertThat(TileRenderer.formatOf(null)).isNull();
  }

  @Test
  void resolve_queryOnlyReference_keepsThePath() {
    assertThat(StyleSourceRules.resolve("https://h/a/style.json", "?view=topo"))
        .isEqualTo("https://h/a/style.json?view=topo");
    assertThat(StyleSourceRules.resolve("https://h/a/style.json?unit=m", "?view=topo"))
        .isEqualTo("https://h/a/style.json?view=topo");
    assertThat(StyleSourceRules.resolve("https://h/a/style.json#x", "?view=topo"))
        .isEqualTo("https://h/a/style.json?view=topo");
    assertThat(StyleSourceRules.resolve("https://h/a/style.json", "other.json"))
        .isEqualTo("https://h/a/other.json");
  }

  @Test
  void basemapSchema_detectedFromVectorLayers() {
    var flavors = new ProtomapsFlavors(null, null, null, JsonMapper.builder().build());
    byte[] basemap =
        ("{\"vector_layers\":[{\"id\":\"earth\"},{\"id\":\"water\"},{\"id\":\"roads\"},"
                + "{\"id\":\"places\"}]}")
            .getBytes(StandardCharsets.UTF_8);
    assertThat(flavors.isBasemapSchema(basemap)).isTrue();
    assertThat(flavors.isBasemapSchema("{\"vector_layers\":[{\"id\":\"earth\"}]}".getBytes()))
        .isFalse();
    assertThat(flavors.isBasemapSchema("not json".getBytes())).isFalse();
  }

  @Test
  void flavors_neverForAStyleLayersPmtilesSource() {
    // Its directory is not a layer directory, so asking would fail; its style draws it anyway.
    var flavors = new ProtomapsFlavors(null, null, null, JsonMapper.builder().build());
    var sub =
        TestLayers.pmtilesLayer(
            "chart/sources/pm", "pm", "https://h/a.pmtiles", null, 14, 0, 0, List.of(), List.of());
    assertThat(flavors.flavors(sub)).isEmpty();
  }

  @Test
  void unknownStyle_messageListsWhatExists() {
    assertThat(new UnknownStyleException("l", "x", List.of()).getMessage())
        .contains("no predefined styles");
    assertThat(new UnknownStyleException("l", "x", List.of("a", "b")).getMessage())
        .contains("no style 'x'")
        .contains("Available: a, b.");
  }

  @Test
  void variantPaths_rejectUnsafeNames() {
    Path root = Path.of("/tmp/layer");
    assertThat(StyleFiles.variantIn(root, "topo")).isEqualTo(root.resolve("styles/topo"));
    assertThatThrownBy(() -> StyleFiles.variantIn(root, "../x"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> StyleFiles.variantIn(root, "default"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void paths_neverEscapeTheirRoot() {
    Path root = Path.of("/tmp/layer");
    assertThatThrownBy(() -> StyleFiles.inside(root, root.resolve("../other")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> StyleFiles.inside(root, root))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(StyleFiles.inside(root, root.resolve("fonts/./a.pbf")))
        .isEqualTo(Path.of("/tmp/layer/fonts/a.pbf"));
    assertThatThrownBy(() -> StyleFiles.fontIn(root, "..", "0-255"))
        .isInstanceOf(IllegalArgumentException.class);

    var config = new org.lockard.xyztilecache.config.XyzConfiguration();
    config.setBaseTileDirectory("/tmp/base");
    var storage =
        new org.lockard.xyztilecache.cache.TileStorage(
            config,
            org.mockito.Mockito.mock(org.lockard.xyztilecache.store.TileInventoryStore.class),
            org.mockito.Mockito.mock(org.lockard.xyztilecache.cache.CacheEvictionService.class));
    var files = new StyleFiles(storage, JsonMapper.builder().build());
    assertThat(files.layerDir("chart")).isEqualTo(Path.of("/tmp/base/chart"));
    for (String bad : new String[] {"..", "../etc", "a/b", "", "."}) {
      assertThatThrownBy(() -> files.layerDir(bad))
          .as(bad)
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThatThrownBy(() -> files.layerDir(null)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void placeholderPattern_linearOnUnclosedBraces() {
    String hostile = "{" + "{|".repeat(50_000);
    org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
        java.time.Duration.ofSeconds(2),
        () -> {
          var m = StyleSourceRules.PLACEHOLDER.matcher(hostile);
          while (m.find()) {
            // nothing: the scan itself must finish quickly
          }
        });
    var m = StyleSourceRules.PLACEHOLDER.matcher("https://h/{z}/{x}/{y}.png?k={key}");
    java.util.List<String> found = new java.util.ArrayList<>();
    while (m.find()) found.add(m.group(1));
    assertThat(found).containsExactly("z", "x", "y", "key");
  }
}
