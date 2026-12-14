package org.lockard.xyztilecache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.File;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** API tokens in xyz.auth.mode=token: the static admin creates them; they act as that admin. */
@SpringBootTest
@AutoConfigureMockMvc
class ApiTokenTokenModeTests {

  private static final String ADMIN = "static-admin-secret";

  @TempDir static File tileDir;

  @Autowired MockMvc mvc;

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry registry) {
    registry.add("xyz.baseTileDirectory", () -> tileDir.getAbsolutePath());
    registry.add("xyz.auth.mode", () -> "token");
    registry.add("xyz.auth.adminToken", () -> ADMIN);
    registry.add(
        "xyz.layers",
        () -> {
          var p = TestLayers.xyzProperties("private", "https://p.example/{z}/{x}/{y}.png");
          p.setAllowedUsers(List.of("someone"));
          return List.of(p);
        });
  }

  @Test
  void adminTokenCreatesApiTokensThatActAsAdmin() throws Exception {
    String body =
        mvc.perform(
                post("/api-tokens")
                    .header("Authorization", "Bearer " + ADMIN)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"name\":\"sync\"}"))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    String token = body.replaceAll(".*\"token\":\"([^\"]+)\".*", "$1");
    assertThat(token).startsWith("xyz_");

    mvc.perform(
            post("/layers")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"id\":\"made\",\"name\":\"m\",\"urlTemplate\":\"https://m.example/{z}/{x}/{y}.png\"}"))
        .andExpect(status().isCreated());
    mvc.perform(get("/api-tokens").header("Authorization", "Bearer " + ADMIN))
        .andExpect(status().isOk());
    // A wrong static token is still rejected, and a bad API token too.
    mvc.perform(get("/layers").header("Authorization", "Bearer nope"))
        .andExpect(status().isUnauthorized());
    mvc.perform(get("/layers").header("Authorization", "Bearer xyz_nope"))
        .andExpect(status().isUnauthorized());
  }
}
