package org.lockard.xyztilecache.security;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;

import java.io.File;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** xyz.security.csp.* reach the header the app sends. */
class ContentSecurityPolicySettingsTest {

  @TempDir static File tileDir;

  @Nested
  @SpringBootTest
  @AutoConfigureMockMvc
  class Disabled {
    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
      registry.add("xyz.baseTileDirectory", () -> tileDir.getAbsolutePath());
      registry.add("xyz.security.csp.enabled", () -> "false");
    }

    @Test
    void noHeader(@Autowired MockMvc mvc) throws Exception {
      mvc.perform(get("/layers")).andExpect(header().doesNotExist("Content-Security-Policy"));
    }
  }

  @Nested
  @SpringBootTest
  @AutoConfigureMockMvc
  class Extra {
    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
      registry.add("xyz.baseTileDirectory", () -> tileDir.getAbsolutePath());
      // Bracketed keys keep the '-' in a map key, as YAML does.
      registry.add("xyz.security.csp.extra[frame-ancestors]", () -> "https://portal.example.com");
      registry.add("xyz.security.csp.extra.connectsrc", () -> "https://api.example.com");
    }

    @Test
    void extraSourcesInHeader(@Autowired MockMvc mvc) throws Exception {
      mvc.perform(get("/layers"))
          .andExpect(
              header()
                  .string(
                      "Content-Security-Policy",
                      containsString("frame-ancestors 'self' https://portal.example.com")))
          .andExpect(
              header()
                  .string(
                      "Content-Security-Policy",
                      containsString("connect-src 'self' https://api.example.com;")));
    }
  }
}
