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
import org.lockard.xyztilecache.geocoder.GeocoderBuildService;
import org.lockard.xyztilecache.service.PreloadService;
import org.lockard.xyztilecache.store.InstanceRegistry;
import org.lockard.xyztilecache.store.LayerStore;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import tools.jackson.databind.json.JsonMapper;

/**
 * What one instance does to another on a shared directory: hazards H1, H2 and H9 to H12 of the
 * 2026-12 review, and what the instances share about each other's background jobs. Each test states
 * the behaviour wanted; one marked {@link KnownHazard} does not hold yet.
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
  void aStartingInstanceLeavesTheOthersRunningPreloadAlone() throws Exception {
    Instance a = start();
    String id = startSlowPreload(a);

    Instance b = start();

    assertThat(preloadStatus(a, id)).isIn("PENDING", "RUNNING");
    assertThat(preloadStatus(b, id)).isIn("PENDING", "RUNNING");
    letInstancesSync();
    assertThat(preloadStatus(a, id)).isIn("PENDING", "RUNNING");
  }

  @Test
  void aStartingInstanceLeavesTheOthersFinishedExportDownloadable() throws Exception {
    Instance a = start();
    String id = finishedExport(a);

    start();
    letInstancesSync();

    a.mvc.perform(get("/exports/" + id + "/download").with(admin())).andExpect(status().isOk());
  }

  /** 2.4: behind a load balancer the status and the download may be asked of any instance. */
  @Test
  void anExportIsReportedAndDownloadableOnTheOtherInstance() throws Exception {
    Instance a = start();
    Instance b = start();
    String id = finishedExport(a);

    assertThat(exportStatus(b, id)).isEqualTo("DONE");
    byte[] zip =
        b.mvc
            .perform(get("/exports/" + id + "/download").with(admin()))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsByteArray();
    assertThat(zip).isNotEmpty();

    // Downloaded once, on whichever instance: gone on both.
    a.mvc.perform(get("/exports/" + id).with(admin())).andExpect(status().isNotFound());
  }

  @Test
  void anExportEndsWithTheInstanceThatRanIt() throws Exception {
    Instance a = start();
    Instance b = start();
    String id = finishedExport(a);
    assertThat(exportStatus(b, id)).isEqualTo("DONE");
    Path staged = baseDir.resolve(".exports").resolve(a.bean(InstanceRegistry.class).id());
    assertThat(staged).isNotEmptyDirectory();

    stop(a);

    b.mvc.perform(get("/exports/" + id).with(admin())).andExpect(status().isNotFound());
    assertThat(staged).doesNotExist();
  }

  @Test
  void aPreloadOfAnInstanceThatStoppedIsFailedByTheOther() throws Exception {
    Instance a = start();
    Instance b = start();
    String id = startSlowPreload(a);
    await().atMost(SOON).until(() -> "RUNNING".equals(preloadStatus(b, id)));

    stop(a);

    await().atMost(SOON).until(() -> "FAILED".equals(preloadStatus(b, id)));
  }

  /** 2.3: the record is removed on one instance, the work runs on the other. */
  @Test
  void aPreloadDeletedOnTheOtherInstanceStops() throws Exception {
    Instance a = start();
    Instance b = start();
    String id = startSlowPreload(a);
    await().atMost(SOON).until(() -> "RUNNING".equals(preloadStatus(b, id)));

    b.mvc.perform(delete("/preloads/" + id).with(admin())).andExpect(status().isNoContent());

    // Not running on A any more: there is nothing left there to cancel.
    await().atMost(SOON.plusSeconds(5)).until(() -> !a.bean(PreloadService.class).cancel(id));
    a.mvc.perform(get("/preloads/" + id).with(admin())).andExpect(status().isNotFound());
  }

  /** 2.4: tile counts are kept by the instance running the job and shared every tick. */
  @Test
  void aRunningPreloadsProgressIsReportedByTheOtherInstance() throws Exception {
    Instance a = start();
    Instance b = start();
    String id = startSlowPreload(a);
    await().atMost(SOON).until(() -> "RUNNING".equals(preloadStatus(b, id)));

    await()
        .atMost(SOON.plusSeconds(5))
        .untilAsserted(
            () -> {
              Map<?, ?> info =
                  JSON.readValue(
                      b.mvc
                          .perform(get("/preloads/" + id).with(admin()))
                          .andReturn()
                          .getResponse()
                          .getContentAsString(),
                      Map.class);
              assertThat(info.get("status")).isEqualTo("RUNNING");
              assertThat(info.get("progress")).isInstanceOf(Map.class);
              Map<?, ?> progress = (Map<?, ?>) info.get("progress");
              assertThat(((Number) progress.get("totalTiles")).longValue()).isPositive();
              assertThat(((Number) progress.get("completedTiles")).longValue()).isPositive();
            });
  }

  @Test
  void aStartingInstanceLeavesTheOthersGeocoderBuildAlone() throws Exception {
    Instance a = start();
    startHangingGeocoderBuild(a, "town");
    Path work = workDirOf("town");

    Instance b = start();

    assertThat(areaStatus(b, "town")).isEqualTo("BUILDING");
    letInstancesSync();
    assertThat(areaStatus(a, "town")).isEqualTo("BUILDING");
    assertThat(work).as("the running build's scratch directory").exists();
    b.mvc
        .perform(post("/geocoder/areas/town/build").with(admin()))
        .andExpect(status().isConflict());
  }

  @Test
  void aGeocoderBuildOfAnInstanceThatStoppedIsFailedByTheOther() throws Exception {
    Instance a = start();
    Instance b = start();
    startHangingGeocoderBuild(a, "town");
    await().atMost(SOON).until(() -> "BUILDING".equals(areaStatus(b, "town")));

    stop(a);

    await().atMost(SOON).until(() -> "FAILED".equals(areaStatus(b, "town")));
  }

  /** 2.3, for builds. */
  @Test
  void aGeocoderAreaDeletedOnTheOtherInstanceStopsItsBuild() throws Exception {
    Instance a = start();
    Instance b = start();
    // The extract trickles in, so the build is reading it (where it can be stopped) all along.
    UPSTREAM.stubFor(
        WireMock.get(urlPathMatching("/trickle/.*"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody("x".repeat(1200))
                    .withChunkedDribbleDelay(1200, 120_000)));
    startGeocoderBuild(a, "town", "/trickle/town.osm.pbf");
    await().atMost(SOON).until(() -> "BUILDING".equals(areaStatus(b, "town")));

    b.mvc.perform(delete("/geocoder/areas/town").with(admin())).andExpect(status().isNoContent());

    await()
        .atMost(SOON.plusSeconds(5))
        .until(() -> !a.bean(GeocoderBuildService.class).isBuilding("town"));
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

  /** A preload on {@code on} whose tiles take seconds each: it runs for the whole test. */
  private static String startSlowPreload(Instance on) throws Exception {
    UPSTREAM.stubFor(
        WireMock.get(urlPathMatching("/slow/.*")).willReturn(ok("tile").withFixedDelay(500)));
    addXyzLayer(on, "slow", "/slow/{z}/{x}/{y}.png");
    return field(
        on.mvc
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
  }

  /** An export of one cached tile, run on {@code on} until it is DONE. */
  private String finishedExport(Instance on) throws Exception {
    stubTiles("streets", "v1");
    addXyzLayer(on, "streets", "/streets/{z}/{x}/{y}.png");
    assertThat(tile(on, "streets").getStatus()).isEqualTo(200);
    await().atMost(SOON).until(() -> Files.exists(baseDir.resolve("streets/1/0/0.png")));
    String id =
        field(
            on.mvc
                .perform(
                    post("/export")
                        .with(admin())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"layers\":[\"streets\"]}"))
                .andExpect(status().isAccepted())
                .andReturn()
                .getResponse(),
            "id");
    await().atMost(SOON).until(() -> "DONE".equals(exportStatus(on, id)));
    return id;
  }

  private static String exportStatus(Instance on, String id) throws Exception {
    return field(
        on.mvc.perform(get("/exports/" + id).with(admin())).andReturn().getResponse(), "status");
  }

  /** A geocoder area on {@code on} whose extract never arrives: its build stays in the download. */
  private static void startHangingGeocoderBuild(Instance on, String id) throws Exception {
    UPSTREAM.stubFor(
        WireMock.get(urlPathMatching("/extracts/.*"))
            .willReturn(aResponse().withStatus(200).withBody("osm").withFixedDelay(120_000)));
    startGeocoderBuild(on, id, "/extracts/" + id + ".osm.pbf");
  }

  private static void startGeocoderBuild(Instance on, String id, String extractPath)
      throws Exception {
    on.mvc
        .perform(
            post("/geocoder/areas")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    JSON.writeValueAsString(
                        Map.of(
                            "id",
                            id,
                            "source",
                            "PBF_URL",
                            "pbfUrl",
                            UPSTREAM.baseUrl() + extractPath,
                            "bbox",
                            Map.of("west", 9.8, "south", 49.8, "east", 10.2, "north", 50.2)))))
        .andExpect(status().isCreated());
    await().atMost(SOON).until(() -> "BUILDING".equals(areaStatus(on, id)));
  }

  /** The scratch directory of the build running for the area. */
  private Path workDirOf(String area) throws Exception {
    Path dir = baseDir.resolve("_geocoder").resolve(area);
    await()
        .atMost(SOON)
        .until(
            () -> {
              try (var children = Files.list(dir)) {
                return children.anyMatch(p -> p.getFileName().toString().startsWith("work-"));
              }
            });
    try (var children = Files.list(dir)) {
      return children
          .filter(p -> p.getFileName().toString().startsWith("work-"))
          .findFirst()
          .orElseThrow();
    }
  }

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
