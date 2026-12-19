package org.lockard.xyztilecache.export;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.zip.ZipOutputStream;
import org.lockard.xyztilecache.model.ExportRequest;
import org.springframework.security.core.Authentication;

/**
 * Extra content of a tile package that is not a layer, under its own top-level directory (e.g.
 * {@code _geocoder/}). {@link ZipPackageReader} hands such entries to the section's import session,
 * with the same size and disk-space guardrails as tiles.
 */
public interface PackageSection {

  /** Top-level directory of the section's entries (not a valid layer id). */
  String directory();

  /** Writes part of the section into an export. */
  @FunctionalInterface
  interface Export {
    void write(ZipOutputStream zos) throws IOException;
  }

  /** Copies the current entry to a file, under the import's size and free-space limits. */
  @FunctionalInterface
  interface EntryCopier {
    long copyTo(Path target) throws IOException;
  }

  /** One import's worth of the section's entries. */
  interface ImportSession {
    /**
     * One entry, by its path below {@link #directory()}.
     *
     * @throws IllegalArgumentException for an entry the section rejects
     */
    void entry(String path, EntryCopier copier) throws IOException;

    /** Applies what was received; returns what was imported, for the summary. */
    List<String> finish() throws IOException;

    /** Drops what was received (the import failed). */
    void abort();
  }

  ImportSession beginImport(Authentication auth);

  /**
   * What this section adds to an export of {@code request} by {@code auth}, if anything.
   *
   * @param zip whether the export is a zip package; only a zip carries sections, so a section the
   *     request names explicitly in another format should refuse with its own message
   */
  default Optional<Export> exportFor(ExportRequest request, boolean zip, Authentication auth) {
    return Optional.empty();
  }
}
