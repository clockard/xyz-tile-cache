package org.lockard.xyztilecache.geocoder;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.io.File;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/** Local misses go to upstream Nominatim (signed-in callers), cached and served offline. */
@SpringBootTest
@AutoConfigureMockMvc
class UpstreamFallbackTests {

  @TempDir static File tileDir;

  @RegisterExtension
  static WireMockExtension nominatim =
      WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry registry) {
    registry.add("xyz.baseTileDirectory", () -> tileDir.getAbsolutePath());
    registry.add("xyz.geocoder.upstream.url", () -> nominatim.baseUrl() + "/");
    registry.add("xyz.geocoder.upstream.userAgent", () -> "test-agent/1.0");
    registry.add("xyz.geocoder.upstream.minIntervalMs", () -> 300);
  }

  @Autowired MockMvc mvc;
  @Autowired GeocoderAreaStore store;
  @Autowired GeocoderService service;
  @Autowired XyzConfiguration configuration;

  static final String PARIS =
      "[{\"place_id\":1,\"name\":\"Paris\",\"lat\":\"48.85\",\"lon\":\"2.35\"}]";

  static RequestPostProcessor user() {
    return jwt().jwt(j -> j.claim("preferred_username", "alice"));
  }

  @BeforeEach
  void setUp() throws Exception {
    nominatim.resetAll();
    configuration.setOffline(false);
    if (store.find("springfield").isEmpty()) {
      GeocoderTestData.addBuiltArea(store, service, "springfield", List.of());
    }
    nominatim.stubFor(
        WireMock.get(urlPathEqualTo("/search"))
            .withQueryParam("q", equalTo("Paris"))
            .willReturn(aResponse().withStatus(200).withBody(PARIS)));
  }

  @Test
  void localHitsNeverGoUpstream() throws Exception {
    mvc.perform(get("/nominatim/search").param("q", "Springfield").with(user()))
        .andExpect(jsonPath("$[0].name").value("Springfield"));
    nominatim.verify(0, getRequestedFor(urlPathEqualTo("/search")));
  }

  @Test
  void anonymousMissesStayLocal() throws Exception {
    mvc.perform(get("/nominatim/search").param("q", "Paris"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$").isEmpty());
    nominatim.verify(0, getRequestedFor(urlPathEqualTo("/search")));
  }

  @Test
  void missGoesUpstreamOnceThenComesFromTheCacheAlsoOffline() throws Exception {
    mvc.perform(
            get("/nominatim/search")
                .param("q", "Paris")
                .param("format", "json")
                .param("unrelated", "secret")
                .header("Accept-Language", "fr")
                .with(user()))
        .andExpect(status().isOk())
        .andExpect(header().string("X-Geocoder-Source", "upstream"))
        .andExpect(jsonPath("$[0].name").value("Paris"));
    nominatim.verify(
        1,
        getRequestedFor(urlPathEqualTo("/search"))
            .withQueryParam("format", equalTo("json"))
            .withQueryParam("accept-language", equalTo("fr"))
            .withQueryParam("unrelated", absent())
            .withHeader("User-Agent", equalTo("test-agent/1.0")));

    mvc.perform(
            get("/nominatim/search")
                .param("q", "Paris")
                .param("format", "json")
                .header("Accept-Language", "fr")
                .with(user()))
        .andExpect(header().string("X-Geocoder-Source", "upstream-cache"))
        .andExpect(jsonPath("$[0].name").value("Paris"));
    nominatim.verify(1, getRequestedFor(urlPathEqualTo("/search")));
    assertThat(service.root().resolve(NominatimProxy.CACHE_DIR)).isNotEmptyDirectory();

    configuration.setOffline(true);
    mvc.perform(
            get("/nominatim/search")
                .param("q", "Paris")
                .param("format", "json")
                .header("Accept-Language", "fr")
                .with(user()))
        .andExpect(jsonPath("$[0].name").value("Paris"));
    // Offline and never asked before: the local (empty) answer.
    mvc.perform(get("/nominatim/search").param("q", "Lyon").with(user()))
        .andExpect(jsonPath("$").isEmpty())
        .andExpect(header().doesNotExist("X-Geocoder-Source"));
    nominatim.verify(1, getRequestedFor(urlPathEqualTo("/search")));
  }

  @Test
  void upstreamErrorsFallBackToTheLocalAnswer() throws Exception {
    nominatim.stubFor(
        WireMock.get(urlPathEqualTo("/reverse")).willReturn(aResponse().withStatus(500)));
    mvc.perform(get("/nominatim/reverse").param("lat", "0").param("lon", "0").with(user()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.error").value("Unable to geocode"));
  }

  @Test
  void requestsAreSpacedOut() throws Exception {
    nominatim.stubFor(
        WireMock.get(urlPathEqualTo("/lookup"))
            .willReturn(aResponse().withStatus(200).withBody("[]")));
    long start = System.nanoTime();
    for (String id : List.of("N1", "N2", "N3")) {
      mvc.perform(get("/nominatim/lookup").param("osm_ids", id).with(user()))
          .andExpect(header().string("X-Geocoder-Source", "upstream"));
    }
    long elapsedMs = (System.nanoTime() - start) / 1_000_000;
    // Three requests 300 ms apart: at least 600 ms.
    assertThat(elapsedMs).isGreaterThanOrEqualTo(590);
    nominatim.verify(3, getRequestedFor(urlPathEqualTo("/lookup")));
  }
}
