package org.lockard.xyztilecache.cache;

import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.lockard.xyztilecache.model.LayerChangedEvent;
import org.lockard.xyztilecache.model.Tile;
import org.lockard.xyztilecache.store.LayerStore;
import org.lockard.xyztilecache.store.TileInventoryStore;
import org.lockard.xyztilecache.tools.FileOps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

@Component
@DependsOn("layerStore")
public class TileWriter {
  private static final Logger LOGGER = LoggerFactory.getLogger(TileWriter.class);

  private final TileStorage storage;
  private final LayerStore layerStore;
  private final TileInventoryStore inventory;
  private final TileLayerResolver resolver;

  public TileWriter(
      final TileStorage storage,
      final LayerStore layerStore,
      final TileInventoryStore inventory,
      final TileLayerResolver resolver) {
    this.storage = storage;
    this.layerStore = layerStore;
    this.inventory = inventory;
    this.resolver = resolver;
  }

  /**
   * Creates each configured layer's tile directory. This used to also walk every file to count it;
   * the totals now come from {@link TileInventoryStore}, which is maintained as tiles are written
   * and persisted across restarts, so startup no longer costs a pass over the whole cache.
   */
  @PostConstruct
  void createLayerDirectories() {
    layerStore
        .getLayers()
        .values()
        .forEach(
            layer -> {
              Path tileDir = storage.layerDir(layer.effectiveId());
              try {
                Files.createDirectories(tileDir);
              } catch (IOException e) {
                LOGGER.error("Failed to create tile directory for {}.", layer.effectiveId(), e);
              }
            });
  }

  @Async
  void storeTile(final Tile tile, final byte[] data) {
    var layer = resolver.resolve(tile.layerId()).orElse(null);
    if (layer == null) {
      LOGGER.debug("Layer {} no longer configured; not persisting tile {}.", tile.layerId(), tile);
      return;
    }
    if (storage.write(tile.layerId(), toPath(tile), data)) {
      LOGGER.debug("Wrote tile {}.", tile);
    }
  }

  /**
   * Removes the on-disk tile directory for a layer that has been removed from the config or whose
   * source has changed (which makes previously-cached tiles stale).
   */
  @EventListener
  void onLayerChanged(LayerChangedEvent event) {
    if (event.kind() != LayerChangedEvent.Kind.REMOVED
        && event.kind() != LayerChangedEvent.Kind.UPDATED_SOURCE) {
      return;
    }
    FileOps.deleteTreeQuietly(storage.layerDir(event.layerName()));
    if (event.kind() == LayerChangedEvent.Kind.UPDATED_SOURCE) {
      inventory.recordReset(event.layerName());
    } else {
      inventory.recordRemoved(event.layerName());
    }
  }

  protected Path toPath(final Tile tile) {
    var layer = resolver.resolve(tile.layerId()).orElse(null);
    String ext = layer != null ? layer.tileFileExtension() : "png";
    return storage.tileFile(tile.layerId(), tile.z(), tile.x(), tile.y(), ext);
  }
}
