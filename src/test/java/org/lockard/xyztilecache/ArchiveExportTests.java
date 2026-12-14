package org.lockard.xyztilecache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.config.LayerProperties;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.pmtiles.PmtilesReader;
import org.lockard.xyztilecache.pmtiles.PmtilesTileType;
import org.lockard.xyztilecache.store.LayerStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/** Roadmap item 3: MBTiles / PMTiles exports, and a PMTiles export re-imported as a layer. */
@SpringBootTest
@AutoConfigureMockMvc
class ArchiveExportTests {

  @TempDir static File tileDir;

  @Autowired MockMvc mvc;
  @Autowired LayerStore layerStore;

  private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 1, 2, 3};

  @DynamicPropertySource
  static void testProperties(DynamicPropertyRegistry registry) {
    registry.add("xyz.baseTileDirectory", () -> tileDir.getAbsolutePath());
    registry.add(
        "xyz.layers",
        () -> {
          LayerProperties img =
              TestLayers.xyzProperties("img", "https://i.example/{z}/{x}/{y}.png");
          LayerProperties vec =
              TestLayers.xyzProperties("vec", "https://v.example/{z}/{x}/{y}.pbf");
          LayerProperties dem =
              TestLayers.xyzProperties("dem", "https://d.example/{z}/{x}/{y}.png");
          dem.setEncoding("terrarium");
          LayerProperties style = new LayerProperties();
          style.setId("sty");
          style.setName("sty");
          style.setSourceType(Layer.SourceType.STYLE);
          style.setUrlTemplate("https://s.example/style.json");
          return List.of(img, vec, dem, style);
        });
  }

  @BeforeAll
  static void cachedTiles() throws Exception {
    for (String layer : List.of("img", "dem")) {
      write(layer, "0/0/0.png", PNG);
      write(layer, "2/0/0.png", PNG);
      write(layer, "2/1/2.png", new byte[] {(byte) 0x89, 'P', 'N', 'G', 9});
      write(layer, "2/3/3.png", PNG);
    }
    // One plain and one gzipped MVT: both come out gzipped.
    write("vec", "1/0/0.pbf", "plain-mvt".getBytes(StandardCharsets.UTF_8));
    write("vec", "1/1/0.pbf", gzip("gz-mvt"));
  }

  private static void write(String layer, String rel, byte[] data) throws Exception {
    Path p = tileDir.toPath().resolve(layer).resolve(rel);
    Files.createDirectories(p.getParent());
    Files.write(p, data);
  }

  private static byte[] gzip(String s) throws Exception {
    var bytes = new java.io.ByteArrayOutputStream();
    try (var gz = new java.util.zip.GZIPOutputStream(bytes)) {
      gz.write(s.getBytes(StandardCharsets.UTF_8));
    }
    return bytes.toByteArray();
  }

  private static RequestPostProcessor admin() {
    return jwt()
        .jwt(j -> j.subject("alice").claim("preferred_username", "alice"))
        .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"));
  }

  private MockHttpServletResponse export(String body) throws Exception {
    String json =
        mvc.perform(
                post("/export").with(admin()).contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isAccepted())
            .andReturn()
            .getResponse()
            .getContentAsString();
    String id = json.replaceAll(".*\"id\":\"([^\"]+)\".*", "$1");
    MockHttpServletResponse download = null;
    for (int i = 0; i < 100; i++) {
      download =
          mvc.perform(get("/exports/" + id + "/download").with(admin())).andReturn().getResponse();
      if (download.getStatus() != 409) break;
      Thread.sleep(50);
    }
    assertThat(download.getStatus()).isEqualTo(200);
    return download;
  }

  private Path save(byte[] bytes, String name) throws Exception {
    Path p = Files.createTempDirectory("export-test").resolve(name);
    Files.write(p, bytes);
    return p;
  }

  @Test
  void pmtilesExportOfABboxRoundTrips() throws Exception {
    // Western half, zooms 0-2: drops 2/3/3 (east).
    MockHttpServletResponse r =
        export(
            "{\"layers\":[\"img\"],\"format\":\"pmtiles\",\"maxZoom\":2,"
                + "\"boundingBox\":{\"west\":-179,\"south\":-80,\"east\":-1,\"north\":80,"
                + "\"maxZoom\":2}}");
    assertThat(r.getContentType()).isEqualTo("application/vnd.pmtiles");
    assertThat(r.getHeader("Content-Disposition")).contains("img-").contains(".pmtiles");
    Path file = save(r.getContentAsByteArray(), "img.pmtiles");
    try (PmtilesReader reader = new PmtilesReader(file)) {
      assertThat(reader.tileType()).isEqualTo(PmtilesTileType.PNG);
      assertThat(reader.getTile(0, 0, 0)).isPresent();
      assertThat(reader.getTile(2, 0, 0)).isPresent();
      assertThat(reader.getTile(2, 1, 2)).isPresent();
      assertThat(reader.getTile(2, 3, 3)).isEmpty();
      assertThat(new String(reader.metadata(), StandardCharsets.UTF_8))
          .contains("\"format\":\"png\"");
    }
  }

  @Test
  void mbtilesExportFlipsRowsAndGzipsVectorTiles() throws Exception {
    Path file =
        save(
            export("{\"layers\":[\"vec\"],\"format\":\"mbtiles\"}").getContentAsByteArray(),
            "v.mbtiles");
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file)) {
      Map<String, String> meta = new HashMap<>();
      try (ResultSet rs = c.createStatement().executeQuery("SELECT name, value FROM metadata")) {
        while (rs.next()) meta.put(rs.getString(1), rs.getString(2));
      }
      assertThat(meta).containsEntry("format", "pbf").containsEntry("maxzoom", "1");
      assertThat(meta.get("json")).contains("vector_layers");
      try (ResultSet rs =
          c.createStatement()
              .executeQuery(
                  "SELECT tile_column, tile_row, tile_data FROM tiles WHERE zoom_level = 1"
                      + " ORDER BY tile_column")) {
        List<String> tiles = new ArrayList<>();
        while (rs.next()) {
          // XYZ row 0 at z1 is TMS row 1.
          assertThat(rs.getInt(2)).isEqualTo(1);
          try (var in = new GZIPInputStream(new ByteArrayInputStream(rs.getBytes(3)))) {
            tiles.add(new String(in.readAllBytes(), StandardCharsets.UTF_8));
          }
        }
        assertThat(tiles).containsExactly("plain-mvt", "gz-mvt");
      }
    }
  }

  @Test
  void severalLayersComeAsAZipOfArchives() throws Exception {
    MockHttpServletResponse r = export("{\"layers\":[\"img\",\"vec\"],\"format\":\"mbtiles\"}");
    assertThat(r.getContentType()).isEqualTo("application/zip");
    List<String> names = new ArrayList<>();
    try (ZipInputStream zis =
        new ZipInputStream(new ByteArrayInputStream(r.getContentAsByteArray()))) {
      ZipEntry e;
      while ((e = zis.getNextEntry()) != null) names.add(e.getName());
    }
    assertThat(names).containsExactlyInAnyOrder("img.mbtiles", "vec.mbtiles");
  }

  @Test
  void demExportKeepsItsEncodingAndReimportsAsAnElevationLayer() throws Exception {
    byte[] archive =
        export("{\"layers\":[\"dem\"],\"format\":\"pmtiles\"}").getContentAsByteArray();
    mvc.perform(
            multipart("/layers/pmtiles")
                .file(
                    new MockMultipartFile(
                        "files", "dem.pmtiles", "application/octet-stream", archive))
                .param("id", "dem-copy")
                .with(admin()))
        .andExpect(status().isCreated());
    assertThat(layerStore.getLayers().get("dem-copy").demEncodingName()).isEqualTo("terrarium");
  }

  @Test
  void rejectsUnknownFormatsAndStyleLayers() throws Exception {
    mvc.perform(
            post("/export")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"layers\":[\"img\"],\"format\":\"geotiff\"}"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            post("/export")
                .with(admin())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"layers\":[\"sty\"],\"format\":\"pmtiles\"}"))
        .andExpect(status().isBadRequest());
  }
}
