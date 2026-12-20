package org.lockard.xyztilecache.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.File;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.TestLayers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** xyz.auth.mode=jwt with xyz.auth.adminToken set: Keycloak JWTs and the static admin token. */
@SpringBootTest
@AutoConfigureMockMvc
class SecurityConfigJwtWithAdminTokenTest {

  /** Not a well-formed bearer token (RFC 6750 b64token): it must not reach the JWT resolver. */
  static final String ADMIN_TOKEN = "Adm!n token #1, for tests";

  @TempDir static File tileDir;

  @Autowired MockMvc mvc;

  @DynamicPropertySource
  static void testProperties(DynamicPropertyRegistry registry) {
    registry.add("xyz.baseTileDirectory", () -> tileDir.getAbsolutePath());
    registry.add("xyz.auth.mode", () -> "jwt");
    registry.add("xyz.auth.adminToken", () -> ADMIN_TOKEN);
    registry.add(
        "xyz.layers",
        () -> {
          var p = TestLayers.xyzProperties("private", "https://p.example/{z}/{x}/{y}.png");
          p.setAllowedUsers(List.of("someone"));
          return List.of(p);
        });
  }

  @Test
  void adminToken_passesTheAdminGate() throws Exception {
    // No such layer: 404 (not 401/403) shows the token cleared the gate.
    mvc.perform(
            delete("/layers/nonexistent")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
        .andExpect(status().isNotFound());
    mvc.perform(
            delete("/layers/nonexistent")
                .header(HttpHeaders.AUTHORIZATION, "bearer " + ADMIN_TOKEN))
        .andExpect(status().isNotFound());
  }

  @Test
  void adminToken_readsPrivateLayers() throws Exception {
    mvc.perform(get("/layers"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[?(@.id == 'private')]").isEmpty());
    mvc.perform(get("/layers").header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[?(@.id == 'private')]").isNotEmpty());
  }

  @Test
  void adminJwt_stillPassesTheAdminGate() throws Exception {
    mvc.perform(
            delete("/layers/nonexistent")
                .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
        .andExpect(status().isNotFound());
  }

  @Test
  void nonAdminJwt_isStillForbidden() throws Exception {
    mvc.perform(
            delete("/layers/nonexistent")
                .with(jwt().jwt(j -> j.subject("dan").claim("preferred_username", "dan"))))
        .andExpect(status().isForbidden());
  }

  @Test
  void anonymousWrite_is401() throws Exception {
    mvc.perform(delete("/layers/nonexistent")).andExpect(status().isUnauthorized());
  }

  @Test
  void bearerThatIsNeitherTheAdminTokenNorAJwt_is401() throws Exception {
    // Left by the admin filter for the JWT decoder, which rejects it: never anonymous.
    for (String wrong : List.of("wrong-token", "Adm!n token #2, for tests")) {
      mvc.perform(get("/layers").header(HttpHeaders.AUTHORIZATION, "Bearer " + wrong))
          .andExpect(status().isUnauthorized())
          .andExpect(
              result ->
                  assertThat(result.getResponse().getHeader("WWW-Authenticate"))
                      .contains("error=\"invalid_token\""));
    }
  }

  @Test
  void adminTokenIsBearerOnly() throws Exception {
    mvc.perform(delete("/layers/nonexistent").header("X-API-Key", ADMIN_TOKEN))
        .andExpect(status().isUnauthorized());
    mvc.perform(delete("/layers/nonexistent").param("key", ADMIN_TOKEN))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void adminTokenCreatesApiTokensThatActAsAdmin() throws Exception {
    String body =
        mvc.perform(
                post("/api-tokens")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"name\":\"sync\"}"))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    String token = body.replaceAll(".*\"token\":\"([^\"]+)\".*", "$1");
    assertThat(token).startsWith("xyz_");

    mvc.perform(delete("/layers/nonexistent").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
        .andExpect(status().isNotFound());
    mvc.perform(get("/layers").header(HttpHeaders.AUTHORIZATION, "Bearer xyz_nope"))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void authConfig_reportsJwtModeWithAdminToken() throws Exception {
    mvc.perform(get("/auth/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.mode").value("jwt"))
        .andExpect(jsonPath("$.adminToken").value(true))
        .andExpect(
            result ->
                assertThat(result.getResponse().getContentAsString()).doesNotContain("Adm!n"));
  }
}
