package org.lockard.xyztilecache.cache;

import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.lockard.xyztilecache.model.LayerChangedEvent;
import org.lockard.xyztilecache.model.Tile;
import org.lockard.xyztilecache.model.TileFileLayer;
import org.lockard.xyztilecache.store.LayerStore;
import org.lockard.xyztilecache.store.TileInventoryStore;
import org.lockard.xyztilecache.tools.FileOps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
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

  /**
   * Stores a fetched tile, unless its layer was removed while the tile was being fetched (writing
   * it then would recreate the deleted directory).
   */
  @Async
  void storeTile(final Tile tile, final TileFileLayer layer, final byte[] data) {
    if (resolver.resolve(tile.layerId()).isEmpty()) {
      LOGGER.debug("Layer {} no longer configured; not persisting tile {}.", tile.layerId(), tile);
      return;
    }
    if (storage.write(tile.layerId(), toPath(tile, layer), data)) {
      LOGGER.debug("Wrote tile {}.", tile);
    }
  }

  /**
   * The one place that decides which of a layer's files a change removes:
   *
   * <ul>
   *   <li>layer removed, or its type changed: the layer's directory;
   *   <li>upstream request changed ({@link org.lockard.xyztilecache.model.Layer#sourceKey()}): the
   *       layer's directory; but for a layer whose files are its data (a PMTiles layer given
   *       another URL) only the tiles cached from the old source: its archives stay;
   *   <li>anything else: nothing.
   * </ul>
   *
   * <p>Runs before every other listener, so that none of them reopens files that are about to go,
   * and only on the instance that made the change ({@link LayerChangedEvent#filesObsolete()}).
   */
  @EventListener
  @Order(LayerChangedEvent.DELETES_FILES)
  void onLayerChanged(LayerChangedEvent event) {
    if (!event.filesObsolete()) {
      return;
    }
    String id = event.layerId();
    Path layerDir = storage.layerDir(id);
    if (event.removed()) {
      FileOps.deleteTreeQuietly(layerDir);
      inventory.recordRemoved(id);
    } else if (event.after().storesOwnTiles()
        && event.after().sourceType() == event.before().sourceType()) {
      deleteCachedTiles(id, layerDir);
    } else {
      FileOps.deleteTreeQuietly(layerDir);
      inventory.recordReset(id);
    }
  }

  /** Deletes the individually cached tiles under {@code layerDir} and nothing else. */
  private void deleteCachedTiles(String layerId, Path layerDir) {
    long[] deleted = new long[2];
    try {
      TileFiles.walk(
          layerDir,
          tile -> {
            Files.deleteIfExists(tile.path());
            deleted[0]++;
            deleted[1] += tile.size();
            TileFiles.pruneEmptyDirs(tile.path().getParent(), layerDir);
            return true;
          });
    } catch (IOException e) {
      LOGGER.warn("Could not delete the cached tiles of {}: {}", layerId, e.getMessage());
    }
    if (deleted[0] > 0) {
      inventory.recordWrite(layerId, -deleted[0], -deleted[1]);
    }
  }

  Path toPath(final Tile tile, final TileFileLayer layer) {
    return storage.tileFile(
        tile.layerId(), tile.z(), tile.x(), tile.y(), layer.tileFileExtension());
  }
}
