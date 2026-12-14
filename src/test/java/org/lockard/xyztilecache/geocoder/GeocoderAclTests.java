package org.lockard.xyztilecache.geocoder;

import static org.hamcrest.Matchers.hasSize;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.File;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** A private area answers only its allowed users and admins. */
@SpringBootTest
@AutoConfigureMockMvc
class GeocoderAclTests {

  @TempDir static File tileDir;

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry registry) {
    registry.add("xyz.baseTileDirectory", () -> tileDir.getAbsolutePath());
  }

  @Autowired MockMvc mvc;
  @Autowired GeocoderAreaStore store;
  @Autowired GeocoderService service;

  @BeforeEach
  void area() throws Exception {
    if (store.find("private").isEmpty()) {
      GeocoderTestData.addBuiltArea(store, service, "private", List.of("alice"));
    }
  }

  @Test
  void anonymousSeesNothing() throws Exception {
    mvc.perform(get("/nominatim/search").param("q", "Springfield"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$", hasSize(0)));
    mvc.perform(get("/nominatim/reverse").param("lat", "50.0003").param("lon", "10.001"))
        .andExpect(jsonPath("$.error").value("Unable to geocode"));
    mvc.perform(get("/nominatim/lookup").param("osm_ids", "R1003"))
        .andExpect(jsonPath("$", hasSize(0)));
    mvc.perform(get("/nominatim/status")).andExpect(status().isInternalServerError());
  }

  @Test
  void allowedUserAndAdminSeeIt() throws Exception {
    mvc.perform(
            get("/nominatim/search")
                .param("q", "Springfield")
                .with(jwt().jwt(j -> j.claim("preferred_username", "alice"))))
        .andExpect(jsonPath("$[0].name").value("Springfield"));
    mvc.perform(
            get("/nominatim/search")
                .param("q", "Springfield")
                .with(jwt().jwt(j -> j.claim("preferred_username", "bob"))))
        .andExpect(jsonPath("$", hasSize(0)));
    mvc.perform(
            get("/nominatim/search")
                .param("q", "Springfield")
                .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
        .andExpect(jsonPath("$[0].name").value("Springfield"));
  }
}
