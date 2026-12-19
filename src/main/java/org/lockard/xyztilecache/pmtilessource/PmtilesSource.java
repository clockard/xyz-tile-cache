package org.lockard.xyztilecache.pmtilessource;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import org.lockard.xyztilecache.cache.TileStorage;
import org.lockard.xyztilecache.model.TileLayerId;
import org.lockard.xyztilecache.model.TileResult;
import org.lockard.xyztilecache.pmtiles.PmtilesReader;
import org.lockard.xyztilecache.pmtiles.PmtilesTileType;
import org.lockard.xyztilecache.pmtiles.RemotePmtilesReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * What {@link PmtilesManager} has open for one PMTiles tile layer: its local archives (extracts
 * first, the configured archive last), its remote archive, its individually cached tiles, and the
 * one tile type it serves. Built whole and replaced whole, so a reader never sees half of a reopen.
 */
final class PmtilesSource {

  private static final Logger LOGGER = LoggerFactory.getLogger(PmtilesSource.class);

  private final TileLayerId id;
  private final List<PmtilesReader> locals;
  private final RemotePmtilesReader remote;
  private final PmtilesTileCache cache;

  /**
   * The tile type the layer serves. Local archives settle it when they open; a layer backed only by
   * a remote archive learns it once that archive's header has been fetched. A layer serves one kind
   * of tile: clients get one content type and one tile extension per layer, and TileJSON and WMTS
   * advertise one format.
   */
  private volatile PmtilesTileType type;

  /**
   * @param locals open local archives, all of {@code type}
   * @param remote the remote archive; null for none
   * @param type the type the local archives settled on; null when there are none
   */
  PmtilesSource(
      TileLayerId id,
      List<PmtilesReader> locals,
      RemotePmtilesReader remote,
      PmtilesTileType type,
      TileStorage storage) {
    this.id = id;
    this.locals = List.copyOf(locals);
    this.remote = remote;
    this.type = type;
    this.cache = new PmtilesTileCache(storage, id, () -> tileType().orElse(PmtilesTileType.MVT));
  }

  /**
   * A tile from the local archives, else the cached tiles, else (unless {@code offline}) the remote
   * archive, whose tiles are then cached on {@code cacheWriter}.
   */
  Optional<TileResult> getTile(int z, int x, int y, boolean offline, Executor cacheWriter)
      throws IOException {
    for (PmtilesReader local : locals) {
      Optional<TileResult> result = local.getTile(z, x, y);
      if (result.isPresent() && result.get().data().length > 0) {
        return result;
      }
    }
    Optional<TileResult> cached = cache.get(z, x, y);
    if (cached.isPresent() || offline || remote == null) {
      return cached;
    }
    Optional<TileResult> result = remote.getTile(z, x, y);
    result.ifPresent(
        tile -> CompletableFuture.runAsync(() -> cache.store(z, x, y, tile), cacheWriter));
    return result;
  }

  /** The tile type, if known; empty until a local archive or the remote header has said. */
  Optional<PmtilesTileType> tileType() {
    PmtilesTileType known = type;
    if (known != null || remote == null) {
      return Optional.ofNullable(known);
    }
    Optional<PmtilesTileType> remoteType = remote.tileType();
    remoteType.ifPresent(t -> type = t);
    return remoteType;
  }

  /** The archive's JSON metadata: from a local archive, else (unless offline) the remote one. */
  Optional<byte[]> metadata(boolean offline) {
    for (PmtilesReader local : locals) {
      try {
        byte[] data = local.metadata();
        if (data.length > 0) return Optional.of(data);
      } catch (IOException e) {
        LOGGER.debug("Metadata of {} unreadable: {}", local.getLocalFile(), e.getMessage());
      }
    }
    if (remote == null || offline) return Optional.empty();
    try {
      return remote.metadata();
    } catch (IOException e) {
      LOGGER.debug("Remote metadata of layer '{}' unreadable: {}", id, e.getMessage());
      return Optional.empty();
    }
  }

  void close() {
    for (PmtilesReader reader : locals) {
      closeQuietly(reader);
    }
  }

  static void closeQuietly(PmtilesReader reader) {
    try {
      reader.close();
    } catch (IOException e) {
      LOGGER.debug("Error closing PmtilesReader", e);
    }
  }
}
