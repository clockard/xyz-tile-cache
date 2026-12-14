package org.lockard.xyztilecache;

import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.cache.CacheEvictionService;
import org.lockard.xyztilecache.cache.TileAccessRecorder;
import org.lockard.xyztilecache.config.LayerProperties;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.LayerPolicy;
import org.lockard.xyztilecache.store.TileInventoryStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/** Roadmap item 1: purge API, per-layer quotas and least-recently-used eviction. */
@SpringBootTest
@AutoConfigureMockMvc
class CacheLifecycleTests {

  @TempDir static File tileDir;

  @RegisterExtension
  static WireMockExtension wireMock =
      WireMockExtension.newInstance()
          .options(wireMockConfig().dynamicPort().gzipDisabled(true))
          .build();

  @Autowired MockMvc mvc;
  @Autowired TileInventoryStore inventory;
  @Autowired CacheEvictionService eviction;
  @Autowired TileAccessRecorder accessRecorder;

  @DynamicPropertySource
  static void testProperties(DynamicPropertyRegistry registry) {
    registry.add("xyz.baseTileDirectory", () -> tileDir.getAbsolutePath());
    registry.add(
        "xyz.layers",
        () -> {
          LayerProperties purge = xyz("purge", null);
          LayerProperties quota = xyz("quota", new LayerPolicy(null, null, null, 1000L));
          LayerProperties local = new LayerProperties();
          local.setId("local");
          local.setName("local");
          local.setSourceType(Layer.SourceType.LOCAL);
          return List.of(purge, quota, local);
        });
  }

  private static LayerProperties xyz(String id, LayerPolicy policy) {
    LayerProperties p = new LayerProperties();
    p.setId(id);
    p.setName(id);
    p.setUrlTemplate(wireMock.baseUrl() + "/" + id + "/{z}/{x}/{y}.png");
    p.setPolicy(policy);
    return p;
  }

  private static RequestPostProcessor admin() {
    return jwt()
        .jwt(j -> j.subject("alice").claim("preferred_username", "alice"))
        .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"));
  }

  @BeforeEach
  void stubs() {
    wireMock.resetAll();
    wireMock.stubFor(WireMock.get(urlPathMatching("/.*")).willReturn(ok("tile-bytes")));
  }

  private static Path tile(String layer, int z, int x, int y) {
    return tileDir.toPath().resolve(layer + "/" + z + "/" + x + "/" + y + ".png");
  }

  private void fetch(String layer, int z, int x, int y) throws Exception {
    mvc.perform(get("/tilesZXY/" + layer + "/" + z + "/" + x + "/" + y + ".png"))
        .andExpect(status().isOk());
    await().atMost(Duration.ofSeconds(5)).until(() -> Files.exists(tile(layer, z, x, y)));
  }

