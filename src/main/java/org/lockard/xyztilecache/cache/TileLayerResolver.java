package org.lockard.xyztilecache.cache;

import java.util.Optional;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.model.StyleSource;
import org.lockard.xyztilecache.service.StyleFiles;
import org.lockard.xyztilecache.store.LayerStore;
import org.springframework.stereotype.Component;

/**
 * Resolves the layer id carried by a {@link org.lockard.xyztilecache.model.Tile}. Plain ids are
 * configured layers. A STYLE layer's sub-sources use composite ids {@code {layerId}/sources/{dir}}:
 * they resolve to an XYZ layer built from the layer's style manifest, so the normal cache pipeline
 * (memory cache, online/offline loaders, disk writer) fetches and stores their tiles under {@code
 * {baseTileDirectory}/{layerId}/sources/{dir}/}.
 */
@Component
public class TileLayerResolver {

  private final LayerStore layerStore;
  private final StyleFiles styleFiles;

  /** {@code styleFiles} may be null (unit tests): sub-source ids then resolve to nothing. */
  public TileLayerResolver(LayerStore layerStore, StyleFiles styleFiles) {
    this.layerStore = layerStore;
    this.styleFiles = styleFiles;
  }

  public Optional<Layer> resolve(String tileLayerId) {
    Optional<String[]> composite = StyleSource.parseCompositeId(tileLayerId);
    if (composite.isEmpty()) {
      return Optional.ofNullable(layerStore.getLayers().get(tileLayerId));
    }
    if (styleFiles == null) return Optional.empty();
    String parentId = composite.get()[0];
    String dir = composite.get()[1];
    if (!(layerStore.getLayers().get(parentId) instanceof StyleLayer parent)) {
      return Optional.empty();
    }
    return styleFiles
        .manifest(parentId)
        .flatMap(m -> m.sourceByDir(dir))
        .map(source -> source.toTileLayer(parent));
  }

  /** The configured layer that owns a tile-layer id: the STYLE layer for a sub-source. */
  public String ownerId(String tileLayerId) {
    return StyleSource.parseCompositeId(tileLayerId).map(p -> p[0]).orElse(tileLayerId);
  }
}
