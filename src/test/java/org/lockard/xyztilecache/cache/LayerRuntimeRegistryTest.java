package org.lockard.xyztilecache.cache;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.lockard.xyztilecache.TestLayers;

class LayerRuntimeRegistryTest {

  @Test
  void subSourceStateLivesAsLongAsItsLayer() {
    LayerRuntimeRegistry registry = new LayerRuntimeRegistry();
    var sub = registry.state("base/sources/tiles");
    sub.incrementTilesServed();

    registry.onLayerChanged(TestLayers.removed("other"));
    registry.onLayerChanged(TestLayers.sourceChanged("base"));
    assertThat(registry.state("base/sources/tiles")).isSameAs(sub);

    registry.onLayerChanged(TestLayers.removed("base"));
    assertThat(registry.state("base/sources/tiles")).isNotSameAs(sub);
  }

  @Test
  void aChangedSourceClosesTheBreakerAndKeepsTheCounters() {
    LayerRuntimeRegistry registry = new LayerRuntimeRegistry();
    var layer = registry.state("base");
    var sub = registry.state("base/sources/tiles");
    var other = registry.state("other");
    for (var state : new LayerRuntimeState[] {layer, sub, other}) {
      state.incrementTilesServed();
      state.sourceThrottled(Duration.ofMinutes(5));
    }

    registry.onLayerChanged(TestLayers.metadataChanged("base"));
    assertThat(layer.requestStrategy()).isEqualTo(RequestStrategy.BLOCK);

    registry.onLayerChanged(TestLayers.sourceChanged("base"));
    assertThat(layer.requestStrategy()).isEqualTo(RequestStrategy.PROCEED);
    assertThat(sub.requestStrategy()).isEqualTo(RequestStrategy.PROCEED);
    assertThat(other.requestStrategy()).isEqualTo(RequestStrategy.BLOCK);
    assertThat(layer.getTilesServed()).isEqualTo(1);
  }
}
