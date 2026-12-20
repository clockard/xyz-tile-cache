package org.lockard.xyztilecache.security;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.File;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.LayerProps;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class SecurityConfigTest {

  @TempDir static File tileDir;

  @DynamicPropertySource
  static void testProperties(DynamicPropertyRegistry registry) {
    registry.add("xyz.baseTileDirectory", () -> tileDir.getAbsolutePath());
    registry.add(
        "xyz.layers",
        () -> {
          LayerProps publicLayer = new LayerProps();
          publicLayer.setName("publicL");
          publicLayer.setUrlTemplate("https://example.com/{z}/{x}/{y}.png");
          return List.of(publicLayer);
        });
  }

  @Test
  void getLayers_anonymous_returns200(@Autowired MockMvc mvc) throws Exception {
    mvc.perform(get("/layers")).andExpect(status().isOk());
  }

  @Test
  void getStats_anonymous_returns200(@Autowired MockMvc mvc) throws Exception {
    mvc.perform(get("/stats")).andExpect(status().isOk());
  }

  @Test
  void postLayers_anonymous_returns401(@Autowired MockMvc mvc) throws Exception {
    mvc.perform(post("/layers").contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void postLayers_nonAdminJwt_returns403(@Autowired MockMvc mvc) throws Exception {
    mvc.perform(
            post("/layers")
                .with(jwt().jwt(j -> j.subject("dan").claim("preferred_username", "dan")))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"x\",\"urlTemplate\":\"https://t.co/{z}/{x}/{y}.png\"}"))
        .andExpect(status().isForbidden());
  }

  @Test
  void deleteLayer_anonymous_returns401(@Autowired MockMvc mvc) throws Exception {
    mvc.perform(delete("/layers/anything")).andExpect(status().isUnauthorized());
  }

  @Test
  void deleteLayer_adminJwt_passesAuth(@Autowired MockMvc mvc) throws Exception {
    // Layer doesn't exist, so we expect 404 (not 401/403). Confirms admin role passes auth gate.
    mvc.perform(
            delete("/layers/nonexistent")
                .with(
                    jwt()
                        .jwt(j -> j.subject("alice").claim("preferred_username", "alice"))
                        .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
        .andExpect(status().isNotFound());
  }

  @Test
  void preload_anonymous_returns401(@Autowired MockMvc mvc) throws Exception {
    mvc.perform(post("/preloads").contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void authConfig_anonymous_returns200(@Autowired MockMvc mvc) throws Exception {
    mvc.perform(get("/auth/config")).andExpect(status().isOk());
  }

  @Test
  void authConfig_exposesAdminRoleForUiGating(@Autowired MockMvc mvc) throws Exception {
    mvc.perform(get("/auth/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.mode").value("jwt"))
        .andExpect(jsonPath("$.adminToken").value(false))
        .andExpect(jsonPath("$.adminRole").value("admin"));
  }

  @Test
  void deleteLayer_bearerThatIsNotAJwt_returns401(@Autowired MockMvc mvc) throws Exception {
    // No xyz.auth.adminToken here: jwt mode accepts JWTs (and API tokens) only.
    mvc.perform(delete("/layers/anything").header("Authorization", "Bearer some-static-token"))
        .andExpect(status().isUnauthorized());
    mvc.perform(delete("/layers/anything").header("Authorization", "Bearer "))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void preflightDeletePreload_returns200WithoutAuth(@Autowired MockMvc mvc) throws Exception {
    // Preflights carry no Authorization header, so they must be answered ahead of the
    // authorization rules in jwt mode too.
    mvc.perform(
            options("/preloads/00000000-0000-0000-0000-000000000000")
                .header("Origin", "http://example.com")
                .header("Access-Control-Request-Method", "DELETE")
                .header("Access-Control-Request-Headers", "authorization"))
        .andExpect(status().isOk())
        .andExpect(header().string("Access-Control-Allow-Origin", "*"));
  }

  @Test
  void preflightPostLayers_returns200WithoutAuth(@Autowired MockMvc mvc) throws Exception {
    mvc.perform(
            options("/layers")
                .header("Origin", "http://example.com")
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "content-type,authorization"))
        .andExpect(status().isOk());
  }

  @Test
  void getLayers_withOrigin_carriesSingleCorsHeader(@Autowired MockMvc mvc) throws Exception {
    mvc.perform(get("/layers").header("Origin", "http://example.com"))
        .andExpect(status().isOk())
        .andExpect(
            result ->
                org.assertj.core.api.Assertions.assertThat(
                        result.getResponse().getHeaders("Access-Control-Allow-Origin"))
                    .containsExactly("*"));
  }

  @Test
  void everyResponseCarriesTheContentSecurityPolicy(@Autowired MockMvc mvc) throws Exception {
    mvc.perform(get("/layers"))
        .andExpect(
            header()
                .string(
                    "Content-Security-Policy",
                    org.hamcrest.Matchers.allOf(
                        org.hamcrest.Matchers.containsString(
                            "script-src 'self' 'wasm-unsafe-eval';"),
                        org.hamcrest.Matchers.containsString("style-src 'self' 'unsafe-inline';"),
                        org.hamcrest.Matchers.containsString("object-src 'none'"))));
  }
}
