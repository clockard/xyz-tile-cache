package org.lockard.xyztilecache.cache;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.store.TileInventoryStore;
import org.lockard.xyztilecache.style.StyleSource;
import org.lockard.xyztilecache.tools.FileOps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

/**
 * The on-disk tile layout, {@code {base}/{tileLayerId}/{z}/{x}/{y}.{ext}}, and the one way tiles
 * are written to it. A tile layer id may be a STYLE layer's sub-source ({@code
 * {id}/sources/{dir}}): its tiles live under the STYLE layer's directory and count toward it.
 */
@Component
public class TileStorage {

  private static final Logger LOGGER = LoggerFactory.getLogger(TileStorage.class);

  private final XyzConfiguration configuration;
  private final TileInventoryStore inventory;
  private final CacheEvictionService eviction;

  /**
   * @param eviction enforces cache quotas after each write; null leaves quotas to the background
   *     sweep
   */
  public TileStorage(
      XyzConfiguration configuration,
      TileInventoryStore inventory,
      @Nullable CacheEvictionService eviction) {
    this.configuration = configuration;
    this.inventory = inventory;
    this.eviction = eviction;
  }

  public Path baseDir() {
    return Path.of(configuration.getBaseTileDirectory());
  }

  /** The directory of a layer (or of a STYLE layer's sub-source). */
  public Path layerDir(String tileLayerId) {
    return baseDir().resolve(tileLayerId);
  }

  public Path tileFile(String tileLayerId, int z, int x, int y, String ext) {
    return layerDir(tileLayerId)
        .resolve(String.valueOf(z))
        .resolve(String.valueOf(x))
        .resolve(y + "." + ext);
  }

  /**
   * The stored file of a tile: under {@code ext}, else under {@code png}, where tiles of every
   * format were stored before layers had their own extension.
   */
  public Optional<Path> findTile(String tileLayerId, int z, int x, int y, String ext) {
    Path preferred = tileFile(tileLayerId, z, x, y, ext);
    if (Files.exists(preferred)) return Optional.of(preferred);
    if (ext.equals("png")) return Optional.empty();
    Path png = tileFile(tileLayerId, z, x, y, "png");
    return Files.exists(png) ? Optional.of(png) : Optional.empty();
  }

  /**
   * Writes a tile file, unless free disk space is below {@code xyz.minFreeDiskBytes}, and counts it
   * toward its layer (a rewrite replaces the old size rather than adding a tile).
   *
   * @return whether the tile was written
   */
  public boolean write(String tileLayerId, Path file, byte[] data) {
    if (FileOps.lowOnSpace(baseDir(), configuration.getMinFreeDiskBytes())) {
      LOGGER.warn(
          "Free disk space is below the minimum ({} MB); tile {} not stored.",
          configuration.getMinFreeDiskBytes() / (1024 * 1024),
          file);
      return false;
    }
    try {
      Files.createDirectories(file.getParent());
      // Refreshing an expired tile overwrites a file that is already counted. Recording it as a
      // second tile would inflate the count on every refresh, which for a layer with a short
      // tileExpirationMinutes (weather radar) grows without bound.
      long previousSize = TileInventoryStore.sizeOrMissing(file);
      Files.write(file, data);
      String ownerId = StyleSource.ownerId(tileLayerId);
      inventory.recordWrite(
          ownerId, previousSize < 0 ? 1 : 0, data.length - Math.max(previousSize, 0));
      if (eviction != null) {
        eviction.afterWrite(ownerId);
      }
      return true;
    } catch (IOException e) {
      LOGGER.debug("Failed to write tile {}: {}", file, e.getMessage());
      return false;
    }
  }
}
