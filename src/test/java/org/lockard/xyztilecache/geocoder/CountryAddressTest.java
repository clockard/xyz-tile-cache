package org.lockard.xyztilecache.geocoder;

import static org.assertj.core.api.Assertions.assertThat;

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
}
