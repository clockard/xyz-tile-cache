package org.lockard.xyztilecache.geocoder;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

/** OVERPASS areas: one query per build, read like an extract, with Overpass's failure modes. */
@SpringBootTest
@AutoConfigureMockMvc
class OverpassTests {

  @TempDir static File tileDir;
  @TempDir static File toolDir;

  @RegisterExtension
  static WireMockExtension overpass =
      WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry registry) {
    registry.add("xyz.baseTileDirectory", () -> tileDir.getAbsolutePath());
    registry.add("xyz.geocoder.overpass.url", () -> overpass.baseUrl() + "/api/interpreter");
    registry.add("xyz.geocoder.overpass.minIntervalMs", () -> 0);
    registry.add("xyz.geocoder.overpass.userAgent", () -> "overpass-test/1.0");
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
  @Autowired XyzConfiguration configuration;

  static final JsonMapper JSON = JsonMapper.builder().build();
  static final Map<String, Object> SPRINGFIELD =
      Map.of("west", 9.8, "south", 49.8, "east", 10.2, "north", 50.2);

  static JwtRequestPostProcessor admin() {
    return jwt().authorities(new SimpleGrantedAuthority("ROLE_ADMIN"));
  }

  @BeforeEach
  void reset() {
    overpass.resetAll();
    configuration.setOffline(false);
  }

  void create(String id, Map<String, Object> bbox, int expect) throws Exception {
    mvc.perform(
            post("/geocoder/areas")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    JSON.writeValueAsString(Map.of("id", id, "source", "OVERPASS", "bbox", bbox))))
        .andExpect(status().is(expect));
  }

  @SuppressWarnings("unchecked")
  Map<String, Object> awaitBuilt(String id) throws Exception {
    for (int i = 0; i < 300; i++) {
      Map<String, Object> area =
          JSON.readValue(
              mvc.perform(get("/geocoder/areas/" + id).with(admin()))
                  .andReturn()
                  .getResponse()
                  .getContentAsString(),
              Map.class);
      if (("READY".equals(area.get("status")) || "FAILED".equals(area.get("status")))
          && area.get("progress") == null) {
        return area;
      }
      Thread.sleep(50);
    }
    throw new AssertionError("not built");
  }

  void answer(int status, byte[] body) {
    overpass.stubFor(
        WireMock.post(urlPathEqualTo("/api/interpreter"))
            .willReturn(aResponse().withStatus(status).withBody(body)));
  }

  @Test
  void queriesOnceAndIndexesTheAnswer() throws Exception {
    answer(200, Files.readAllBytes(GeocoderTestData.osmFile()));
    create("town", SPRINGFIELD, 201);
    Map<String, Object> area = awaitBuilt("town");
    assertThat(area).containsEntry("status", "READY").containsEntry("featureCount", 14);
    overpass.verify(
        1,
        postRequestedFor(urlPathEqualTo("/api/interpreter"))
            .withHeader("User-Agent", equalTo("overpass-test/1.0"))
            .withRequestBody(containing("data="))
            .withRequestBody(containing("out%3Axml"))
            .withRequestBody(containing("49.800000%2C9.800000%2C50.200000%2C10.200000")));
    mvc.perform(get("/nominatim/search").param("q", "Moe's Tavern").param("addressdetails", "1"))
        .andExpect(jsonPath("$[0].address.road").value("Main Street"));

    // Offline: the rebuild reuses the last answer without asking again.
    configuration.setOffline(true);
    mvc.perform(post("/geocoder/areas/town/build").with(admin())).andExpect(status().isAccepted());
    Map<String, Object> rebuilt = awaitBuilt("town");
    assertThat(rebuilt).containsEntry("status", "READY").doesNotContainKey("error");
    assertThat(rebuilt.get("builtAt")).isNotEqualTo(area.get("builtAt"));
    overpass.verify(1, postRequestedFor(urlPathEqualTo("/api/interpreter")));
  }

  @Test
  void aRuntimeErrorRemarkIsAFailure() throws Exception {
    answer(
        200,
        ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<osm version=\"0.6\">\n"
                + "<remark> runtime error: Query timed out in \"query\" at line 3 after 180 seconds. </remark>\n</osm>\n")
            .getBytes());
    create("timeout", SPRINGFIELD, 201);
    Map<String, Object> area = awaitBuilt("timeout");
    assertThat(area).containsEntry("status", "FAILED");
    assertThat((String) area.get("error"))
        .contains("Overpass could not answer")
        .contains("timed out");
  }

  @Test
  void busyServerIsAskedAgain() throws Exception {
    overpass.stubFor(
        WireMock.post(urlPathEqualTo("/api/interpreter"))
            .inScenario("busy")
            .whenScenarioStateIs(Scenario.STARTED)
            .willReturn(aResponse().withStatus(429).withHeader("Retry-After", "1"))
            .willSetStateTo("free"));
    overpass.stubFor(
        WireMock.post(urlPathEqualTo("/api/interpreter"))
            .inScenario("busy")
            .whenScenarioStateIs("free")
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody(Files.readAllBytes(GeocoderTestData.osmFile()))));
    create("busy", SPRINGFIELD, 201);
    assertThat(awaitBuilt("busy")).containsEntry("status", "READY");
    overpass.verify(2, postRequestedFor(urlPathEqualTo("/api/interpreter")));
  }

  /** A gateway in front of Overpass answers 502 while its backends are down for a moment. */
  @Test
  void badGatewayIsAskedAgain() throws Exception {
    overpass.stubFor(
        WireMock.post(urlPathEqualTo("/api/interpreter"))
            .inScenario("gateway")
            .whenScenarioStateIs(Scenario.STARTED)
            .willReturn(aResponse().withStatus(502).withHeader("Retry-After", "1"))
            .willSetStateTo("up"));
    overpass.stubFor(
        WireMock.post(urlPathEqualTo("/api/interpreter"))
            .inScenario("gateway")
            .whenScenarioStateIs("up")
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody(Files.readAllBytes(GeocoderTestData.osmFile()))));
    create("gateway", SPRINGFIELD, 201);
    assertThat(awaitBuilt("gateway")).containsEntry("status", "READY");
    overpass.verify(2, postRequestedFor(urlPathEqualTo("/api/interpreter")));
  }

  @Test
  void largeAreasAreRefusedAndSourcesSayWhatHappens() throws Exception {
    create("huge", Map.of("west", 5, "south", 45, "east", 15, "north", 55), 400);
    mvc.perform(get("/geocoder/sources"))
        .andExpect(jsonPath("$[?(@.id == 'OVERPASS')].inputs[0]").value("bbox"));
    mvc.perform(
            post("/geocoder/areas/preview")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    JSON.writeValueAsString(Map.of("source", "OVERPASS", "bbox", SPRINGFIELD))))
        .andExpect(jsonPath("$.action").value("Query & Index"))
        .andExpect(jsonPath("$.description").value(org.hamcrest.Matchers.containsString("km²")));
  }

  @Test
  void queryAndSwitches() {
    XyzConfiguration config = new XyzConfiguration();
    OverpassConnector c = new OverpassConnector(config, null);
    String q = c.query(new GeocoderArea.GeoBox(9.8, 49.8, 10.2, 50.2));
    assertThat(q)
        .startsWith("[out:xml][timeout:180]")
        .contains("[bbox:49.800000,9.800000,50.200000,10.200000]")
        .contains("node[name];")
        .contains("admin_level~\"^([4-9]|10)$\"")
        .contains("(._;>;);")
        .doesNotContain("rel[name];");
    assertThat(OverpassConnector.areaKm2(new GeocoderArea.GeoBox(0, 0, 1, 1)))
        .isBetween(12_000.0, 12_500.0);
    config.getGeocoder().getOverpass().setUrl("");
    assertThat(c.enabled()).isFalse();
    assertThatThrownBy(
            () ->
                c.validate(
                    new GeocoderArea(
                        "x",
                        "x",
                        new GeocoderArea.GeoBox(0, 0, 0.1, 0.1),
                        GeocoderArea.Source.OVERPASS,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        0,
                        null,
                        null,
                        null)))
        .hasMessageContaining("not configured");
  }
}
