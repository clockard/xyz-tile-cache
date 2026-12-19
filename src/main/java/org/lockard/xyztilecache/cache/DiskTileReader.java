package org.lockard.xyztilecache.cache;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Optional;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.Tile;
import org.lockard.xyztilecache.model.TileFileLayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Reads tiles from the disk cache for {@link TileLoader}. */
public class DiskTileReader {
  private static final Logger LOGGER = LoggerFactory.getLogger(DiskTileReader.class);

  /** A tile read from disk; {@code expired} when older than the layer's expiration. */
  public record DiskTile(byte[] data, boolean expired) {}

  private final XyzConfiguration configuration;
  private final TileStorage storage;

  public DiskTileReader(final XyzConfiguration configuration, final TileStorage storage) {
    this.configuration = configuration;
    this.storage = storage;
  }

  /** The tile's file, if it is on disk. */
  public Optional<DiskTile> load(final Tile tile, final TileFileLayer layer) throws IOException {
    final Path file = toFile(tile, layer);
    final byte[] data;
    final long lastModified;
    try {
      lastModified = Files.getLastModifiedTime(file).toMillis();
      data = Files.readAllBytes(file);
    } catch (NoSuchFileException e) {
      return Optional.empty();
    }
    final int expirationMinutes = layer.tileExpirationMinutes();
    // In offline mode there is no source to refresh from, so nothing expires.
    boolean expired =
        !configuration.isOffline()
            && expirationMinutes > 0
            && System.currentTimeMillis() - lastModified > expirationMinutes * 60_000L;
    if (expired) {
      LOGGER.debug("Tile {} on disk has expired.", tile);
    }
    return Optional.of(new DiskTile(data, expired));
  }

  public Path toFile(final Tile tile, final TileFileLayer layer) {
    String ext = layer.tileFileExtension();
    return storage
        .findTile(tile.layerId(), tile.z(), tile.x(), tile.y(), ext)
        .orElse(storage.tileFile(tile.layerId(), tile.z(), tile.x(), tile.y(), ext));
  }
}
