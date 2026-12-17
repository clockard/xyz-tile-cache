package org.lockard.xyztilecache.geocoder;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

/** {@code /geocoder/areas}: create, download or upload an extract, build, change and delete. */
@SpringBootTest
@AutoConfigureMockMvc
class GeocoderAreaApiTests {

  @TempDir static File tileDir;
  @TempDir static File toolDir;

  @RegisterExtension
  static WireMockExtension wireMock =
      WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry registry) {
    registry.add("xyz.baseTileDirectory", () -> tileDir.getAbsolutePath());
    registry.add(
        "xyz.geocoder.ogr2ogrCommand",
        () -> {
          try {
            return GeocoderTestData.stubOgr2ogr(toolDir.toPath()).toString();
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          }
        });
  }

  @Autowired MockMvc mvc;
  @Autowired GeocoderService service;

  static final JsonMapper JSON = JsonMapper.builder().build();

  static JwtRequestPostProcessor admin() {
    return jwt().authorities(new SimpleGrantedAuthority("ROLE_ADMIN"));
  }

  static byte[] osm() throws IOException {
    return Files.readAllBytes(GeocoderTestData.osmFile());
  }

  String createJson(Map<String, Object> body) {
    return JSON.writeValueAsString(body);
  }

  /** Polls the area until its build has finished. */
  @SuppressWarnings("unchecked")
  Map<String, Object> awaitBuilt(String id) throws Exception {
    for (int i = 0; i < 200; i++) {
      String body =
          mvc.perform(get("/geocoder/areas/" + id).with(admin()))
              .andReturn()
              .getResponse()
              .getContentAsString();
      Map<String, Object> area = JSON.readValue(body, Map.class);
      if ("READY".equals(area.get("status")) || "FAILED".equals(area.get("status"))) return area;
      Thread.sleep(50);
    }
    throw new AssertionError("Area " + id + " did not finish building.");
  }

  @Test
  void writesNeedAdmin() throws Exception {
    String body = createJson(Map.of("id", "x", "source", "PBF_UPLOAD"));
    mvc.perform(post("/geocoder/areas").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isUnauthorized());
    mvc.perform(
            post("/geocoder/areas")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
                .with(jwt().jwt(j -> j.claim("preferred_username", "alice"))))
        .andExpect(status().isForbidden());
  }

  @Test
  void downloadsAndBuildsAPbfUrlArea() throws Exception {
    wireMock.stubFor(
        WireMock.get(urlPathEqualTo("/extracts/springfield.osm.pbf"))
            .willReturn(aResponse().withStatus(200).withBody(osm())));
    mvc.perform(
            post("/geocoder/areas")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    createJson(
                        Map.of(
                            "name",
                            "Spring Field!",
                            "source",
                            "PBF_URL",
                            "pbfUrl",
                            wireMock.baseUrl() + "/extracts/springfield.osm.pbf",
                            "bbox",
                            Map.of("west", 9.8, "south", 49.8, "east", 10.2, "north", 50.2)))))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.id").value("spring-field"))
        .andExpect(jsonPath("$.status").value("PENDING"));
    Map<String, Object> area = awaitBuilt("spring-field");
    assertThat(area).containsEntry("status", "READY").containsEntry("featureCount", 14);
    assertThat(area.get("builtAt")).isNotNull();
    assertThat(service.areaDir("spring-field").resolve("source.osm")).exists();
    mvc.perform(get("/nominatim/search").param("q", "Moe's Tavern"))
        .andExpect(jsonPath("$[0].name").value("Moe's Tavern"));

    // Rebuild while the source is failing (500; a busy 503 would be retried first): the extract
    // already downloaded is used.
    wireMock.stubFor(
        WireMock.get(urlPathEqualTo("/extracts/springfield.osm.pbf"))
            .willReturn(aResponse().withStatus(500)));
    mvc.perform(post("/geocoder/areas/spring-field/build").with(admin()))
        .andExpect(status().isAccepted());
    assertThat(awaitBuilt("spring-field")).containsEntry("status", "READY");

    mvc.perform(delete("/geocoder/areas/spring-field").with(admin()))
        .andExpect(status().isNoContent());
    assertThat(service.areaDir("spring-field")).doesNotExist();
    mvc.perform(get("/geocoder/areas/spring-field").with(admin())).andExpect(status().isNotFound());
  }

  @Test
  void failedDownloadMarksTheAreaFailed() throws Exception {
    wireMock.stubFor(
        WireMock.get(urlPathEqualTo("/extracts/missing.osm.pbf"))
            .willReturn(aResponse().withStatus(404)));
    mvc.perform(
            post("/geocoder/areas")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    createJson(
                        Map.of(
                            "id",
                            "missing",
                            "source",
                            "PBF_URL",
                            "pbfUrl",
                            wireMock.baseUrl() + "/extracts/missing.osm.pbf"))))
        .andExpect(status().isCreated());
    Map<String, Object> area = awaitBuilt("missing");
    assertThat(area).containsEntry("status", "FAILED");
    assertThat((String) area.get("error")).contains("HTTP 404");
  }

  @Test
  void uploadBuildsAndComputesTheBbox() throws Exception {
    mvc.perform(
            post("/geocoder/areas")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(createJson(Map.of("id", "uploaded", "source", "PBF_UPLOAD"))))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.status").value("PENDING"));
    mvc.perform(post("/geocoder/areas/uploaded/build").with(admin()))
        .andExpect(status().isConflict());
    mvc.perform(
            multipart("/geocoder/areas/uploaded/upload")
                .file(
                    new MockMultipartFile(
                        "file", "junk.bin", "application/octet-stream", new byte[] {1, 2, 3}))
                .with(admin()))
        .andExpect(status().isBadRequest());
    mvc.perform(
            multipart("/geocoder/areas/uploaded/upload")
                .file(new MockMultipartFile("file", "springfield.osm", "application/xml", osm()))
                .with(admin()))
        .andExpect(status().isAccepted());
    Map<String, Object> area = awaitBuilt("uploaded");
    assertThat(area).containsEntry("status", "READY");
    @SuppressWarnings("unchecked")
    Map<String, Object> bbox = (Map<String, Object>) area.get("bbox");
    assertThat(((Number) bbox.get("west")).doubleValue()).isLessThan(9.99);
    assertThat(((Number) bbox.get("north")).doubleValue()).isGreaterThan(50.1);

    // Make it private: anonymous callers no longer see it at all.
    mvc.perform(
            put("/geocoder/areas/uploaded")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(createJson(Map.of("allowedUsers", java.util.List.of("alice")))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.allowedUsers[0]").value("alice"))
        .andExpect(jsonPath("$.status").value("READY"));
    mvc.perform(get("/geocoder/areas/uploaded")).andExpect(status().isNotFound());
    mvc.perform(get("/geocoder/areas")).andExpect(jsonPath("$[?(@.id == 'uploaded')]").isEmpty());
    mvc.perform(
            get("/geocoder/areas/uploaded")
                .with(jwt().jwt(j -> j.claim("preferred_username", "alice"))))
        .andExpect(status().isOk());
  }

  @Test
  void sourcesAndPreview() throws Exception {
    mvc.perform(get("/geocoder/sources"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[?(@.id == 'PBF_URL')].inputs[0]").value("url"))
        .andExpect(jsonPath("$[?(@.id == 'PBF_UPLOAD')].rebuildable").value(false))
        .andExpect(
            jsonPath("$[?(@.id == 'VECTOR_TILES')].label").value("Names in cached vector tiles"));
    String body =
        createJson(
            Map.of(
                "source",
                "PBF_URL",
                "pbfUrl",
                "https://example.com/x.osm.pbf",
                "bbox",
                Map.of("west", 9.8, "south", 49.8, "east", 10.2, "north", 50.2)));
    mvc.perform(
            post("/geocoder/areas/preview")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.action").value("Download & Index"))
        .andExpect(
            jsonPath("$.description")
                .value(org.hamcrest.Matchers.containsString("https://example.com/x.osm.pbf")))
        .andExpect(
            jsonPath("$.warnings[0]").value(org.hamcrest.Matchers.containsString("whole file")))
        .andExpect(jsonPath("$.error").doesNotExist());
    mvc.perform(
            post("/geocoder/areas/preview")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(createJson(Map.of("source", "PBF_URL"))))
        .andExpect(jsonPath("$.error").value("pbfUrl is required."));
    mvc.perform(
            post("/geocoder/areas/preview")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(createJson(Map.of("source", "PBF_UPLOAD"))))
        .andExpect(jsonPath("$.action").value("Upload & Index"));
    mvc.perform(
            post("/geocoder/areas/preview").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isUnauthorized());
    // Nothing was created.
    mvc.perform(get("/geocoder/areas/preview").with(admin())).andExpect(status().isNotFound());
  }

  @Test
  void rejectsInvalidAreas() throws Exception {
    for (Map<String, Object> body :
        java.util.List.<Map<String, Object>>of(
            Map.of("id", "a", "source", "PBF_URL"),
            Map.of("id", "a", "source", "PBF_URL", "pbfUrl", "file:///etc/passwd"),
            Map.of("id", "../x", "source", "PBF_UPLOAD"),
            Map.of("id", "a"),
            Map.of(
                "id",
                "a",
                "source",
                "PBF_UPLOAD",
                "bbox",
                Map.of("west", 10, "south", 50, "east", 9, "north", 51)))) {
      mvc.perform(
              post("/geocoder/areas")
                  .with(admin())
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(createJson(body)))
          .andExpect(status().isBadRequest());
    }
    mvc.perform(
            post("/geocoder/areas")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(createJson(Map.of("id", "dup", "source", "PBF_UPLOAD"))))
        .andExpect(status().isCreated());
    mvc.perform(
            post("/geocoder/areas")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(createJson(Map.of("id", "dup", "source", "PBF_UPLOAD"))))
        .andExpect(status().isBadRequest());
  }
}
