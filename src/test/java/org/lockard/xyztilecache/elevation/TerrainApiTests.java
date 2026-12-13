package org.lockard.xyztilecache.elevation;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.data.Offset.offset;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.io.File;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.config.LayerProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/** Cesium terrain endpoints over a WireMock terrarium source shaped as a plane at every zoom. */
@SpringBootTest
@AutoConfigureMockMvc
class TerrainApiTests {

  static final int TILE = 16;
  static final int MAX_Z = 2;

  @TempDir static File tileDir;

  @RegisterExtension
  static WireMockExtension wireMock =
      WireMockExtension.newInstance()
          .options(wireMockConfig().dynamicPort().gzipDisabled(true))
          .build();

  @Autowired MockMvc mvc;

  static LayerProperties dem(String id, String path, int maxZoom, List<String> users) {
    LayerProperties p = new LayerProperties();
    p.setId(id);
    p.setName(id);
    p.setUrlTemplate(wireMock.baseUrl() + path + "/{z}/{x}/{y}.png");
    p.setMaxZoom(maxZoom);
    p.setEncoding("terrarium");
    p.setAllowedUsers(users);
    return p;
  }

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry registry) {
    registry.add("xyz.baseTileDirectory", () -> tileDir.getAbsolutePath());
    registry.add(
        "xyz.layers",
        () -> {
          LayerProperties imagery = new LayerProperties();
          imagery.setId("img");
          imagery.setName("img");
          imagery.setUrlTemplate(wireMock.baseUrl() + "/img/{z}/{x}/{y}.png");
          return List.of(
              dem("dem", "/dem", MAX_Z, List.of()),
              dem("secret", "/secret", MAX_Z, List.of("bob")),
              imagery);
        });
  }

  @BeforeEach
  void stubs() throws IOException {
    for (int z = 0; z <= MAX_Z; z++) {
      for (int x = 0; x < (1 << z); x++) {
        for (int y = 0; y < (1 << z); y++) {
          int ox = x * TILE;
          int oy = y * TILE;
          byte[] png =
              DemTestTiles.png(
                  TILE, DemEncoding.TERRARIUM, (c, r) -> ElevationApiTests.plane(ox + c, oy + r));
          wireMock.stubFor(
              get("/dem/" + z + "/" + x + "/" + y + ".png")
                  .willReturn(aResponse().withStatus(200).withBody(png)));
        }
      }
    }
  }

  @Test
  void layerJsonDescribesAMercatorTmsPyramid() throws Exception {
    mvc.perform(MockMvcRequestBuilders.get("/layers/dem/terrain/layer.json"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.format").value("quantized-mesh-1.0"))
        .andExpect(jsonPath("$.scheme").value("tms"))
        .andExpect(jsonPath("$.projection").value("EPSG:3857"))
        .andExpect(jsonPath("$.tiles[0]").value("{z}/{x}/{y}.terrain?v={version}"))
        .andExpect(jsonPath("$.maxzoom").value(MAX_Z))
        .andExpect(jsonPath("$.available.length()").value(MAX_Z + 1))
        .andExpect(jsonPath("$.available[2][0].endX").value(3))
        .andExpect(jsonPath("$.extensions[0]").value("octvertexnormals"));
  }

  @Test
  void tileIsGzippedQuantizedMeshOfTheDem() throws Exception {
    // XYZ tile 2/1/1 is TMS row 4 - 1 - 1 = 2.
    byte[] gz =
        mvc.perform(MockMvcRequestBuilders.get("/layers/dem/terrain/2/1/2.terrain"))
            .andExpect(status().isOk())
            .andExpect(header().string("Content-Encoding", "gzip"))
            .andExpect(header().string("Content-Type", "application/vnd.quantized-mesh"))
            .andReturn()
            .getResponse()
            .getContentAsByteArray();
    QuantizedMeshDecoder.Decoded d = QuantizedMeshDecoder.decode(QuantizedMeshDecoder.gunzip(gz));
    // Corners sit half a pixel outside the tile's pixel centres (16..31 on both axes).
    assertThat((double) d.minHeight()).isCloseTo(ElevationApiTests.plane(15.5, 15.5), offset(0.05));
    assertThat((double) d.maxHeight()).isCloseTo(ElevationApiTests.plane(31.5, 31.5), offset(0.05));
    assertThat(d.normals()).isNull();
    assertThat(d.west()).isNotEmpty();
  }

  @Test
  void normalsWhenCesiumAsksForThem() throws Exception {
    byte[] gz =
        mvc.perform(
                MockMvcRequestBuilders.get("/layers/dem/terrain/1/0/0.terrain")
                    .header(
                        "Accept",
                        "application/vnd.quantized-mesh;extensions=octvertexnormals,"
                            + "application/octet-stream;q=0.9,*/*;q=0.01"))
            .andExpect(status().isOk())
            .andExpect(header().string("Content-Type", containsString("octvertexnormals")))
            .andExpect(header().stringValues("Vary", hasItem(containsString("Accept"))))
            .andReturn()
            .getResponse()
            .getContentAsByteArray();
    QuantizedMeshDecoder.Decoded d = QuantizedMeshDecoder.decode(QuantizedMeshDecoder.gunzip(gz));
    assertThat(d.normals()).hasSize(2 * d.u().length);
  }

  @Test
  void rejectsOutOfRangeUnknownAndPrivate() throws Exception {
    mvc.perform(MockMvcRequestBuilders.get("/layers/dem/terrain/3/0/0.terrain"))
        .andExpect(status().isNotFound());
    mvc.perform(MockMvcRequestBuilders.get("/layers/dem/terrain/1/2/0.terrain"))
        .andExpect(status().isNotFound());
    mvc.perform(MockMvcRequestBuilders.get("/layers/dem/terrain/1/0/-1.terrain"))
        .andExpect(status().isNotFound());
    mvc.perform(MockMvcRequestBuilders.get("/layers/img/terrain/layer.json"))
        .andExpect(status().isNotFound());
    mvc.perform(MockMvcRequestBuilders.get("/layers/nope/terrain/0/0/0.terrain"))
        .andExpect(status().isNotFound());
    mvc.perform(MockMvcRequestBuilders.get("/layers/secret/terrain/layer.json"))
        .andExpect(status().isUnauthorized());
    mvc.perform(
            MockMvcRequestBuilders.get("/layers/secret/terrain/layer.json")
                .with(
                    org.springframework.security.test.web.servlet.request
                        .SecurityMockMvcRequestPostProcessors.jwt()
                        .jwt(j -> j.subject("eve").claim("preferred_username", "eve"))))
        .andExpect(status().isForbidden());
  }

  @Test
  void missingDemTilesGiveFlatSeaLevelMesh() throws Exception {
    // "secret" has no stubs at all: every DEM tile 404s, so the mesh is flat at 0 m.
    byte[] gz =
        mvc.perform(
                MockMvcRequestBuilders.get("/layers/secret/terrain/0/0/0.terrain")
                    .with(
                        org.springframework.security.test.web.servlet.request
                            .SecurityMockMvcRequestPostProcessors.jwt()
                            .jwt(j -> j.subject("bob").claim("preferred_username", "bob"))))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsByteArray();
    QuantizedMeshDecoder.Decoded d = QuantizedMeshDecoder.decode(QuantizedMeshDecoder.gunzip(gz));
    assertThat(d.minHeight()).isZero();
    assertThat(d.maxHeight()).isZero();
    // Flat, but the whole-world tile is still subdivided so the globe is round, not faceted.
    assertThat(d.u().length).isEqualTo(17 * 17); // 16 x 16 segments at zoom 0
    assertThat(maxSag(d, -180, 180, -85.0511, 85.0511))
        .isLessThanOrEqualTo(TerrainService.geometricError(0));
  }

  /**
   * Largest gap, in metres, between a triangle's centroid and the surface at the same place: how
   * far the flat triangles cut inside the curved Earth.
   */
  static double maxSag(
      QuantizedMeshDecoder.Decoded d, double west, double east, double south, double north) {
    double worst = 0;
    int[] t = d.triangles();
    for (int i = 0; i < t.length; i += 3) {
      double[] c = new double[3];
      double u = 0;
      double v = 0;
      for (int k = 0; k < 3; k++) {
        int vi = t[i + k];
        double lon = west + (east - west) * d.u()[vi] / 32767.0;
        double lat = south + (north - south) * d.v()[vi] / 32767.0;
        double[] p = QuantizedMeshEncoder.toEcef(lat, lon, 0);
        for (int j = 0; j < 3; j++) c[j] += p[j] / 3;
        u += d.u()[vi] / 3.0;
        v += d.v()[vi] / 3.0;
      }
      double[] surface =
          QuantizedMeshEncoder.toEcef(
              south + (north - south) * v / 32767.0, west + (east - west) * u / 32767.0, 0);
      double sag = norm(surface) - norm(c);
      worst = Math.max(worst, sag);
    }
    return worst;
  }

  private static double norm(double[] p) {
    return Math.sqrt(p[0] * p[0] + p[1] * p[1] + p[2] * p[2]);
  }
}
