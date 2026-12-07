package org.lockard.xyztilecache;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.notFound;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.store.LayerStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * What an online instance exports must be all an offline instance needs: STYLE layers with their
 * named variants (documents, glyphs, sprites, data) and PMTiles basemap layers with their flavors'
 * glyphs and detection marker. Simulated in one instance: export online, delete the layers, go
 * offline, import, then serve everything with no request leaving the instance (the renderer aside).
 */
@SpringBootTest
@AutoConfigureMockMvc
class OfflineExportRoundTripTests {

  @RegisterExtension
  static WireMockExtension wireMock =
      WireMockExtension.newInstance()
          .options(wireMockConfig().dynamicPort().gzipDisabled(true))
          .build();

  static final byte[] GLYPHS = {0x0a, 0x03, 0x41, 0x42, 0x43};
  static final byte[] MVT = {0x1a, 0x02, 0x08, 0x01};
  static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 7};
  static final Path TILES;
  static final Path ARCHIVES;

  static {
    try {
      TILES = Files.createTempDirectory("roundtrip-tiles");
      ARCHIVES = Files.createTempDirectory("roundtrip-archives");
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Autowired MockMvc mvc;
  @Autowired LayerStore layerStore;
  @Autowired XyzConfiguration configuration;

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry registry) {
    registry.add("xyz.baseTileDirectory", TILES::toString);
    registry.add("xyz.layers", List::of);
    registry.add("xyz.render.url", wireMock::baseUrl);
    registry.add("xyz.render.protomapsAssetsUrl", () -> wireMock.baseUrl() + "/assets");
    // Only ranges someone looked at are stored: the export must fill in the rest.
    registry.add("xyz.styles.prefetchGlyphs", () -> "false");
  }

  static RequestPostProcessor admin() {
    return jwt()
        .jwt(j -> j.subject("admin").claim("preferred_username", "admin"))
        .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"));
  }

  static String fixture(String name) throws IOException {
    try (InputStream in =
        OfflineExportRoundTripTests.class.getResourceAsStream("/styles/" + name)) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8)
          .replace("https://tiles.openwaters.io", wireMock.baseUrl());
    }
  }

  /** Seascape with its own glyphs and sprite (a variant that shares neither). */
  String altStyle() throws IOException {
    var mapper = JsonMapper.builder().build();
    var style = (ObjectNode) mapper.readTree(fixture("seascape-style.json"));
    style.put("glyphs", wireMock.baseUrl() + "/alt-fonts/{fontstack}/{range}.pbf");
    style.put("sprite", wireMock.baseUrl() + "/alt-sprite");
    return mapper.writeValueAsString(style);
  }

  @BeforeEach
  void stubs() throws Exception {
    wireMock.resetAll();
    configuration.setOffline(false);
    wireMock.stubFor(
        WireMock.get(urlPathEqualTo("/seascape/style.json"))
            .willReturn(okJson(fixture("seascape-style.json"))));
    wireMock.stubFor(
        WireMock.get(urlPathEqualTo("/seascape/style.json"))
            .withQueryParam("view", equalTo("alt"))
            .willReturn(okJson(altStyle())));
    for (String tj : List.of("raster", "vector", "coverage")) {
      wireMock.stubFor(
          WireMock.get("/seascape/" + tj + ".json")
              .willReturn(okJson(fixture("seascape-" + tj + ".json"))));
    }
    for (String fonts : List.of("fonts", "alt-fonts", "assets/fonts")) {
      wireMock.stubFor(WireMock.get(urlPathMatching("/" + fonts + "/.*")).willReturn(notFound()));
    }
    wireMock.stubFor(
        WireMock.get(urlPathMatching("/(alt-fonts|fonts|assets/fonts)/[^/]+/0-255\\.pbf"))
            .willReturn(ok().withBody(GLYPHS)));
    wireMock.stubFor(WireMock.get(urlPathMatching("/alt-sprite.*")).willReturn(ok().withBody(PNG)));
    wireMock.stubFor(WireMock.get(urlPathMatching("/remote/.*")).willReturn(notFound()));
    for (String id : List.copyOf(layerStore.getLayers().keySet())) {
      mvc.perform(delete("/layers/" + id).with(admin()));
    }
  }

  @AfterEach
  void online() {
    configuration.setOffline(false);
  }

  @Test
  void styleLayerWithVariants_exportedOnline_servesEverythingOffline() throws Exception {
    mvc.perform(
            post("/layers")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"sourceType\":\"STYLE\",\"id\":\"chart\",\"name\":\"Chart\","
                        + "\"urlTemplate\":\""
                        + wireMock.baseUrl()
                        + "/seascape/style.json\",\"excludedSources\":[\"osm\"],"
                        + "\"styles\":{\"topo\":\"?view=topo\",\"alt\":\"?view=alt\"}}"))
        .andExpect(status().isCreated());
    Path cached = TILES.resolve("chart/sources/seascape-vector/6/10/12.pbf");
    Files.createDirectories(cached.getParent());
    Files.write(cached, MVT);

    byte[] zip = export("chart");
    List<String> entries = entries(zip);
    assertThat(entries)
        .contains(
            "chart/layer.json",
            "chart/style.json",
            "chart/style-manifest.json",
            "chart/styles/topo/style.json",
            "chart/styles/alt/style.json",
            "chart/styles/alt/sprite/default.json",
            "chart/styles/alt/sprite/default@2x.png",
            "chart/sources/seascape-vector/6/10/12.pbf");
    // Every glyph range of every font stack, for the default style and alt's own glyphs.
    assertThat(entries.stream().filter(e -> e.startsWith("chart/fonts/Noto Sans Medium/")))
        .hasSize(256);
    assertThat(
            entries.stream().filter(e -> e.startsWith("chart/styles/alt/fonts/Noto Sans Medium/")))
        .hasSize(256);

    goOfflineAndImport(zip, "chart");

    mvc.perform(get("/layers/chart/styles"))
        .andExpect(jsonPath("$.styles[1]").value("alt"))
        .andExpect(jsonPath("$.styles[2]").value("topo"));
    for (String style : List.of("default", "topo", "alt")) {
      mvc.perform(get("/layers/chart/style.json").param("style", style)).andExpect(status().isOk());
    }
    mvc.perform(get("/layers/chart/fonts/Noto Sans Medium/0-255.pbf"))
        .andExpect(content().bytes(GLYPHS));
    mvc.perform(get("/layers/chart/styles/alt/fonts/Noto Sans Medium/0-255.pbf"))
        .andExpect(content().bytes(GLYPHS));
    mvc.perform(get("/layers/chart/styles/alt/sprite/default.png"))
        .andExpect(status().isOk())
        .andExpect(content().bytes(PNG));
    mvc.perform(get("/layers/chart/sources/seascape-vector/6/10/12.pbf"))
        .andExpect(content().bytes(MVT));
    // Renders: the renderer is local; nothing else is asked for.
    wireMock.stubFor(
        WireMock.get(urlPathMatching("/tiles/.*"))
            .willReturn(aResponse().withHeader("Content-Type", "image/png").withBody(PNG)));
    mvc.perform(get("/tilesZYX/chart/6/12/10.png").param("style", "alt"))
        .andExpect(status().isOk());
    wireMock.verify(0, getRequestedFor(urlPathMatching("/(?!tiles/).*")));
  }

  @Test
  void pmtilesBasemap_exportedOnline_keepsItsFlavorsOffline() throws Exception {
    // An archive in the layer's directory (e.g. a preload extract) and a remote URL.
    TestPmtiles.write(TILES.resolve("base/extract.pmtiles"), TestPmtiles.BASEMAP_METADATA, MVT, 15);
    pmtilesLayer("base");
    mvc.perform(get("/layers/base/styles")).andExpect(jsonPath("$.styles.length()").value(5));

    byte[] zip = export("base");
    List<String> entries = entries(zip);
    assertThat(entries).contains("base/extract.pmtiles", "base/.protomaps-basemap");
    for (String stack : List.of("Noto Sans Regular", "Noto Sans Medium", "Noto Sans Italic")) {
      assertThat(entries.stream().filter(e -> e.startsWith("base/fonts/" + stack + "/")))
          .hasSize(256);
    }
    // Sprites come from the jar, not the package.
    assertThat(entries).noneMatch(e -> e.contains("/sprite/"));

    goOfflineAndImport(zip, "base");
    assertFlavorsServedOffline("base");
  }

  @Test
  void pmtilesWithOnlyCachedTiles_markerCarriesTheFlavors() throws Exception {
    // Detected online from the remote archive earlier; offline there is no metadata to read.
    Path dir = TILES.resolve("cached");
    Files.createDirectories(dir.resolve("12/1201"));
    Files.write(dir.resolve("12/1201/1560.pbf"), MVT);
    Files.write(dir.resolve(".protomaps-basemap"), new byte[0]);
    pmtilesLayer("cached");

    byte[] zip = export("cached");
    assertThat(entries(zip))
        .contains("cached/.protomaps-basemap", "cached/12/1201/1560.pbf")
        .noneMatch(e -> e.startsWith("cached/fonts/") && !e.endsWith(".pbf"));

    goOfflineAndImport(zip, "cached");
    assertFlavorsServedOffline("cached");
    mvc.perform(get("/tilesZYX/cached/12/1560/1201.mvt")).andExpect(content().bytes(MVT));
  }

  private void pmtilesLayer(String id) throws Exception {
    mvc.perform(
            post("/layers")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"sourceType\":\"PMTILES\",\"id\":\""
                        + id
                        + "\",\"name\":\""
                        + id
                        + "\",\"maxZoom\":15,\"urlTemplate\":\""
                        + wireMock.baseUrl()
                        + "/remote/"
                        + id
                        + ".pmtiles\"}"))
        .andExpect(status().isCreated());
  }

  private void assertFlavorsServedOffline(String id) throws Exception {
    mvc.perform(get("/layers/" + id + "/styles")).andExpect(jsonPath("$.styles.length()").value(5));
    mvc.perform(get("/layers/" + id + "/style.json").param("style", "dark"))
        .andExpect(status().isOk());
    mvc.perform(get("/layers/" + id + "/fonts/Noto Sans Regular/0-255.pbf"))
        .andExpect(content().bytes(GLYPHS));
    mvc.perform(get("/layers/" + id + "/sprite/dark@2x.png")).andExpect(status().isOk());
    wireMock.stubFor(
        WireMock.get(urlPathMatching("/tiles/.*"))
            .willReturn(aResponse().withHeader("Content-Type", "image/png").withBody(PNG)));
    mvc.perform(get("/tilesZYX/" + id + "/12/1560/1201.png").param("style", "dark"))
        .andExpect(status().isOk())
        .andExpect(content().bytes(PNG));
    wireMock.verify(0, getRequestedFor(urlPathMatching("/(?!tiles/).*")));
  }

  /** Deletes the layer (and its files), switches to offline mode and imports the package. */
  private void goOfflineAndImport(byte[] zip, String id) throws Exception {
    mvc.perform(delete("/layers/" + id).with(admin())).andExpect(status().is2xxSuccessful());
    assertThat(TILES.resolve(id)).doesNotExist();
    mvc.perform(
            put("/config/offline")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"offline\":true}"))
        .andExpect(status().isOk());
    wireMock.resetRequests();
    mvc.perform(
            multipart("/import")
                .file(new MockMultipartFile("file", "x.zip", "application/zip", zip))
                .with(admin()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.layersAdded[0]").value(id));
  }

  private byte[] export(String id) throws Exception {
    var mapper = JsonMapper.builder().build();
    String job =
        mvc.perform(
                post("/export")
                    .with(admin())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"layers\":[\"" + id + "\"]}"))
            .andExpect(status().isAccepted())
            .andReturn()
            .getResponse()
            .getContentAsString();
    String jobId = mapper.readTree(job).path("id").asString();
    String state = "";
    for (int i = 0; i < 200 && !state.equals("DONE") && !state.equals("FAILED"); i++) {
      Thread.sleep(50);
      state =
          mapper
              .readTree(
                  mvc.perform(get("/exports/" + jobId).with(admin()))
                      .andReturn()
                      .getResponse()
                      .getContentAsString())
              .path("status")
              .asString();
    }
    assertThat(state).isEqualTo("DONE");
    return mvc.perform(get("/exports/" + jobId + "/download").with(admin()))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsByteArray();
  }

  private static List<String> entries(byte[] zip) throws IOException {
    List<String> out = new ArrayList<>();
    try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zip))) {
      for (ZipEntry e; (e = zis.getNextEntry()) != null; ) out.add(e.getName());
    }
    return out;
  }
}
