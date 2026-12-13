package org.lockard.xyztilecache.elevation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class PolylineTest {

  // Google's reference example.
  private static final String ENCODED = "_p~iF~ps|U_ulLnnqC_mqNvxq`@";
  private static final List<LatLng> POINTS =
      List.of(new LatLng(38.5, -120.2), new LatLng(40.7, -120.95), new LatLng(43.252, -126.453));

  @Test
  void decodesReferenceExample() {
    assertThat(Polyline.decode(ENCODED)).isEqualTo(POINTS);
  }

  @Test
  void encodesReferenceExample() {
    assertThat(Polyline.encode(POINTS)).isEqualTo(ENCODED);
  }

  @Test
  void rejectsBadInput() {
    assertThatThrownBy(() -> Polyline.decode("_p~iF~ps|U_"))
        .isInstanceOf(ElevationRequestException.class);
    assertThatThrownBy(() -> Polyline.decode("  ")).isInstanceOf(ElevationRequestException.class);
    assertThatThrownBy(() -> Polyline.decode("~~~~~~~~~~"))
        .isInstanceOf(ElevationRequestException.class);
  }
}
