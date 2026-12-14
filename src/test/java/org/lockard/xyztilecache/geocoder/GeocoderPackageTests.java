package org.lockard.xyztilecache.geocoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.Test;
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

/** Geocoder areas travel in zip packages: exported with their index, imported ready to search. */
@SpringBootTest
@AutoConfigureMockMvc
class GeocoderPackageTests {

  @TempDir static File tileDir;

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry registry) {
    registry.add("xyz.baseTileDirectory", () -> tileDir.getAbsolutePath());
  }

  @Autowired MockMvc mvc;
  @Autowired GeocoderAreaStore store;
  @Autowired GeocoderService service;
  @Autowired GeocoderBuildService builds;

  static final JsonMapper JSON = JsonMapper.builder().build();

  static JwtRequestPostProcessor admin() {
    return jwt()
        .jwt(j -> j.claim("preferred_username", "admin"))
        .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"));
  }

  @SuppressWarnings("unchecked")
  byte[] export(Map<String, Object> request) throws Exception {
    String body =
        mvc.perform(
                post("/export")
                    .with(admin())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(JSON.writeValueAsString(request)))
            .andExpect(status().isAccepted())
            .andReturn()
            .getResponse()
            .getContentAsString();
    String id = (String) JSON.readValue(body, Map.class).get("id");
    for (int i = 0; i < 200; i++) {
      Map<String, Object> job =
          JSON.readValue(
              mvc.perform(get("/exports/" + id).with(admin()))
                  .andReturn()
                  .getResponse()
                  .getContentAsString(),
              Map.class);
      if ("DONE".equals(job.get("status"))) break;
      assertThat(job.get("status")).isNotEqualTo("FAILED");
      Thread.sleep(50);
    }
    return mvc.perform(get("/exports/" + id + "/download").with(admin()))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsByteArray();
  }

  static List<String> entries(byte[] zip) throws Exception {
    List<String> names = new ArrayList<>();
    try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
      ZipEntry e;
      while ((e = in.getNextEntry()) != null) names.add(e.getName());
    }
    return names;
  }

  @Test
  void roundTrip() throws Exception {
    GeocoderTestData.addBuiltArea(store, service, "springfield", List.of());
    String layer = "topo";

    // Outside the area: not carried. Covering it (or no bbox): carried. Named: carried.
    Map<String, Object> elsewhere =
        Map.of("west", 0, "south", 0, "east", 1, "north", 1, "maxZoom", 1);
    assertThat(entries(export(Map.of("layers", List.of(layer), "boundingBox", elsewhere))))
        .noneMatch(n -> n.startsWith("_geocoder/"));
    Map<String, Object> covering =
        Map.of("west", 9, "south", 49, "east", 11, "north", 51, "maxZoom", 1);
    byte[] zip = export(Map.of("layers", List.of(layer), "boundingBox", covering));
    assertThat(entries(zip))
        .contains("_geocoder/springfield/area.json")
        .anyMatch(n -> n.startsWith("_geocoder/springfield/index/segments_"));
    assertThat(
            entries(
                export(
                    Map.of(
                        "layers", List.of(layer),
                        "boundingBox", elsewhere,
                        "geocoderAreas", List.of("springfield")))))
        .contains("_geocoder/springfield/area.json");
    mvc.perform(
            post("/export")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    JSON.writeValueAsString(
                        Map.of("layers", List.of(layer), "geocoderAreas", List.of("nope")))))
        .andExpect(status().isNotFound());

    // Gone locally, then imported from the package: searchable again.
    builds.delete("springfield");
    mvc.perform(get("/nominatim/search").param("q", "Springfield"))
        .andExpect(jsonPath("$").isEmpty());
    mvc.perform(
            multipart("/import")
                .file(new MockMultipartFile("file", "package.zip", "application/zip", zip))
                .with(admin()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.geocoderAreasImported[0]").value("springfield"));
    assertThat(store.find("springfield").orElseThrow().status())
        .isEqualTo(GeocoderArea.Status.READY);
    mvc.perform(get("/nominatim/search").param("q", "Springfield"))
        .andExpect(jsonPath("$[0].name").value("Springfield"));

    // The same package again: not newer, so left alone.
    mvc.perform(
            multipart("/import")
                .file(new MockMultipartFile("file", "package.zip", "application/zip", zip))
                .with(admin()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.geocoderAreasImported").isEmpty());
    assertThat(service.areaDir("springfield"))
        .isDirectoryNotContaining(p -> p.getFileName().toString().startsWith("import-"));
  }

  @Test
  void rejectsUnsafeEntries() throws Exception {
    java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
    try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(bytes)) {
      zos.putNextEntry(new ZipEntry("_geocoder/evil/index/x;rm"));
      zos.write(1);
      zos.closeEntry();
    }
    mvc.perform(
            multipart("/import")
                .file(
                    new MockMultipartFile(
                        "file", "bad.zip", "application/zip", bytes.toByteArray()))
                .with(admin()))
        .andExpect(status().is4xxClientError());
    assertThat(service.areaDir("evil"))
        .satisfiesAnyOf(p -> assertThat(p).doesNotExist(), p -> assertThat(p).isEmptyDirectory());
  }
}
