package org.lockard.xyztilecache;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.notFound;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.lockard.xyztilecache.TestAuth.admin;
import static org.lockard.xyztilecache.TestAuth.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.cache.LayerRuntimeRegistry;
import org.lockard.xyztilecache.model.TileLayerId;
import org.lockard.xyztilecache.store.LayerStore;
import org.lockard.xyztilecache.style.StyleFiles;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * STYLE layers end to end against the real Seascape style (served by WireMock, which also plays the
 * renderer sidecar under /tiles/...).
 */
@SpringBootTest
@AutoConfigureMockMvc
class StyleLayerTests {

  @TempDir static File tileDir;

  @RegisterExtension
  static WireMockExtension wireMock =
      WireMockExtension.newInstance()
          .options(wireMockConfig().dynamicPort().gzipDisabled(true))
          .build();

  static final byte[] GLYPHS = {0x0a, 0x03, 0x41, 0x42, 0x43};
  static final byte[] MVT = {0x1a, 0x02, 0x08, 0x01};
  static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 1, 2, 3};
  static final String TOKEN = "s3cret";

  @Autowired MockMvc mvc;
  @Autowired LayerStore layerStore;
  @Autowired StyleFiles styleFiles;
  @Autowired LayerRuntimeRegistry runtime;

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry registry) {
    registry.add("xyz.baseTileDirectory", () -> tileDir.getAbsolutePath());
    registry.add("xyz.layers", List::of);
    // Nothing is excluded by default; these tests exercise exclusion with the OSM source.
    registry.add("xyz.styles.excludedSourceHosts[0]", () -> "tile.openstreetmap.org");
    registry.add("xyz.render.url", () -> wireMock.baseUrl() + "/");
    registry.add("xyz.render.internalBaseUrl", () -> "http://cache-internal:8383/");
    registry.add("xyz.render.serviceToken", () -> TOKEN);
    registry.add("xyz.render.maxAgeSeconds", () -> "120");
    registry.add("xyz.render.margin", () -> "16");
    registry.add("xyz.render.memoryCacheBytes", () -> "1000000");
  }

  /** Fixture with tiles.openwaters.io pointed at WireMock; the OSM source keeps its real host. */
  static String fixture(String name) throws IOException {
    try (InputStream in = StyleLayerTests.class.getResourceAsStream("/styles/" + name)) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8)
          .replace("https://tiles.openwaters.io", wireMock.baseUrl());
    }
  }

  String styleUrl(String query) {
    return wireMock.baseUrl() + "/seascape/style.json" + query;
  }

  @BeforeEach
  void stubs() throws Exception {
    wireMock.resetAll();
    wireMock.stubFor(
        WireMock.get(urlPathEqualTo("/seascape/style.json"))
            .willReturn(okJson(fixture("seascape-style.json"))));
    for (String tj : List.of("raster", "vector", "coverage")) {
      wireMock.stubFor(
          WireMock.get("/seascape/" + tj + ".json")
              .willReturn(okJson(fixture("seascape-" + tj + ".json"))));
    }
    wireMock.stubFor(WireMock.get(urlPathMatching("/fonts/.*")).willReturn(notFound()));
    wireMock.stubFor(
        WireMock.get(urlPathEqualTo("/fonts/Noto%20Sans%20Medium/0-255.pbf"))
            .willReturn(ok().withBody(GLYPHS)));
    wireMock.stubFor(
        WireMock.get(urlPathMatching("/seascape/6/1[01]/12.pbf")).willReturn(ok().withBody(MVT)));
    for (String id : List.copyOf(layerStore.getLayers().keySet())) {
      mvc.perform(delete("/layers/" + id).with(admin()));
    }
  }

  void create(String id, String extraJson) throws Exception {
    mvc.perform(
            post("/layers")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"sourceType\":\"STYLE\",\"id\":\""
                        + id
                        + "\",\"name\":\"Seascape\",\"urlTemplate\":\""
                        + styleUrl("")
                        + "\""
                        + extraJson
                        + "}"))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.sourceType").value("STYLE"))
        .andExpect(jsonPath("$.format").value("png"));
  }

  @Test
  void create_storesStyleFilesInLayerDir_andDropsOsm() throws Exception {
    create("chart", "");

    Path dir = tileDir.toPath().resolve("chart");
    assertThat(dir.resolve("style.json")).exists();
    assertThat(dir.resolve("style-manifest.json")).exists();
    assertThat(dir.resolve("fonts/Noto Sans Medium/0-255.pbf")).hasBinaryContent(GLYPHS);
    assertThat(tileDir.toPath().resolve("_styles")).doesNotExist();
    // One layer, not one per source.
    assertThat(layerStore.getLayers()).containsOnlyKeys("chart");

    var manifest = styleFiles.manifest("chart").orElseThrow();
    assertThat(manifest.sources())
        .containsOnlyKeys("seascape-dem", "seascape-vector", "seascape-coverage");
    assertThat(manifest.sources().get("seascape-vector").sourceInfo().minZoom()).isEqualTo(4);
    assertThat(manifest.warnings()).anyMatch(w -> w.contains("'osm'"));
    wireMock.verify(256, getRequestedFor(urlPathMatching("/fonts/Noto%20Sans%20Medium/.*")));
  }

  @Test
  void styleJson_pointsAtLayerEndpoints() throws Exception {
    create("chart", "");
    mvc.perform(get("/layers/chart/style.json"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sources.osm").doesNotExist())
        .andExpect(jsonPath("$.layers[*].id", not(hasItem("osm-base"))))
        .andExpect(
            jsonPath("$.sources.seascape-dem.tiles[0]")
                .value("http://localhost/layers/chart/sources/seascape-dem/{z}/{x}/{y}.webp"))
        .andExpect(jsonPath("$.sources.seascape-dem.encoding").value("terrarium"))
        .andExpect(jsonPath("$.sources.seascape-vector.minzoom").value(4))
        .andExpect(
            jsonPath("$.glyphs")
                .value("http://localhost/layers/chart/fonts/{fontstack}/{range}.pbf"));
    mvc.perform(get("/layers/chart/style.json").param("internal", "true"))
        .andExpect(
            jsonPath("$.sources.seascape-vector.tiles[0]")
                .value(
                    "http://cache-internal:8383/layers/chart/sources/seascape-vector/{z}/{x}/{y}.pbf"));
    mvc.perform(get("/layers/chart/tilejson"))
        .andExpect(jsonPath("$.format").value("png"))
        .andExpect(jsonPath("$.tileSize").value(256));
  }

  @Test
  void sourceTile_cachedInsideLayerDir() throws Exception {
    create("chart", "");
    mvc.perform(get("/layers/chart/sources/seascape-vector/6/10/12.pbf"))
        .andExpect(status().isOk())
        .andExpect(header().string("Content-Type", "application/x-protobuf"))
        .andExpect(content().bytes(MVT));
    Path stored = tileDir.toPath().resolve("chart/sources/seascape-vector/6/10/12.pbf");
    for (int i = 0; i < 50 && !Files.exists(stored); i++) Thread.sleep(50);
    assertThat(stored).hasBinaryContent(MVT);
    // Below the source's min zoom: 404 without asking upstream.
    mvc.perform(get("/layers/chart/sources/seascape-vector/3/1/1.pbf"))
        .andExpect(status().isNotFound());
    mvc.perform(get("/layers/chart/sources/nope/6/10/12.pbf")).andExpect(status().isNotFound());
    wireMock.verify(0, getRequestedFor(urlPathEqualTo("/seascape/3/1/1.pbf")));
  }

  @Test
  void sourceTile_answeredLikeTileEndpoints() throws Exception {
    create("chart", "");
    long before =
        runtime.state(TileLayerId.parse("chart/sources/seascape-vector")).getTilesServed();

    mvc.perform(get("/layers/chart/sources/seascape-vector/6/10/12.pbf"))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "public, max-age=86400"));
    // Off the world grid: 404 before anything is resolved.
    mvc.perform(get("/layers/chart/sources/seascape-vector/6/64/12.pbf"))
        .andExpect(status().isNotFound());

    assertThat(runtime.state(TileLayerId.parse("chart/sources/seascape-vector")).getTilesServed())
        .isEqualTo(before + 1);
  }

  @Test
  void renderedTile_proxiedToRenderer_notStored() throws Exception {
    create("chart", ",\"scale\":2");
    wireMock.stubFor(
        WireMock.get(urlPathEqualTo("/tiles/5/3/4@2x.png"))
            .willReturn(aResponse().withHeader("Content-Type", "image/png").withBody(PNG)));

    mvc.perform(get("/tilesZXY/chart/5/3/4.png"))
        .andExpect(status().isOk())
        .andExpect(header().string("Content-Type", "image/png"))
        .andExpect(header().string("Cache-Control", "public, max-age=120"))
        .andExpect(content().bytes(PNG));
    mvc.perform(get("/tilesZXY/chart/5/3/4.png")).andExpect(status().isOk());
    wireMock.verify(
        1,
        getRequestedFor(urlPathEqualTo("/tiles/5/3/4@2x.png"))
            .withQueryParam(
                "url",
                matching(
                    "http://cache-internal:8383/layers/chart/style\\.json\\?internal=true"
                        + "&v=[0-9a-f]+&renderToken="
                        + TOKEN))
            .withQueryParam("tileSize", equalTo("256"))
            .withQueryParam("margin", equalTo("16")));
    assertThat(tileDir.toPath().resolve("chart/5")).doesNotExist();
  }

  @Test
  void rendererErrors_mapTo404_500_503() throws Exception {
    create("chart", "");
    wireMock.stubFor(
        WireMock.get(urlPathEqualTo("/tiles/6/1/1.png")).willReturn(aResponse().withStatus(500)));
    wireMock.stubFor(
        WireMock.get(urlPathEqualTo("/tiles/6/1/2.png")).willReturn(aResponse().withStatus(404)));
    wireMock.stubFor(
        WireMock.get(urlPathEqualTo("/tiles/6/1/3.png")).willReturn(aResponse().withStatus(400)));
    mvc.perform(get("/tilesZXY/chart/6/1/2.png")).andExpect(status().isNotFound());
    mvc.perform(get("/tilesZXY/chart/6/1/3.png")).andExpect(status().isInternalServerError());
    // A renderer failure feeds the layer's circuit breaker: 503, then blocked (no request).
    mvc.perform(get("/tilesZXY/chart/6/1/1.png")).andExpect(status().isServiceUnavailable());
    mvc.perform(get("/tilesZXY/chart/6/1/2.png")).andExpect(status().isServiceUnavailable());
    wireMock.verify(1, getRequestedFor(urlPathEqualTo("/tiles/6/1/2.png")));
  }

  @Test
  void failedImport_leavesNoLayerOrFiles() throws Exception {
    wireMock.stubFor(WireMock.get("/bad/style.json").willReturn(okJson("{\"version\": 7}")));
    wireMock.stubFor(WireMock.get("/down/style.json").willReturn(WireMock.serverError()));
    for (String[] c :
        List.of(
            new String[] {"bad", "/bad/style.json", "400"},
            new String[] {"down", "/down/style.json", "502"})) {
      mvc.perform(
              post("/layers")
                  .with(admin())
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      "{\"sourceType\":\"STYLE\",\"id\":\""
                          + c[0]
                          + "\",\"urlTemplate\":\""
                          + wireMock.baseUrl()
                          + c[1]
                          + "\"}"))
          .andExpect(status().is(Integer.parseInt(c[2])));
      assertThat(layerStore.getLayer(c[0])).isEmpty();
      assertThat(tileDir.toPath().resolve(c[0])).doesNotExist();
    }
    try (var entries = Files.list(tileDir.toPath())) {
      assertThat(entries.map(p -> p.getFileName().toString()))
          .noneMatch(n -> n.startsWith(".style-import-"));
    }
  }

  @Test
  void duplicate_update_refresh_delete() throws Exception {
    create("chart", "");
    mvc.perform(
            post("/layers")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"sourceType\":\"STYLE\",\"id\":\"chart\",\"urlTemplate\":\""
                        + styleUrl("")
                        + "\"}"))
        .andExpect(status().isConflict());

    // Cache a source tile, then change only the name: files are kept.
    mvc.perform(get("/layers/chart/sources/seascape-vector/6/11/12.pbf"))
        .andExpect(status().isOk());
    Path tile = tileDir.toPath().resolve("chart/sources/seascape-vector/6/11/12.pbf");
    for (int i = 0; i < 50 && !Files.exists(tile); i++) Thread.sleep(50);
    mvc.perform(
            put("/layers/chart")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"sourceType\":\"STYLE\",\"name\":\"Renamed\",\"urlTemplate\":\""
                        + styleUrl("")
                        + "\"}"))
        .andExpect(status().isOk());
    assertThat(tile).exists();
    assertThat(layerStore.getLayer("chart").orElseThrow().name()).isEqualTo("Renamed");

    // Refresh keeps tiles of sources whose URL did not change.
    mvc.perform(post("/layers/chart/refresh").with(admin())).andExpect(status().isOk());
    assertThat(tile).exists();
    assertThat(tileDir.toPath().resolve("chart/style.json")).exists();

    // A new style URL re-imports and drops the old cache.
    mvc.perform(
            put("/layers/chart")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"sourceType\":\"STYLE\",\"urlTemplate\":\"" + styleUrl("?unit=ft") + "\"}"))
        .andExpect(status().isOk());
    assertThat(tile).doesNotExist();
    assertThat(tileDir.toPath().resolve("chart/style-manifest.json")).exists();
    wireMock.verify(
        getRequestedFor(urlPathEqualTo("/seascape/style.json"))
            .withQueryParam("unit", equalTo("ft")));

    mvc.perform(post("/layers/nope/refresh").with(admin())).andExpect(status().isNotFound());
    mvc.perform(delete("/layers/chart").with(admin())).andExpect(status().isNoContent());
    assertThat(tileDir.toPath().resolve("chart")).doesNotExist();
  }

  @Test
  void writes_requireAdmin() throws Exception {
    String body =
        "{\"sourceType\":\"STYLE\",\"id\":\"x\",\"urlTemplate\":\"" + styleUrl("") + "\"}";
    mvc.perform(post("/layers").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isUnauthorized());
    mvc.perform(
            post("/layers").with(user("bob")).contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isForbidden());
    wireMock.verify(0, getRequestedFor(anyUrl()));
  }

  @Test
  void privateLayer_aclCoversEverything_rendererTokenReadsIt() throws Exception {
    create("secret", ",\"allowedUsers\":[\"alice\"]");
    for (String path :
        List.of(
            "/tilesZXY/secret/5/3/4.png",
            "/layers/secret/style.json",
            "/layers/secret/sources/seascape-vector/6/10/12.pbf",
            "/layers/secret/fonts/Noto Sans Medium/0-255.pbf")) {
      mvc.perform(get(path)).andExpect(status().isUnauthorized());
      mvc.perform(get(path).with(user("bob"))).andExpect(status().isForbidden());
    }
    mvc.perform(get("/layers/secret/style.json").with(user("alice")))
        .andExpect(status().isOk())
        .andExpect(content().string(not(containsString(TOKEN))));

    mvc.perform(
            get("/layers/secret/style.json").param("internal", "true").param("renderToken", TOKEN))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.sources.seascape-vector.tiles[0]")
                .value(
                    "http://cache-internal:8383/layers/secret/sources/seascape-vector/{z}/{x}/{y}.pbf?renderToken="
                        + TOKEN));
    mvc.perform(
            get("/layers/secret/sources/seascape-vector/6/10/12.pbf").param("renderToken", TOKEN))
        .andExpect(status().isOk());
    mvc.perform(get("/layers/secret/style.json").param("renderToken", "nope"))
        .andExpect(status().isUnauthorized());
    mvc.perform(delete("/layers/secret").param("renderToken", TOKEN))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void assets_validatedAndServed() throws Exception {
    create("chart", "");
    mvc.perform(get("/layers/chart/fonts/Noto Sans Medium/0-255.pbf"))
        .andExpect(status().isOk())
        .andExpect(header().string("Content-Type", "application/x-protobuf"))
        .andExpect(content().bytes(GLYPHS));
    mvc.perform(get("/layers/chart/fonts/Noto Sans Medium Italic/512-767.pbf"))
        .andExpect(status().isOk())
        .andExpect(content().bytes(new byte[0]));
    mvc.perform(get("/layers/chart/fonts/Noto Sans Medium/1-256.pbf"))
        .andExpect(status().isBadRequest());
    mvc.perform(get("/layers/chart/sprite/..x.png")).andExpect(status().isBadRequest());
    mvc.perform(get("/layers/chart/sprite/default.gif")).andExpect(status().isBadRequest());
    mvc.perform(get("/layers/chart/sprite/default.png")).andExpect(status().isNotFound());
    mvc.perform(get("/layers/chart/data/x.exe")).andExpect(status().isBadRequest());
    mvc.perform(get("/layers/nope/style.json")).andExpect(status().isNotFound());
  }

  @Test
  void invalidOptions_rejected() throws Exception {
    for (String extra : List.of(",\"format\":\"gif\"", ",\"tileSize\":300", ",\"scale\":3")) {
      mvc.perform(
              post("/layers")
                  .with(admin())
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      "{\"sourceType\":\"STYLE\",\"id\":\"x\",\"urlTemplate\":\""
                          + styleUrl("")
                          + "\""
                          + extra
                          + "}"))
          .andExpect(status().isBadRequest());
    }
    assertThat(layerStore.getLayer("x")).isEmpty();
  }

  @Test
  void stylePreview_listsSourcesForChoosing() throws Exception {
    mvc.perform(
            post("/layers/style-preview")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"url\":\"" + styleUrl("") + "\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.name").value("Open Waters Seascape"))
        .andExpect(jsonPath("$.sources.length()").value(4))
        .andExpect(jsonPath("$.sources[?(@.name=='osm')].available").value(false))
        .andExpect(
            jsonPath("$.sources[?(@.name=='osm')].reason")
                .value(org.hamcrest.Matchers.hasItem(containsString("excluded"))))
        .andExpect(jsonPath("$.sources[?(@.name=='seascape-coverage')].available").value(true))
        .andExpect(jsonPath("$.sources[?(@.name=='seascape-coverage')].layers").value(4))
        .andExpect(jsonPath("$.sources[?(@.name=='seascape-dem')].type").value("raster-dem"));
    // Nothing is stored by a preview, and only admins can make the server fetch a URL.
    assertThat(layerStore.getLayers()).isEmpty();
    mvc.perform(
            post("/layers/style-preview")
                .with(user("bob"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"url\":\"" + styleUrl("") + "\"}"))
        .andExpect(status().isForbidden());
    mvc.perform(
            post("/layers/style-preview")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"url\":\"ftp://x/style.json\"}"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void excludedSources_droppedWithTheirLayers_andChangeableLater() throws Exception {
    create("chart", ",\"excludedSources\":[\"seascape-coverage\"]");
    var manifest = styleFiles.manifest("chart").orElseThrow();
    assertThat(manifest.sources()).containsOnlyKeys("seascape-dem", "seascape-vector");
    // User exclusions are a choice, not a warning.
    assertThat(manifest.warnings()).noneMatch(w -> w.contains("seascape-coverage"));
    mvc.perform(get("/layers/chart/style.json"))
        .andExpect(jsonPath("$.sources.seascape-coverage").doesNotExist())
        .andExpect(jsonPath("$.layers[*].source", not(hasItem("seascape-coverage"))));
    mvc.perform(get("/layers"))
        .andExpect(jsonPath("$[0].excludedSources[0]").value("seascape-coverage"));

    // Cache a vector tile, then also exclude the DEM: the style is re-imported, the vector tile is
    // kept, the DEM is gone.
    mvc.perform(get("/layers/chart/sources/seascape-vector/6/10/12.pbf"))
        .andExpect(status().isOk());
    Path tile = tileDir.toPath().resolve("chart/sources/seascape-vector/6/10/12.pbf");
    for (int i = 0; i < 50 && !Files.exists(tile); i++) Thread.sleep(50);
    mvc.perform(
            put("/layers/chart")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"sourceType\":\"STYLE\",\"urlTemplate\":\""
                        + styleUrl("")
                        + "\",\"excludedSources\":[\"seascape-coverage\",\"seascape-dem\"]}"))
        .andExpect(status().isOk());
    assertThat(styleFiles.manifest("chart").orElseThrow().sources())
        .containsOnlyKeys("seascape-vector");
    assertThat(tile).exists();
    mvc.perform(get("/layers/chart/style.json"))
        .andExpect(jsonPath("$.sources.seascape-dem").doesNotExist());

    // Include everything again.
    mvc.perform(
            put("/layers/chart")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"sourceType\":\"STYLE\",\"urlTemplate\":\"" + styleUrl("") + "\"}"))
        .andExpect(status().isOk());
    assertThat(styleFiles.manifest("chart").orElseThrow().sources()).hasSize(3);
    assertThat(tile).exists();
  }

  @Test
  void excludedLayers_leftOutWhenServed_changeWithoutReimport() throws Exception {
    create("chart", ",\"excludedLayers\":[\"depth-shading\",\"contour-labels\"]");
    String importedAt = styleFiles.manifest("chart").orElseThrow().importedAt();
    mvc.perform(get("/layers/chart/style.json"))
        .andExpect(jsonPath("$.layers[*].id", not(hasItem("depth-shading"))))
        .andExpect(jsonPath("$.layers[*].id", not(hasItem("contour-labels"))))
        .andExpect(jsonPath("$.layers[*].id", hasItem("depth-hillshade")))
        // The source stays: other layers still draw from it.
        .andExpect(jsonPath("$.sources.seascape-dem").exists());

    // Render once to see the style version the renderer is given.
    wireMock.stubFor(
        WireMock.get(urlPathEqualTo("/tiles/4/1/1.png"))
            .willReturn(aResponse().withHeader("Content-Type", "image/png").withBody(PNG)));
    mvc.perform(get("/tilesZXY/chart/4/1/1.png")).andExpect(status().isOk());
    String firstUrl =
        wireMock
            .findAll(getRequestedFor(urlPathEqualTo("/tiles/4/1/1.png")))
            .get(0)
            .queryParameter("url")
            .firstValue();

    // Include contour-labels again: no re-import, the served style and the version change.
    mvc.perform(
            put("/layers/chart")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"sourceType\":\"STYLE\",\"urlTemplate\":\""
                        + styleUrl("")
                        + "\",\"excludedLayers\":[\"depth-shading\"]}"))
        .andExpect(status().isOk());
    assertThat(styleFiles.manifest("chart").orElseThrow().importedAt()).isEqualTo(importedAt);
    mvc.perform(get("/layers/chart/style.json"))
        .andExpect(jsonPath("$.layers[*].id", hasItem("contour-labels")))
        .andExpect(jsonPath("$.layers[*].id", not(hasItem("depth-shading"))));
    mvc.perform(get("/tilesZXY/chart/4/1/1.png")).andExpect(status().isOk());
    var renders = wireMock.findAll(getRequestedFor(urlPathEqualTo("/tiles/4/1/1.png")));
    assertThat(renders).hasSize(2); // memory cache dropped the stale render
    String secondUrl = renders.get(1).queryParameter("url").firstValue();
    assertThat(firstUrl).contains("&v=");
    assertThat(secondUrl).isNotEqualTo(firstUrl);
  }

  @Test
  void stylePreview_listsStyleLayers() throws Exception {
    mvc.perform(
            post("/layers/style-preview")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"url\":\"" + styleUrl("") + "\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.layers.length()").value(11))
        .andExpect(jsonPath("$.layers[?(@.id=='osm-base')].source").value("osm"))
        .andExpect(jsonPath("$.layers[?(@.id=='depth-areas')].sourceLayer").value("depare"))
        .andExpect(jsonPath("$.layers[?(@.id=='depth-areas')].type").value("fill"));
  }

  @Test
  void layerWithoutImportedStyle_is503() throws Exception {
    layerStore.addLayer(
        TestLayers.styleLayer("pending", "P", styleUrl(""), null, 0, 0, null, 0, 0, 0, null, null));
    mvc.perform(get("/tilesZXY/pending/1/1/1.png")).andExpect(status().isServiceUnavailable());
    mvc.perform(get("/layers/pending/style.json")).andExpect(status().isServiceUnavailable());
  }

  // ── Named styles (variants) ────────────────────────────────────────────────

  /** The Seascape style with its own glyphs and sprite and one extra raster source. */
  String altFixture() throws IOException {
    var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
    var style =
        (tools.jackson.databind.node.ObjectNode) mapper.readTree(fixture("seascape-style.json"));
    style.put("glyphs", wireMock.baseUrl() + "/alt-fonts/{fontstack}/{range}.pbf");
    style.put("sprite", wireMock.baseUrl() + "/alt-sprite");
    var extra = ((tools.jackson.databind.node.ObjectNode) style.get("sources")).putObject("extra");
    extra.put("type", "raster");
    extra.putArray("tiles").add(wireMock.baseUrl() + "/extra/{z}/{x}/{y}.png");
    return mapper.writeValueAsString(style);
  }

  @Test
  void variants_shareSources_ownDifferingAssets_andRenderPerStyle() throws Exception {
    wireMock.stubFor(
        WireMock.get(urlPathEqualTo("/seascape/style.json"))
            .withQueryParam("view", equalTo("alt"))
            .willReturn(okJson(altFixture())));
    wireMock.stubFor(WireMock.get(urlPathMatching("/alt-fonts/.*")).willReturn(notFound()));
    wireMock.stubFor(
        WireMock.get(urlPathEqualTo("/alt-fonts/Noto%20Sans%20Medium/0-255.pbf"))
            .willReturn(ok().withBody(GLYPHS)));
    wireMock.stubFor(WireMock.get(urlPathMatching("/alt-sprite.*")).willReturn(ok().withBody(PNG)));
    create("chart", ",\"styles\":{\"topo\":\"?view=topo\",\"alt\":\"?view=alt\"}");

    Path dir = tileDir.toPath().resolve("chart");
    assertThat(dir.resolve("styles/topo/style.json")).exists();
    assertThat(dir.resolve("styles/alt/style.json")).exists();
    // topo uses the default style's glyphs; alt has its own, plus its own sprite.
    assertThat(dir.resolve("styles/topo/fonts")).doesNotExist();
    assertThat(dir.resolve("styles/alt/fonts/Noto Sans Medium/0-255.pbf")).exists();
    assertThat(dir.resolve("styles/alt/sprite/default.json")).exists();
    var manifest = styleFiles.manifest("chart").orElseThrow();
    assertThat(manifest.variants()).containsOnlyKeys("topo", "alt");
    // One cached copy of each source across all three styles.
    assertThat(manifest.allSources().stream().map(s -> s.dir()))
        .containsExactlyInAnyOrder("seascape-dem", "seascape-vector", "seascape-coverage", "extra");

    mvc.perform(get("/layers/chart/styles"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.default").value("default"))
        .andExpect(jsonPath("$.styles[0]").value("default"))
        .andExpect(jsonPath("$.styles[1]").value("alt"))
        .andExpect(jsonPath("$.styles[2]").value("topo"));

    mvc.perform(get("/layers/chart/style.json").param("style", "topo"))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.sources.seascape-vector.tiles[0]")
                .value("http://localhost/layers/chart/sources/seascape-vector/{z}/{x}/{y}.pbf"))
        .andExpect(
            jsonPath("$.glyphs")
                .value("http://localhost/layers/chart/fonts/{fontstack}/{range}.pbf"));
    mvc.perform(get("/layers/chart/style.json").param("style", "alt"))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.sources.extra.tiles[0]")
                .value("http://localhost/layers/chart/sources/extra/{z}/{x}/{y}.png"))
        .andExpect(
            jsonPath("$.glyphs")
                .value("http://localhost/layers/chart/styles/alt/fonts/{fontstack}/{range}.pbf"))
        .andExpect(
            jsonPath("$.sprite").value("http://localhost/layers/chart/styles/alt/sprite/default"));
    mvc.perform(get("/layers/chart/style.json").param("style", "nope"))
        .andExpect(status().isNotFound());
    mvc.perform(get("/layers/chart/styles/alt/fonts/Noto Sans Medium/0-255.pbf"))
        .andExpect(status().isOk())
        .andExpect(content().bytes(GLYPHS));
    mvc.perform(get("/layers/chart/styles/alt/sprite/default.png"))
        .andExpect(status().isOk())
        .andExpect(content().bytes(PNG));

    wireMock.stubFor(
        WireMock.get(urlPathEqualTo("/tiles/5/3/4.webp"))
            .willReturn(aResponse().withHeader("Content-Type", "image/webp").withBody(PNG)));
    mvc.perform(get("/tilesZXY/chart/5/3/4.webp").param("style", "topo"))
        .andExpect(status().isOk())
        .andExpect(content().bytes(PNG));
    wireMock.verify(
        getRequestedFor(urlPathEqualTo("/tiles/5/3/4.webp"))
            .withQueryParam(
                "url", matching(".*/layers/chart/style\\.json\\?internal=true&style=topo&v=.*")));
    mvc.perform(get("/tilesZXY/chart/5/3/4.png").param("style", "nope"))
        .andExpect(status().isBadRequest())
        .andExpect(content().string(containsString("Available: default, alt, topo")));
  }

  @Test
  void refresh_keepsSharedSourceTiles_andDropsRemovedVariants() throws Exception {
    create("chart", ",\"styles\":{\"topo\":\"?view=topo\"}");
    Path tile = tileDir.toPath().resolve("chart/sources/seascape-vector/6/10/12.pbf");
    Files.createDirectories(tile.getParent());
    Files.write(tile, MVT);

    mvc.perform(
            put("/layers/chart")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"sourceType\":\"STYLE\",\"id\":\"chart\",\"name\":\"Seascape\","
                        + "\"urlTemplate\":\""
                        + styleUrl("")
                        + "\"}"))
        .andExpect(status().isOk());
    assertThat(tile).exists();
    assertThat(tileDir.toPath().resolve("chart/styles")).doesNotExist();
    assertThat(styleFiles.manifest("chart").orElseThrow().variants()).isEmpty();
  }

  @Test
  void invalidStyleNames_rejected() throws Exception {
    mvc.perform(
            post("/layers")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"sourceType\":\"STYLE\",\"id\":\"bad\",\"name\":\"B\",\"urlTemplate\":\""
                        + styleUrl("")
                        + "\",\"styles\":{\"default\":\"?x=1\"}}"))
        .andExpect(status().isBadRequest());
  }
}