  @Test
  void purgeByBboxAndZoomDeletesOnlyMatchingTilesAndRefetches() throws Exception {
    // z2: tile 0/0 is the north-west quarter (lon -180..-90); 3/3 is the south-east one.
    fetch("purge", 2, 0, 0);
    fetch("purge", 2, 3, 3);
    fetch("purge", 3, 0, 0);
    long before = inventory.tiles("purge");

    String body =
        mvc.perform(
                delete("/layers/purge/tiles")
                    .with(admin())
                    .param("bbox", "-180,0,-91,85")
                    .param("maxZoom", "2"))
            .andExpect(status().isAccepted())
            .andExpect(jsonPath("$.layerId").value("purge"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    String jobId = body.replaceAll(".*\"id\":\"([^\"]+)\".*", "$1");
    await()
        .atMost(Duration.ofSeconds(5))
        .until(
            () ->
                mvc.perform(get("/layers/purge/tiles/purges/" + jobId).with(admin()))
                    .andReturn()
                    .getResponse()
                    .getContentAsString()
                    .contains("\"DONE\""));

    assertThat(tile("purge", 2, 0, 0)).doesNotExist();
    assertThat(tile("purge", 2, 3, 3)).exists();
    assertThat(tile("purge", 3, 0, 0)).exists(); // above maxZoom
    assertThat(inventory.tiles("purge")).isEqualTo(before - 1);

    // The memory cache was dropped too: the purged tile comes from the source again.
    fetch("purge", 2, 0, 0);
    wireMock.verify(2, getRequestedFor(urlPathEqualTo("/purge/2/0/0.png")));
  }

  @Test
  void purgeNeedsAdminAndRefusesUploadedLayers() throws Exception {
    mvc.perform(delete("/layers/purge/tiles")).andExpect(status().isUnauthorized());
    mvc.perform(get("/layers/purge/tiles/purges")).andExpect(status().isForbidden());
    mvc.perform(delete("/layers/local/tiles").with(admin())).andExpect(status().isBadRequest());
    mvc.perform(delete("/layers/nope/tiles").with(admin())).andExpect(status().isNotFound());
    mvc.perform(delete("/layers/purge/tiles").with(admin()).param("bbox", "1,2,3"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void quotaEvictsLeastRecentlyUsedTilesAndNeverTouchesLocalLayers() throws Exception {
    // Uploaded tiles of a LOCAL layer: never evicted, whatever the global settings.
    Path localTile = tile("local", 1, 0, 0);
    Files.createDirectories(localTile.getParent());
    Files.write(localTile, new byte[2000]);

    // Ten 100-byte tiles fill the 1000-byte quota exactly; then give them ages, x=0 oldest.
    wireMock.stubFor(WireMock.get(urlPathMatching("/quota/.*")).willReturn(ok("x".repeat(100))));
    for (int x = 0; x < 10; x++) {
      fetch("quota", 4, x, 0);
    }
    for (int x = 0; x < 10; x++) {
      setTimes(tile("quota", 4, x, 0), Duration.ofHours(20 - x));
    }
    assertThat(inventory.bytes("quota")).isEqualTo(1000);

    // One more tile: 1100 bytes, over quota. Eviction goes down to 90% (900 bytes), so the two
    // least recently used tiles go.
    fetch("quota", 4, 15, 15);
    await().atMost(Duration.ofSeconds(5)).until(() -> inventory.bytes("quota") == 900);
    assertThat(tile("quota", 4, 0, 0)).doesNotExist();
    assertThat(tile("quota", 4, 1, 0)).doesNotExist();
    assertThat(tile("quota", 4, 2, 0)).exists();
    assertThat(tile("quota", 4, 15, 15)).exists();
    assertThat(localTile).exists();
    assertThat(eviction.quotaFor(localLayer())).isZero();

    mvc.perform(get("/stats"))
        .andExpect(jsonPath("$.layers[?(@.name=='quota')].maxCacheBytes").value(1000));
  }

  @Test
  void servedTilesGetTheirAccessTimeRecorded() throws Exception {
    fetch("purge", 5, 1, 1);
    Path file = tile("purge", 5, 1, 1);
    setTimes(file, Duration.ofDays(3));
    FileTime old =
        Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class)
            .lastAccessTime();

    // Served from memory, the file is not read; the recorder still marks it used.
    mvc.perform(get("/tilesZXY/purge/5/1/1.png")).andExpect(status().isOk());
    accessRecorder.flush();

    var attrs = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class);
    assertThat(attrs.lastAccessTime().toMillis()).isGreaterThan(old.toMillis());
    // The write time, which tile expiry reads, is unchanged.
    assertThat(attrs.lastModifiedTime().toMillis()).isLessThan(old.toMillis() + 1000);
  }

  private Layer localLayer() {
    return TestLayers.local("local");
  }

  private static void setTimes(Path file, Duration age) throws IOException {
    FileTime t = FileTime.fromMillis(System.currentTimeMillis() - age.toMillis());
    Files.getFileAttributeView(file, BasicFileAttributeView.class).setTimes(t, t, null);
  }
}
