package org.lockard.xyztilecache.geocoder;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * How one kind of source gets its data. A connector validates an area's settings, fetches or
 * locates the data, and opens one of the shared {@link FeatureReader}s over it; everything after
 * that (classification, addresses, indexing, jobs, status) is shared. Register a connector as a
 * Spring bean; {@link GeocoderSources} finds it.
 */
public interface SourceConnector {

  GeocoderArea.Source id();

  /** For people choosing a source. */
  String label();

  /**
   * What a client supplies for this source: {@code bbox}, {@code url}, {@code file}, {@code layer}.
   */
  List<String> inputs();

  /**
   * What creating (or building) {@code area} will do, in words for the person about to do it.
   *
   * @param action the button's verb, e.g. "Download & Index"
   * @param text what happens, e.g. which file is downloaded and what is indexed
   * @param warnings what may go wrong or cost a lot (a large download, offline)
   */
  record Description(String action, String text, List<String> warnings) {}

  /** Describes {@code area}, which has passed {@link #validate}. */
  Description describe(GeocoderArea area);

  /** Whether the source is configured; a disabled source is not offered. */
  default boolean enabled() {
    return true;
  }

  /** Layers a client may choose for the {@code layer} input. */
  default List<String> layers() {
    return List.of();
  }

  /** Whether creating an area starts its build (an upload area waits for its file). */
  default boolean buildsOnCreate() {
    return true;
  }

  /** Whether the area can be rebuilt without new input (a new upload, say). */
  default boolean rebuildable() {
    return true;
  }

  /**
   * Whether its data is tiles a preload fetches (an area created with a {@code preloadId} waits).
   */
  default boolean readsPreloadedTiles() {
    return false;
  }

  /**
   * Source-specific checks; the fields every area has are checked by the build service.
   *
   * @throws IllegalArgumentException for an invalid setting
   */
  void validate(GeocoderArea area);

  /**
   * When an area is created: starts a download its first build should wait for.
   *
   * @return the preload to wait for, if any
   */
  default Optional<String> startDownload(GeocoderArea area) throws IOException {
    return Optional.empty();
  }

  /**
   * @throws IllegalStateException if a build cannot start now (e.g. nothing uploaded yet)
   */
  default void checkBuildable(GeocoderArea area) {}

  /** Gets the data ready (in the build job) and opens a reader over it. */
  FeatureReader open(GeocoderArea area, Path workDir, BuildProgress progress)
      throws IOException, InterruptedException;
}
