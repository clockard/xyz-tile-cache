package org.lockard.xyztilecache.cache;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.TileFormat;

/**
 * The individually cached tile files of a layer directory: {@code {z}/{x}/{y}.{ext}}, and for a
 * STYLE layer also {@code sources/{dir}/{z}/{x}/{y}.{ext}}. Everything else in a layer directory
 * (PMTiles archives, styles, glyphs, sprites, markers) is not a cached tile and is never touched by
 * purges or eviction.
 */
public final class TileFiles {

  private static final Pattern TILE =
      Pattern.compile(
          "(?:sources/[^/]+/)?(\\d{1,2})/(\\d{1,8})/(\\d{1,8})\\.("
              + TileFormat.FILE_EXTENSION_PATTERN
              + ")");

  private TileFiles() {}

  /** A cached tile file with its position and the attributes the walk read. */
  public record TileFile(Path path, int z, int x, int y, long size, long recencyMillis) {}

  /** What a walk does with each tile file; return false to stop the walk. */
  @FunctionalInterface
  public interface Visitor {
    boolean visit(TileFile file) throws IOException;
  }

  /**
   * True for layers whose cached tiles can be dropped: they have a source to fetch them from again.
   * LOCAL layers hold uploaded data; PMTILES layers are served from their archives.
   */
  public static boolean isEvictable(Layer layer) {
    return layer != null
        && layer.sourceType() != Layer.SourceType.LOCAL
        && layer.sourceType() != Layer.SourceType.PMTILES;
  }

  /** Walks the tile files under {@code layerDir}; a missing directory has none. */
  public static void walk(Path layerDir, Visitor visitor) throws IOException {
    if (!Files.isDirectory(layerDir)) {
      return;
    }
    IOException[] failure = new IOException[1];
    Files.walkFileTree(
        layerDir,
        new SimpleFileVisitor<>() {
          @Override
          public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
            if (!attrs.isRegularFile()) return FileVisitResult.CONTINUE;
            String rel = layerDir.relativize(file).toString().replace('\\', '/');
            Matcher m = TILE.matcher(rel);
            if (!m.matches()) return FileVisitResult.CONTINUE;
            TileFile tile =
                new TileFile(
                    file,
                    Integer.parseInt(m.group(1)),
                    Integer.parseInt(m.group(2)),
                    Integer.parseInt(m.group(3)),
                    attrs.size(),
                    recency(attrs));
            try {
              return visitor.visit(tile) ? FileVisitResult.CONTINUE : FileVisitResult.TERMINATE;
            } catch (IOException e) {
              failure[0] = e;
              return FileVisitResult.TERMINATE;
            }
          }

          @Override
          public FileVisitResult visitFileFailed(Path file, IOException exc) {
            return FileVisitResult.CONTINUE;
          }
        });
    if (failure[0] != null) {
      throw failure[0];
    }
  }

  /**
   * When a tile was last used: the later of its write (fetch/refresh) and its last recorded access
   * ({@link TileAccessRecorder} sets the access time of served tiles).
   */
  static long recency(BasicFileAttributes attrs) {
    return Math.max(millis(attrs.lastModifiedTime()), millis(attrs.lastAccessTime()));
  }

  private static long millis(FileTime time) {
    return time == null ? 0 : time.toMillis();
  }

  /**
   * Deletes {@code dir} and its parents up to (not including) {@code stop} while they are empty.
   */
  static void pruneEmptyDirs(Path dir, Path stop) {
    Path d = dir;
    while (d != null && !d.equals(stop) && d.startsWith(stop)) {
      try (var entries = Files.list(d)) {
        if (entries.findAny().isPresent()) return;
      } catch (IOException e) {
        return;
      }
      try {
        Files.delete(d);
      } catch (IOException e) {
        return;
      }
      d = d.getParent();
    }
  }
}
