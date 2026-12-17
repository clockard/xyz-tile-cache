package org.lockard.xyztilecache.geocoder;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Countries for vector-tile gazetteers come from the bundled outlines, not the nearest label. */
class CountryAddressTest {

  static final CountryBoundaries BOUNDARIES = new CountryBoundaries();

  static AddressResolver resolver() {
    AddressResolver r = new AddressResolver();
    for (CountryBoundaries.Country c : BOUNDARIES.countries()) {
      r.addArea(new AddressResolver.Area(c.name(), "country", 4, c.geometry(), c.iso()));
    }
    return r;
  }

  @Test
  void outlinesNameTheCountry() {
    assertThat(BOUNDARIES.countries()).hasSizeGreaterThan(200);
    AddressResolver r = resolver();
    // Border cities a nearest-label guess got wrong.
    assertThat(r.countryAt(48.5734, 7.7521)).isEqualTo("fr"); // Strasbourg
    assertThat(r.countryAt(55.7558, 37.6173)).isEqualTo("ru"); // Moscow
    assertThat(r.countryAt(42.3149, -83.0364)).isEqualTo("ca"); // Windsor, Ontario
    assertThat(r.countryAt(42.3314, -83.0458)).isEqualTo("us"); // Detroit
    assertThat(r.countryAt(0, -30)).isNull(); // mid-Atlantic
  }

  @Test
  void coastalPlacesTakeTheNearbyCountry() {
    AddressResolver r = resolver();
    // Lagos lies on the coast, partly outside the simplified outline.
    Map<String, String> lagos = r.resolve(6.4541, 3.3947, 16, "city", "Lagos", Map.of(), null);
    assertThat(lagos).containsEntry("country_code", "ng");
    // Far out at sea: nothing.
    assertThat(r.resolve(0, -30, 30, "natural", "Buoy", Map.of(), null))
        .doesNotContainKey("country");
  }

  @Test
  void regionLabelsOnlyNameRegionsOfTheSameCountry() {
    AddressResolver r = resolver();
    // Alsace's label point, inside France; Baden-Württemberg's, inside Germany.
    r.addPlace(new AddressResolver.PlacePoint("Alsace", "state", 8, 48.3, 7.45, 400_000, "fr"));
    r.addPlace(
        new AddressResolver.PlacePoint("Baden-Württemberg", "state", 8, 48.55, 7.9, 400_000, "de"));
    // Strasbourg is closer to the German label, but is in France.
    assertThat(r.resolve(48.5734, 7.7521, 16, "city", "Strasbourg", Map.of(), null))
        .containsEntry("state", "Alsace")
        .containsEntry("country_code", "fr");
    // Kehl, across the river.
    assertThat(r.resolve(48.5734, 7.8155, 16, "town", "Kehl", Map.of(), null))
        .containsEntry("state", "Baden-Württemberg");
  }

  static Geometry.Polygons square(double w, double s, double e, double n) {
    return new Geometry.Polygons(
        List.of(List.<double[][]>of(new double[][] {{w, s}, {e, s}, {e, n}, {w, n}, {w, s}})));
  }

  @Test
  void aStateCodeOverridesACoarseCountryOutline() {
    AddressResolver r = new AddressResolver();
    // The coarse outline of country A reaches over the border; the state polygon is exact.
    r.addArea(new AddressResolver.Area("Aland", "country", 4, square(0, 0, 2, 2), "aa"));
    r.addArea(new AddressResolver.Area("Beland", "country", 4, square(2, 0, 4, 2), "bb"));
    r.addArea(new AddressResolver.Area("West Bee", "state", 8, square(1.9, 0, 3, 2), "bb"));
    assertThat(r.resolve(1.0, 1.95, 30, "amenity", "Cafe", Map.of(), null))
        .containsEntry("state", "West Bee")
        .containsEntry("country", "Beland")
        .containsEntry("country_code", "bb");
    // Away from the border the outline answers.
    assertThat(r.resolve(1.0, 1.0, 30, "amenity", "Cafe", Map.of(), null))
        .containsEntry("country", "Aland")
        .containsEntry("country_code", "aa");
    assertThat(OsmTags.countryCode(Map.of("ISO3166-2", "CH-SG"))).isEqualTo("ch");
    assertThat(OsmTags.countryCode(Map.of("ISO3166-2", "XX"))).isNull();
  }
}
