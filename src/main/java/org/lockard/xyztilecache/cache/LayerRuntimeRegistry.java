package org.lockard.xyztilecache.cache;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.LayerChangedEvent;
import org.lockard.xyztilecache.model.TileLayerId;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Runtime state of each tile layer: its source's circuit breaker and its serve/fetch counters.
 * Keyed by {@link TileLayerId}, so a STYLE layer's sub-sources have their own; all of them go when
 * their layer is removed, and their breakers close when its source changes. State is not persisted.
 */
@Component
public class LayerRuntimeRegistry {

  private final Map<TileLayerId, LayerRuntimeState> states = new ConcurrentHashMap<>();

  /** Renderer breakers of non-STYLE layers, apart so a renderer outage never blocks raw tiles. */
  private final Map<String, LayerRuntimeState> renderStates = new ConcurrentHashMap<>();

  public LayerRuntimeState state(TileLayerId tileLayerId) {
    return states.computeIfAbsent(tileLayerId, k -> new LayerRuntimeState());
  }

  /** The breaker rendering {@code layer} feeds: a STYLE layer's own, else a separate one. */
  public LayerRuntimeState renderState(Layer layer) {
    if (layer.sourceType() == Layer.SourceType.STYLE) {
      return state(layer.tileLayerId());
    }
    return renderStates.computeIfAbsent(layer.effectiveId(), k -> new LayerRuntimeState());
  }

  /** A changed layer gets a fresh renderer breaker (its style or source may now work). */
  public void resetRenderState(String layerId) {
    renderStates.remove(layerId);
  }

  @EventListener
  void onLayerChanged(LayerChangedEvent event) {
    String id = event.layerId();
    if (event.removed()) {
      states.keySet().removeIf(k -> k.belongsTo(id));
    } else if (event.sourceChanged()) {
      // The block was earned by the old source; the new one is asked right away. Counters stay.
      states.forEach(
          (k, state) -> {
            if (k.belongsTo(id)) {
              state.resetBreaker();
            }
          });
    }
    renderStates.remove(id);
  }
}
