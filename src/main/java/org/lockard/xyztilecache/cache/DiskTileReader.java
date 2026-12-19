package org.lockard.xyztilecache.cache;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.Tile;
import org.lockard.xyztilecache.model.TileFileLayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads tiles from the disk cache for {@link OnlineCacheLoader}, the only cache loader, which
 * checks the runtime offline flag itself (so toggling {@code /config/offline} takes effect).
 */
public class DiskTileReader {
  private static final Logger LOGGER = LoggerFactory.getLogger(DiskTileReader.class);

  private final XyzConfiguration configuration;
  private final TileStorage storage;
  private final TileLayerResolver resolver;

  public DiskTileReader(
      final XyzConfiguration configuration,
      final TileStorage storage,
      final TileLayerResolver resolver) {
    this.configuration = configuration;
    this.storage = storage;
    this.resolver = resolver;
  }

  public byte[] load(final Tile tile) throws Exception {
    LOGGER.debug("Loading tile {} from local file cache.", tile);
    final TileFileLayer layer = requireLayer(tile);
    final File file = toFile(tile);
    final int expirationMinutes = layer.tileExpirationMinutes();
    // In offline mode there is no source to refresh from, so a stale tile beats a 404 and the
    // expiration check is skipped entirely.
    if (!configuration.isOffline() && expirationMinutes > 0 && file.exists()) {
      final long ageMs = System.currentTimeMillis() - file.lastModified();
      if (ageMs > expirationMinutes * 60_000L) {
        LOGGER.debug("Tile {} has expired ({} mins old), evicting.", tile, ageMs / 60_000);
        throw new TileExpiredException(readBytes(file));
      }
    }
    return readBytes(file);
  }

  private static byte[] readBytes(final File file) throws java.io.IOException {
    try (final var fis = new FileInputStream(file);
        final var bis = new BufferedInputStream(fis)) {
      return bis.readAllBytes();
    }
  }

  public File toFile(final Tile tile) {
    String ext = requireLayer(tile).tileFileExtension();
    return storage
        .findTile(tile.layerId(), tile.z(), tile.x(), tile.y(), ext)
        .orElse(storage.tileFile(tile.layerId(), tile.z(), tile.x(), tile.y(), ext))
        .toFile();
  }

  private TileFileLayer requireLayer(final Tile tile) {
    if (resolver.resolve(tile.layerId()).orElse(null) instanceof TileFileLayer layer) {
      return layer;
    }
    throw new IllegalArgumentException(
        "Layer %s is not configured, or keeps no tile files.".formatted(tile.layerId()));
  }
}
