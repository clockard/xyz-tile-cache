package org.lockard.xyztilecache.elevation;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class TerrainServiceTest {

  @Test
  void curvatureLimitLoosensWithZoom() {
    // Cesium's level-0 error is ~154 km: edges up to ~25 degrees, 17 of the 256 cells.
    assertThat(TerrainService.geometricError(0)).isBetween(154_000.0, 154_200.0);
    assertThat(TerrainService.maxCurvatureSpan(0)).isEqualTo(17);
    assertThat(TerrainService.maxCurvatureSpan(1)).isEqualTo(25);
    assertThat(TerrainService.maxCurvatureSpan(7)).isLessThan(256);
    // From zoom 8 a whole tile is small enough for its curvature to fit the error.
    assertThat(TerrainService.maxCurvatureSpan(8)).isGreaterThanOrEqualTo(256);
    assertThat(TerrainService.geometricError(1)).isEqualTo(TerrainService.LEVEL_ZERO_ERROR / 2);
  }
}
