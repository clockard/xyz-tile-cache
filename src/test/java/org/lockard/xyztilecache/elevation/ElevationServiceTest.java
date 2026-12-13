package org.lockard.xyztilecache.elevation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.data.Offset.offset;

import java.util.List;
import org.junit.jupiter.api.Test;

class ElevationServiceTest {

  @Test
  void samplePathSpacesPointsByDistance() {
    List<LatLng> path = List.of(new LatLng(0, 0), new LatLng(0, 1), new LatLng(0, 3));
    List<LatLng> s = ElevationService.samplePath(path, 4);
    assertThat(s).hasSize(4);
    assertThat(s.get(0).lng()).isCloseTo(0, offset(1e-9));
    assertThat(s.get(1).lng()).isCloseTo(1, offset(1e-6));
    assertThat(s.get(2).lng()).isCloseTo(2, offset(1e-6));
    assertThat(s.get(3).lng()).isCloseTo(3, offset(1e-9));
  }

  @Test
  void samplePathOfOnePointRepeatsIt() {
    assertThat(ElevationService.samplePath(List.of(new LatLng(1, 2)), 3))
        .containsExactly(new LatLng(1, 2), new LatLng(1, 2), new LatLng(1, 2));
  }

  @Test
  void samplePathWithRepeatedPoints() {
    List<LatLng> s = ElevationService.samplePath(List.of(new LatLng(5, 5), new LatLng(5, 5)), 2);
    assertThat(s).containsExactly(new LatLng(5, 5), new LatLng(5, 5));
  }

  @Test
  void haversineOneDegreeAtEquator() {
    assertThat(ElevationService.haversine(new LatLng(0, 0), new LatLng(0, 1)))
        .isCloseTo(111_195, offset(5.0));
  }

  @Test
  void catmullRomReproducesLines() {
    double[] p = {1, 2, 3, 4};
    assertThat(DemSampler.catmullRom(p, 0.25)).isCloseTo(2.25, offset(1e-12));
    assertThat(DemSampler.catmullRom(p, 0)).isEqualTo(2.0);
  }

  @Test
  void interpolationParse() {
    assertThat(Interpolation.parse(null)).isEqualTo(Interpolation.BILINEAR);
    assertThat(Interpolation.parse("CUBIC")).isEqualTo(Interpolation.CUBIC);
    assertThat(Interpolation.parse("nearest")).isEqualTo(Interpolation.NEAREST);
  }
}
