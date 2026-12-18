package org.lockard.xyztilecache.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.lockard.xyztilecache.TestLayers;
import org.lockard.xyztilecache.model.StyleManifest;
import org.lockard.xyztilecache.model.StyleSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class StyleRewriterTest {

  private static final JsonMapper MAPPER = JsonMapper.builder().build();
  private static final String BASE = "http://cache:8383";

  private static ObjectNode seascape() throws Exception {
    try (InputStream in =
        StyleRewriterTest.class.getResourceAsStream("/styles/seascape-style.json")) {
      return (ObjectNode) MAPPER.readTree(in);
    }
  }

  private static StyleSource src(String dir, String ext, Integer min, int max) {
    return new StyleSource(
        dir,
        "https://up/" + dir + "/{z}/{x}/{y}." + ext,
        "© Open Waters",
        max,
        TestLayers.tileSourceInfo(
            min, null, null, null, List.of(-180.0, -85.0, 180.0, 85.0), null));
  }

  private static StyleManifest manifest(
      Map<String, StyleSource> sources, Map<String, String> sprites, boolean spriteArray) {
    return new StyleManifest(
        sources,
        Map.of(),
        "https://up/fonts/{fontstack}/{range}.pbf",
        List.of("Noto Sans Medium"),
        sprites,
        spriteArray,
        List.of(),
        "2026-12-05T00:00:00Z");
  }

  @Test
  void tileSources_pointAtCacheWithLayerZoomRange() throws Exception {
    ObjectNode upstream = seascape();
    ObjectNode out =
        StyleRewriter.rewrite(
            upstream,
            "seascape",
            manifest(
                Map.of(
                    "seascape-dem", src("seascape-dem", "webp", null, 18),
                    "seascape-vector", src("seascape-vector", "pbf", 4, 15)),
                Map.of(),
                false),
            new StyleRewriter.Target(BASE, Map.of()));

    JsonNode dem = out.path("sources").path("seascape-dem");
    assertThat(dem.path("url").isMissingNode()).isTrue();
    assertThat(dem.path("tiles").get(0).asString())
        .isEqualTo(BASE + "/layers/seascape/sources/seascape-dem/{z}/{x}/{y}.webp");
    assertThat(dem.path("maxzoom").asInt()).isEqualTo(18);
    // Source settings MapLibre needs and TileJSON does not carry are kept.
    assertThat(dem.path("encoding").asString()).isEqualTo("terrarium");
    assertThat(dem.path("tileSize").asInt()).isEqualTo(512);

    JsonNode vec = out.path("sources").path("seascape-vector");
    assertThat(vec.path("minzoom").asInt()).isEqualTo(4);
    assertThat(vec.path("attribution").asString()).isEqualTo("© Open Waters");

    assertThat(out.path("glyphs").asString())
        .isEqualTo(BASE + "/layers/seascape/fonts/{fontstack}/{range}.pbf");
    // Layers (and their expressions) are untouched; the input is not modified.
    assertThat(out.path("layers")).isEqualTo(upstream.path("layers"));
    assertThat(upstream.path("sources").path("seascape-dem").path("url").asString())
        .startsWith("https://tiles.openwaters.io/");
  }

  @Test
  void query_isAppendedToEveryUrl() throws Exception {
    ObjectNode out =
        StyleRewriter.rewrite(
            seascape(),
            "seascape",
            manifest(
                Map.of("seascape-dem", src("seascape-dem", "webp", null, 18)),
                Map.of("default", "https://up/sprite"),
                false),
            new StyleRewriter.Target(BASE, Map.of("renderToken", "a b")));
    assertThat(out.path("sources").path("seascape-dem").path("tiles").get(0).asString())
        .endsWith(".webp?renderToken=a+b");
    assertThat(out.path("glyphs").asString()).endsWith("{range}.pbf?renderToken=a+b");
    assertThat(out.path("sprite").asString())
        .isEqualTo(BASE + "/layers/seascape/sprite/default?renderToken=a+b");
  }

  @Test
  void sourcesNotInManifest_areLeftAsUpstream() throws Exception {
    ObjectNode out =
        StyleRewriter.rewrite(
            seascape(),
            "seascape",
            manifest(Map.of(), Map.of(), false),
            new StyleRewriter.Target(BASE, Map.of()));
    // e.g. pmtiles:// sources, which the renderer reads directly
    assertThat(out.path("sources").path("seascape-dem").path("url").asString())
        .startsWith("https://tiles.openwaters.io/");
  }

  @Test
  void spriteArray_keepsIdsAndOrder() throws Exception {
    ObjectNode upstream = seascape();
    var arr = upstream.putArray("sprite");
    arr.addObject().put("id", "default").put("url", "https://up/a");
    arr.addObject().put("id", "extra").put("url", "https://up/b");
    ObjectNode out =
        StyleRewriter.rewrite(
            upstream,
            "s",
            manifest(Map.of(), Map.of("default", "https://up/a", "extra", "https://up/b"), true),
            new StyleRewriter.Target(BASE, Map.of()));
    assertThat(out.path("sprite").get(0).path("id").asString()).isEqualTo("default");
    assertThat(out.path("sprite").get(1).path("url").asString())
        .isEqualTo(BASE + "/layers/s/sprite/extra");
  }

  @Test
  void excludedLayers_areLeftOut_restKeepsOrder() throws Exception {
    ObjectNode upstream = seascape();
    ObjectNode out =
        StyleRewriter.rewrite(
            upstream,
            "seascape",
            manifest(Map.of(), Map.of(), false),
            new StyleRewriter.Target(BASE, Map.of()),
            java.util.Set.of("osm-base", "soundings"));
    List<String> ids = new java.util.ArrayList<>();
    out.path("layers").forEach(l -> ids.add(l.path("id").asString()));
    List<String> expected = new java.util.ArrayList<>();
    upstream.path("layers").forEach(l -> expected.add(l.path("id").asString()));
    expected.removeAll(List.of("osm-base", "soundings"));
    assertThat(ids).isEqualTo(expected);
    assertThat(upstream.path("layers").size()).isEqualTo(expected.size() + 2); // input untouched
  }

  @Test
  void fontstacks_seascape() throws Exception {
    assertThat(StyleRewriter.fontstacks(seascape()))
        .containsExactly("Noto Sans Medium", "Noto Sans Medium Italic");
  }

  @Test
  void fontstacks_expressionsAndLegacyStops() throws Exception {
    JsonNode style =
        MAPPER.readTree(
            """
            {"layers": [
              {"layout": {"text-font": ["Open Sans Regular", "Arial Unicode MS Regular"]}},
              {"layout": {"text-font": ["step", ["zoom"], ["literal", ["A Bold"]], 10,
                                        ["literal", ["A Regular"]]]}},
              {"layout": {"text-font": ["coalesce", ["get", "font"], ["literal", ["B"]]]}},
              {"layout": {"text-font": {"stops": [[5, ["C"]], [10, ["D"]]]}}},
              {"layout": {"text-field": "no font"}}
            ]}
            """);
    assertThat(StyleRewriter.fontstacks(style))
        .containsExactlyInAnyOrder(
            "Open Sans Regular,Arial Unicode MS Regular", "A Bold", "A Regular", "B", "C", "D");
  }

  @Test
  void helpers_resolveAndUrls() {
    assertThat(StyleLayerService.resolve("https://h/a/style.json", "tiles/{z}/{x}/{y}.pbf"))
        .isEqualTo("https://h/a/tiles/{z}/{x}/{y}.pbf");
    assertThat(StyleLayerService.resolve("https://h/a/style.json", "/f/{fontstack}/{range}.pbf"))
        .isEqualTo("https://h/f/{fontstack}/{range}.pbf");
    assertThat(StyleLayerService.resolve("https://h/a/s.json", "https://o/x"))
        .isEqualTo("https://o/x");
    assertThat(StyleLayerService.glyphUrl("https://h/{fontstack}/{range}.pbf", "A B,C", "0-255"))
        .isEqualTo("https://h/A%20B%2CC/0-255.pbf");
    assertThat(StyleLayerService.spriteUrl("https://h/sprite?key=1", "@2x.png"))
        .isEqualTo("https://h/sprite@2x.png?key=1");
    assertThat(StyleLayerService.uniqueDir("seascape dem/x", new java.util.HashSet<>()))
        .isEqualTo("seascape-dem-x");
    var used = new java.util.HashSet<String>(java.util.Set.of("a"));
    assertThat(StyleLayerService.uniqueDir("a", used)).isEqualTo("a-2");
    assertThat(StyleLayerService.uniqueDir("_x", used)).isEqualTo("s_x");
  }

  @Test
  void assetNameValidation() {
    assertThat(StyleFiles.isSafeFontstack("Noto Sans Medium,Arial")).isTrue();
    assertThat(StyleFiles.isSafeFontstack("../etc")).isFalse();
    assertThat(StyleFiles.isSafeFontstack("a/b")).isFalse();
    assertThat(StyleFiles.isValidRange("256-511")).isTrue();
    assertThat(StyleFiles.isValidRange("1-256")).isFalse();
    assertThat(StyleFiles.isValidRange("65536-65791")).isFalse();
    assertThat(StyleFiles.isSafeDataFile("pts.geojson")).isTrue();
    assertThat(StyleFiles.isSafeDataFile("../pts.geojson")).isFalse();
  }
}
