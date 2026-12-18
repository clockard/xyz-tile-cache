package org.lockard.xyztilecache;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.lockard.xyztilecache.TestAuth.admin;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.tomakehurst.wiremock.client.WireMock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.lockard.xyztilecache.store.LayerStore;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import tools.jackson.databind.json.JsonMapper;

/**
 * What one instance does to another on a shared directory: hazards H1, H2 and H9 to H12 of the
 * 2026-12 review. Each test states the behaviour wanted; the ones marked {@link KnownHazard} do not
 * hold yet.
 */
class MultiInstanceHazardTests extends TwoInstanceTestBase {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Duration SOON = SYNCED.plusSeconds(3);

  @Test
  void aLayerAddedOnOneInstanceIsServedByTheOther() throws Exception {
    Instance a = start();
    Instance b = start();
    stubTiles("streets", "v1");
    addXyzLayer(a, "streets", "/streets/{z}/{x}/{y}.png");

    await().atMost(SOON).until(() -> tile(b, "streets").getStatus() == 200);
    assertThat(tile(b, "streets").getContentAsString()).isEqualTo("v1");
  }

  @Test
  void aSourceChangeWipesTheLayerDirectoryOnce() throws Exception {
    Instance a = start();
    Instance b = start();
    addXyzLayer(a, "streets", "/streets/{z}/{x}/{y}.png");
    await().atMost(SOON).until(() -> layerUrl(b, "streets") != null);

    String changed = UPSTREAM.baseUrl() + "/other/{z}/{x}/{y}.png";
    a.mvc
        .perform(
            put("/layers/streets")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(xyzLayerJson("streets", changed)))
        .andExpect(status().isOk());
    // A has wiped the directory and refills it from the new source (written here directly, so
    // the file is there before B's next sync).
    Path refilled = baseDir.resolve("streets/1/0/0.png");
    Files.createDirectories(refilled.getParent());
    Files.writeString(refilled, "from the new source");

    await().atMost(SOON).until(() -> changed.equals(layerUrl(b, "streets")));
    letInstancesSync();
    assertThat(refilled).as("tile A stored after the change, once B has seen the change").exists();
  }

  @Test
  void aPmtilesLayerAddedOnOneInstanceIsServedByTheOther() throws Exception {
    Instance a = start();
    Instance b = start();
    byte[] archive =
        Files.readAllBytes(
            TestPmtiles.write(
                baseDir.resolve("upload/h2.pmtiles"),
                "{\"vector_layers\":[{\"id\":\"roads\"}]}",
                "mvt-bytes".getBytes(StandardCharsets.UTF_8),
                4));
    a.mvc
        .perform(
            multipart("/layers/pmtiles")
                .file(
                    new MockMultipartFile(
                        "files", "h2.pmtiles", "application/octet-stream", archive))
                .param("id", "h2")
                .with(admin()))
        .andExpect(status().isCreated());
    a.mvc.perform(get("/tilesZYX/h2/0/0/0.mvt")).andExpect(status().isOk());

    await().atMost(SOON).until(() -> hasLayer(b, "h2"));
    await()
        .atMost(SOON)
        .untilAsserted(
            () -> b.mvc.perform(get("/tilesZYX/h2/0/0/0.mvt")).andExpect(status().isOk()));
  }

  /** H12, for archives: an upload on one instance is opened by the others. */
  @Test
  void anArchiveAddedOnOneInstanceIsServedByTheOther() throws Exception {
    Instance a = start();
    Instance b = start();
    a.mvc
        .perform(
            multipart("/layers/pmtiles")
                .file(archive("first.pmtiles", 0))
                .param("id", "grow")
                .param("maxZoom", "4")
                .with(admin()))
        .andExpect(status().isCreated());
    await()
        .atMost(SOON)
        .untilAsserted(
            () -> b.mvc.perform(get("/tilesZYX/grow/0/0/0.mvt")).andExpect(status().isOk()));
    b.mvc.perform(get("/tilesZYX/grow/1/0/0.mvt")).andExpect(status().isNoContent());

    a.mvc
        .perform(multipart("/layers/grow/pmtiles").file(archive("second.pmtiles", 1)).with(admin()))
        .andExpect(status().is2xxSuccessful());

    await()
        .atMost(SOON)
        .untilAsserted(
            () -> b.mvc.perform(get("/tilesZYX/grow/1/0/0.mvt")).andExpect(status().isOk()));
  }

