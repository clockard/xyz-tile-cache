package org.lockard.xyztilecache.geocoder;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The Springfield gazetteer: classification, addresses, search ranking and reverse lookups. */
class GeocoderIndexTest {

  @TempDir static Path dir;
  static GeocoderIndex index;

  @BeforeAll
  static void build() throws Exception {
    index = GeocoderIndex.open(GeocoderTestData.buildIndex(dir));
  }

  @AfterAll
  static void close() {
    index.close();
  }

  static List<GeoPlace> search(String q) throws Exception {
    return index.search(q, GeocoderIndex.Filters.none(), 10).stream()
        .map(GeocoderIndex.Hit::place)
        .toList();
  }

  static GeoPlace reverse(double lat, double lon, int zoom) throws Exception {
    return index
        .reverse(lat, lon, GeocoderService.maxRankForZoom(zoom), GeocoderIndex.Filters.none())
        .map(GeocoderIndex.Hit::place)
        .orElse(null);
  }

  @Test
  void cityIsOneResultAtItsLabelNodeWithTheNodesNames() throws Exception {
    List<GeoPlace> results = search("Springfield");
    GeoPlace city = results.getFirst();
    assertThat(city.key()).isEqualTo("R1003"); // the boundary, linked with place node 13
    assertThat(city.cls()).isEqualTo("boundary");
    assertThat(city.placeRank()).isEqualTo(16);
    assertThat(city.addressType()).isEqualTo("city");
    assertThat(city.lat()).isEqualTo(50.0);
    assertThat(city.lon()).isEqualTo(10.0);
    assertThat(city.names()).containsEntry("name:de", "Springfeld");
    assertThat(results).extracting(GeoPlace::key).doesNotContain("N13");
    assertThat(city.address())
        .containsExactly(
            Map.entry("city", "Springfield"),
            Map.entry("state", "Northshire"),
            Map.entry("country", "Freedonia"),
            Map.entry("country_code", "fd"));
    assertThat(search("Springfeld").getFirst().key()).isEqualTo("R1003");
  }

  @Test
  void poiAddressCombinesItsTagsWithTheAreasAroundIt() throws Exception {
    GeoPlace moes = search("Moe's Tavern").getFirst();
    assertThat(moes.cls()).isEqualTo("amenity");
    assertThat(moes.type()).isEqualTo("bar");
    assertThat(moes.layer()).isEqualTo("poi");
    assertThat(moes.address())
        .containsExactly(
            Map.entry("amenity", "Moe's Tavern"),
            Map.entry("house_number", "12"),
            Map.entry("road", "Main Street"),
            Map.entry("suburb", "Old Town"),
            Map.entry("city", "Springfield"),
            Map.entry("state", "Northshire"),
            Map.entry("country", "Freedonia"),
            Map.entry("country_code", "fd"));
    assertThat(moes.extratags()).containsEntry("opening_hours", "Mo-Su 10:00-02:00");
    assertThat(moes.countryCode()).isEqualTo("fd");
  }

  @Test
  void addressesAreSearchableByNumberAndStreet() throws Exception {
    GeoPlace house = search("742 Evergreen Terrace").getFirst();
    assertThat(house.name()).isNull();
    assertThat(house.cls()).isEqualTo("place");
    assertThat(house.type()).isEqualTo("house");
    assertThat(house.address())
        .containsEntry("house_number", "742")
        .containsEntry("road", "Evergreen Terrace")
        .containsEntry("postcode", "12345")
        .containsEntry("city", "Springfield");
  }

  @Test
  void houseWithoutStreetTagTakesTheNearestStreet() throws Exception {
    GeoPlace five =
        search("5 Main Street").stream()
            .filter(p -> "place".equals(p.cls()))
            .findFirst()
            .orElseThrow();
    assertThat(five.address())
        .containsEntry("house_number", "5")
        .containsEntry("road", "Main Street");
  }

  @Test
  void accentsAndPrefixesMatch() throws Exception {
    assertThat(search("zurichstrasse").getFirst().name()).isEqualTo("Zürichstraße");
    assertThat(search("Shelby").getFirst().name()).isEqualTo("Shelbyville");
    assertThat(search("Mount Splash").getFirst().name()).isEqualTo("Mount Splashmore");
  }

  @Test
  void addressContextNarrowsTheSearch() throws Exception {
    assertThat(search("Main Street, Springfield"))
        .extracting(GeoPlace::name)
        .first()
        .isEqualTo("Main Street");
    assertThat(search("Main Street, Shelbyville")).isEmpty();
  }

  @Test
  void villageOutsideTheCityHasNoCity() throws Exception {
    GeoPlace village = search("Shelbyville").getFirst();
    assertThat(village.type()).isEqualTo("village");
    assertThat(village.address())
        .containsExactly(
            Map.entry("village", "Shelbyville"),
            Map.entry("state", "Northshire"),
            Map.entry("country", "Freedonia"),
            Map.entry("country_code", "fd"));
  }

  @Test
  void filtersByLayerViewboxAndRank() throws Exception {
    GeocoderIndex.Filters poiOnly =
        new GeocoderIndex.Filters(Set.of("poi"), null, null, null, null, null, null, false);
    // POIs only: the school by name first, then the bar by its address.
    assertThat(index.search("Springfield", poiOnly, 10))
        .extracting(h -> h.place().name())
        .containsExactly("Springfield Elementary", "Moe's Tavern");
    GeocoderIndex.Filters aroundShelbyville =
        new GeocoderIndex.Filters(
            null, null, null, null, null, null, new double[] {10.1, 50.05, 10.15, 50.15}, true);
    assertThat(index.search("Shelbyville", aroundShelbyville, 10))
        .extracting(h -> h.place().name())
        .containsExactlyInAnyOrder("Shelbyville", "Shelbyville Road");
    assertThat(index.search("Springfield", aroundShelbyville, 10)).isEmpty();
  }

  @Test
  void reverseFindsTheNearestStreetOrPoi() throws Exception {
    assertThat(reverse(50.0001, 10.0002, 18).name()).isEqualTo("Main Street");
    assertThat(reverse(50.0003, 10.001, 18).name()).isEqualTo("Moe's Tavern");
    assertThat(reverse(49.996, 10.002, 18).name()).isEqualTo("Springfield Elementary");
  }

  @Test
  void reverseZoomPicksTheDetailLevel() throws Exception {
    assertThat(reverse(50.0001, 10.0002, 10).name()).isEqualTo("Springfield");
    assertThat(reverse(50.0001, 10.0002, 5).name()).isEqualTo("Northshire");
    assertThat(reverse(50.0001, 10.0002, 3).name()).isEqualTo("Freedonia");
    assertThat(reverse(50.1005, 10.1205, 13).name()).isEqualTo("Shelbyville");
    // Far from anything finer: the state.
    assertThat(reverse(49.86, 9.86, 18).name()).isEqualTo("Northshire");
  }

  @Test
  void lookupByOsmId() throws Exception {
    assertThat(index.lookup(List.of("R1003", "W104", "N999")))
        .extracting(GeoPlace::name)
        .containsExactlyInAnyOrder("Springfield", "Main Street");
    Optional<GeoPlace> street = index.lookup(List.of("W104")).stream().findFirst();
    assertThat(street.orElseThrow().geometry()).isInstanceOf(Geometry.Lines.class);
  }
}
