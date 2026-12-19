package org.lockard.xyztilecache.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class TileLayerIdTest {

  @Test
  void parseReadsBackToString() {
    TileLayerId sub = TileLayerId.of("chart", "dem");
    assertThat(sub.toString()).isEqualTo("chart/sources/dem");
    assertThat(TileLayerId.parse("chart/sources/dem")).isEqualTo(sub);
    assertThat(TileLayerId.parse("chart")).isEqualTo(TileLayerId.of("chart"));
    assertThat(TileLayerId.of("chart").toString()).isEqualTo("chart");
  }

  @Test
  void anUnsafeSubSourceIsNotOne() {
    assertThat(TileLayerId.parse("chart/sources/../x").isSubSource()).isFalse();
    assertThat(TileLayerId.parse("/sources/x").isSubSource()).isFalse();
    assertThatThrownBy(() -> TileLayerId.of("chart", "../x"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void belongsToItsOwnerOnly() {
    assertThat(TileLayerId.of("chart", "dem").belongsTo("chart")).isTrue();
    assertThat(TileLayerId.of("chart").belongsTo("chart")).isTrue();
    assertThat(TileLayerId.of("chart2").belongsTo("chart")).isFalse();
    assertThat(TileLayerId.of("chart", "dem").belongsTo("chart/sources/dem")).isFalse();
  }

  @Test
  void dirIsUnderTheOwner() {
    Path base = Path.of("/data");
    assertThat(TileLayerId.of("roads").dirIn(base)).isEqualTo(Path.of("/data/roads"));
    assertThat(TileLayerId.of("chart", "dem").dirIn(base))
        .isEqualTo(Path.of("/data/chart/sources/dem"));
  }
}
