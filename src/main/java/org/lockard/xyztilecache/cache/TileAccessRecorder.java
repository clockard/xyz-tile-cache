package org.lockard.xyztilecache.cache;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.Tile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Remembers which tiles were served and, in batches, sets their files' access time, so cache
 * eviction is least recently <em>used</em>. Most serves come from memory and never touch the file;
 * setting the time explicitly also works on volumes mounted {@code noatime}. The modification time
 * is left alone: it is what tile expiry reads.
 */
@Component
public class TileAccessRecorder {

  private static final Logger LOGGER = LoggerFactory.getLogger(TileAccessRecorder.class);

  /** Bound on remembered tiles between flushes; past it, further serves are not recorded. */
  static final int MAX_PENDING = 200_000;

  private final XyzConfiguration configuration;
  private final TileLayerResolver resolver;
  private volatile Set<Tile> pending = ConcurrentHashMap.newKeySet();
  private final AtomicInteger size = new AtomicInteger();

  public TileAccessRecorder(XyzConfiguration configuration, TileLayerResolver resolver) {
    this.configuration = configuration;
    this.resolver = resolver;
  }

  /** Notes that {@code tile} was served. Cheap: no I/O. */
  public void record(Tile tile) {
    if (size.get() >= MAX_PENDING) {
      return;
    }
    if (pending.add(tile)) {
      size.incrementAndGet();
    }
  }

  @Scheduled(
      initialDelayString = "${xyz.cache.accessFlushSeconds:60}000",
      fixedDelayString = "${xyz.cache.accessFlushSeconds:60}000")
  public void flush() {
    Set<Tile> batch = pending;
    pending = ConcurrentHashMap.newKeySet();
    size.set(0);
    if (batch.isEmpty()) return;
    FileTime now = FileTime.fromMillis(System.currentTimeMillis());
    int touched = 0;
    for (Tile tile : batch) {
      Path file = fileOf(tile);
      if (file == null) continue;
      try {
        Files.getFileAttributeView(file, BasicFileAttributeView.class).setTimes(null, now, null);
        touched++;
      } catch (IOException e) {
        // Not on disk (memory only, evicted, or never stored): nothing to keep fresh.
      }
    }
    LOGGER.debug("Recorded access to {} of {} served tile(s).", touched, batch.size());
  }

  /** Pending tiles, for tests. */
  List<Tile> pendingTiles() {
    return new ArrayList<>(pending);
  }

  private Path fileOf(Tile tile) {
    Layer layer = resolver.resolve(tile.layerId()).orElse(null);
    if (layer == null || !TileFiles.isEvictable(layer)) return null;
    Path base = Paths.get(configuration.getBaseTileDirectory(), tile.layerId());
    Path dir = base.resolve(String.valueOf(tile.z())).resolve(String.valueOf(tile.x()));
    Path preferred = dir.resolve(tile.y() + "." + layer.tileFileExtension());
    if (Files.exists(preferred)) return preferred;
    Path png = dir.resolve(tile.y() + ".png");
    return Files.exists(png) ? png : null;
  }
}
