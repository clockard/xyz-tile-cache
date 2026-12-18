package org.lockard.xyztilecache;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.serverError;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.pmtiles.TestRangeResponseTransformer;
import org.lockard.xyztilecache.service.PmtilesManager;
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
import tools.jackson.databind.ObjectMapper;

/**
 * A STYLE layer's pmtiles:// source is cached like a PMTILES layer, inside the layer's directory:
 * archives (bbox extracts) under sources/{dir}/ are read first, then cached tiles, then the remote
 * archive; archives export and import with the layer, so it works offline.
 */
@SpringBootTest
@AutoConfigureMockMvc
class StylePmtilesSourceTests {

  @TempDir static File tileDir;

  static final byte[] FIXTURE = load("test_fixture_1.pmtiles");

  static byte[] load(String name) {
    try {
      URL url = StylePmtilesSourceTests.class.getClassLoader().getResource(name);
      return Files.readAllBytes(Path.of(url.toURI()));
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  @RegisterExtension
  static WireMockExtension wireMock =
      WireMockExtension.newInstance()
          .options(
              wireMockConfig()
                  .dynamicPort()
                  .gzipDisabled(true)
                  .extensions(new TestRangeResponseTransformer(FIXTURE)))
          .build();

  @Autowired MockMvc mvc;
  @Autowired LayerStore layerStore;
  @Autowired StyleFiles styleFiles;
  @Autowired PmtilesManager pmtilesManager;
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
    wireMock.stubFor(
        WireMock.get("/pm/style.json")
            .willReturn(
                okJson(
                    """
                    {"version": 8, "name": "PM",
                     "sources": {"pm": {"type": "vector", "url": "pmtiles://%s/a.pmtiles"}},
                     "layers": [{"id": "l", "type": "line", "source": "pm", "source-layer": "x"}]}
                    """
                        .formatted(wireMock.baseUrl()))));
    wireMock.stubFor(
        WireMock.get("/a.pmtiles")
            .willReturn(aResponse().withStatus(206).withTransformers("range")));
    for (String id : List.copyOf(layerStore.getLayers().keySet())) {
      mvc.perform(delete("/layers/" + id).with(admin()));
    }
    mvc.perform(
            post("/layers")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"sourceType\":\"STYLE\",\"id\":\"pmstyle\",\"urlTemplate\":\""
                        + wireMock.baseUrl()
                        + "/pm/style.json\"}"))
        .andExpect(status().isCreated());
  }

  @Test
  void pmtilesSource_isCachedInTheLayerDirectory() throws Exception {
    var source = styleFiles.manifest("pmstyle").orElseThrow().sources().get("pm");
    assertThat(source.isPmtiles()).isTrue();
    assertThat(source.urlTemplate()).isEqualTo(wireMock.baseUrl() + "/a.pmtiles");
    String ext = source.sourceInfo().format();

    mvc.perform(get("/layers/pmstyle/style.json"))
        .andExpect(
            jsonPath("$.sources.pm.tiles[0]")
                .value("http://localhost/layers/pmstyle/sources/pm/{z}/{x}/{y}." + ext))
        .andExpect(jsonPath("$.sources.pm.url").doesNotExist());

    mvc.perform(get("/layers/pmstyle/sources/pm/0/0/0." + ext))
        .andExpect(status().isOk())
        .andExpect(header().exists("Content-Type"));
    Path cached = tileDir.toPath().resolve("pmstyle/sources/pm/0/0/0." + ext);
    for (int i = 0; i < 50 && !Files.exists(cached); i++) Thread.sleep(50);
    assertThat(cached).exists();
  }

  @Test
  void localArchive_servesWithoutUpstream_andRoundTripsThroughExport() throws Exception {
    String ext =
        styleFiles.manifest("pmstyle").orElseThrow().sources().get("pm").sourceInfo().format();
    // An archive in the source directory, as a preload's bbox extract would leave it.
    Path archive = tileDir.toPath().resolve("pmstyle/sources/pm/extract.pmtiles");
    Files.createDirectories(archive.getParent());
    Files.write(archive, FIXTURE);
    pmtilesManager.notifyFileAvailable(archive);

    wireMock.stubFor(WireMock.get("/a.pmtiles").willReturn(serverError()));
    wireMock.resetRequests();
    mvc.perform(get("/layers/pmstyle/sources/pm/0/0/0." + ext)).andExpect(status().isOk());
    wireMock.verify(0, getRequestedFor(urlPathEqualTo("/a.pmtiles")));

    byte[] zip = export("{\"layers\":[\"pmstyle\"]}");
    List<String> entries = new ArrayList<>();
    try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zip))) {
      for (ZipEntry e; (e = zis.getNextEntry()) != null; ) entries.add(e.getName());
    }
    assertThat(entries)
        .contains(
            "pmstyle/layer.json",
            "pmstyle/style.json",
            "pmstyle/style-manifest.json",
            "pmstyle/sources/pm/extract.pmtiles");

    // Wipe, re-import: the archive comes back and serves the source with the upstream down.
    mvc.perform(delete("/layers/pmstyle").with(admin())).andExpect(status().isNoContent());
    assertThat(tileDir.toPath().resolve("pmstyle")).doesNotExist();
    mvc.perform(
            multipart("/import")
                .file(new MockMultipartFile("file", "x.zip", "application/zip", zip))
                .with(admin()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.pmtilesImported").value(1));
    assertThat(archive).exists();
    wireMock.resetRequests();
    mvc.perform(get("/layers/pmstyle/sources/pm/0/0/0." + ext)).andExpect(status().isOk());
    wireMock.verify(0, getRequestedFor(urlPathEqualTo("/a.pmtiles")));
  }

  @Test
  void preloadOfAStyleReportsItsSubSourceExtract(
      @Autowired org.lockard.xyztilecache.service.PreloadService preloads) {
    var preload = new org.lockard.xyztilecache.model.Preload();
    preload.setName("area");
    preload.setLayers(List.of("pmstyle"));
    assertThat(preloads.pmtilesExtractPath(preload))
        .isEqualTo(tileDir.toPath().resolve("pmstyle/sources/pm/area.pmtiles"));
  }

  @Test
  void unreadableArchive_failsTheImport() throws Exception {
    wireMock.stubFor(
        WireMock.get("/bad/style.json")
            .willReturn(
                okJson(
                    "{\"version\":8,\"sources\":{\"p\":{\"type\":\"vector\",\"url\":\"pmtiles://"
                        + wireMock.baseUrl()
                        + "/missing.pmtiles\"}},\"layers\":[]}")));
    wireMock.stubFor(WireMock.get("/missing.pmtiles").willReturn(WireMock.notFound()));
    mvc.perform(
            post("/layers")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"sourceType\":\"STYLE\",\"id\":\"bad\",\"urlTemplate\":\""
                        + wireMock.baseUrl()
                        + "/bad/style.json\"}"))
        .andExpect(status().isBadGateway());
    assertThat(layerStore.getLayer("bad")).isEmpty();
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
        .andReturn()
        .getResponse()
        .getContentAsByteArray();
  }
}
