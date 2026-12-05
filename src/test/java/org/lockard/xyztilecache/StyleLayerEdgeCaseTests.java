package org.lockard.xyztilecache;

import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.notFound;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.serverError;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.io.File;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.service.StyleFiles;
import org.lockard.xyztilecache.store.LayerStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/** Startup import of configured STYLE layers, lazy glyphs and the less common source shapes. */
@SpringBootTest
@AutoConfigureMockMvc
class StyleLayerEdgeCaseTests {

  @TempDir static File tileDir;

  @RegisterExtension
  static WireMockExtension wireMock =
      WireMockExtension.newInstance()
          .options(wireMockConfig().dynamicPort().gzipDisabled(true))
          // The startup import runs asynchronously against the stub registered in props(); a
          // per-test reset could remove it before the import reads it.
          .resetOnEachTest(false)
          .build();

  static final byte[] MVT = {0x1a, 0x02, 0x08, 0x01};

  @Autowired MockMvc mvc;
  @Autowired LayerStore layerStore;
  @Autowired StyleFiles styleFiles;

  static String startupStyle() {
    return """
        {"version": 8, "name": "Startup", "glyphs": "%1$s/f/{fontstack}/{range}.pbf",
         "sources": {"r": {"type": "raster", "tileSize": 256, "minzoom": 2, "maxzoom": 9,
                           "bounds": [-10, -10, 10, 10], "attribution": "A",
                           "tiles": ["/r/{z}/{x}/{y}.png"]},
                     "blocked": {"type": "raster", "tiles": ["https://tiles.blocked.example/{z}/{x}/{y}.png"]},
                     "blockedjson": {"type": "vector", "url": "https://cdn.blocked.example/tiles.json"}},
         "layers": [{"id": "r", "type": "raster", "source": "r"},
                    {"id": "t", "type": "symbol", "source": "r",
                     "layout": {"text-font": ["Lazy Font"], "text-field": "x"}}]}
        """
        .formatted(wireMock.baseUrl());
  }

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry registry) {
    wireMock.stubFor(WireMock.get("/startup/style.json").willReturn(okJson(startupStyle())));
    registry.add("xyz.baseTileDirectory", () -> tileDir.getAbsolutePath());
    registry.add("xyz.styles.prefetchGlyphs", () -> "false");
    registry.add("xyz.styles.importOnStartup", () -> "true");
    registry.add("xyz.styles.excludedSourceHosts[0]", () -> "blocked.example");
    // Layers from config: imported after startup because they have no stored style yet.
    registry.add("xyz.layers[0].id", () -> "startup");
    registry.add("xyz.layers[0].name", () -> "Startup style");
    registry.add("xyz.layers[0].sourceType", () -> "STYLE");
    registry.add("xyz.layers[0].urlTemplate", () -> wireMock.baseUrl() + "/startup/style.json");
    registry.add("xyz.layers[0].format", () -> "webp");
    registry.add("xyz.layers[0].tileSize", () -> "512");
    registry.add("xyz.layers[0].scale", () -> "2");
    registry.add("xyz.layers[1].id", () -> "broken");
    registry.add("xyz.layers[1].sourceType", () -> "STYLE");
    registry.add("xyz.layers[1].urlTemplate", () -> wireMock.baseUrl() + "/missing/style.json");
  }

  static RequestPostProcessor admin() {
    return jwt()
        .jwt(j -> j.subject("admin").claim("preferred_username", "admin"))
        .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"));
  }

  private void awaitStartupImport() throws InterruptedException {
    for (int i = 0; i < 200 && styleFiles.manifest("startup").isEmpty(); i++) {
      styleFiles.invalidate("startup");
      Thread.sleep(50);
    }
    assertThat(styleFiles.manifest("startup")).isPresent();
  }

  @Test
  void configuredLayer_importedAtStartup_withInlineTilesAndExclusions() throws Exception {
    awaitStartupImport();
    var m = styleFiles.manifest("startup").orElseThrow();
    assertThat(m.sources()).containsOnlyKeys("r");
    assertThat(m.warnings()).hasSize(2).allMatch(w -> w.contains("excluded"));
    var r = m.sources().get("r");
    assertThat(r.urlTemplate()).isEqualTo(wireMock.baseUrl() + "/r/{z}/{x}/{y}.png");
    assertThat(r.maxZoom()).isEqualTo(9);
    assertThat(r.sourceInfo().minZoom()).isEqualTo(2);
    assertThat(r.sourceInfo().tileSize()).isEqualTo(256);
    assertThat(styleFiles.manifest("broken")).isEmpty();

    var layer =
        (org.lockard.xyztilecache.model.StyleLayer) layerStore.getLayer("startup").orElseThrow();
    assertThat(layer.format()).isEqualTo("webp");
    assertThat(layer.tileSize()).isEqualTo(512);
    assertThat(layer.scale()).isEqualTo(2);

    mvc.perform(get("/layers/startup/style.json"))
        .andExpect(jsonPath("$.sources.r.minzoom").value(2))
        .andExpect(jsonPath("$.sources.r.bounds[2]").value(10.0))
        .andExpect(jsonPath("$.sources.r.attribution").value("A"));
  }

  @Test
  void glyphs_fetchedLazilyAndCached() throws Exception {
    awaitStartupImport();
    wireMock.stubFor(
        WireMock.get(urlPathEqualTo("/f/Lazy%20Font/0-255.pbf"))
            .willReturn(ok().withBody(new byte[] {7})));
    wireMock.stubFor(
        WireMock.get(urlPathEqualTo("/f/Lazy%20Font/256-511.pbf")).willReturn(serverError()));
    mvc.perform(get("/layers/startup/fonts/Lazy Font/0-255.pbf"))
        .andExpect(status().isOk())
        .andExpect(content().bytes(new byte[] {7}));
    mvc.perform(get("/layers/startup/fonts/Lazy Font/0-255.pbf")).andExpect(status().isOk());
    wireMock.verify(1, getRequestedFor(urlPathEqualTo("/f/Lazy%20Font/0-255.pbf")));
    mvc.perform(get("/layers/startup/fonts/Lazy Font/256-511.pbf"))
        .andExpect(status().isBadGateway());
  }

  @Test
  void genericSources() throws Exception {
    String base = wireMock.baseUrl();
    wireMock.stubFor(
        WireMock.get("/generic/style.json")
            .willReturn(
                okJson(
                    """
                    {"version": 8, "name": "Generic",
                     "sprite": [{"id": "default", "url": "%1$s/generic/sprite"},
                                {"id": "extra", "url": "%1$s/generic/extra"}],
                     "sources": {
                       "tms": {"type": "vector", "scheme": "tms", "maxzoom": 10,
                               "tiles": ["%1$s/tms/{z}/{x}/{y}"]},
                       "quad": {"type": "raster", "tiles": ["%1$s/q/{quadkey}.png"]},
                       "keyed": {"type": "raster", "tiles": ["%1$s/k/{z}/{x}/{y}.png?key=abc"]},
                       "pts": {"type": "geojson", "data": "data/points.geojson"},
                       "inline": {"type": "geojson", "data": {"type": "FeatureCollection", "features": []}},
                       "img": {"type": "image", "url": "%1$s/img.webp", "coordinates": [[0,1],[1,1],[1,0],[0,0]]},
                       "geo404": {"type": "geojson", "data": "%1$s/nothere.geojson"},
                       "vid": {"type": "video", "urls": ["x.mp4"], "coordinates": []}
                     },
                     "layers": [
                       {"id": "a", "type": "line", "source": "tms", "source-layer": "l"},
                       {"id": "b", "type": "raster", "source": "quad"},
                       {"id": "c", "type": "circle", "source": "pts"}
                     ]}
                    """
                        .formatted(base))));
    wireMock.stubFor(
        WireMock.get("/generic/data/points.geojson")
            .willReturn(okJson("{\"type\":\"FeatureCollection\",\"features\":[]}")));
    wireMock.stubFor(
        WireMock.get(urlPathMatching("/generic/(sprite|extra)\\.json")).willReturn(okJson("{}")));
    wireMock.stubFor(
        WireMock.get(urlPathMatching("/generic/(sprite|extra)\\.png"))
            .willReturn(ok().withBody(new byte[] {1})));
    wireMock.stubFor(WireMock.get(urlPathMatching("/generic/.*@2x.*")).willReturn(notFound()));
    wireMock.stubFor(WireMock.get("/img.webp").willReturn(ok().withBody(new byte[] {9})));
    wireMock.stubFor(WireMock.get(urlPathMatching("/nothere.*")).willReturn(notFound()));
    wireMock.stubFor(WireMock.get("/tms/3/2/6").willReturn(ok().withBody(MVT)));

    mvc.perform(
            post("/layers")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"sourceType\":\"STYLE\",\"id\":\"gen\",\"urlTemplate\":\""
                        + base
                        + "/generic/style.json\"}"))
        .andExpect(status().isCreated());
    var m = styleFiles.manifest("gen").orElseThrow();
    assertThat(m.sources()).containsOnlyKeys("tms", "keyed");
    assertThat(m.sourceData()).containsOnlyKeys("pts", "img");
    assertThat(m.warnings())
        .anyMatch(w -> w.contains("'quad'"))
        .anyMatch(w -> w.contains("API key"))
        .anyMatch(w -> w.contains("'vid'"))
        .anyMatch(w -> w.contains("'geo404'"));

    // Vector source without .pbf suffix is stored and served as MVT; TMS y is flipped upstream.
    mvc.perform(get("/layers/gen/sources/tms/3/2/1.pbf"))
        .andExpect(status().isOk())
        .andExpect(header().string("Content-Type", "application/x-protobuf"));

    mvc.perform(get("/layers/gen/style.json"))
        .andExpect(jsonPath("$.sources.quad").doesNotExist())
        .andExpect(jsonPath("$.sources.vid").doesNotExist())
        .andExpect(jsonPath("$.layers[*].id", not(hasItem("b"))))
        .andExpect(jsonPath("$.sources.tms.scheme").doesNotExist())
        .andExpect(
            jsonPath("$.sources.pts.data").value("http://localhost/layers/gen/data/pts.geojson"))
        .andExpect(jsonPath("$.sources.img.url").value("http://localhost/layers/gen/data/img.webp"))
        .andExpect(jsonPath("$.sources.inline.data.type").value("FeatureCollection"))
        .andExpect(jsonPath("$.sprite[1].url").value("http://localhost/layers/gen/sprite/extra"));
    mvc.perform(get("/layers/gen/sprite/extra.png"))
        .andExpect(status().isOk())
        .andExpect(content().bytes(new byte[] {1}));
    mvc.perform(get("/layers/gen/sprite/default@2x.png")).andExpect(status().isNotFound());
    mvc.perform(get("/layers/gen/data/pts.geojson"))
        .andExpect(status().isOk())
        .andExpect(header().string("Content-Type", "application/geo+json"));
    mvc.perform(get("/layers/gen/data/img.webp")).andExpect(content().bytes(new byte[] {9}));
  }

  @Test
  void stylePreview_classifiesEverySourceShape() throws Exception {
    String base = wireMock.baseUrl();
    wireMock.stubFor(
        WireMock.get("/preview/style.json")
            .willReturn(
                okJson(
                    """
                    {"version": 8, "name": "Mixed",
                     "sources": {
                       "tj": {"type": "vector", "url": "tiles.json"},
                       "tjblocked": {"type": "vector", "url": "https://cdn.blocked.example/tiles.json"},
                       "xyz": {"type": "raster", "tiles": ["%1$s/r/{z}/{x}/{y}.png"]},
                       "quad": {"type": "raster", "tiles": ["%1$s/q/{quadkey}.png"]},
                       "pm": {"type": "vector", "url": "pmtiles://%1$s/a.pmtiles"},
                       "pmblocked": {"type": "raster-dem", "url": "pmtiles://https://x.blocked.example/a.pmtiles"},
                       "mb": {"type": "vector", "url": "mapbox://mapbox.streets"},
                       "none": {"type": "raster"},
                       "geo": {"type": "geojson", "data": "data/points.geojson"},
                       "inline": {"type": "geojson", "data": {"type": "FeatureCollection", "features": []}},
                       "img": {"type": "image", "url": "%1$s/img.png", "coordinates": []},
                       "vid": {"type": "video", "urls": ["x.mp4"], "coordinates": []}
                     },
                     "layers": [{"id": "a", "type": "line", "source": "tj", "source-layer": "l"},
                                {"id": "b", "type": "line", "source": "tj", "source-layer": "m"},
                                {"id": "bg", "type": "background"}]}
                    """
                        .formatted(base))));
    var result =
        mvc.perform(
                post("/layers/style-preview")
                    .with(admin())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"url\":\"" + base + "/preview/style.json\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.name").value("Mixed"))
            .andExpect(jsonPath("$.sources.length()").value(12))
            .andReturn()
            .getResponse()
            .getContentAsString();
    var sources = new java.util.HashMap<String, tools.jackson.databind.JsonNode>();
    tools.jackson.databind.json.JsonMapper.builder()
        .build()
        .readTree(result)
        .path("sources")
        .forEach(n -> sources.put(n.path("name").asString(), n));
    for (String ok : List.of("tj", "xyz", "pm", "geo", "inline", "img")) {
      assertThat(sources.get(ok).path("available").asBoolean()).as(ok).isTrue();
    }
    assertThat(sources.get("tj").path("layers").asInt()).isEqualTo(2);
    assertThat(sources.get("tj").path("url").asString()).isEqualTo(base + "/preview/tiles.json");
    assertThat(sources.get("geo").path("url").asString())
        .isEqualTo(base + "/preview/data/points.geojson");
    assertThat(sources.get("inline").path("url").isMissingNode()).isTrue();
    assertThat(sources.get("tjblocked").path("reason").asString()).contains("excluded");
    assertThat(sources.get("pmblocked").path("reason").asString()).contains("excluded");
    assertThat(sources.get("quad").path("reason").asString()).contains("{quadkey}");
    assertThat(sources.get("mb").path("reason").asString()).contains("mapbox://");
    assertThat(sources.get("none").path("reason").asString()).contains("no url");
    assertThat(sources.get("vid").path("reason").asString()).contains("video");

    wireMock.stubFor(WireMock.get("/preview/v7.json").willReturn(okJson("{\"version\":7}")));
    wireMock.stubFor(WireMock.get("/preview/down.json").willReturn(serverError()));
    mvc.perform(
            post("/layers/style-preview")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"url\":\"" + base + "/preview/v7.json\"}"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            post("/layers/style-preview")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"url\":\"" + base + "/preview/down.json\"}"))
        .andExpect(status().isBadGateway());
    mvc.perform(
            post("/layers/style-preview")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void rejectedStyles() throws Exception {
    String base = wireMock.baseUrl();
    wireMock.stubFor(WireMock.get("/array.json").willReturn(okJson("[1]")));
    wireMock.stubFor(WireMock.get("/garbage.json").willReturn(ok("not json")));
    wireMock.stubFor(
        WireMock.get("/badsprite.json")
            .willReturn(
                okJson(
                    "{\"version\":8,\"sources\":{},\"layers\":[],\"sprite\":[{\"id\":\"../x\",\"url\":\"s\"}]}")));
    wireMock.stubFor(
        WireMock.get("/mb.json")
            .willReturn(
                okJson(
                    "{\"version\":8,\"sources\":{\"s\":{\"type\":\"vector\",\"url\":\"mapbox://mapbox.streets\"}},\"layers\":[]}")));
    wireMock.stubFor(
        WireMock.get("/tjdown/style.json")
            .willReturn(
                okJson(
                    "{\"version\":8,\"sources\":{\"d\":{\"type\":\"vector\",\"url\":\""
                        + base
                        + "/tjdown/tiles.json\"}},\"layers\":[]}")));
    wireMock.stubFor(WireMock.get("/tjdown/tiles.json").willReturn(notFound()));
    for (String[] c :
        List.of(
            new String[] {"mb1", "mapbox://styles/x", "400"},
            new String[] {"ftp", "ftp://example.com/style.json", "400"},
            new String[] {"arr", base + "/array.json", "400"},
            new String[] {"garbage", base + "/garbage.json", "400"},
            new String[] {"badsprite", base + "/badsprite.json", "400"},
            new String[] {"mb2", base + "/mb.json", "400"},
            new String[] {"tjdown", base + "/tjdown/style.json", "502"})) {
      mvc.perform(
              post("/layers")
                  .with(admin())
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      "{\"sourceType\":\"STYLE\",\"id\":\""
                          + c[0]
                          + "\",\"urlTemplate\":\""
                          + c[1]
                          + "\"}"))
          .andExpect(status().is(Integer.parseInt(c[2])));
      assertThat(layerStore.getLayer(c[0])).isEmpty();
    }
  }
}
