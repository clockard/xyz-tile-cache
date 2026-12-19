package org.lockard.xyztilecache.geocoder;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.awt.Point;
import java.io.File;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.LayerProps;
import org.lockard.xyztilecache.XyzUtil;
import org.lockard.xyztilecache.model.Layer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

/** A VECTOR_TILES area harvests names from a vector layer's (Protomaps-schema) tiles. */
@SpringBootTest
@AutoConfigureMockMvc
class VectorHarvestTests {

  @TempDir static File tileDir;

  @RegisterExtension
  static WireMockExtension wireMock =
      WireMockExtension.newInstance()
          .options(wireMockConfig().dynamicPort().gzipDisabled(true))
          .build();

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry registry) {
    registry.add("xyz.baseTileDirectory", () -> tileDir.getAbsolutePath());
    registry.add(
        "xyz.layers",
        () -> {
          var vector = new LayerProps();
          vector.setId("vec");
          vector.setName("Vector");
          vector.setUrlTemplate(wireMock.baseUrl() + "/vec/{z}/{x}/{y}.pbf");
          vector.setMaxZoom(14);
          var remote = new LayerProps();
          remote.setId("remote-pm");
          remote.setName("Remote PMTiles");
          remote.setSourceType(Layer.SourceType.PMTILES);
          remote.setUrlTemplate(wireMock.baseUrl() + "/world.pmtiles");
          remote.setMaxZoom(14);
          var raster = new LayerProps();
          raster.setId("raster");
          raster.setName("Raster");
          raster.setUrlTemplate(wireMock.baseUrl() + "/raster/{z}/{x}/{y}.png");
          return List.of(vector, raster, remote);
        });
  }

  @Autowired MockMvc mvc;

  static final int Z = 12;
  static final int PLACE_Z = 9;
  static final Map<String, Object> BBOX =
      Map.of("west", 9.995, "south", 49.997, "east", 10.005, "north", 50.003);

  static MvtTestWriter.Feature point(
      Map<String, Object> props, double lon, double lat, int z, Point t) {
    return new MvtTestWriter.Feature(
        0,
        MvtReader.POINT,
        props,
        List.<int[][]>of(new int[][] {MvtTestWriter.pixel(lon, lat, z, t.x, t.y)}));
  }

  static void serveTiles() {
    Point t = XyzUtil.getTileNumber(50.0, 10.0, Z);
    int[] a = MvtTestWriter.pixel(9.996, 50.0, Z, t.x, t.y);
    int[] b = MvtTestWriter.pixel(10.004, 50.0, Z, t.x, t.y);
    int[] l1 = MvtTestWriter.pixel(9.997, 50.002, Z, t.x, t.y);
    int[] l2 = MvtTestWriter.pixel(9.999, 50.001, Z, t.x, t.y);
    byte[] tile =
        new MvtTestWriter()
            .add(
                "places",
                point(
                    Map.of(
                        "kind",
                        "locality",
                        "kind_detail",
                        "city",
                        "name",
                        "Springfield",
                        "name:de",
                        "Springfeld"),
                    10.0005,
                    50.0005,
                    Z,
                    t))
            .add(
                "pois", point(Map.of("kind", "bar", "name", "Moe's Tavern"), 10.001, 50.0003, Z, t))
            .add("pois", point(Map.of("kind", "cafe", "name", "Far Cafe"), 10.02, 50.02, Z, t))
            .add(
                "roads",
                new MvtTestWriter.Feature(
                    5,
                    MvtReader.LINESTRING,
                    Map.of(
                        "kind", "minor_road", "kind_detail", "residential", "name", "Main Street"),
                    List.<int[][]>of(new int[][] {a, b})))
            .add(
                "water",
                new MvtTestWriter.Feature(
                    0,
                    MvtReader.POLYGON,
                    Map.of("kind", "lake", "name", "Springfield Lake"),
                    // Clockwise on screen (y down): an exterior ring.
                    List.<int[][]>of(
                        new int[][] {
                          {l1[0], l1[1]}, {l2[0], l1[1]}, {l2[0], l2[1]}, {l1[0], l2[1]}
                        })))
            .bytes();
    wireMock.stubFor(
        WireMock.get("/vec/%d/%d/%d.pbf".formatted(Z, t.x, t.y))
            .willReturn(aResponse().withStatus(200).withBody(tile)));
    // A coarser tile carries the country label, outside the area. Its Wikidata id matches the
    // bundled country outline, which gives addresses their country (with the label's name).
    Point c = XyzUtil.getTileNumber(50.0, 10.0, PLACE_Z);
    byte[] countries =
        new MvtTestWriter()
            .add(
                "places",
                point(
                    Map.of("kind", "country", "name", "Deutschland", "wikidata", "Q183"),
                    10.3,
                    50.3,
                    PLACE_Z,
                    c))
            .bytes();
    wireMock.stubFor(
        WireMock.get("/vec/%d/%d/%d.pbf".formatted(PLACE_Z, c.x, c.y))
            .willReturn(aResponse().withStatus(200).withBody(countries)));
  }

  static final JsonMapper JSON = JsonMapper.builder().build();

  String create(Map<String, Object> body, int expect) throws Exception {
    return mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                    "/geocoder/areas")
                .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_ADMIN")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(body)))
        .andExpect(status().is(expect))
        .andReturn()
        .getResponse()
        .getContentAsString();
  }

  @SuppressWarnings("unchecked")
  Map<String, Object> awaitBuilt(String id) throws Exception {
    for (int i = 0; i < 200; i++) {
      Map<String, Object> area =
          JSON.readValue(
              mvc.perform(get("/geocoder/areas/" + id))
                  .andReturn()
                  .getResponse()
                  .getContentAsString(),
              Map.class);
      if ("READY".equals(area.get("status")) || "FAILED".equals(area.get("status"))) return area;
      Thread.sleep(50);
    }
    throw new AssertionError("not built");
  }

  @Test
  void harvestsNamesWithAddresses() throws Exception {
    serveTiles();
    create(
        Map.of(
            "id",
            "vec-area",
            "source",
            "VECTOR_TILES",
            "vectorLayerId",
            "vec",
            "vectorMaxZoom",
            Z,
            "bbox",
            BBOX),
        201);
    Map<String, Object> area = awaitBuilt("vec-area");
    assertThat(area).containsEntry("status", "READY");
    // Springfield, Moe's, Main Street, the lake; not the cafe or the country outside the bbox.
    assertThat(area).containsEntry("featureCount", 4);

    mvc.perform(get("/nominatim/search").param("q", "Moe's Tavern").param("addressdetails", "1"))
        .andExpect(jsonPath("$[0].category").value("amenity"))
        .andExpect(jsonPath("$[0].type").value("bar"))
        .andExpect(jsonPath("$[0].osm_type").doesNotExist())
        .andExpect(jsonPath("$[0].address.road").value("Main Street"))
        .andExpect(jsonPath("$[0].address.city").value("Springfield"))
        .andExpect(jsonPath("$[0].address.country").value("Deutschland"))
        .andExpect(jsonPath("$[0].address.country_code").value("de"));
    mvc.perform(get("/nominatim/search").param("q", "Springfeld"))
        .andExpect(jsonPath("$[0].type").value("city"));
    mvc.perform(get("/nominatim/search").param("q", "Far Cafe")).andExpect(jsonPath("$").isEmpty());
    // The country label is outside the area: it names addresses but is no result of its own.
    mvc.perform(get("/nominatim/search").param("q", "Deutschland"))
        .andExpect(jsonPath("$[?(@.type == 'country')]").isEmpty())
        .andExpect(jsonPath("$[0].name").value("Springfield"));
    mvc.perform(get("/nominatim/reverse").param("lat", "50.0015").param("lon", "9.998"))
        .andExpect(jsonPath("$.name").value("Springfield Lake"));
    mvc.perform(get("/nominatim/reverse").param("lat", "50.0001").param("lon", "10.0"))
        .andExpect(jsonPath("$.name").value("Main Street"));
  }

  @Test
  void anAreaOfAPreloadIsBuiltWhenItsTilesAreIn() throws Exception {
    serveTiles();
    // Every other tile of the preload: an empty tile.
    wireMock.stubFor(
        WireMock.get(com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching("/vec/.*"))
            .atPriority(10)
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody(
                        new MvtTestWriter()
                            .add(
                                "earth",
                                new MvtTestWriter.Feature(
                                    0,
                                    MvtReader.POINT,
                                    Map.of("kind", "earth"),
                                    List.<int[][]>of(new int[][] {{1, 1}})))
                            .bytes())));
    // The preload knows nothing of the geocoder: an old client's geocode block is not an area.
    String preload =
        mvc.perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                        "/preloads")
                    .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_ADMIN")))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        JSON.writeValueAsString(
                            Map.of(
                                "name",
                                "Springfield preload",
                                "boundingBox",
                                BBOX,
                                "maxZoom",
                                Z,
                                "layers",
                                List.of("vec"),
                                "geocode",
                                Map.of("layerId", "vec")))))
            .andExpect(status().isAccepted())
            .andReturn()
            .getResponse()
            .getContentAsString();
    String preloadId = (String) JSON.readValue(preload, Map.class).get("id");
    mvc.perform(get("/geocoder/areas/springfield-preload")).andExpect(status().isNotFound());
    // The area is a second request, naming the preload; it may not name a layer outside it.
    mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                    "/geocoder/areas")
                .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_ADMIN")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    JSON.writeValueAsString(
                        Map.of(
                            "source",
                            "VECTOR_TILES",
                            "vectorLayerId",
                            "raster",
                            "preloadId",
                            preloadId))))
        .andExpect(status().isBadRequest());
    mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                    "/geocoder/areas")
                .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_ADMIN")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    JSON.writeValueAsString(
                        Map.of(
                            "source",
                            "VECTOR_TILES",
                            "vectorLayerId",
                            "vec",
                            "preloadId",
                            preloadId))))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.id").value("springfield-preload"));
    Map<String, Object> area = awaitBuilt("springfield-preload");
    assertThat(area).containsEntry("status", "READY").containsEntry("vectorMaxZoom", Z);
    assertThat(area.get("preloadId")).isNull();
    mvc.perform(get("/nominatim/search").param("q", "Main Street"))
        .andExpect(jsonPath("$[0].name").value("Main Street"));
  }

  @Test
  void remotePmtilesAreaGoesThroughOneExtract() throws Exception {
    // Online over a remote PMTiles layer: a preload (one pmtiles extract) is queued instead of
    // tile-by-tile fetches. Without the pmtiles CLI here the extract fails, and so does the area.
    String body =
        create(
            Map.of(
                "id",
                "remote",
                "source",
                "VECTOR_TILES",
                "vectorLayerId",
                "remote-pm",
                "vectorMaxZoom",
                10,
                "bbox",
                BBOX),
            201);
    assertThat(body).contains("\"preloadId\"");
    Map<String, Object> area = awaitBuilt("remote");
    assertThat((String) area.get("error")).startsWith("Preload did not finish");
    mvc.perform(get("/preloads").with(jwt().authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
        .andExpect(jsonPath("$[?(@.layers[0] == 'remote-pm')]").isNotEmpty());
  }

  @Test
  void sourcesListVectorLayersAndPreviewSaysWhatHappens() throws Exception {
    mvc.perform(get("/geocoder/sources"))
        .andExpect(
            jsonPath("$[?(@.id == 'VECTOR_TILES')].layers[*]")
                .value(org.hamcrest.Matchers.containsInAnyOrder("remote-pm", "vec")));
    for (String[] c :
        new String[][] {
          {"vec", "Index", "tiles at zoom 12"},
          {"remote-pm", "Download & Index", "one PMTiles extract"}
        }) {
      mvc.perform(
              org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                      "/geocoder/areas/preview")
                  .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_ADMIN")))
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      JSON.writeValueAsString(
                          Map.of(
                              "source",
                              "VECTOR_TILES",
                              "vectorLayerId",
                              c[0],
                              "vectorMaxZoom",
                              12,
                              "bbox",
                              BBOX))))
          .andExpect(jsonPath("$.action").value(c[1]))
          .andExpect(jsonPath("$.description").value(org.hamcrest.Matchers.containsString(c[2])));
    }
    mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                    "/geocoder/areas/preview")
                .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_ADMIN")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    JSON.writeValueAsString(
                        Map.of("source", "VECTOR_TILES", "vectorLayerId", "raster", "bbox", BBOX))))
        .andExpect(jsonPath("$.error").value("Layer 'raster' is not a vector layer."));
  }

  @Test
  void areaWithoutCachedTilesFails() throws Exception {
    create(
        Map.of(
            "id",
            "empty",
            "source",
            "VECTOR_TILES",
            "vectorLayerId",
            "vec",
            "vectorMaxZoom",
            10,
            "bbox",
            Map.of("west", -60.01, "south", -30.01, "east", -60.0, "north", -30.0)),
        201);
    Map<String, Object> area = awaitBuilt("empty");
    assertThat(area).containsEntry("status", "FAILED");
    assertThat((String) area.get("error")).contains("preload it first");
  }

  @Test
  void rejectsUnsuitableLayers() throws Exception {
    Map<String, Object> base = Map.of("source", "VECTOR_TILES", "bbox", BBOX);
    for (Map<String, Object> extra :
        List.<Map<String, Object>>of(
            Map.of("id", "r1", "vectorLayerId", "raster"),
            Map.of("id", "r2", "vectorLayerId", "nope"),
            Map.of("id", "r3", "vectorLayerId", "vec", "vectorMaxZoom", 15),
            Map.of(
                "id",
                "r4",
                "vectorLayerId",
                "vec",
                "vectorMaxZoom",
                14,
                "bbox",
                Map.of("west", -100, "south", -50, "east", 100, "north", 50)))) {
      Map<String, Object> body = new java.util.HashMap<>(base);
      body.putAll(extra);
      create(body, 400);
    }
    // No bbox.
    create(Map.of("id", "r5", "source", "VECTOR_TILES", "vectorLayerId", "vec"), 400);
  }
}