  /** An archive holding the one tile {@code zoom}/0/0. */
  private MockMultipartFile archive(String name, int zoom) throws Exception {
    Path file = baseDir.resolve("upload").resolve(name);
    Files.createDirectories(file.getParent());
    try (var w =
        new org.lockard.xyztilecache.pmtiles.PmtilesWriter(
            file, org.lockard.xyztilecache.pmtiles.PmtilesTileType.MVT, zoom)) {
      w.addTile(zoom, 0, 0, "mvt-bytes".getBytes(StandardCharsets.UTF_8));
      w.finish(
          "{\"vector_layers\":[{\"id\":\"roads\"}]}".getBytes(StandardCharsets.UTF_8),
          new double[] {-180, -85, 180, 85});
    }
    return new MockMultipartFile(
        "files", name, "application/octet-stream", Files.readAllBytes(file));
  }

  @Test
  @KnownHazard("H9, fixed in 2.2")
  void aStartingInstanceLeavesTheOthersRunningPreloadAlone() throws Exception {
    Instance a = start();
    // Slow tiles: the preload is still running when the second instance is up.
    UPSTREAM.stubFor(
        WireMock.get(urlPathMatching("/slow/.*")).willReturn(ok("tile").withFixedDelay(2_000)));
    addXyzLayer(a, "slow", "/slow/{z}/{x}/{y}.png");
    String id =
        field(
            a.mvc
                .perform(
                    post("/preloads")
                        .with(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                            """
                            {"name": "slow-preload", "maxZoom": 6, "layers": ["slow"],
                             "boundingBox": {"north": 85, "south": -85, "east": 180, "west": -180}}
                            """))
                .andExpect(status().isAccepted())
                .andReturn()
                .getResponse(),
            "id");

    Instance b = start();

    assertThat(preloadStatus(a, id)).isIn("PENDING", "RUNNING");
    assertThat(preloadStatus(b, id)).isIn("PENDING", "RUNNING");
    letInstancesSync();
    assertThat(preloadStatus(a, id)).isIn("PENDING", "RUNNING");
  }

  @Test
  @KnownHazard("H10, fixed in 2.2")
  void aStartingInstanceLeavesTheOthersFinishedExportDownloadable() throws Exception {
    Instance a = start();
    stubTiles("streets", "v1");
    addXyzLayer(a, "streets", "/streets/{z}/{x}/{y}.png");
    assertThat(tile(a, "streets").getStatus()).isEqualTo(200);
    await().atMost(SOON).until(() -> Files.exists(baseDir.resolve("streets/1/0/0.png")));
    String id =
        field(
            a.mvc
                .perform(
                    post("/export")
                        .with(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"layers\":[\"streets\"]}"))
                .andExpect(status().isAccepted())
                .andReturn()
                .getResponse(),
            "id");
    await()
        .atMost(SOON)
        .until(
            () ->
                "DONE"
                    .equals(
                        field(
                            a.mvc
                                .perform(get("/exports/" + id).with(admin()))
                                .andReturn()
                                .getResponse(),
                            "status")));

    start();

    a.mvc.perform(get("/exports/" + id + "/download").with(admin())).andExpect(status().isOk());
  }

