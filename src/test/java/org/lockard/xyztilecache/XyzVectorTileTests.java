package org.lockard.xyztilecache;

import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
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

/** XYZ layers whose template ends in .pbf serve and cache raw MVT tiles. */
@SpringBootTest
@AutoConfigureMockMvc
class XyzVectorTileTests {

  @TempDir static File tileDir;

  @RegisterExtension
  static WireMockExtension wireMock =
      WireMockExtension.newInstance()
          .options(wireMockConfig().dynamicPort().gzipDisabled(true))
          .build();

  @DynamicPropertySource
  static void testProperties(DynamicPropertyRegistry registry) {
    registry.add("xyz.baseTileDirectory", () -> tileDir.getAbsolutePath());
    registry.add(
        "xyz.layers",
        () -> {
          var vector = new LayerProperties();
          vector.setId("vec");
          vector.setName("Vector");
          vector.setUrlTemplate(wireMock.baseUrl() + "/vec/{z}/{x}/{y}.pbf");
          vector.setMinZoom(4);
          vector.setMaxZoom(15);
          var dem = new LayerProperties();
          dem.setId("dem");
          dem.setName("DEM");
          dem.setUrlTemplate(wireMock.baseUrl() + "/dem/{z}/{x}/{y}.webp");
          dem.setTileSize(512);
          dem.setEncoding("terrarium");
          dem.setMaxZoom(18);
          return List.of(vector, dem);
        });
  }

  @Test
  void rawMvt_servedAsProtobufAndStoredAsPbf(@Autowired MockMvc mvc) throws Exception {
    byte[] mvt = {0x1a, 0x02, 0x08, 0x01};
    wireMock.stubFor(WireMock.get("/vec/5/10/12.pbf").willReturn(ok().withBody(mvt)));

    mvc.perform(get("/tilesZXY/vec/5/10/12.pbf"))
        .andExpect(status().isOk())
        .andExpect(header().string("Content-Type", "application/x-protobuf"))
        .andExpect(header().doesNotExist("Content-Encoding"))
        .andExpect(content().bytes(mvt));

    Path stored = tileDir.toPath().resolve("vec/5/10/12.pbf");
    for (int i = 0; i < 50 && !Files.exists(stored); i++) Thread.sleep(50);
    assertThat(stored).exists().hasBinaryContent(mvt);
  }

  @Test
  void gzippedMvt_passesThroughWithContentEncoding(@Autowired MockMvc mvc) throws Exception {
    byte[] gz = {0x1f, (byte) 0x8b, 8, 0, 0, 0, 0, 0, 0, 3};
    wireMock.stubFor(WireMock.get("/vec/6/1/1.pbf").willReturn(ok().withBody(gz)));

    mvc.perform(get("/tilesZXY/vec/6/1/1.pbf"))
        .andExpect(status().isOk())
        .andExpect(header().string("Content-Type", "application/x-protobuf"))
        .andExpect(header().string("Content-Encoding", "gzip"))
        .andExpect(content().bytes(gz));
  }

  @Test
  void belowMinZoom_404WithoutUpstreamRequest(@Autowired MockMvc mvc) throws Exception {
    wireMock.stubFor(WireMock.get(anyUrl()).willReturn(ok().withBody(new byte[] {1})));
    mvc.perform(get("/tilesZXY/vec/3/1/1.pbf")).andExpect(status().isNotFound());
    wireMock.verify(0, getRequestedFor(urlPathEqualTo("/vec/3/1/1.pbf")));
  }

  @Test
  void tileJson_describesVectorSource(@Autowired MockMvc mvc) throws Exception {
    mvc.perform(get("/layers/vec/tilejson"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.format").value("pbf"))
        .andExpect(jsonPath("$.minzoom").value(4))
        .andExpect(jsonPath("$.maxzoom").value(15))
        .andExpect(jsonPath("$.vector_layers").isArray())
        .andExpect(
            jsonPath("$.tiles[0]")
                .value(org.hamcrest.Matchers.endsWith("/tilesZXY/vec/{z}/{x}/{y}.pbf")));
  }

  @Test
  void tileJson_describesRasterDemSource(@Autowired MockMvc mvc) throws Exception {
    mvc.perform(get("/layers/dem/tilejson"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.format").value("webp"))
        .andExpect(jsonPath("$.tileSize").value(512))
        .andExpect(jsonPath("$.encoding").value("terrarium"))
        .andExpect(jsonPath("$.vector_layers").doesNotExist());
  }
}
