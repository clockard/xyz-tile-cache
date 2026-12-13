package org.lockard.xyztilecache;

import static org.hamcrest.Matchers.closeTo;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.lockard.xyztilecache.config.LayerProperties;
import org.lockard.xyztilecache.elevation.DemEncoding;
import org.lockard.xyztilecache.elevation.DemTestTiles;
import org.lockard.xyztilecache.model.Layer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** A raster PMTiles archive marked {@code encoding: mapbox} answers elevation queries. */
@SpringBootTest
@AutoConfigureMockMvc
class ElevationPmtilesTest {

  static final Path TILES;
  static final Path ARCHIVE;

  static {
    try {
      TILES = Files.createTempDirectory("dem-pm-tiles");
      ARCHIVE =
          TestPmtiles.write(
              Files.createTempDirectory("dem-pm").resolve("dem.pmtiles"),
              "{\"name\":\"dem\"}",
              DemTestTiles.flat(8, DemEncoding.MAPBOX, 1234.5),
              0,
              2);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Autowired MockMvc mvc;

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry registry) {
    registry.add("xyz.baseTileDirectory", TILES::toString);
    registry.add(
        "xyz.layers",
        () -> {
          LayerProperties p = new LayerProperties();
          p.setId("pmdem");
          p.setName("pmdem");
          p.setSourceType(Layer.SourceType.PMTILES);
          p.setUrlTemplate(ARCHIVE.toString());
          p.setMaxZoom(3);
          p.setEncoding("mapbox");
          return List.of(p);
        });
  }

  @Test
  void pointQueryReadsTheArchive() throws Exception {
    mvc.perform(get("/v1/pmdem").param("locations", "40,-105"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.results[0].elevation").value(closeTo(1234.5, 0.06)));
  }

  @Test
  void tileJsonCarriesEncodingAndPngFormat() throws Exception {
    mvc.perform(get("/layers/pmdem/tilejson"))
        .andExpect(jsonPath("$.encoding").value("mapbox"))
        .andExpect(jsonPath("$.format").value("png"));
  }
}
