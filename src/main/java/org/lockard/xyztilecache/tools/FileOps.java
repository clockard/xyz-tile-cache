package org.lockard.xyztilecache.tools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** File-system helpers shared by everything that writes under the base directory. */
public final class FileOps {

  private static final Logger LOGGER = LoggerFactory.getLogger(FileOps.class);

  private FileOps() {}

  /** Deletes {@code root} and everything under it; nothing to do when it does not exist. */
  public static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root)) return;
    try (Stream<Path> paths = Files.walk(root)) {
      for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  /** {@link #deleteTree}, logging instead of throwing: for cleanup after a failure. */
  public static void deleteTreeQuietly(Path root) {
    try {
      deleteTree(root);
    } catch (IOException e) {
      LOGGER.warn("Could not delete {}: {}", root, e.getMessage());
    }
  }

  /** Free bytes on the file system holding {@code path} (or its nearest existing ancestor). */
  public static long usableSpace(Path path) throws IOException {
    Path p = path.toAbsolutePath();
    while (p != null && !Files.exists(p)) {
      p = p.getParent();
    }
    if (p == null) throw new IOException("No existing directory above " + path);
    return Files.getFileStore(p).getUsableSpace();
  }

  /**
   * Whether writing under {@code path} would take free space below {@code minFreeBytes}. An
   * unreadable file system counts as having space: the write itself will report the problem.
   */
  public static boolean lowOnSpace(Path path, long minFreeBytes) {
    try {
      return usableSpace(path) < minFreeBytes;
    } catch (IOException e) {
      LOGGER.debug("Could not read free space of {}: {}", path, e.getMessage());
      return false;
    }
  }
}
