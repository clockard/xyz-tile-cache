package org.lockard.xyztilecache.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.lockard.xyztilecache.TestAuth.admin;
import static org.lockard.xyztilecache.TestAuth.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.LayerProps;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.store.LayerStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc
class ImportExportControllerTest {

  @TempDir static File tileDir;

  @DynamicPropertySource
  static void testProperties(DynamicPropertyRegistry registry) {
    registry.add("xyz.baseTileDirectory", () -> tileDir.getAbsolutePath());
    registry.add(
        "xyz.layers",
        () -> {
          LayerProps pub = new LayerProps();
          pub.setName("public-layer");
          pub.setUrlTemplate("https://example.com/pub/{z}/{y}/{x}");
          pub.setMaxZoom(5);

          LayerProps aliceOnly = new LayerProps();
          aliceOnly.setName("alice-only");
          aliceOnly.setUrlTemplate("https://example.com/alice/{z}/{y}/{x}");
          aliceOnly.setAllowedUsers(List.of("alice"));
          aliceOnly.setMaxZoom(5);

          LayerProps pmtilesLayer = new LayerProps();
          pmtilesLayer.setName("vector-layer");
          pmtilesLayer.setUrlTemplate("https://example.com/vec/{z}/{x}/{y}.pbf");
          pmtilesLayer.setMaxZoom(5);

          LayerProps vectorPmtiles = new LayerProps();
          vectorPmtiles.setId("vector-pmtiles");
          vectorPmtiles.setName("Vector PMTiles");
          vectorPmtiles.setSourceType(Layer.SourceType.PMTILES);
          vectorPmtiles.setUrlTemplate(
              tileDir.getAbsolutePath() + "/vector-pmtiles/basemap.pmtiles");
          vectorPmtiles.setMaxZoom(14);

          return List.of(pub, aliceOnly, pmtilesLayer, vectorPmtiles);
        });
  }

  @Autowired MockMvc mvc;
  @Autowired LayerStore layerStore;
  @Autowired ObjectMapper objectMapper;

  @BeforeEach
  void seedTiles() throws Exception {
    Path pub = Paths.get(tileDir.getAbsolutePath(), "public-layer");
    Files.createDirectories(pub.resolve("0").resolve("0"));
    Files.write(pub.resolve("0").resolve("0").resolve("0.png"), new byte[] {1, 2, 3});
    Files.createDirectories(pub.resolve("1").resolve("0"));
    Files.write(pub.resolve("1").resolve("0").resolve("0.png"), new byte[] {4, 5, 6});

    Path al = Paths.get(tileDir.getAbsolutePath(), "alice-only");
    Files.createDirectories(al.resolve("0").resolve("0"));
    Files.write(al.resolve("0").resolve("0").resolve("0.png"), new byte[] {9});
  }

