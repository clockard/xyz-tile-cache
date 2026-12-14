package org.lockard.xyztilecache.sync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.TestLayers;
import org.lockard.xyztilecache.cache.TileWriter;
import org.lockard.xyztilecache.config.LayerProperties;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.BoundingBox;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.security.ApiTokenService;
import org.lockard.xyztilecache.store.LayerStore;
import org.lockard.xyztilecache.store.TileInventoryStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Roadmap item 4: this Spring context is HQ, on a real port; the field node is built from plain
 * objects in its own directory and pulls from it with alice's API token.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
class SyncTests {

  @TempDir static File hqDir;
  @TempDir Path fieldDir;

  @LocalServerPort int port;
  @Autowired ApiTokenService hqTokens;
  @Autowired MockMvc mvc;

  private static final long T0 = 1_700_000_000_000L;

  private final JsonMapper mapper =
      JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES).build();
  private XyzConfiguration fieldConfig;
  private LayerStore fieldLayers;
  private TileInventoryStore fieldInventory;
  private SyncCursorStore fieldCursors;
  private SyncService field;
  private String aliceToken;

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry registry) {
    registry.add("xyz.baseTileDirectory", () -> hqDir.getAbsolutePath());
    registry.add(
        "xyz.layers",
        () -> {
          LayerProperties pub =
              TestLayers.xyzProperties("pub", "https://p.example/{z}/{x}/{y}.png");
          LayerProperties priv =
              TestLayers.xyzProperties("priv", "https://q.example/{z}/{x}/{y}.png");
          priv.setAllowedUsers(List.of("bob"));
          LayerProperties pm = new LayerProperties();
          pm.setId("pm");
          pm.setName("pm");
          pm.setSourceType(Layer.SourceType.PMTILES);
          return List.of(pub, priv, pm);
        });
  }

  @BeforeAll
  static void hqTiles() throws Exception {
    hqTile("pub", "1/0/0.png", "a", T0);
    hqTile("pub", "1/1/1.png", "b", T0);
    hqTile("pub", "3/7/7.png", "c", T0); // far south-east
    hqTile("priv", "1/0/0.png", "secret", T0);
  }

  private static void hqTile(String layer, String rel, String data, long mtime) throws Exception {
    Path p = hqDir.toPath().resolve(layer).resolve(rel);
    Files.createDirectories(p.getParent());
    Files.writeString(p, data);
    Files.setLastModifiedTime(p, FileTime.fromMillis(mtime));
  }

  @BeforeEach
  void field() throws Exception {
    Jwt jwt =
        Jwt.withTokenValue("t")
            .header("alg", "none")
            .subject("sub-alice")
            .claim("preferred_username", "alice")
            .build();
    aliceToken =
        hqTokens
            .create(new JwtAuthenticationToken(jwt, List.of(), "sub-alice"), "field", 1)
            .token();

    fieldConfig = new XyzConfiguration();
    fieldConfig.setBaseTileDirectory(fieldDir.toString());
    fieldConfig.installLayers(List.of());
    fieldLayers = new LayerStore(fieldConfig, mapper, e -> {});
    fieldLayers.init();
    fieldInventory = new TileInventoryStore(fieldConfig, mapper);
    fieldInventory.init();
    fieldCursors = new SyncCursorStore(fieldConfig, mapper);
    fieldCursors.init();
  }

  private SyncService fieldService(XyzConfiguration.SyncSource source) {
    fieldConfig.getSync().setSources(List.of(source));
    TileWriter writer = new TileWriter(fieldConfig, fieldLayers, fieldInventory);
    SyncService s =
        new SyncService(
            fieldConfig,
            fieldLayers,
            writer,
            fieldCursors,
            mapper,
            e -> {},
            new DefaultListableBeanFactory().getBeanProvider(TaskScheduler.class),
            new org.lockard.xyztilecache.cache.UpstreamThrottle(fieldConfig));
    s.schedule();
    return s;
  }

  private XyzConfiguration.SyncSource source(String url) {
    XyzConfiguration.SyncSource src = new XyzConfiguration.SyncSource();
    src.setName("hq");
    src.setUrl(url);
    src.setToken(aliceToken);
    src.setBatchSize(2);
    return src;
  }

  /** A local URL nothing listens on: connections are refused at once. */
  private static String closedPort() throws java.io.IOException {
    try (java.net.ServerSocket s = new java.net.ServerSocket(0)) {
      return "http://localhost:" + s.getLocalPort();
    }
  }

  @AfterEach
  void close() throws Exception {
    fieldCursors.close();
    fieldInventory.close();
    fieldLayers.close();
  }

  private Path fieldTile(String layer, String rel) {
    return fieldDir.resolve(layer).resolve(rel);
  }

  @Test
  void pullsReadableLayersThenOnlyWhatChanged() throws Exception {
    field = fieldService(source("http://localhost:" + port));
    field.runBlocking("hq");

    SyncService.SourceStatus st = field.status().getFirst();
    assertThat(st.state()).isEqualTo("OK");
    assertThat(st.tilesPulled()).isEqualTo(3);
    assertThat(st.layers()).containsKey("pm");
    assertThat(st.layers().get("pm")).startsWith("skipped");
    assertThat(fieldLayers.getLayers()).containsKey("pub").doesNotContainKey("priv");
    assertThat(Files.readString(fieldTile("pub", "1/1/1.png"))).isEqualTo("b");
    assertThat(Files.getLastModifiedTime(fieldTile("pub", "1/1/1.png")).toMillis()).isEqualTo(T0);
    assertThat(fieldInventory.tiles("pub")).isEqualTo(3);

    // HQ changes one tile and adds another: the next pull brings exactly those.
    hqTile("pub", "1/1/1.png", "b2", System.currentTimeMillis() + 5000);
    hqTile("pub", "2/0/0.png", "d", System.currentTimeMillis() + 5000);
    field.runBlocking("hq");
    assertThat(field.status().getFirst().tilesPulled()).isEqualTo(2);
    assertThat(Files.readString(fieldTile("pub", "1/1/1.png"))).isEqualTo("b2");
    assertThat(fieldInventory.tiles("pub")).isEqualTo(4);

    // Nothing new: nothing pulled.
    field.runBlocking("hq");
    assertThat(field.status().getFirst().tilesPulled()).isZero();
  }

  @Test
  void areaAndZoomLimitTheTiles() throws Exception {
    XyzConfiguration.SyncSource src = source("http://localhost:" + port);
    BoundingBox west = new BoundingBox();
    west.setWest(-179);
    west.setEast(-1);
    west.setSouth(1);
    west.setNorth(80);
    src.setBoundingBox(west);
    src.setMaxZoom(2);
    src.setLayers(List.of("pub"));
    field = fieldService(src);
    field.runBlocking("hq");
    assertThat(fieldTile("pub", "1/0/0.png")).exists();
    assertThat(fieldTile("pub", "1/1/1.png")).doesNotExist();
    assertThat(fieldTile("pub", "3/7/7.png")).doesNotExist();
  }

  @Test
  void anUnreachableSourceIsAStatusNotAFailure() throws Exception {
    field = fieldService(source(closedPort()));
    field.runBlocking("hq");
    assertThat(field.status().getFirst().state()).isEqualTo("UNREACHABLE");
  }

  @Test
  void aConflictingLocalLayerIsLeftAlone() throws Exception {
    fieldLayers.addLayer(TestLayers.xyz("pub", "https://elsewhere.example/{z}/{x}/{y}.png"));
    field = fieldService(source("http://localhost:" + port));
    field.runBlocking("hq");
    assertThat(field.status().getFirst().layers().get("pub")).contains("different source");
    assertThat(fieldTile("pub", "1/0/0.png")).doesNotExist();
  }

  @Test
  void optionsControlLayerCreationAndUpdates() throws Exception {
    // createLayers off: nothing is created, nothing pulled.
    XyzConfiguration.SyncSource src = source("http://localhost:" + port);
    src.setCreateLayers(false);
    field = fieldService(src);
    assertThat(field.runBlocking("hq").layers().get("pub")).contains("createLayers is false");
    assertThat(fieldLayers.getLayers()).doesNotContainKey("pub");

    // updateLayers on: a different local definition is replaced and the layer pulled.
    fieldLayers.addLayer(TestLayers.xyz("pub", "https://elsewhere.example/{z}/{x}/{y}.png"));
    src.setCreateLayers(true);
    src.setUpdateLayers(true);
    src.setMaxBytesPerSecond(1_000_000);
    field = fieldService(src);
    SyncService.SourceStatus st = field.runBlocking("hq");
    assertThat(st.state()).isEqualTo("OK");
    assertThat(fieldLayers.getLayers().get("pub").urlTemplate()).startsWith("https://p.example");
    assertThat(fieldTile("pub", "1/0/0.png")).exists();
  }

  @Test
  void runNowAndStatusForUnknownAndKnownSources() throws Exception {
    field = fieldService(source(closedPort()));
    assertThat(field.status().getFirst().state()).isEqualTo("IDLE");
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> field.runNow("nope"))
        .isInstanceOf(java.util.NoSuchElementException.class);
    field.runNow(null);
    long deadline = System.currentTimeMillis() + 5000;
    while (!field.status().getFirst().state().equals("UNREACHABLE")
        && System.currentTimeMillis() < deadline) {
      Thread.sleep(20);
    }
    assertThat(field.status().getFirst().state()).isEqualTo("UNREACHABLE");
  }

  @Test
  void aRejectedTokenFailsTheLayerNotTheRun() throws Exception {
    XyzConfiguration.SyncSource src = source("http://localhost:" + port);
    src.setToken("");
    src.setLayers(List.of("pub"));
    field = fieldService(src);
    // Anonymous still reads the public layer.
    assertThat(field.runBlocking("hq").state()).isEqualTo("OK");
    src.setToken("xyz_not-a-real-token");
    field = fieldService(src);
    // GET /layers answers 401: treated like no link.
    assertThat(field.runBlocking("hq").state()).isEqualTo("UNREACHABLE");
  }

  @Test
  void serverEndpointsApplyTheLayerAcl() throws Exception {
    mvc.perform(get("/sync/manifest").param("layer", "priv")).andExpect(status().isNotFound());
    mvc.perform(get("/sync/manifest").param("layer", "pm").param("key", aliceToken))
        .andExpect(status().isBadRequest());
    String manifest =
        mvc.perform(
                get("/sync/manifest").param("layer", "pub").param("since", String.valueOf(T0 - 1)))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(manifest).contains("\"path\":\"1/0/0.png\"");

    byte[] zip =
        mvc.perform(
                post("/sync/tiles")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"layer\":\"pub\",\"paths\":[\"1/0/0.png\",\"9/9/9.png\"]}"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsByteArray();
    List<String> names = new ArrayList<>();
    try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
      for (var e = in.getNextEntry(); e != null; e = in.getNextEntry()) names.add(e.getName());
    }
    assertThat(names).containsExactly("1/0/0.png");
    mvc.perform(
            post("/sync/tiles")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"layer\":\"pub\",\"paths\":[\"../priv/1/0/0.png\"]}"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            post("/sync/tiles")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"layer\":\"priv\",\"paths\":[\"1/0/0.png\"]}"))
        .andExpect(status().isNotFound());
    mvc.perform(get("/sync/status")).andExpect(status().isForbidden());
    mvc.perform(post("/sync/run")).andExpect(status().isUnauthorized());
  }
}
