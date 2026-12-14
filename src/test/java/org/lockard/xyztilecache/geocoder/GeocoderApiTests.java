package org.lockard.xyztilecache.geocoder;

import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.File;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** {@code /nominatim/*} answers in Nominatim's shapes from a built Springfield area. */
@SpringBootTest
@AutoConfigureMockMvc
class GeocoderApiTests {

  @TempDir static File tileDir;

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry registry) {
    registry.add("xyz.baseTileDirectory", () -> tileDir.getAbsolutePath());
  }

  @Autowired MockMvc mvc;
  @Autowired GeocoderAreaStore store;
  @Autowired GeocoderService service;

  @BeforeEach
  void area() throws Exception {
    if (store.find("springfield").isEmpty()) {
      GeocoderTestData.addBuiltArea(store, service, "springfield", List.of());
    }
  }

  @Test
  void searchJson() throws Exception {
    mvc.perform(get("/nominatim/search").param("q", "Springfield").param("format", "json"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].osm_type").value("relation"))
        .andExpect(jsonPath("$[0].osm_id").value(1003))
        .andExpect(jsonPath("$[0].class").value("boundary"))
        .andExpect(jsonPath("$[0].type").value("administrative"))
        .andExpect(jsonPath("$[0].addresstype").value("city"))
        .andExpect(jsonPath("$[0].lat").value("50.0000000"))
        .andExpect(jsonPath("$[0].lon").value("10.0000000"))
        .andExpect(jsonPath("$[0].display_name").value("Springfield, Northshire, Freedonia"))
        .andExpect(jsonPath("$[0].licence").value(startsWith("Data © OpenStreetMap")))
        .andExpect(jsonPath("$[0].boundingbox", hasSize(4)))
        .andExpect(jsonPath("$[0].place_id").isNumber())
        .andExpect(jsonPath("$[0].address").doesNotExist());
  }

  @Test
  void searchJsonv2WithDetails() throws Exception {
    mvc.perform(
            get("/nominatim/search")
                .param("q", "Moe's Tavern")
                .param("format", "jsonv2")
                .param("addressdetails", "1")
                .param("extratags", "1")
                .param("namedetails", "1"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].category").value("amenity"))
        .andExpect(jsonPath("$[0].type").value("bar"))
        .andExpect(jsonPath("$[0].address.road").value("Main Street"))
        .andExpect(jsonPath("$[0].address.house_number").value("12"))
        .andExpect(jsonPath("$[0].address.country_code").value("fd"))
        .andExpect(jsonPath("$[0].extratags.opening_hours").value("Mo-Su 10:00-02:00"))
        .andExpect(jsonPath("$[0].namedetails.name").value("Moe's Tavern"))
        .andExpect(
            jsonPath("$[0].display_name")
                .value(
                    "Moe's Tavern, 12, Main Street, Old Town, Springfield, Northshire, Freedonia"));
  }

  @Test
  void searchGeojsonWithPolygon() throws Exception {
    mvc.perform(
            get("/nominatim/search")
                .param("q", "Springfield Elementary")
                .param("format", "geojson")
                .param("polygon_geojson", "1"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.type").value("FeatureCollection"))
        .andExpect(jsonPath("$.licence").exists())
        .andExpect(jsonPath("$.features[0].properties.category").value("amenity"))
        .andExpect(jsonPath("$.features[0].properties.osm_type").value("way"))
        .andExpect(jsonPath("$.features[0].bbox", hasSize(4)))
        .andExpect(jsonPath("$.features[0].geometry.type").value("Polygon"));
  }

  @Test
  void searchGeocodejson() throws Exception {
    mvc.perform(
            get("/nominatim/search")
                .param("q", "742 Evergreen Terrace")
                .param("format", "geocodejson"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.geocoding.version").value("0.1.0"))
        .andExpect(jsonPath("$.geocoding.query").value("742 Evergreen Terrace"))
        .andExpect(jsonPath("$.features[0].properties.geocoding.type").value("house"))
        .andExpect(jsonPath("$.features[0].properties.geocoding.osm_type").value("N"))
        .andExpect(jsonPath("$.features[0].properties.geocoding.housenumber").value("742"))
        .andExpect(jsonPath("$.features[0].properties.geocoding.street").value("Evergreen Terrace"))
        .andExpect(jsonPath("$.features[0].properties.geocoding.city").value("Springfield"))
        .andExpect(jsonPath("$.features[0].geometry.type").value("Point"));
  }

  @Test
  void acceptLanguagePicksTheName() throws Exception {
    mvc.perform(
            get("/nominatim/search")
                .param("q", "Springfield")
                .header("Accept-Language", "de-DE,de;q=0.9"))
        .andExpect(jsonPath("$[0].name").value("Springfeld"))
        .andExpect(jsonPath("$[0].display_name").value("Springfeld, Northshire, Freedonia"));
  }

  @Test
  void structuredSearch() throws Exception {
    mvc.perform(
            get("/nominatim/search").param("street", "Main Street").param("city", "Springfield"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].name").value("Main Street"));
  }

  @Test
  void badRequestsGetNominatimErrors() throws Exception {
    mvc.perform(get("/nominatim/search").param("q", "x").param("city", "y"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error.code").value(400));
    mvc.perform(get("/nominatim/search").param("q", "x").param("format", "xml"))
        .andExpect(status().isBadRequest());
    mvc.perform(get("/nominatim/search")).andExpect(status().isBadRequest());
    mvc.perform(get("/nominatim/search").param("q", "x").param("viewbox", "1,2,3"))
        .andExpect(status().isBadRequest());
    mvc.perform(get("/nominatim/reverse").param("lat", "abc").param("lon", "1"))
        .andExpect(status().isBadRequest());
    mvc.perform(get("/nominatim/lookup").param("osm_ids", "X12"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void reverse() throws Exception {
    mvc.perform(get("/nominatim/reverse").param("lat", "50.0003").param("lon", "10.001"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.name").value("Moe's Tavern"))
        .andExpect(jsonPath("$.address.city").value("Springfield"));
    mvc.perform(
            get("/nominatim/reverse")
                .param("lat", "50.0003")
                .param("lon", "10.001")
                .param("zoom", "10")
                .param("format", "geojson"))
        .andExpect(jsonPath("$.features[0].properties.name").value("Springfield"));
    mvc.perform(get("/nominatim/reverse").param("lat", "0").param("lon", "0"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.error").value("Unable to geocode"));
  }

  @Test
  void lookupKeepsTheRequestedOrder() throws Exception {
    mvc.perform(get("/nominatim/lookup").param("osm_ids", "W104,R1003,N424242"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$", hasSize(2)))
        .andExpect(jsonPath("$[0].name").value("Main Street"))
        .andExpect(jsonPath("$[1].name").value("Springfield"));
  }

  @Test
  void statusEndpoint() throws Exception {
    mvc.perform(get("/nominatim/status"))
        .andExpect(status().isOk())
        .andExpect(content().string("OK"));
    mvc.perform(get("/nominatim/status").param("format", "json"))
        .andExpect(jsonPath("$.status").value(0))
        .andExpect(jsonPath("$.message").value("OK"))
        .andExpect(jsonPath("$.data_updated").value("2026-12-01T00:00:00Z"));
  }
}
