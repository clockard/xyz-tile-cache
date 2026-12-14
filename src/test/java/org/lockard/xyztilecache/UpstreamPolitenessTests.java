package org.lockard.xyztilecache;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.io.File;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.config.LayerProperties;
import org.lockard.xyztilecache.model.LayerPolicy;
import org.lockard.xyztilecache.store.LayerStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** Roadmap item 2: preloadAllowed, rate limits, User-Agent and 429 handling. */
@SpringBootTest
@AutoConfigureMockMvc
class UpstreamPolitenessTests {

  @TempDir static File tileDir;

  @RegisterExtension
  static WireMockExtension wireMock =
      WireMockExtension.newInstance()
          .options(wireMockConfig().dynamicPort().gzipDisabled(true))
          .build();

  @Autowired MockMvc mvc;
  @Autowired LayerStore layerStore;

  @DynamicPropertySource
  static void testProperties(DynamicPropertyRegistry registry) {
    registry.add("xyz.baseTileDirectory", () -> tileDir.getAbsolutePath());
    registry.add("xyz.upstream.contact", () -> "ops@example.org");
    registry.add("xyz.upstream.maxWaitMillis", () -> "100");
    registry.add(
        "xyz.layers",
        () ->
            List.of(
                layer("nopreload", "/nopreload", new LayerPolicy(false, null, null, null)),
                layer("slow", "/slow", new LayerPolicy(null, 5.0, null, null)),
                layer("throttled", "/throttled", null),
                layer("ua", "/ua", null)));
  }

  private static LayerProperties layer(String id, String path, LayerPolicy policy) {
    LayerProperties p = new LayerProperties();
    p.setId(id);
    p.setName(id);
    p.setUrlTemplate(wireMock.baseUrl() + path + "/{z}/{x}/{y}.png");
    p.setPolicy(policy);
    return p;
  }

  @BeforeEach
  void reset() {
    for (String id : List.of("nopreload", "slow", "throttled", "ua")) {
      layerStore.getRuntimeState(id).sourceSucceeded();
    }
    wireMock.resetAll();
  }

  private static org.springframework.test.web.servlet.request.RequestPostProcessor admin() {
    return jwt()
        .jwt(j -> j.subject("alice").claim("preferred_username", "alice"))
        .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"));
  }

  @Test
  void preloadOfForbiddenLayerIsRejected() throws Exception {
    mvc.perform(
            post("/preloads")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"boundingBox\":{\"north\":1,\"south\":0,\"east\":1,\"west\":0},"
                        + "\"maxZoom\":1,\"layers\":[\"nopreload\",\"ua\"]}"))
        .andExpect(status().isBadRequest())
        .andExpect(content().string(org.hamcrest.Matchers.containsString("nopreload")));
  }

  @Test
  void browsingAForbiddenLayerStillWorks() throws Exception {
    wireMock.stubFor(WireMock.get(urlPathMatching("/nopreload/.*")).willReturn(ok("png")));
    mvc.perform(get("/tilesZXY/nopreload/1/0/0.png")).andExpect(status().isOk());
  }

  @Test
  void policyIsExposedOnTheLayer() throws Exception {
    mvc.perform(get("/layers").with(admin()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[?(@.id=='nopreload')].policy.preloadAllowed").value(false))
        .andExpect(jsonPath("$[?(@.id=='ua')].policy").isEmpty());
  }

  @Test
  void userAgentCarriesTheContact() throws Exception {
    wireMock.stubFor(WireMock.get(urlPathMatching("/ua/.*")).willReturn(ok("png")));
    mvc.perform(get("/tilesZXY/ua/2/1/1.png")).andExpect(status().isOk());
    wireMock.verify(
        getRequestedFor(urlPathEqualTo("/ua/2/1/1.png"))
            .withHeader("User-Agent", matching("xyz-tile-cache/\\S+ \\(\\+ops@example\\.org\\)")));
  }

  @Test
  void rateLimitedLayerSpacesRequestsAndRefusesBeyondTheWait() throws Exception {
    wireMock.stubFor(WireMock.get(urlPathMatching("/slow/.*")).willReturn(ok("png")));
    // 5/s = one slot every 200 ms; a map request waits at most 100 ms.
    mvc.perform(get("/tilesZXY/slow/3/0/0.png")).andExpect(status().isOk());
    mvc.perform(get("/tilesZXY/slow/3/0/1.png")).andExpect(status().isServiceUnavailable());
    Thread.sleep(250);
    mvc.perform(get("/tilesZXY/slow/3/0/2.png")).andExpect(status().isOk());
    List<LoggedRequest> requests = wireMock.findAll(getRequestedFor(urlPathMatching("/slow/.*")));
    assertThat(requests).hasSize(2);
    long gap =
        requests.get(1).getLoggedDate().getTime() - requests.get(0).getLoggedDate().getTime();
    assertThat(gap).isGreaterThanOrEqualTo(180);
    // Waiting for a slot is not a source failure.
    assertThat(layerStore.getRuntimeState("slow").requestStrategy())
        .isEqualTo(org.lockard.xyztilecache.model.Layer.RequestStrategy.PROCEED);
  }

  @Test
  void retryAfterBlocksTheLayer() throws Exception {
    wireMock.stubFor(
        WireMock.get(urlPathMatching("/throttled/.*"))
            .willReturn(aResponse().withStatus(429).withHeader("Retry-After", "30")));
    mvc.perform(get("/tilesZXY/throttled/1/0/0.png")).andExpect(status().isServiceUnavailable());
    mvc.perform(get("/tilesZXY/throttled/1/1/0.png")).andExpect(status().isServiceUnavailable());
    // The second request never reached the source: the layer is blocked for 30 s.
    wireMock.verify(1, getRequestedFor(urlPathMatching("/throttled/.*")));
    assertThat(layerStore.getRuntimeState("throttled").getUpstreamThrottled()).isEqualTo(1);
    mvc.perform(get("/stats"))
        .andExpect(jsonPath("$.layers[?(@.name=='throttled')].upstreamThrottled").value(1));
  }
}
