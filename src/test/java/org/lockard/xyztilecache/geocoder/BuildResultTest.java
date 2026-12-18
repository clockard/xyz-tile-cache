package org.lockard.xyztilecache.geocoder;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;

class BuildResultTest {

  /** A street's point is its middle; the area must also cover its ends, or reverse misses it. */
  @Test
  void extentCoversWholeGeometriesNotJustTheirPoints() {
    BuildResult.Tally tally = new BuildResult.Tally();
    tally.add(
        new GeoPlace(
            "W10",
            "highway",
            "residential",
            "Probe Street",
            Map.of(),
            Map.of(),
            "road",
            Map.of(),
            40.0,
            -100.0,
            new double[] {40.0, 40.0, -100.01, -99.99},
            26,
            0.1,
            null,
            null,
            null));
    assertThat(tally.result().extent()).containsExactly(-100.01, 40.0, -99.99, 40.0);
  }
}
