package org.lockard.xyztilecache.cache;

import java.util.Optional;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.StyleLayer;
import org.lockard.xyztilecache.model.TileLayerId;
import org.lockard.xyztilecache.store.LayerStore;
import org.lockard.xyztilecache.style.StyleFiles;
import org.springframework.stereotype.Component;

/**
 * Resolves the {@link TileLayerId} carried by a {@link org.lockard.xyztilecache.model.Tile}. Plain
 * ids are configured layers. A STYLE layer's sub-sources resolve to an XYZ layer built from the
 * layer's style manifest, so the normal cache pipeline (memory cache, online/offline loaders, disk
 * writer) fetches and stores their tiles under {@code
 * {baseTileDirectory}/{layerId}/sources/{dir}/}.
 */
@Component
public class TileLayerResolver {

  private final LayerStore layerStore;
  private final StyleFiles styleFiles;

  public TileLayerResolver(LayerStore layerStore, StyleFiles styleFiles) {
    this.layerStore = layerStore;
    this.styleFiles = styleFiles;
  }

  public Optional<Layer> resolve(TileLayerId tileLayerId) {
    Layer owner = layerStore.getLayers().get(tileLayerId.owner());
    if (!tileLayerId.isSubSource()) {
      return Optional.ofNullable(owner);
    }
    if (!(owner instanceof StyleLayer parent)) {
      return Optional.empty();
    }
    return styleFiles
        .manifest(parent.effectiveId())
        .flatMap(m -> m.sourceByDir(tileLayerId.sub()))
        .map(source -> source.toTileLayer(parent));
  }
}
