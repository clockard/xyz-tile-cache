package org.lockard.xyztilecache.handler;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.lockard.xyztilecache.TestLayers;
import org.lockard.xyztilecache.model.Layer;

/** Every spelling of "the layer's own style" becomes null before it reaches the services. */
class RequestedStyleTest {

  private final Layer style =
      TestLayers.styleLayer(
          "s",
          "S",
          "https://example.com/style.json",
          "png",
          256,
          1,
          null,
          14,
          0,
          0,
          List.of(),
          List.of(),
          List.of(),
          List.of(),
          Map.of("topo", "?view=topo"));
  private final Layer pmtiles = TestLayers.vectorPmtiles("p", "https://example.com/p.pmtiles");

  @Test
  void ownStyle_isNull() {
    for (String own : new String[] {null, "", " ", "default"}) {
      assertThat(TileService.requestedStyle(style, own)).isNull();
    }
    for (String own : new String[] {null, "", "vector"}) {
      assertThat(TileService.requestedStyle(pmtiles, own)).isNull();
    }
  }

  @Test
  void namedStyle_isKept() {
    assertThat(TileService.requestedStyle(style, "topo")).isEqualTo("topo");
    // Each kind's default name is only its own: elsewhere it is just an unknown style.
    assertThat(TileService.requestedStyle(style, "vector")).isEqualTo("vector");
    assertThat(TileService.requestedStyle(pmtiles, "default")).isEqualTo("default");
    assertThat(TileService.requestedStyle(pmtiles, "dark")).isEqualTo("dark");
  }
}
