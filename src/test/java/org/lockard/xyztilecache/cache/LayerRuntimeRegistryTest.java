package org.lockard.xyztilecache.cache;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.lockard.xyztilecache.model.LayerChangedEvent;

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
}
