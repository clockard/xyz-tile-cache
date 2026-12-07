package org.lockard.xyztilecache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.lockard.xyztilecache.cache.TileLayerResolver;
import org.lockard.xyztilecache.config.LayerProperties;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.model.StyleManifest;
import org.lockard.xyztilecache.model.StyleSource;
import org.lockard.xyztilecache.model.TileSourceInfo;
import org.lockard.xyztilecache.model.XyzLayer;
import org.lockard.xyztilecache.security.RenderTokenAuthFilter;
import org.lockard.xyztilecache.service.StyleFiles;
import org.lockard.xyztilecache.store.LayerStore;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

class StyleLayerUnitTest {

  private static final JsonMapper MAPPER =
      JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES).build();

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void defaultsAndValidation() {
    var l = new StyleLayer("s", "S", "https://x/style.json", null, 0, 0, null, 0, 0, 0, null, null);
    assertThat(l.format()).isEqualTo("png");
    assertThat(l.tileSize()).isEqualTo(256);
    assertThat(l.scale()).isEqualTo(1);
    assertThat(l.maxZoom()).isEqualTo(22);
    assertThat(l.tileFileExtension()).isEqualTo("png");
    assertThat(l.sourceType()).isEqualTo(Layer.SourceType.STYLE);
    assertThat(l.withId("q").id()).isEqualTo("q");
    assertThat(new StyleLayer("s", "S", "u", "jpeg", 512, 2, null, 0, 0, 0, null, null).format())
        .isEqualTo("jpg");
    assertThatThrownBy(() -> new StyleLayer("s", "S", "u", "gif", 0, 0, null, 0, 0, 0, null, null))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void subSourcesExpireLikeTheirStyleLayer() {
    var parent =
        new StyleLayer("s", "S", "https://x/style.json", null, 0, 0, null, 0, 0, 90, null, null);
    var xyz = new StyleSource("v", "https://x/{z}/{x}/{y}.pbf", null, 14, null);
    var pmtiles = new StyleSource("p", "https://x/a.pmtiles", null, 14, null, StyleSource.PMTILES);
    assertThat(xyz.toTileLayer(parent).tileExpirationMinutes()).isEqualTo(90);
    assertThat(pmtiles.toTileLayer(parent).tileExpirationMinutes()).isEqualTo(90);
  }

  @Test
  void jsonRoundTrip() throws Exception {
    var l =
        new StyleLayer(
            "s",
            "S",
            "https://x/s.json?view=topo",
            "webp",
            512,
            2,
            "A",
            18,
            0,
            0,
            List.of("u"),
            List.of());
    Layer read = MAPPER.readValue(MAPPER.writeValueAsString(l), Layer.class);
    assertThat(read).isEqualTo(l);
  }

  @Test
  void excludedSources_roundTripAndDecideReimport() throws Exception {
    var a =
        new StyleLayer(
            "s",
            "S",
            "https://x/s.json",
            null,
            0,
            0,
            null,
            0,
            0,
            0,
            null,
            null,
            List.of("osm", "dem"));
    Layer read = MAPPER.readValue(MAPPER.writeValueAsString(a), Layer.class);
    assertThat(read).isEqualTo(a);
    var reordered =
        new StyleLayer(
            "s",
            "Renamed",
            "https://x/s.json",
            "webp",
            0,
            0,
            null,
            0,
            0,
            0,
            null,
            null,
            List.of("dem", "osm"));
    assertThat(a.sameStyleAs(reordered)).isTrue();
    var fewer = new StyleLayer("s", "S", "https://x/s.json", null, 0, 0, null, 0, 0, 0, null, null);
    assertThat(fewer.excludedSources()).isEmpty();
    assertThat(a.sameStyleAs(fewer)).isFalse();
    assertThat(fewer.sameStyleAs(fewer.withId("t"))).isTrue();
    var otherUrl =
        new StyleLayer("s", "S", "https://x/t.json", null, 0, 0, null, 0, 0, 0, null, null);
    assertThat(fewer.sameStyleAs(otherUrl)).isFalse();
  }

  @Test
  void excludedLayers_roundTrip_andDoNotForceReimport() throws Exception {
    var l =
        new StyleLayer(
            "s",
            "S",
            "https://x/s.json",
            null,
            0,
            0,
            null,
            0,
            0,
            0,
            null,
            null,
            List.of("osm"),
            List.of("background", "land_area"));
    assertThat(MAPPER.readValue(MAPPER.writeValueAsString(l), Layer.class)).isEqualTo(l);
    var withoutLayers =
        new StyleLayer(
            "s", "S", "https://x/s.json", null, 0, 0, null, 0, 0, 0, null, null, List.of("osm"));
    assertThat(withoutLayers.excludedLayers()).isEmpty();
    // Layers are left out when the style is served: no re-import needed.
    assertThat(l.sameStyleAs(withoutLayers)).isTrue();
    assertThat(l.withId("t").excludedLayers()).containsExactly("background", "land_area");
  }

  @Test
  void yamlProperties_buildStyleLayer() {
    var p = new LayerProperties();
    p.setSourceType(Layer.SourceType.STYLE);
    p.setId("chart");
    p.setName("Chart");
    p.setUrlTemplate("https://x/style.json");
    p.setFormat("webp");
    p.setTileSize(512);
    p.setScale(2);
    p.setExcludedSources(List.of("osm"));
    p.setExcludedLayers(List.of("background"));
    var l = (StyleLayer) p.toLayer();
    assertThat(l.excludedSources()).containsExactly("osm");
    assertThat(p.getExcludedSources()).containsExactly("osm");
    assertThat(l.excludedLayers()).containsExactly("background");
    assertThat(p.getExcludedLayers()).containsExactly("background");
    assertThat(l.urlTemplate()).isEqualTo("https://x/style.json");
    assertThat(l.format()).isEqualTo("webp");
    assertThat(l.tileSize()).isEqualTo(512);
    assertThat(l.scale()).isEqualTo(2);
  }

  @Test
  void compositeIds() {
    assertThat(StyleSource.compositeId("chart", "dem")).isEqualTo("chart/sources/dem");
    assertThat(StyleSource.parseCompositeId("chart/sources/dem"))
        .hasValueSatisfying(
            p -> {
              assertThat(p[0]).isEqualTo("chart");
              assertThat(p[1]).isEqualTo("dem");
            });
    assertThat(StyleSource.parseCompositeId("chart")).isEmpty();
    assertThat(StyleSource.parseCompositeId("chart/sources/../x")).isEmpty();
    assertThat(StyleSource.parseCompositeId(null)).isEmpty();
  }

  @Test
  void resolver_buildsSubSourceLayerFromManifest() {
    LayerStore store = mock(LayerStore.class);
    StyleFiles files = mock(StyleFiles.class);
    var parent =
        new StyleLayer(
            "chart", "Chart", "u", null, 0, 0, null, 0, 0, 0, List.of("alice"), List.of());
    var info = new TileSourceInfo(4, null, null, null, null, null, "pbf");
    var manifest =
        new StyleManifest(
            Map.of(
                "seascape-vector",
                new StyleSource("seascape-vector", "https://up/{z}/{x}/{y}", "A", 15, info)),
            Map.of(),
            null,
            List.of(),
            Map.of(),
            false,
            List.of(),
            null);
    when(store.getLayers()).thenReturn(Map.of("chart", parent));
    when(files.manifest("chart")).thenReturn(Optional.of(manifest));
    var resolver = new TileLayerResolver(store, files);

    var sub = (XyzLayer) resolver.resolve("chart/sources/seascape-vector").orElseThrow();
    assertThat(sub.effectiveId()).isEqualTo("chart/sources/seascape-vector");
    assertThat(sub.tileFileExtension()).isEqualTo("pbf");
    assertThat(sub.effectiveMinZoom()).isEqualTo(4);
    assertThat(sub.maxZoom()).isEqualTo(15);
    assertThat(sub.allowedUsers()).containsExactly("alice");
    assertThat(resolver.resolve("chart/sources/nope")).isEmpty();
    assertThat(resolver.resolve("other/sources/x")).isEmpty();
    assertThat(resolver.resolve("chart")).containsSame(parent);
    assertThat(resolver.ownerId("chart/sources/seascape-vector")).isEqualTo("chart");
    assertThat(resolver.ownerId("plain")).isEqualTo("plain");
    assertThat(new TileLayerResolver(store, null).resolve("chart/sources/seascape-vector"))
        .isEmpty();
  }

  @Test
  void tokenFilter_onlyGetWithMatchingToken() throws Exception {
    var filter = new RenderTokenAuthFilter("tok");
    assertThat(authenticate(filter, "GET", "tok")).isTrue();
    assertThat(authenticate(filter, "HEAD", "tok")).isTrue();
    assertThat(authenticate(filter, "GET", "nope")).isFalse();
    assertThat(authenticate(filter, "GET", null)).isFalse();
    assertThat(authenticate(filter, "POST", "tok")).isFalse();
    assertThat(authenticate(new RenderTokenAuthFilter(""), "GET", "")).isFalse();
  }

  private static boolean authenticate(RenderTokenAuthFilter filter, String method, String token)
      throws Exception {
    SecurityContextHolder.clearContext();
    var req = new MockHttpServletRequest(method, "/layers/x/style.json");
    if (token != null) req.setParameter("renderToken", token);
    filter.doFilter(req, new MockHttpServletResponse(), new MockFilterChain());
    var auth = SecurityContextHolder.getContext().getAuthentication();
    return auth != null && "renderer".equals(auth.getPrincipal());
  }
}