  @AfterEach
  void cleanPmtilesDir() throws Exception {
    Path vecDir = Paths.get(tileDir.getAbsolutePath(), "vector-pmtiles");
    if (!Files.isDirectory(vecDir)) return;
    try (var walk = Files.walk(vecDir)) {
      walk.filter(p -> !p.equals(vecDir))
          .sorted((a, b) -> b.compareTo(a))
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (Exception ignored) {
                }
              });
    }
  }

  // ── async helpers ─────────────────────────────────────────────────────────

  /** Submit POST /export and return the job id from the 202 response. */
  private String submitExport(String body, RequestPostProcessor auth) throws Exception {
    MvcResult result =
        mvc.perform(
                post("/export").with(auth).contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isAccepted())
            .andReturn();
    return objectMapper.readTree(result.getResponse().getContentAsString()).get("id").asString();
  }

  /**
   * Poll GET /exports/{id} until status is DONE (or FAILED), then fetch the zip via GET
   * /exports/{id}/download. The same auth used to submit must be passed here.
   */
  private Map<String, byte[]> waitAndDownload(String jobId, RequestPostProcessor auth)
      throws Exception {
    String jobStatus = "PENDING";
    for (int i = 0; i < 100 && !"DONE".equals(jobStatus) && !"FAILED".equals(jobStatus); i++) {
      Thread.sleep(100);
      String body =
          mvc.perform(get("/exports/" + jobId).with(auth))
              .andReturn()
              .getResponse()
              .getContentAsString();
      jobStatus = objectMapper.readTree(body).get("status").asString();
    }
    assertThat(jobStatus).isEqualTo("DONE");
    MvcResult result =
        mvc.perform(get("/exports/" + jobId + "/download").with(auth))
            .andExpect(status().isOk())
            .andReturn();
    return readZip(result.getResponse().getContentAsByteArray());
  }

  // ── /export ───────────────────────────────────────────────────────────────

  @Test
  void export_anonymous_returns401() throws Exception {
    mvc.perform(
            post("/export")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"layers\":[\"public-layer\"]}"))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void export_emptyLayers_returns400() throws Exception {
    mvc.perform(
            post("/export")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"layers\":[]}"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void export_unknownLayer_returns404() throws Exception {
    mvc.perform(
            post("/export")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"layers\":[\"does-not-exist\"]}"))
        .andExpect(status().isNotFound());
  }

  @Test
  void export_vectorLayer_returnsZipWithLayerJson() throws Exception {
    String jobId = submitExport("{\"layers\":[\"vector-layer\"]}", admin());
    Map<String, byte[]> entries = waitAndDownload(jobId, admin());
    assertThat(entries).containsKey("vector-layer/layer.json");
    Layer roundTripped =
        objectMapper.readValue(entries.get("vector-layer/layer.json"), Layer.class);
    assertThat(roundTripped.urlTemplate()).isEqualTo("https://example.com/vec/{z}/{x}/{y}.pbf");
  }

  @Test
  void export_userWithoutAccess_returns403() throws Exception {
    mvc.perform(
            post("/export")
                .with(user("dan"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"layers\":[\"alice-only\"]}"))
        .andExpect(status().isForbidden());
  }

  @Test
  void export_publicLayer_anonymousUserJwt_returnsZipWithLayerJsonAndTiles() throws Exception {
    String jobId = submitExport("{\"layers\":[\"public-layer\"]}", user("dan"));
    MvcResult download =
        mvc.perform(get("/exports/" + jobId + "/download").with(user("dan"))).andReturn();

    // Poll until done (download endpoint returns 409 while not ready)
    for (int i = 0; i < 100 && download.getResponse().getStatus() == 409; i++) {
      Thread.sleep(100);
      download = mvc.perform(get("/exports/" + jobId + "/download").with(user("dan"))).andReturn();
    }

    assertThat(download.getResponse().getStatus()).isEqualTo(200);
    assertThat(download.getResponse().getContentType()).contains("application/zip");
    assertThat(download.getResponse().getHeader("Content-Disposition"))
        .contains("attachment")
        .contains("tile-export-");

    Map<String, byte[]> entries = readZip(download.getResponse().getContentAsByteArray());
    assertThat(entries)
        .containsKeys(
            "public-layer/layer.json", "public-layer/0/0/0.png", "public-layer/1/0/0.png");
    assertThat(entries.get("public-layer/0/0/0.png")).containsExactly(1, 2, 3);

    Layer roundTripped =
        objectMapper.readValue(entries.get("public-layer/layer.json"), Layer.class);
    assertThat(roundTripped.effectiveId()).isEqualTo("public-layer");
    assertThat(roundTripped.urlTemplate()).isEqualTo("https://example.com/pub/{z}/{y}/{x}");
  }

  @Test
  void export_userWithAccess_returnsZip() throws Exception {
    String jobId = submitExport("{\"layers\":[\"alice-only\"]}", user("alice"));
    Map<String, byte[]> entries = waitAndDownload(jobId, user("alice"));
    assertThat(entries).containsKeys("alice-only/layer.json", "alice-only/0/0/0.png");
  }

  @Test
  void export_admin_skipsTilesOutsideBbox() throws Exception {
    Path pub = Paths.get(tileDir.getAbsolutePath(), "public-layer");
    Files.createDirectories(pub.resolve("1").resolve("1"));
    Files.write(pub.resolve("1").resolve("1").resolve("1.png"), new byte[] {7, 7, 7});

    String body =
        "{\"layers\":[\"public-layer\"],"
            + "\"boundingBox\":{\"north\":85,\"south\":1,\"east\":-1,\"west\":-179,\"maxZoom\":5}}";

    String jobId = submitExport(body, admin());
    Map<String, byte[]> entries = waitAndDownload(jobId, admin());
    assertThat(entries).containsKeys("public-layer/layer.json", "public-layer/0/0/0.png");
    assertThat(entries).containsKey("public-layer/1/0/0.png");
    assertThat(entries).doesNotContainKey("public-layer/1/1/1.png");
  }

  @Test
  void export_admin_layerWithoutTileDir_returnsOnlyLayerJson() throws Exception {
    LayerProps empty = new LayerProps();
    empty.setName("empty-layer");
    empty.setUrlTemplate("https://example.com/empty/{z}/{y}/{x}");
    empty.setMaxZoom(3);
    layerStore.addLayer(empty.toLayer());

    String jobId = submitExport("{\"layers\":[\"empty-layer\"]}", admin());
    Map<String, byte[]> entries = waitAndDownload(jobId, admin());
    assertThat(entries.keySet()).containsExactly("empty-layer/layer.json");
  }

  @Test
  void export_admin_minAndMaxZoomOverridesAreApplied() throws Exception {
    String body =
        "{\"layers\":[\"public-layer\"],"
            + "\"minZoom\":1,\"maxZoom\":1,"
            + "\"boundingBox\":{\"north\":85,\"south\":1,\"east\":-1,\"west\":-179,\"maxZoom\":5}}";

    String jobId = submitExport(body, admin());
    Map<String, byte[]> entries = waitAndDownload(jobId, admin());
    assertThat(entries).containsKeys("public-layer/layer.json", "public-layer/1/0/0.png");
    assertThat(entries).doesNotContainKey("public-layer/0/0/0.png");
  }

  @Test
  void export_admin_blankLayerIdInList_returns400() throws Exception {
    mvc.perform(
            post("/export")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"layers\":[\"  \"]}"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void export_noLayers_returns400() throws Exception {
    mvc.perform(post("/export").with(admin()).contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().isBadRequest());
  }

  // ── GET /exports ──────────────────────────────────────────────────────────

  @Test
  void listExports_noAuth_returns401() throws Exception {
    mvc.perform(get("/exports")).andExpect(status().isUnauthorized());
  }

  @Test
  void listExports_noJobs_returnsEmptyList() throws Exception {
    mvc.perform(get("/exports").with(user("nobody")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$").isArray())
        .andExpect(jsonPath("$.length()").value(0));
  }

  @Test
  void listExports_returnsOnlyOwnJobs() throws Exception {
    String adminJobId = submitExport("{\"layers\":[\"public-layer\"]}", admin());
    String aliceJobId = submitExport("{\"layers\":[\"alice-only\"]}", user("alice"));

    String aliceBody =
        mvc.perform(get("/exports").with(user("alice")))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(aliceBody).contains(aliceJobId);
    assertThat(aliceBody).doesNotContain(adminJobId);
  }

  // ── GET /exports/{id} ─────────────────────────────────────────────────────

  @Test
  void getExportStatus_noAuth_returns401() throws Exception {
    mvc.perform(get("/exports/any-id")).andExpect(status().isUnauthorized());
  }

  @Test
  void getExportStatus_unknownId_returns404() throws Exception {
    mvc.perform(get("/exports/no-such-id").with(admin())).andExpect(status().isNotFound());
  }

  @Test
  void getExportStatus_wrongUser_returns403() throws Exception {
    String jobId = submitExport("{\"layers\":[\"public-layer\"]}", admin());
    mvc.perform(get("/exports/" + jobId).with(user("dan"))).andExpect(status().isForbidden());
  }

  @Test
  void getExportStatus_pendingJob_returnsPendingOrRunningOrDone() throws Exception {
    String jobId = submitExport("{\"layers\":[\"public-layer\"]}", admin());
    String body =
        mvc.perform(get("/exports/" + jobId).with(admin()))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    JsonNode node = objectMapper.readTree(body);
    assertThat(node.get("id").asString()).isEqualTo(jobId);
    assertThat(node.get("status").asString()).isIn("PENDING", "RUNNING", "DONE");
    assertThat(node.get("filename").asString()).startsWith("tile-export-");
  }

  // ── GET /exports/{id}/download ────────────────────────────────────────────

  @Test
  void downloadExport_noAuth_returns401() throws Exception {
    mvc.perform(get("/exports/any-id/download")).andExpect(status().isUnauthorized());
  }

  @Test
  void downloadExport_unknownId_returns404() throws Exception {
    mvc.perform(get("/exports/no-such-id/download").with(admin()))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.error").value("Export job not found"));
  }

  @Test
  void downloadExport_wrongUser_returns403() throws Exception {
    String jobId = submitExport("{\"layers\":[\"public-layer\"]}", admin());
    // Wait until the job is done so we don't get a 409 instead
    waitAndDownload(jobId, admin());
    // The job is now cleaned up (404), so re-submit for the 403 check
    String jobId2 = submitExport("{\"layers\":[\"public-layer\"]}", admin());
    for (int i = 0; i < 100; i++) {
      Thread.sleep(100);
      String s =
          mvc.perform(get("/exports/" + jobId2).with(admin()))
              .andReturn()
              .getResponse()
              .getContentAsString();
      if ("DONE".equals(objectMapper.readTree(s).get("status").asString())) break;
    }
    mvc.perform(get("/exports/" + jobId2 + "/download").with(user("dan")))
        .andExpect(status().isForbidden());
  }

  @Test
  void downloadExport_pendingJob_returns409() throws Exception {
    MvcResult submit =
        mvc.perform(
                post("/export")
                    .with(admin())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"layers\":[\"public-layer\"]}"))
            .andExpect(status().isAccepted())
            .andReturn();
    String jobId =
        objectMapper.readTree(submit.getResponse().getContentAsString()).get("id").asString();

    // Immediately try to download — may be PENDING/RUNNING (409) or already done (200)
    int sc =
        mvc.perform(get("/exports/" + jobId + "/download").with(admin()))
            .andReturn()
            .getResponse()
            .getStatus();
    assertThat(sc).isIn(200, 409);
  }

  @Test
  void downloadExport_completedJob_servesZipAndCleansUp() throws Exception {
    String jobId = submitExport("{\"layers\":[\"public-layer\"]}", admin());
    waitAndDownload(jobId, admin());
    // After download the job is removed — second request returns 404
    mvc.perform(get("/exports/" + jobId + "/download").with(admin()))
        .andExpect(status().isNotFound());
  }

  // ── /import ───────────────────────────────────────────────────────────────

  @Test
  void importZip_anonymous_returns401() throws Exception {
    MockMultipartFile file =
        new MockMultipartFile("file", "x.zip", "application/zip", buildZip(Map.of()));
    mvc.perform(multipart("/import").file(file)).andExpect(status().isUnauthorized());
  }

  @Test
  void importZip_emptyFile_returns400() throws Exception {
    MockMultipartFile empty =
        new MockMultipartFile("file", "x.zip", "application/zip", new byte[0]);
    mvc.perform(multipart("/import").file(empty).with(admin())).andExpect(status().isBadRequest());
  }

  @Test
  void importZip_freshLayer_registersLayerAndWritesTiles() throws Exception {
    LayerProps fresh = new LayerProps();
    fresh.setName("imported-fresh");
    fresh.setUrlTemplate("https://example.com/fresh/{z}/{y}/{x}");
    fresh.setMaxZoom(7);

    byte[] zip =
        buildZip(
            Map.of(
                "imported-fresh/layer.json",
                objectMapper.writeValueAsBytes(fresh),
                "imported-fresh/3/4/5.png",
                new byte[] {10, 11}));

    MockMultipartFile file = new MockMultipartFile("file", "x.zip", "application/zip", zip);
    mvc.perform(multipart("/import").file(file).with(admin()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.layersAdded[0]").value("imported-fresh"))
        .andExpect(jsonPath("$.tilesWritten").value(1));

    assertThat(layerStore.getLayer("imported-fresh")).isPresent();
    assertThat(layerStore.getLayer("imported-fresh").get().maxZoom()).isEqualTo(7);
    Path tile = Paths.get(tileDir.getAbsolutePath(), "imported-fresh", "3", "4", "5.png");
    assertThat(Files.readAllBytes(tile)).containsExactly(10, 11);
  }

  @Test
  void importZip_existingLayerId_skipsLayerJsonStillWritesTiles() throws Exception {
    LayerProps impostor = new LayerProps();
    impostor.setName("public-layer");
    impostor.setUrlTemplate("https://malicious.example.com/{z}/{y}/{x}");
    impostor.setMaxZoom(99);

    byte[] zip =
        buildZip(
            Map.of(
                "public-layer/layer.json",
                objectMapper.writeValueAsBytes(impostor),
                "public-layer/2/2/2.png",
                new byte[] {77}));

    MockMultipartFile file = new MockMultipartFile("file", "x.zip", "application/zip", zip);
    mvc.perform(multipart("/import").file(file).with(admin()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.layersSkipped[0]").value("public-layer"))
        .andExpect(jsonPath("$.tilesWritten").value(1));

    assertThat(layerStore.getLayer("public-layer").get().urlTemplate())
        .isEqualTo("https://example.com/pub/{z}/{y}/{x}");
    Path imported = Paths.get(tileDir.getAbsolutePath(), "public-layer", "2", "2", "2.png");
    assertThat(Files.readAllBytes(imported)).containsExactly(77);
  }

  @Test
  void importZip_overwritesExistingTileFile() throws Exception {
    Path pub = Paths.get(tileDir.getAbsolutePath(), "public-layer");
    Files.createDirectories(pub.resolve("4").resolve("4"));
    Files.write(pub.resolve("4").resolve("4").resolve("4.png"), new byte[] {1});

    byte[] zip = buildZip(Map.of("public-layer/4/4/4.png", new byte[] {99, 99}));
    MockMultipartFile file = new MockMultipartFile("file", "x.zip", "application/zip", zip);
    mvc.perform(multipart("/import").file(file).with(admin())).andExpect(status().isOk());

    assertThat(Files.readAllBytes(pub.resolve("4").resolve("4").resolve("4.png")))
        .containsExactly(99, 99);
  }

  /** H7 of the 2026-12 review: an imported tile replaces the copy held in memory. */
  @Test
  void importZip_tileAlreadyServed_isServedFromTheImportAfterwards() throws Exception {
    Path pub = Paths.get(tileDir.getAbsolutePath(), "public-layer");
    Files.createDirectories(pub.resolve("3").resolve("3"));
    Files.write(pub.resolve("3").resolve("3").resolve("3.png"), new byte[] {1});
    mvc.perform(get("/tilesZYX/public-layer/3/3/3.png"))
        .andExpect(status().isOk())
        .andExpect(content().bytes(new byte[] {1}));

    byte[] zip = buildZip(Map.of("public-layer/3/3/3.png", new byte[] {99, 99}));
    MockMultipartFile file = new MockMultipartFile("file", "x.zip", "application/zip", zip);
    mvc.perform(multipart("/import").file(file).with(admin())).andExpect(status().isOk());

    mvc.perform(get("/tilesZYX/public-layer/3/3/3.png"))
        .andExpect(status().isOk())
        .andExpect(content().bytes(new byte[] {99, 99}));
  }

  @Test
  void importZip_zipSlipPath_returns400AndWritesNothing() throws Exception {
    byte[] zip = buildZip(Map.of("../escape.png", new byte[] {0}));
    MockMultipartFile file = new MockMultipartFile("file", "x.zip", "application/zip", zip);
    mvc.perform(multipart("/import").file(file).with(admin())).andExpect(status().isBadRequest());

    Path baseDir = Paths.get(tileDir.getAbsolutePath()).toAbsolutePath().normalize();
    Path escape = baseDir.getParent().resolve("escape.png");
    assertThat(escape).doesNotExist();
  }

  @Test
  void importZip_invalidLayerId_returns400() throws Exception {
    byte[] zip = buildZip(Map.of("../etc/passwd", new byte[] {0}));
    MockMultipartFile file = new MockMultipartFile("file", "x.zip", "application/zip", zip);
    mvc.perform(multipart("/import").file(file).with(admin())).andExpect(status().isBadRequest());
  }

  @Test
  void importZip_strayTopLevelFileAndUnknownExtension_areIgnored() throws Exception {
    byte[] zip =
        buildZip(
            Map.of(
                "README", new byte[] {1, 2, 3},
                "imported-junk/notes.txt", new byte[] {4, 5, 6},
                "imported-junk/3/4/5.png", new byte[] {7}));
    MockMultipartFile file = new MockMultipartFile("file", "x.zip", "application/zip", zip);
    mvc.perform(multipart("/import").file(file).with(admin()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.tilesWritten").value(1));

    Path notes = Paths.get(tileDir.getAbsolutePath(), "imported-junk", "notes.txt");
    assertThat(notes).doesNotExist();
  }

  @Test
  void importZip_layerJsonWithBlankId_takesIdFromDirectory() throws Exception {
    LayerProps blank = new LayerProps();
    blank.setUrlTemplate("https://example.com/blank/{z}/{y}/{x}");
    blank.setMaxZoom(4);
    byte[] zip =
        buildZip(Map.of("imported-by-dirname/layer.json", objectMapper.writeValueAsBytes(blank)));
    MockMultipartFile file = new MockMultipartFile("file", "x.zip", "application/zip", zip);
    mvc.perform(multipart("/import").file(file).with(admin()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.layersAdded[0]").value("imported-by-dirname"));
    assertThat(layerStore.getLayer("imported-by-dirname")).isPresent();
    assertThat(layerStore.getLayer("imported-by-dirname").get().name())
        .isEqualTo("imported-by-dirname");
  }

  @Test
  void importZip_layerJsonInvalidLayer_isSkipped() throws Exception {
    LayerProps broken = new LayerProps();
    broken.setName("broken-layer");
    broken.setUrlTemplate("");
    byte[] zip =
        buildZip(Map.of("broken-layer/layer.json", objectMapper.writeValueAsBytes(broken)));
    MockMultipartFile file = new MockMultipartFile("file", "x.zip", "application/zip", zip);
    mvc.perform(multipart("/import").file(file).with(admin()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.layersSkipped[0]").value("broken-layer"));
    assertThat(layerStore.getLayer("broken-layer")).isEmpty();
  }

  @Test
  void importZip_missingFileParam_returns400() throws Exception {
    mvc.perform(multipart("/import").with(admin())).andExpect(status().isBadRequest());
  }

  @Test
  void importZip_userWithoutLayerAccess_returns403AndWritesNothing() throws Exception {
    byte[] zip = buildZip(Map.of("alice-only/2/2/2.png", new byte[] {5}));
    MockMultipartFile file = new MockMultipartFile("file", "x.zip", "application/zip", zip);
    mvc.perform(multipart("/import").file(file).with(user("bob")))
        .andExpect(status().isForbidden());

    Path tile = Paths.get(tileDir.getAbsolutePath(), "alice-only", "2", "2", "2.png");
    assertThat(tile).doesNotExist();
  }

  @Test
  void importZip_nonAdminNewLayer_returns403() throws Exception {
    LayerProps fresh = new LayerProps();
    fresh.setName("non-admin-fresh");
    fresh.setUrlTemplate("https://example.com/fresh/{z}/{y}/{x}");
    byte[] zip =
        buildZip(
            Map.of(
                "non-admin-fresh/layer.json",
                objectMapper.writeValueAsBytes(fresh),
                "non-admin-fresh/3/4/5.png",
                new byte[] {10}));
    MockMultipartFile file = new MockMultipartFile("file", "x.zip", "application/zip", zip);
    mvc.perform(multipart("/import").file(file).with(user("alice")))
        .andExpect(status().isForbidden());
    assertThat(layerStore.getLayer("non-admin-fresh")).isEmpty();
  }

  @Test
  void importZip_adminCanImportToAllowedLayer() throws Exception {
    byte[] zip = buildZip(Map.of("alice-only/5/5/5.png", new byte[] {77}));
    MockMultipartFile file = new MockMultipartFile("file", "x.zip", "application/zip", zip);
    mvc.perform(multipart("/import").file(file).with(admin()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.tilesWritten").value(1));
    Path tile = Paths.get(tileDir.getAbsolutePath(), "alice-only", "5", "5", "5.png");
    assertThat(Files.readAllBytes(tile)).containsExactly(77);
  }

  @Test
  void importZip_adminCanImportToPublicLayer() throws Exception {
    byte[] zip = buildZip(Map.of("public-layer/5/5/5.png", new byte[] {88}));
    MockMultipartFile file = new MockMultipartFile("file", "x.zip", "application/zip", zip);
    mvc.perform(multipart("/import").file(file).with(admin()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.tilesWritten").value(1));
  }

  // ── PMTILES layer export ───────────────────────────────────────────

  @Test
  void export_vectorPmtilesLayer_includesPmtilesFile() throws Exception {
    Path layerDir = tileDir.toPath().resolve("vector-pmtiles");
    Files.createDirectories(layerDir);
    Files.write(layerDir.resolve("basemap.pmtiles"), new byte[] {0x01, 0x02, 0x03});

    String jobId = submitExport("{\"layers\":[\"vector-pmtiles\"]}", admin());
    Map<String, byte[]> entries = waitAndDownload(jobId, admin());
    assertThat(entries).containsKey("vector-pmtiles/layer.json");
    assertThat(entries).containsKey("vector-pmtiles/basemap.pmtiles");
    assertThat(entries.get("vector-pmtiles/basemap.pmtiles")).containsExactly(0x01, 0x02, 0x03);
  }

  @Test
  void export_vectorPmtilesLayer_noFile_returnsOnlyLayerJson() throws Exception {
    String jobId = submitExport("{\"layers\":[\"vector-pmtiles\"]}", admin());
    Map<String, byte[]> entries = waitAndDownload(jobId, admin());
    assertThat(entries.keySet()).containsExactly("vector-pmtiles/layer.json");
  }

  // ── PMTILES layer import ───────────────────────────────────────────

  @Test
  void importZip_vectorPmtiles_writesToLayerDir() throws Exception {
    byte[] zip = buildZip(Map.of("vector-pmtiles/region.pmtiles", new byte[] {0x0a, 0x0b, 0x0c}));
    MockMultipartFile file = new MockMultipartFile("file", "x.zip", "application/zip", zip);
    mvc.perform(multipart("/import").file(file).with(admin()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.pmtilesImported").value(1));

    Path pmtilesPath = tileDir.toPath().resolve("vector-pmtiles").resolve("region.pmtiles");
    assertThat(Files.readAllBytes(pmtilesPath)).containsExactly(0x0a, 0x0b, 0x0c);
  }

  @Test
  void importZip_vectorPmtiles_unsafeFilename_isSkipped() throws Exception {
    byte[] zip = buildZip(Map.of("vector-pmtiles/bad!file.pmtiles", new byte[] {0x01}));
    MockMultipartFile file = new MockMultipartFile("file", "x.zip", "application/zip", zip);
    mvc.perform(multipart("/import").file(file).with(admin()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.pmtilesImported").value(0));

    assertThat(tileDir.toPath().resolve("vector-pmtiles").resolve("bad!file.pmtiles"))
        .doesNotExist();
  }

  @Test
  void importZip_layerJsonWithMismatchedId_takesIdFromDirectory() throws Exception {
    LayerProps mismatch = new LayerProps();
    mismatch.setName("original-name");
    mismatch.setUrlTemplate("https://example.com/m/{z}/{y}/{x}");
    mismatch.setMaxZoom(4);
    byte[] zip = buildZip(Map.of("dir-name/layer.json", objectMapper.writeValueAsBytes(mismatch)));
    MockMultipartFile file = new MockMultipartFile("file", "x.zip", "application/zip", zip);
    mvc.perform(multipart("/import").file(file).with(admin()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.layersAdded[0]").value("dir-name"));
    assertThat(layerStore.getLayer("dir-name")).isPresent();
    assertThat(layerStore.getLayer("dir-name").get().name()).isEqualTo("original-name");
  }

  // ── VECTOR_PMTILES bbox and cached tile export ────────────────────────────

  @Test
  void export_vectorPmtilesLayer_includesCachedTiles() throws Exception {
    Path layerDir = tileDir.toPath().resolve("vector-pmtiles");
    Files.createDirectories(layerDir.resolve("0").resolve("0"));
    Files.write(layerDir.resolve("0").resolve("0").resolve("0.pbf"), new byte[] {0x10, 0x20});
    Files.createDirectories(layerDir.resolve("1").resolve("1"));
    Files.write(layerDir.resolve("1").resolve("1").resolve("1.pbf"), new byte[] {0x30, 0x40});

    String jobId = submitExport("{\"layers\":[\"vector-pmtiles\"]}", admin());
    Map<String, byte[]> entries = waitAndDownload(jobId, admin());
    assertThat(entries).containsKey("vector-pmtiles/0/0/0.pbf");
    assertThat(entries.get("vector-pmtiles/0/0/0.pbf")).containsExactly(0x10, 0x20);
    assertThat(entries).containsKey("vector-pmtiles/1/1/1.pbf");
  }

  @Test
  void export_vectorPmtilesLayer_withBbox_skipsPmtilesWhenCliUnavailable() throws Exception {
    Path layerDir = tileDir.toPath().resolve("vector-pmtiles");
    Files.createDirectories(layerDir);
    Files.write(layerDir.resolve("basemap.pmtiles"), new byte[] {0x01, 0x02, 0x03});

    String body =
        "{\"layers\":[\"vector-pmtiles\"],"
            + "\"boundingBox\":{\"north\":85,\"south\":1,\"east\":180,\"west\":-179,\"maxZoom\":1}}";
    String jobId = submitExport(body, admin());
    Map<String, byte[]> entries = waitAndDownload(jobId, admin());
    assertThat(entries).containsKey("vector-pmtiles/layer.json");
    // pmtiles extract CLI is not available in test env — file is skipped, not included
    assertThat(entries).doesNotContainKey("vector-pmtiles/basemap.pmtiles");
  }

  @Test
  void export_vectorPmtilesLayer_withBbox_filtersCachedTiles() throws Exception {
    Path layerDir = tileDir.toPath().resolve("vector-pmtiles");
    // z=1 x=0 y=0 is in western/northern hemisphere → included by bbox below
    Files.createDirectories(layerDir.resolve("1").resolve("0"));
    Files.write(layerDir.resolve("1").resolve("0").resolve("0.pbf"), new byte[] {0x50});
    // z=1 x=1 y=1 is in eastern hemisphere → excluded
    Files.createDirectories(layerDir.resolve("1").resolve("1"));
    Files.write(layerDir.resolve("1").resolve("1").resolve("1.pbf"), new byte[] {0x60});

    String body =
        "{\"layers\":[\"vector-pmtiles\"],"
            + "\"boundingBox\":{\"north\":85,\"south\":1,\"east\":-1,\"west\":-179,\"maxZoom\":1}}";
    String jobId = submitExport(body, admin());
    Map<String, byte[]> entries = waitAndDownload(jobId, admin());
    assertThat(entries).containsKey("vector-pmtiles/1/0/0.pbf");
    assertThat(entries.get("vector-pmtiles/1/0/0.pbf")).containsExactly(0x50);
    assertThat(entries).doesNotContainKey("vector-pmtiles/1/1/1.pbf");
  }

  @Test
  void importZip_vectorPmtiles_cachedTiles_writesToLayerDir() throws Exception {
    byte[] zip = buildZip(Map.of("vector-pmtiles/2/3/4.pbf", new byte[] {0x01, 0x02}));
    MockMultipartFile file = new MockMultipartFile("file", "x.zip", "application/zip", zip);
    mvc.perform(multipart("/import").file(file).with(admin()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.tilesWritten").value(1));

    Path tile =
        tileDir.toPath().resolve("vector-pmtiles").resolve("2").resolve("3").resolve("4.pbf");
    assertThat(Files.readAllBytes(tile)).containsExactly(0x01, 0x02);
  }

  // ── helpers ───────────────────────────────────────────────────────────────

  private static byte[] buildZip(Map<String, byte[]> entries) throws Exception {
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    try (ZipOutputStream zos = new ZipOutputStream(bos)) {
      for (Map.Entry<String, byte[]> e : entries.entrySet()) {
        zos.putNextEntry(new ZipEntry(e.getKey()));
        zos.write(e.getValue());
        zos.closeEntry();
      }
    }
    return bos.toByteArray();
  }

  private static Map<String, byte[]> readZip(byte[] data) throws Exception {
    Map<String, byte[]> out = new HashMap<>();
    try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(data))) {
      ZipEntry e;
      while ((e = zis.getNextEntry()) != null) {
        if (e.isDirectory()) continue;
        out.put(e.getName(), zis.readAllBytes());
      }
    }
    return out;
  }
}
