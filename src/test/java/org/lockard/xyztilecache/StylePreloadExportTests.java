package org.lockard.xyztilecache;

import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.model.BoundingBox;
import org.lockard.xyztilecache.service.PreloadService;
import org.lockard.xyztilecache.service.StyleFiles;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Preloading and exporting a STYLE layer act on its sub-sources and style files. */
@SpringBootTest
@AutoConfigureMockMvc
class StylePreloadExportTests {

  @TempDir static File tileDir;

  @RegisterExtension
  static WireMockExtension wireMock =
      WireMockExtension.newInstance()
          .options(wireMockConfig().dynamicPort().gzipDisabled(true))
          .build();

  static final byte[] MVT = {0x1a, 0x02, 0x08, 0x01};
  static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G'};
  static final byte[] GLYPHS = {0x0a, 0x01, 0x41};

  @Autowired MockMvc mvc;
  @Autowired LayerStore layerStore;
  @Autowired StyleFiles styleFiles;
  @Autowired PreloadService preloadService;
  @Autowired ObjectMapper mapper;

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry registry) {
    registry.add("xyz.baseTileDirectory", () -> tileDir.getAbsolutePath());
    registry.add("xyz.layers", List::of);
  }

  static RequestPostProcessor admin() {
    return jwt()
        .jwt(j -> j.subject("admin").claim("preferred_username", "admin"))
        .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"));
  }

  @BeforeEach
  void setUp() throws Exception {
    String base = wireMock.baseUrl();
    wireMock.stubFor(
        WireMock.get("/s/style.json")
            .willReturn(
                okJson(
                    """
                    {"version": 8, "name": "Exp", "glyphs": "%1$s/f/{fontstack}/{range}.pbf",
                     "sources": {
                       "v": {"type": "vector", "minzoom": 1, "maxzoom": 2, "tiles": ["%1$s/v/{z}/{x}/{y}"]},
                       "r": {"type": "raster", "maxzoom": 1, "tiles": ["%1$s/r/{z}/{x}/{y}.png"]}
                     },
                     "layers": [{"id": "t", "type": "symbol", "source": "v", "source-layer": "x",
                                 "layout": {"text-font": ["F"], "text-field": "a"}}]}
                    """
                        .formatted(base))));
    wireMock.stubFor(WireMock.get(urlPathMatching("/f/.*")).willReturn(ok().withBody(GLYPHS)));
    wireMock.stubFor(WireMock.get(urlPathMatching("/v/.*")).willReturn(ok().withBody(MVT)));
    wireMock.stubFor(WireMock.get(urlPathMatching("/r/.*")).willReturn(ok().withBody(PNG)));
    for (String id : List.copyOf(layerStore.getLayers().keySet())) {
      mvc.perform(delete("/layers/" + id).with(admin()));
    }
    mvc.perform(
            post("/layers")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"sourceType\":\"STYLE\",\"id\":\"exp\",\"urlTemplate\":\""
                        + base
                        + "/s/style.json\"}"))
        .andExpect(status().isCreated());
    wireMock.resetRequests();
  }

  private static BoundingBox box(
      double north, double south, double east, double west, int maxZoom) {
    BoundingBox b = new BoundingBox();
    b.setNorth(north);
    b.setSouth(south);
    b.setEast(east);
    b.setWest(west);
    b.setMaxZoom(maxZoom);
    return b;
  }

  private void awaitRequests(String pathRegex, int n) throws InterruptedException {
    for (int i = 0;
        i < 100 && wireMock.findAll(getRequestedFor(urlPathMatching(pathRegex))).size() < n;
        i++) {
      Thread.sleep(50);
    }
  }

  @Test
  void preload_fetchesSubSourcesWithinTheirZoomRange() throws Exception {
    var preload =
        preloadService.submit(
            "p", box(80, -80, 179, -179, 2), 2, Set.of("exp"), List.of(), List.of());
    assertThat(preload.getLayers()).containsExactly("exp");

    // v: z1 (4) + z2 (16) tiles; r: z0 (1) + z1 (4). Nothing outside each source's range.
    awaitRequests("/[vr]/.*", 25);
    Thread.sleep(200);
    assertThat(wireMock.findAll(getRequestedFor(urlPathMatching("/v/.*")))).hasSize(20);
    assertThat(wireMock.findAll(getRequestedFor(urlPathMatching("/r/.*")))).hasSize(5);
    wireMock.verify(0, getRequestedFor(urlPathEqualTo("/v/0/0/0")));
    Path stored = tileDir.toPath().resolve("exp/sources/v/2/0/0.pbf");
    for (int i = 0; i < 50 && !Files.exists(stored); i++) Thread.sleep(50);
    assertThat(stored).exists();
  }

  private byte[] export(String body) throws Exception {
    String job =
        mvc.perform(
                post("/export").with(admin()).contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isAccepted())
            .andReturn()
            .getResponse()
            .getContentAsString();
    String jobId = mapper.readTree(job).path("id").asString();
    String state = "";
    for (int i = 0; i < 100 && !state.equals("DONE"); i++) {
      Thread.sleep(50);
      JsonNode s =
          mapper.readTree(
              mvc.perform(get("/exports/" + jobId).with(admin()))
                  .andReturn()
                  .getResponse()
                  .getContentAsString());
      state = s.path("status").asString();
    }
    assertThat(state).isEqualTo("DONE");
    return mvc.perform(get("/exports/" + jobId + "/download").with(admin()))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsByteArray();
  }

  private static List<String> entries(byte[] zip) throws Exception {
    List<String> entries = new ArrayList<>();
    try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zip))) {
      for (ZipEntry e; (e = zis.getNextEntry()) != null; ) entries.add(e.getName());
    }
    return entries;
  }

  @Test
  void export_bboxAndZoom_allStyleFilesButOnlyMatchingSourceTiles_thenImportRoundTrip()
      throws Exception {
    // Cache: v at z1 (0,0) and (1,1) and z2 (0,0); r at z0.
    for (String path :
        List.of(
            "/layers/exp/sources/v/1/0/0.pbf",
            "/layers/exp/sources/v/1/1/1.pbf",
            "/layers/exp/sources/v/2/0/0.pbf",
            "/layers/exp/sources/r/0/0/0.png")) {
      mvc.perform(get(path)).andExpect(status().isOk());
    }
    Path last = tileDir.toPath().resolve("exp/sources/r/0/0/0.png");
    for (int i = 0; i < 50 && !Files.exists(last); i++) Thread.sleep(50);
    Thread.sleep(200);

    // North-west quadrant, maxZoom 1: v z1 (0,0) only (z2 is above the requested max), r z0.
    byte[] zip =
        export(
            "{\"layers\":[\"exp\"],\"maxZoom\":1,\"boundingBox\":{\"north\":80,\"south\":1,\"east\":-1,\"west\":-179,\"maxZoom\":5}}");
    List<String> entries = entries(zip);
    assertThat(entries)
        .contains(
            "exp/layer.json",
            "exp/style.json",
            "exp/style-manifest.json",
            "exp/fonts/F/0-255.pbf",
            "exp/sources/v/1/0/0.pbf",
            "exp/sources/r/0/0/0.png")
        .doesNotContain("exp/sources/v/1/1/1.pbf", "exp/sources/v/2/0/0.pbf");

    // Whole layer without bbox: every cached tile.
    assertThat(entries(export("{\"layers\":[\"exp\"]}")))
        .contains("exp/sources/v/1/1/1.pbf", "exp/sources/v/2/0/0.pbf");

    // Wipe and import: the layer, its style and tiles come back without any network fetch.
    mvc.perform(delete("/layers/exp").with(admin())).andExpect(status().isNoContent());
    assertThat(tileDir.toPath().resolve("exp")).doesNotExist();
    wireMock.resetRequests();
    mvc.perform(
            multipart("/import")
                .file(new MockMultipartFile("file", "x.zip", "application/zip", zip))
                .with(admin()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.layersAdded[0]").value("exp"))
        .andExpect(jsonPath("$.tilesWritten").value(2));
    assertThat(styleFiles.manifest("exp")).isPresent();
    assertThat(tileDir.toPath().resolve("exp/fonts/F/0-255.pbf")).hasBinaryContent(GLYPHS);
    mvc.perform(get("/layers/exp/style.json")).andExpect(status().isOk());
    mvc.perform(get("/layers/exp/sources/v/1/0/0.pbf")).andExpect(status().isOk());
    mvc.perform(get("/layers/exp/fonts/F/0-255.pbf")).andExpect(status().isOk());
    wireMock.verify(0, getRequestedFor(urlPathMatching(".*")));
  }

  @Test
  void import_intoExistingLayerWithoutStyle_writesEveryStyleFile() throws Exception {
    byte[] zip = export("{\"layers\":[\"exp\"]}");
    // style-manifest.json sorts before style.json: the manifest landing first must not make the
    // import skip style.json as "already imported".
    List<String> entries = entries(zip);
    assertThat(entries.indexOf("exp/style-manifest.json"))
        .isLessThan(entries.indexOf("exp/style.json"));

    // Recreate the layer without importing its style (as a YAML layer on an offline box).
    mvc.perform(delete("/layers/exp").with(admin())).andExpect(status().isNoContent());
    layerStore.addLayer(
        new org.lockard.xyztilecache.model.StyleLayer(
            "exp",
            "exp",
            wireMock.baseUrl() + "/s/style.json",
            null,
            0,
            0,
            null,
            0,
            0,
            0,
            null,
            null));
    assertThat(styleFiles.manifest("exp")).isEmpty();

    mvc.perform(
            multipart("/import")
                .file(new MockMultipartFile("file", "x.zip", "application/zip", zip))
                .with(admin()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.layersSkipped[0]").value("exp"));
    assertThat(styleFiles.manifest("exp")).isPresent();
    assertThat(tileDir.toPath().resolve("exp/style.json")).exists();
    mvc.perform(get("/layers/exp/style.json")).andExpect(status().isOk());
  }

  @Test
  void glyphs_onlyStacksOfTheStyleAreStored() throws Exception {
    Path known = tileDir.toPath().resolve("exp/fonts/F/256-511.pbf");
    Files.deleteIfExists(known);
    mvc.perform(get("/layers/exp/fonts/F/256-511.pbf")).andExpect(status().isOk());
    assertThat(known).hasBinaryContent(GLYPHS);

    // Any reader can name a stack: it is passed through, never written to disk.
    mvc.perform(get("/layers/exp/fonts/Made Up/0-255.pbf")).andExpect(status().isOk());
    assertThat(tileDir.toPath().resolve("exp/fonts/Made Up")).doesNotExist();
  }

  @Test
  void import_ignoresUnknownOrUnsafeStyleEntries() throws Exception {
    var out = new ByteArrayOutputStream();
    try (var zos = new ZipOutputStream(out)) {
      for (String name :
          List.of(
              "exp/evil.sh",
              "exp/fonts/a/b/0-255.pbf",
              "exp/sources/v/1/0/x.pbf",
              "exp/sprite/a.exe")) {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(new byte[] {1});
        zos.closeEntry();
      }
      // The layer exists with a style: its style files are not replaced.
      zos.putNextEntry(new ZipEntry("exp/style.json"));
      zos.write("{}".getBytes());
      zos.closeEntry();
    }
    mvc.perform(
            multipart("/import")
                .file(new MockMultipartFile("file", "x.zip", "application/zip", out.toByteArray()))
                .with(admin()))
        .andExpect(status().isOk());
    Path dir = tileDir.toPath().resolve("exp");
    assertThat(dir.resolve("evil.sh")).doesNotExist();
    assertThat(dir.resolve("sprite/a.exe")).doesNotExist();
    assertThat(Files.readString(dir.resolve("style.json"))).contains("\"version\"");
  }
}
