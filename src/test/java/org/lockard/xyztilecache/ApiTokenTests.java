package org.lockard.xyztilecache;

import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/** Roadmap item 5: personal API tokens that act as the user who created them. */
@SpringBootTest
@AutoConfigureMockMvc
class ApiTokenTests {

  @TempDir static File tileDir;

  @RegisterExtension
  static WireMockExtension wireMock =
      WireMockExtension.newInstance()
          .options(wireMockConfig().dynamicPort().gzipDisabled(true))
          .build();

  @Autowired MockMvc mvc;

  @DynamicPropertySource
  static void testProperties(DynamicPropertyRegistry registry) {
    registry.add("xyz.baseTileDirectory", () -> tileDir.getAbsolutePath());
    registry.add(
        "xyz.layers",
        () -> {
          LayerProps alice = TestLayers.xyzProperties("alice-only", url("a"));
          alice.setAllowedUsers(List.of("alice"));
          LayerProps team = TestLayers.xyzProperties("team-only", url("t"));
          team.setAllowedGroups(List.of("foresters"));
          LayerProps bob = TestLayers.xyzProperties("bob-only", url("b"));
          bob.setAllowedUsers(List.of("bob"));
          return List.of(alice, team, bob);
        });
  }

  private static String url(String p) {
    return wireMock.baseUrl() + "/" + p + "/{z}/{x}/{y}.png";
  }

  @BeforeEach
  void stub() {
    wireMock.stubFor(WireMock.get(urlPathMatching("/.*")).willReturn(ok("png")));
  }

  private static RequestPostProcessor alice() {
    return jwt()
        .jwt(
            j ->
                j.subject("sub-alice")
                    .claim("preferred_username", "alice")
                    .claim("groups", List.of("foresters")));
  }

  private static RequestPostProcessor admin() {
    return jwt()
        .jwt(j -> j.subject("sub-root").claim("preferred_username", "root"))
        .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"));
  }

  private String create(RequestPostProcessor who, String name) throws Exception {
    String body =
        mvc.perform(
                post("/api-tokens")
                    .with(who)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"name\":\"" + name + "\",\"lifetimeDays\":30}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.info.name").value(name))
            .andExpect(jsonPath("$.info.secretHash").doesNotExist())
            .andReturn()
            .getResponse()
            .getContentAsString();
    String token = body.replaceAll(".*\"token\":\"([^\"]+)\".*", "$1");
    assertThat(token).startsWith("xyz_");
    return token;
  }

  @Test
  void tokenActsAsItsUserForUsernameAndGroupAcls() throws Exception {
    String token = create(alice(), "qgis");

    mvc.perform(get("/tilesZXY/alice-only/1/0/0.png").header("Authorization", "Bearer " + token))
        .andExpect(status().isOk());
    mvc.perform(get("/tilesZXY/team-only/1/0/0.png").header("X-API-Key", token))
        .andExpect(status().isOk());
    mvc.perform(get("/tilesZXY/alice-only/1/1/0.png").param("key", token))
        .andExpect(status().isOk());
    // Not alice's: forbidden, exactly as for her login.
    mvc.perform(get("/tilesZXY/bob-only/1/0/0.png").param("key", token))
        .andExpect(status().isForbidden());
    // And anonymous is still refused.
    mvc.perform(get("/tilesZXY/alice-only/1/0/0.png")).andExpect(status().isUnauthorized());
    // GET /layers is filtered the same way.
    mvc.perform(get("/layers").param("key", token))
        .andExpect(jsonPath("$[?(@.id=='alice-only')]").isNotEmpty())
        .andExpect(jsonPath("$[?(@.id=='bob-only')]").isEmpty());
  }

  @Test
  void writeAccessFollowsTheUsersRole() throws Exception {
    String userToken = create(alice(), "user");
    String adminToken = create(admin(), "ops");
    String layer =
        "{\"id\":\"via-token\",\"name\":\"t\",\"urlTemplate\":\"https://x.example/{z}/{x}/{y}.png\"}";
    mvc.perform(
            post("/layers")
                .header("Authorization", "Bearer " + userToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content(layer))
        .andExpect(status().isForbidden());
    mvc.perform(
            post("/layers")
                .header("Authorization", "Bearer " + adminToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content(layer))
        .andExpect(status().isCreated());
    // Admins read everything.
    mvc.perform(get("/tilesZXY/bob-only/2/0/0.png").param("key", adminToken))
        .andExpect(status().isOk());
  }

  @Test
  void exportsMadeWithATokenBelongToTheUser() throws Exception {
    String token = create(alice(), "export");
    mvc.perform(
            post("/export")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"layers\":[\"alice-only\"]}"))
        .andExpect(status().isAccepted());
    mvc.perform(get("/exports").with(alice())).andExpect(jsonPath("$.length()").value(1));
  }

  @Test
  void tokensCannotManageTokensAndBadOnesAreRejected() throws Exception {
    String token = create(alice(), "cli");
    mvc.perform(get("/api-tokens").param("key", token))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("interactive")));
    mvc.perform(
            post("/api-tokens")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"more\"}"))
        .andExpect(status().isForbidden());

    String forged = token.substring(0, token.length() - 4) + "AAAA";
    mvc.perform(get("/tilesZXY/team-only/1/0/0.png").param("key", forged))
        .andExpect(status().isUnauthorized());
    mvc.perform(get("/layers").header("Authorization", "Bearer xyz_nonsense"))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void usersListAndRevokeTheirOwnTokens() throws Exception {
    String token = create(alice(), "phone");
    String id = token.substring(4, 20);
    mvc.perform(get("/api-tokens").with(alice()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[?(@.id=='" + id + "')].name").value("phone"))
        .andExpect(jsonPath("$[0].secretHash").doesNotExist());
    // Someone else's view does not include it, unless an admin asks for all.
    mvc.perform(get("/api-tokens").with(admin()))
        .andExpect(jsonPath("$[?(@.id=='" + id + "')]").isEmpty());
    mvc.perform(get("/api-tokens").param("all", "true").with(admin()))
        .andExpect(jsonPath("$[?(@.id=='" + id + "')]").isNotEmpty());
    mvc.perform(get("/api-tokens").param("all", "true").with(alice()))
        .andExpect(status().isForbidden());
    mvc.perform(get("/api-tokens")).andExpect(status().isUnauthorized());

    mvc.perform(delete("/api-tokens/" + id).with(alice())).andExpect(status().isNoContent());
    mvc.perform(get("/tilesZXY/team-only/3/0/0.png").param("key", token))
        .andExpect(status().isUnauthorized());
    mvc.perform(delete("/api-tokens/" + id).with(alice())).andExpect(status().isNotFound());
  }

  @Test
  void tileJsonAndWmtsCarryTheQueryKey() throws Exception {
    String token = create(alice(), "wmts");
    mvc.perform(get("/layers/alice-only/tilejson").param("key", token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.tiles[0]").value(org.hamcrest.Matchers.endsWith("?key=" + token)));
    String xml =
        mvc.perform(get("/wmts/1.0.0/WMTSCapabilities.xml").param("key", token))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(xml).contains("alice-only/{TileMatrix}/{TileCol}/{TileRow}.png?key=" + token);
  }

  @Test
  void lifetimeLimitsAreEnforced() throws Exception {
    mvc.perform(
            post("/api-tokens")
                .with(alice())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"forever\",\"lifetimeDays\":0}"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            post("/api-tokens")
                .with(alice())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"\"}"))
        .andExpect(status().isBadRequest());
  }
}
