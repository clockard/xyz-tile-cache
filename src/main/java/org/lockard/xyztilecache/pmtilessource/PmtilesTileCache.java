package org.lockard.xyztilecache.pmtilessource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.function.Supplier;
import org.lockard.xyztilecache.cache.TileStorage;
import org.lockard.xyztilecache.model.TileFormat;
import org.lockard.xyztilecache.model.TileLayerId;
import org.lockard.xyztilecache.model.TileResult;
import org.lockard.xyztilecache.pmtiles.PmtilesTileType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Tiles of a PMTiles layer fetched from its remote archive, kept as individual files in the layer's
 * directory (see {@link TileStorage}) so they serve offline.
 */
public class PmtilesTileCache {

  private static final Logger LOGGER = LoggerFactory.getLogger(PmtilesTileCache.class);

  private final TileStorage storage;
  private final TileLayerId tileLayerId;

  /**
   * The layer's tile type, read on each use rather than captured: a layer backed only by a remote
   * archive does not know its type until that archive's header has been fetched, which happens
   * after this cache is constructed.
   */
  private final Supplier<PmtilesTileType> tileType;

  public PmtilesTileCache(
      TileStorage storage, TileLayerId tileLayerId, Supplier<PmtilesTileType> tileType) {
    this.storage = storage;
    this.tileLayerId = tileLayerId;
    this.tileType = tileType;
  }

  public Optional<TileResult> get(int z, int x, int y) {
    Path path = cachePath(z, x, y);
    if (!Files.exists(path)) {
      return Optional.empty();
    }
    try {
      byte[] data = Files.readAllBytes(path);
      return Optional.of(
          new TileResult(data, TileFormat.isGzip(data), tileType.get().contentType()));
    } catch (IOException e) {
      LOGGER.debug("Failed to read cached vector tile {}/{}/{}: {}", z, x, y, e.getMessage());
      return Optional.empty();
    }
  }

  public void store(int z, int x, int y, TileResult result) {
    storage.write(tileLayerId, cachePath(z, x, y), result.data());
  }

  public Path cachePath(int z, int x, int y) {
    return storage.tileFile(tileLayerId, z, x, y, tileType.get().extension());
  }
}
