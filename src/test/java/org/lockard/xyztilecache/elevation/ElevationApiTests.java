package org.lockard.xyztilecache.elevation;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.notFound;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.hamcrest.Matchers.closeTo;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
import org.lockard.xyztilecache.XyzUtil;
import org.lockard.xyztilecache.config.LayerProperties;
import org.lockard.xyztilecache.model.Layer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * OpenTopoData-compatible API over a WireMock terrarium source whose heights are a plane in global
 * pixel coordinates, so nearest, bilinear and cubic answers are exactly predictable.
 */
@SpringBootTest
@AutoConfigureMockMvc
class ElevationApiTests {

  static final int TILE = 16;
  static final int Z = 2;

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
    p.setSourceType(Layer.SourceType.XYZ);
    p.setUrlTemplate(wireMock.baseUrl() + path + "/{z}/{x}/{y}.png");
    p.setMaxZoom(maxZoom);
    p.setEncoding("terrarium");
    p.setAllowedUsers(users);
    return p;
  }

  static LayerProperties withSourceResolution(LayerProperties p) {
    p.setSourceResolution(new org.lockard.xyztilecache.model.ResolutionRange(3, 90));
    return p;
  }

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry registry) {
    registry.add("xyz.baseTileDirectory", () -> tileDir.getAbsolutePath());
    registry.add("xyz.elevation.maxLocations", () -> 6);
    registry.add(
        "xyz.layers",
        () -> {
          LayerProperties imagery = new LayerProperties();
          imagery.setId("img");
          imagery.setName("img");
          imagery.setUrlTemplate(wireMock.baseUrl() + "/img/{z}/{x}/{y}.png");
          return List.of(
              withSourceResolution(dem("dem", "/dem", Z, List.of())),
              dem("sparse", "/sparse", Z, List.of()),
              dem("empty", "/empty", Z, List.of()),
              dem("hole", "/hole", Z, List.of()),
              dem("secret", "/secret", Z, List.of("bob")),
              imagery);
        });
  }

  /** Height of global pixel (col, row) at zoom Z in the "dem" source. */
  static double plane(double col, double row) {
    return 1000 + col * 0.5 + row * 0.25;
  }

  /** Expected bilinear/cubic answer: the plane at the point's continuous pixel position. */
  static double expected(double lat, double lng) {
    XyzUtil.WorldPixel p = XyzUtil.pixelOf(lat, lng, Z, TILE);
    return plane(p.x() - 0.5, p.y() - 0.5);
  }

  @BeforeEach
  void stubs() throws IOException {
    int n = 1 << Z;
    for (int x = 0; x < n; x++) {
      for (int y = 0; y < n; y++) {
        int ox = x * TILE;
        int oy = y * TILE;
        byte[] png = DemTestTiles.png(TILE, DemEncoding.TERRARIUM, (c, r) -> plane(ox + c, oy + r));
        wireMock.stubFor(
            get("/dem/" + Z + "/" + x + "/" + y + ".png")
                .willReturn(aResponse().withStatus(200).withBody(png)));
        wireMock.stubFor(
            get("/secret/" + Z + "/" + x + "/" + y + ".png")
                .willReturn(aResponse().withStatus(200).withBody(png)));
      }
    }
    byte[] flat = DemTestTiles.flat(TILE, DemEncoding.TERRARIUM, 500);
    wireMock.stubFor(get(urlPathMatching("/sparse/2/.*")).willReturn(notFound()));
    wireMock.stubFor(
        get(urlPathMatching("/sparse/1/.*"))
            .willReturn(aResponse().withStatus(200).withBody(flat)));
    wireMock.stubFor(get(urlPathMatching("/empty/.*")).willReturn(notFound()));
    // Tiles exist but every pixel is NoData.
    byte[] holes = DemTestTiles.png(TILE, DemEncoding.TERRARIUM, (c, r) -> Double.NaN);
    wireMock.stubFor(
        get(urlPathMatching("/hole/.*")).willReturn(aResponse().withStatus(200).withBody(holes)));
  }

  @Test
  void bilinearIsTheDefaultAndExactOnAPlane() throws Exception {
    mvc.perform(MockMvcRequestBuilders.get("/v1/dem").param("locations", "10.5,20.25|-30,-100"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("OK"))
        .andExpect(jsonPath("$.results[0].dataset").value("dem"))
        .andExpect(jsonPath("$.results[0].location.lat").value(10.5))
        .andExpect(jsonPath("$.results[0].location.lng").value(20.25))
        .andExpect(jsonPath("$.results[0].elevation").value(closeTo(expected(10.5, 20.25), 0.02)))
        .andExpect(jsonPath("$.results[1].elevation").value(closeTo(expected(-30, -100), 0.02)));
  }

  @Test
  void interpolationAcrossATileEdge() throws Exception {
    // lng 0 is the boundary between tile columns 1 and 2 at z2.
    for (String method : List.of("bilinear", "cubic")) {
      mvc.perform(
              MockMvcRequestBuilders.get("/v1/dem")
                  .param("locations", "5,0")
                  .param("interpolation", method))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.results[0].elevation").value(closeTo(expected(5, 0), 0.02)));
    }
  }

  @Test
  void nearestSnapsToAPixel() throws Exception {
    XyzUtil.WorldPixel p = XyzUtil.pixelOf(12, 34, Z, TILE);
    double want = plane(Math.floor(p.x()), Math.floor(p.y()));
    mvc.perform(
            MockMvcRequestBuilders.get("/v1/dem")
                .param("locations", "12,34")
                .param("interpolation", "nearest"))
        .andExpect(jsonPath("$.results[0].elevation").value(closeTo(want, 0.02)));
  }

  @Test
  void fallsBackToCoarserZoomWhenTileMissing() throws Exception {
    mvc.perform(MockMvcRequestBuilders.get("/v1/sparse").param("locations", "1,1"))
        .andExpect(jsonPath("$.results[0].elevation").value(closeTo(500, 0.02)));
  }

  @Test
  void datasetFallbackAndNodataValue() throws Exception {
    mvc.perform(MockMvcRequestBuilders.get("/v1/empty,dem").param("locations", "1,1"))
        .andExpect(jsonPath("$.results[0].dataset").value("dem"))
        .andExpect(jsonPath("$.results[0].elevation").value(closeTo(expected(1, 1), 0.02)));
    mvc.perform(MockMvcRequestBuilders.get("/v1/empty").param("locations", "1,1"))
        .andExpect(jsonPath("$.results[0].elevation").value(nullValue()));
    mvc.perform(
            MockMvcRequestBuilders.get("/v1/empty")
                .param("locations", "1,1")
                .param("nodata_value", "-9999"))
        .andExpect(jsonPath("$.results[0].elevation").value(-9999.0));
  }

  @Test
  void polylineWithSamples() throws Exception {
    String line = Polyline.encode(List.of(new LatLng(10, 10), new LatLng(20, 20)));
    mvc.perform(
            MockMvcRequestBuilders.get("/v1/dem").param("locations", line).param("samples", "3"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.results.length()").value(3))
        .andExpect(jsonPath("$.results[0].location.lat").value(closeTo(10, 1e-6)))
        .andExpect(jsonPath("$.results[2].location.lng").value(closeTo(20, 1e-6)));
  }

  @Test
  void postJsonAndForm() throws Exception {
    mvc.perform(
            post("/v1/dem")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"locations\":[[1,2],{\"lat\":3,\"lon\":4},\"5,6\"],"
                        + "\"interpolation\":\"nearest\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.results.length()").value(3))
        .andExpect(jsonPath("$.results[1].location.lng").value(4.0));
    mvc.perform(
            post("/v1/dem")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("locations", "1,2|3,4"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.results.length()").value(2));
  }

  @Test
  void geojsonFormat() throws Exception {
    mvc.perform(
            MockMvcRequestBuilders.get("/v1/dem")
                .param("locations", "1,2")
                .param("format", "geojson"))
        .andExpect(jsonPath("$.type").value("FeatureCollection"))
        .andExpect(jsonPath("$.features[0].geometry.coordinates[0]").value(2.0))
        .andExpect(jsonPath("$.features[0].geometry.coordinates[1]").value(1.0))
        .andExpect(jsonPath("$.features[0].properties.dataset").value("dem"));
  }

  @Test
  void invalidRequests() throws Exception {
    expectInvalid("/v1/dem", "locations", "", "No locations");
    expectInvalid("/v1/dem", "locations", "91,0", "out of range");
    expectInvalid("/v1/dem", "locations", "1,2,3", "Unable to parse");
    expectInvalid("/v1/dem", "locations", "a,b", "Unable to parse");
    expectInvalid("/v1/dem", "locations", "1,1|2,2|3,3|4,4|5,5|6,6|7,7", "Too many");
    expectInvalid("/v1/nope", "locations", "1,1", "not in config");
    expectInvalid("/v1/img", "locations", "1,1", "not in config");
    expectInvalid("/v1/secret", "locations", "1,1", "not in config");
    mvc.perform(
            MockMvcRequestBuilders.get("/v1/dem")
                .param("locations", "1,1")
                .param("interpolation", "spline"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.status").value("INVALID_REQUEST"));
    mvc.perform(
            MockMvcRequestBuilders.get("/v1/dem").param("locations", "1,1").param("samples", "1"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            MockMvcRequestBuilders.get("/v1/dem").param("locations", "1,1").param("format", "xml"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            MockMvcRequestBuilders.get("/v1/dem")
                .param("locations", "1,1")
                .param("nodata_value", "abc"))
        .andExpect(status().isBadRequest());
  }

  private void expectInvalid(String path, String param, String value, String message)
      throws Exception {
    mvc.perform(MockMvcRequestBuilders.get(path).param(param, value))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.status").value("INVALID_REQUEST"))
        .andExpect(jsonPath("$.error").value(containsString(message)));
  }

  @Test
  void privateDatasetForItsUser() throws Exception {
    mvc.perform(
            MockMvcRequestBuilders.get("/v1/secret")
                .param("locations", "1,1")
                .with(jwt().jwt(j -> j.subject("bob").claim("preferred_username", "bob"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.results[0].dataset").value("secret"));
  }

  @Test
  void datasetsListsReadableDemLayers() throws Exception {
    mvc.perform(MockMvcRequestBuilders.get("/datasets"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("OK"))
        .andExpect(
            jsonPath("$.results[*].name", containsInAnyOrder("dem", "sparse", "empty", "hole")))
        .andExpect(jsonPath("$.results[0].child_datasets").isEmpty());
    mvc.perform(
            MockMvcRequestBuilders.get("/datasets")
                .with(jwt().jwt(j -> j.subject("bob").claim("preferred_username", "bob"))))
        .andExpect(jsonPath("$.results[*].name", hasItem("secret")))
        .andExpect(jsonPath("$.results[*].name", not(hasItem("img"))));
  }

  @Test
  void datasetsDescribeEachLayer() throws Exception {
    // Decode a "dem" tile first so its real tile size (16 px) is known.
    mvc.perform(MockMvcRequestBuilders.get("/v1/dem").param("locations", "1,1"))
        .andExpect(status().isOk());
    double equator = 2 * Math.PI * 6_378_137.0;
    mvc.perform(MockMvcRequestBuilders.get("/datasets"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.results[?(@.name == 'dem')].display_name").value(hasItem("dem")))
        .andExpect(jsonPath("$.results[?(@.name == 'dem')].encoding").value(hasItem("terrarium")))
        .andExpect(jsonPath("$.results[?(@.name == 'dem')].max_zoom").value(hasItem(Z)))
        .andExpect(
            jsonPath("$.results[?(@.name == 'dem')].resolution")
                .value(hasItem(closeTo(equator / (TILE * (1 << Z)), 0.01))))
        .andExpect(
            jsonPath("$.results[?(@.name == 'dem')].source_resolution.min").value(hasItem(3.0)))
        .andExpect(
            jsonPath("$.results[?(@.name == 'dem')].source_resolution.max").value(hasItem(90.0)))
        // Not configured: left out rather than guessed.
        .andExpect(
            jsonPath("$.results[?(@.name == 'empty')].source_resolution")
                .value(org.hamcrest.Matchers.empty()))
        // No tile ever decoded (the source 404s): the usual 256 px is assumed.
        .andExpect(
            jsonPath("$.results[?(@.name == 'empty')].resolution")
                .value(hasItem(closeTo(equator / (256 * (1 << Z)), 0.01))));
  }

  @Test
  void datasetsAtALocationKeepOnlyThoseWithDataThere() throws Exception {
    double equator = 2 * Math.PI * 6_378_137.0;
    double cosLat = Math.cos(Math.toRadians(40));
    mvc.perform(MockMvcRequestBuilders.get("/datasets").param("location", "40,-100"))
        .andExpect(status().isOk())
        // "empty" has no tiles and "hole" only NoData there; "secret" is not readable.
        .andExpect(jsonPath("$.results[*].name", containsInAnyOrder("dem", "sparse")))
        // dem answers at its max zoom; resolution is the pixel size at 40N.
        .andExpect(jsonPath("$.results[?(@.name == 'dem')].zoom").value(hasItem(Z)))
        .andExpect(
            jsonPath("$.results[?(@.name == 'dem')].resolution")
                .value(hasItem(closeTo(equator * cosLat / (TILE * (1 << Z)), 0.01))))
        // sparse has no z2 tiles, so it answers from z1: twice as coarse.
        .andExpect(jsonPath("$.results[?(@.name == 'sparse')].zoom").value(hasItem(1)))
        .andExpect(jsonPath("$.results[?(@.name == 'sparse')].max_zoom").value(hasItem(Z)))
        .andExpect(
            jsonPath("$.results[?(@.name == 'sparse')].resolution")
                .value(hasItem(closeTo(equator * cosLat / (TILE * 2), 0.01))));
    // Without a location: no zoom field, equator resolution, all datasets.
    mvc.perform(MockMvcRequestBuilders.get("/datasets"))
        .andExpect(jsonPath("$.results[0].zoom").doesNotExist());
  }

  @Test
  void datasetsLocationMustBeOnePoint() throws Exception {
    for (String bad : List.of("40", "1,1|2,2", "91,0", "a,b")) {
      mvc.perform(MockMvcRequestBuilders.get("/datasets").param("location", bad))
          .andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.status").value("INVALID_REQUEST"));
    }
  }

  @Test
  void health() throws Exception {
    mvc.perform(MockMvcRequestBuilders.get("/health"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("OK"));
  }
}
