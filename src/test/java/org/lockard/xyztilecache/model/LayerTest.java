package org.lockard.xyztilecache.model;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.lockard.xyztilecache.TestLayers;

class LayerTest {

  // ── Layer data model tests ────────────────────────────────────────────────

  @Test
  void doesUrlHaveTime_trueWhenUrlTemplateContainsTimePlaceholder() {
    Layer layer =
        TestLayers.xyzLayer(
            "t",
            "t",
            "https://example.com/{time}/{z}/{x}/{y}.png",
            null,
            22,
            0,
            0,
            java.util.List.of(),
            java.util.List.of(),
            java.util.Map.of(),
            null);
    assertThat(layer.doesUrlHaveTime()).isTrue();
  }

  @Test
  void doesUrlHaveTime_trueWhenWmtsTimeEnabled() {
    Layer layer =
        TestLayers.wmtsKvpLayer(
            "t",
            "t",
            "https://example.com/wmts",
            null,
            22,
            0,
            0,
            java.util.List.of(),
            java.util.List.of(),
            java.util.Map.of(),
            "L",
            "EPSG:3857",
            "default",
            "image/png",
            true,
            null);
    assertThat(layer.doesUrlHaveTime()).isTrue();
  }

  @Test
  void doesUrlHaveTime_falseWhenNoTimePlaceholderAndWmtsTimeDisabled() {
    Layer layer =
        TestLayers.xyzLayer(
            "t",
            "t",
            "https://example.com/{z}/{x}/{y}.png",
            null,
            22,
            0,
            0,
            java.util.List.of(),
            java.util.List.of(),
            java.util.Map.of(),
            null);
    assertThat(layer.doesUrlHaveTime()).isFalse();
  }
}
