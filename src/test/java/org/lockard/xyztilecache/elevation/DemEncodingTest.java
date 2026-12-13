package org.lockard.xyztilecache.elevation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.data.Offset.offset;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DemEncodingTest {

  @ParameterizedTest
  @ValueSource(doubles = {-10994.0, -400.0, 0.0, 0.5, 1234.567, 8848.86})
  void terrariumRoundTripsWithinAStep(double h) {
    float back = DemEncoding.TERRARIUM.decode(DemEncoding.TERRARIUM.encode(h));
    assertThat((double) back).isCloseTo(h, offset(1.0 / 256 + 1e-3));
  }

  @ParameterizedTest
  @ValueSource(doubles = {-400.0, 0.0, 1234.5, 8848.86})
  void mapboxRoundTripsWithinAStep(double h) {
    float back = DemEncoding.MAPBOX.decode(DemEncoding.MAPBOX.encode(h));
    assertThat((double) back).isCloseTo(h, offset(0.05 + 1e-3));
  }

  @Test
  void knownPixels() {
    // Terrarium sea level: v = 32768 -> R=128 G=0 B=0.
    assertThat(DemEncoding.TERRARIUM.decode(0xff800000)).isEqualTo(0f);
    // Mapbox sea level: (0 + 10000) * 10 = 100000 = 0x0186A0.
    assertThat(DemEncoding.MAPBOX.decode(0xff0186a0)).isEqualTo(0f);
  }

  @Test
  void blackAndTransparentAreNoData() {
    assertThat(DemEncoding.TERRARIUM.decode(0xff000000)).isNaN();
    assertThat(DemEncoding.MAPBOX.decode(0x00123456)).isNaN();
    assertThat(DemEncoding.TERRARIUM.encode(Double.NaN)).isEqualTo(0xff000000);
  }

  @Test
  void parseIsLenient() {
    assertThat(DemEncoding.parse(" Terrarium ")).contains(DemEncoding.TERRARIUM);
    assertThat(DemEncoding.parse("mapbox")).contains(DemEncoding.MAPBOX);
    assertThat(DemEncoding.parse("bogus")).isEmpty();
    assertThat(DemEncoding.parse(null)).isEmpty();
    assertThat(DemEncoding.isValid(null)).isTrue();
    assertThat(DemEncoding.isValid("bogus")).isFalse();
    assertThat(DemEncoding.TERRARIUM.id()).isEqualTo("terrarium");
  }
}