  @Test
  @KnownHazard("H11, fixed in 2.2")
  void aStartingInstanceLeavesTheOthersGeocoderBuildAlone() throws Exception {
    Instance a = start();
    // The extract never arrives while the test runs: the build stays in its download.
    UPSTREAM.stubFor(
        WireMock.get(urlPathMatching("/extracts/.*"))
            .willReturn(aResponse().withStatus(200).withBody("osm").withFixedDelay(120_000)));
    a.mvc
        .perform(
            post("/geocoder/areas")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    JSON.writeValueAsString(
                        Map.of(
                            "id",
                            "town",
                            "source",
                            "PBF_URL",
                            "pbfUrl",
                            UPSTREAM.baseUrl() + "/extracts/town.osm.pbf",
                            "bbox",
                            Map.of("west", 9.8, "south", 49.8, "east", 10.2, "north", 50.2)))))
        .andExpect(status().isCreated());
    await().atMost(SOON).until(() -> "BUILDING".equals(areaStatus(a, "town")));

    Instance b = start();

    assertThat(areaStatus(b, "town")).isEqualTo("BUILDING");
    letInstancesSync();
    assertThat(areaStatus(a, "town")).isEqualTo("BUILDING");
  }

  @Test
  void aPurgeOnOneInstanceReachesTheOthersMemoryCache() throws Exception {
    Instance a = start();
    Instance b = start();
    stubTiles("streets", "v1");
    addXyzLayer(a, "streets", "/streets/{z}/{x}/{y}.png");
    await().atMost(SOON).until(() -> tile(b, "streets").getStatus() == 200);
    assertThat(tile(a, "streets").getContentAsString()).isEqualTo("v1");
    assertThat(tile(b, "streets").getContentAsString()).isEqualTo("v1");

    stubTiles("streets", "v2");
    a.mvc.perform(delete("/layers/streets/tiles").with(admin())).andExpect(status().isAccepted());
    await().atMost(SOON).until(() -> "v2".equals(tile(a, "streets").getContentAsString()));

    await().atMost(SOON).until(() -> "v2".equals(tile(b, "streets").getContentAsString()));
  }

  // ── Helpers ───────────────────────────────────────────────────────────────

  private static void stubTiles(String path, String body) {
    UPSTREAM.stubFor(WireMock.get(urlPathMatching("/" + path + "/.*")).willReturn(ok(body)));
  }

  private static String xyzLayerJson(String id, String urlTemplate) {
    return JSON.writeValueAsString(
        Map.of("id", id, "name", id, "sourceType", "XYZ", "urlTemplate", urlTemplate));
  }

  private static void addXyzLayer(Instance on, String id, String path) throws Exception {
    on.mvc
        .perform(
            post("/layers")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(xyzLayerJson(id, UPSTREAM.baseUrl() + path)))
        .andExpect(status().is2xxSuccessful());
  }

  private static boolean hasLayer(Instance on, String id) {
    return on.bean(LayerStore.class).getLayer(id).isPresent();
  }

  private static String layerUrl(Instance on, String id) {
    return on.bean(LayerStore.class).getLayer(id).map(l -> l.urlTemplate()).orElse(null);
  }

  private static MockHttpServletResponse tile(Instance on, String layer) throws Exception {
    return on.mvc.perform(get("/tilesZYX/" + layer + "/1/0/0.png")).andReturn().getResponse();
  }

  private static String preloadStatus(Instance on, String id) throws Exception {
    return field(
        on.mvc.perform(get("/preloads/" + id).with(admin())).andReturn().getResponse(), "status");
  }

  private static String areaStatus(Instance on, String id) throws Exception {
    return field(
        on.mvc.perform(get("/geocoder/areas/" + id).with(admin())).andReturn().getResponse(),
        "status");
  }

  /** A top-level field of a JSON response, as text; null when the response has no such field. */
  private static String field(MockHttpServletResponse response, String name) throws Exception {
    String body = response.getContentAsString();
    if (body.isBlank() || !body.trim().startsWith("{")) {
      return null;
    }
    Object value = JSON.readValue(body, Map.class).get(name);
    return value == null ? null : value.toString();
  }
}
