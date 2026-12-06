package org.lockard.xyztilecache;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.lockard.xyztilecache.config.LayerProperties;
import org.lockard.xyztilecache.model.Layer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Protomaps flavors of a PMTiles basemap layer ({@code ?style=dark}), rendered by the renderer
 * (WireMock under /tiles/...) from a style this cache generates; raw vector tiles are unchanged.
 */
@SpringBootTest
@AutoConfigureMockMvc
class PmtilesFlavorTests {

  @RegisterExtension
  static WireMockExtension wireMock =
      WireMockExtension.newInstance()
          .options(wireMockConfig().dynamicPort().gzipDisabled(true))
          .build();

  static final byte[] MVT = {0x1a, 0x02, 0x08, 0x01};
  static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 9, 9};
  static final String TOKEN = "t0ken";
  static final Path TILES;
  static final Path BASEMAP;
  static final Path OTHER;

  static {
    try {
      TILES = Files.createTempDirectory("flavor-tiles");
      Path archives = Files.createTempDirectory("flavor-archives");
      BASEMAP =
          TestPmtiles.write(
              archives.resolve("basemap.pmtiles"), TestPmtiles.BASEMAP_METADATA, MVT, 15);
      OTHER =
          TestPmtiles.write(
              archives.resolve("other.pmtiles"),
              "{\"vector_layers\":[{\"id\":\"buildings\"}]}",
              MVT,
              14);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Autowired MockMvc mvc;

  static LayerProperties pmtiles(String id, Path file) {
    LayerProperties p = new LayerProperties();
    p.setId(id);
    p.setName(id);
    p.setSourceType(Layer.SourceType.PMTILES);
    p.setUrlTemplate(file.toString());
    p.setMaxZoom(15);
    return p;
  }

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry registry) {
    registry.add("xyz.baseTileDirectory", TILES::toString);
    registry.add("xyz.layers", () -> List.of(pmtiles("base", BASEMAP), pmtiles("other", OTHER)));
    registry.add("xyz.render.url", wireMock::baseUrl);
    registry.add("xyz.render.internalBaseUrl", () -> "http://cache-internal:8383");
    registry.add("xyz.render.serviceToken", () -> TOKEN);
    registry.add("xyz.render.maxAgeSeconds", () -> "60");
    registry.add("xyz.render.protomapsAssetsUrl", () -> wireMock.baseUrl() + "/assets/");
  }

  @BeforeEach
  void stubs() {
    wireMock.resetAll();
  }

  @Test
  void stylesEndpoint_listsFlavorsOnlyForBasemapArchives() throws Exception {
    mvc.perform(get("/layers/base/styles"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.default").value("vector"))
        .andExpect(jsonPath("$.styles[0]").value("light"))
        .andExpect(jsonPath("$.styles[1]").value("dark"))
        .andExpect(jsonPath("$.styles.length()").value(5));
    mvc.perform(get("/layers/other/styles"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.styles.length()").value(0));
    mvc.perform(get("/layers/missing/styles")).andExpect(status().isNotFound());
  }

  @Test
  void flavorTile_renderedFromGeneratedStyle_vectorUnchanged() throws Exception {
    wireMock.stubFor(
        WireMock.get(urlPathEqualTo("/tiles/17/3/5.webp"))
            .willReturn(aResponse().withHeader("Content-Type", "image/webp").withBody(PNG)));

    // Deeper than the archive's maxZoom: the style overzooms its tiles.
    mvc.perform(get("/tilesZYX/base/17/5/3.webp").param("style", "dark"))
        .andExpect(status().isOk())
        .andExpect(header().string("Content-Type", "image/webp"))
        .andExpect(header().string("Cache-Control", "public, max-age=60"))
        .andExpect(content().bytes(PNG));
    wireMock.verify(
        getRequestedFor(urlPathEqualTo("/tiles/17/3/5.webp"))
            .withQueryParam(
                "url",
                matching(
                    "http://cache-internal:8383/layers/base/style\\.json\\?internal=true"
                        + "&style=dark&v=[0-9a-f]+&renderToken="
                        + TOKEN))
            .withQueryParam("tileSize", equalTo("256")));

    // No style (or style=vector): the raw tile, and no zoom beyond the archive's.
    mvc.perform(get("/tilesZYX/base/0/0/0.mvt"))
        .andExpect(status().isOk())
        .andExpect(content().bytes(MVT));
    mvc.perform(get("/tilesZYX/base/0/0/0.mvt").param("style", "vector"))
        .andExpect(status().isOk())
        .andExpect(content().bytes(MVT));
    mvc.perform(get("/tilesZYX/base/17/5/3.mvt")).andExpect(status().isNotFound());
  }

  @Test
  void unknownStyle_orNonBasemapArchive_is400() throws Exception {
    mvc.perform(get("/tilesZYX/base/1/0/0.png").param("style", "neon"))
        .andExpect(status().isBadRequest())
        .andExpect(content().string(org.hamcrest.Matchers.containsString("Available: light")));
    mvc.perform(get("/tilesZYX/other/1/0/0.png").param("style", "dark"))
        .andExpect(status().isBadRequest())
        .andExpect(content().string(org.hamcrest.Matchers.containsString("no predefined styles")));
    wireMock.verify(0, getRequestedFor(WireMock.anyUrl()));
  }

  @Test
  void flavorStyle_pointsAtTheLayersTilesFontsAndSprite() throws Exception {
    mvc.perform(
            get("/layers/base/style.json")
                .param("style", "dark")
                .param("internal", "true")
                .param("renderToken", TOKEN))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.sources.protomaps.tiles[0]")
                .value(
                    "http://cache-internal:8383/tilesZYX/base/{z}/{y}/{x}.mvt?renderToken="
                        + TOKEN))
        .andExpect(jsonPath("$.sources.protomaps.maxzoom").value(15))
        .andExpect(
            jsonPath("$.glyphs")
                .value(
                    "http://cache-internal:8383/layers/base/fonts/{fontstack}/{range}.pbf"
                        + "?renderToken="
                        + TOKEN))
        .andExpect(
            jsonPath("$.sprite")
                .value("http://cache-internal:8383/layers/base/sprite/dark?renderToken=" + TOKEN))
        .andExpect(jsonPath("$.layers.length()").value(org.hamcrest.Matchers.greaterThan(50)));
    // Clients without the token get no token back.
    mvc.perform(get("/layers/base/style.json").param("style", "light"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sprite").value("http://localhost/layers/base/sprite/light"));
    mvc.perform(get("/layers/base/style.json").param("style", "neon"))
        .andExpect(status().isNotFound());
    mvc.perform(get("/layers/other/style.json").param("style", "dark"))
        .andExpect(status().isNotFound());
    mvc.perform(get("/layers/base/style.json").param("style", "Bad!"))
        .andExpect(status().isBadRequest());
    // Flavors share one set of fonts and sprites: no per-style paths.
    mvc.perform(get("/layers/base/styles/dark/sprite/dark.json")).andExpect(status().isNotFound());
    mvc.perform(get("/layers/base/styles/Bad!/sprite/dark.json"))
        .andExpect(status().isBadRequest());
    mvc.perform(get("/layers/base/styles/Bad!/fonts/Noto Sans Regular/0-255.pbf"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void sprites_servedFromTheJar_glyphsFetchedOnFirstUse() throws Exception {
    wireMock.stubFor(
        WireMock.get(urlPathEqualTo("/assets/fonts/Noto%20Sans%20Regular/0-255.pbf"))
            .willReturn(ok().withBody(MVT)));

    for (String name : List.of("dark@2x.json", "light.png", "black@2x.png")) {
      mvc.perform(get("/layers/base/sprite/" + name)).andExpect(status().isOk());
    }
    byte[] json =
        mvc.perform(get("/layers/base/sprite/dark.json"))
            .andExpect(status().isOk())
            .andExpect(header().string("Content-Type", "application/json"))
            .andReturn()
            .getResponse()
            .getContentAsByteArray();
    assertThat(new String(json)).startsWith("{");
    mvc.perform(get("/layers/base/sprite/neon.json")).andExpect(status().isNotFound());
    for (int i = 0; i < 2; i++) {
      mvc.perform(get("/layers/base/fonts/Noto Sans Regular/0-255.pbf"))
          .andExpect(status().isOk())
          .andExpect(content().bytes(MVT));
    }
    // Sprites never touch the network or the disk; glyphs are fetched once and stored.
    wireMock.verify(0, getRequestedFor(WireMock.urlPathMatching("/assets/sprites/.*")));
    wireMock.verify(
        1, getRequestedFor(urlPathEqualTo("/assets/fonts/Noto%20Sans%20Regular/0-255.pbf")));
    assertThat(TILES.resolve("base/sprite")).doesNotExist();
    assertThat(TILES.resolve("base/fonts/Noto Sans Regular/0-255.pbf")).exists();
    // Layers without flavors have no style assets.
    mvc.perform(get("/layers/other/sprite/dark.json")).andExpect(status().isNotFound());
  }
}
