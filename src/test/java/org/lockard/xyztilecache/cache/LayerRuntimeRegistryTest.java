package org.lockard.xyztilecache.cache;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.LayerChangedEvent;
import org.lockard.xyztilecache.model.LayerRuntimeState;

class LayerRuntimeRegistryTest {

  @Test
  void subSourceStateLivesAsLongAsItsLayer() {
    LayerRuntimeRegistry registry = new LayerRuntimeRegistry();
    var sub = registry.state("base/sources/tiles");
    sub.incrementTilesServed();

    registry.onLayerChanged(new LayerChangedEvent("other", LayerChangedEvent.Kind.REMOVED));
    registry.onLayerChanged(new LayerChangedEvent("base", LayerChangedEvent.Kind.UPDATED_SOURCE));
    assertThat(registry.state("base/sources/tiles")).isSameAs(sub);

    registry.onLayerChanged(new LayerChangedEvent("base", LayerChangedEvent.Kind.REMOVED));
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

    registry.onLayerChanged(new LayerChangedEvent("base", LayerChangedEvent.Kind.UPDATED_METADATA));
    assertThat(layer.requestStrategy()).isEqualTo(Layer.RequestStrategy.BLOCK);

    registry.onLayerChanged(new LayerChangedEvent("base", LayerChangedEvent.Kind.UPDATED_SOURCE));
    assertThat(layer.requestStrategy()).isEqualTo(Layer.RequestStrategy.PROCEED);
    assertThat(sub.requestStrategy()).isEqualTo(Layer.RequestStrategy.PROCEED);
    assertThat(other.requestStrategy()).isEqualTo(Layer.RequestStrategy.BLOCK);
    assertThat(layer.getTilesServed()).isEqualTo(1);
  }
}
