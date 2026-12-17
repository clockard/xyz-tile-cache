package org.lockard.xyztilecache.geocoder;

import java.io.IOException;

/**
 * Named features of a source, ready to read. A reader is read twice (the pipeline's two passes), so
 * it must be able to replay its features.
 */
public interface FeatureReader {

  /**
   * What a source provides, so the pipeline can fill gaps without knowing which source it is.
   *
   * @param adminBoundaries the source has administrative boundary polygons (else countries come
   *     from the bundled outlines, and region labels only name places in their own country)
   * @param splitsFeatures the source cuts one feature into pieces (tiles at their edges), which the
   *     pipeline joins again; features of sources without this are distinct objects
   */
  record Capabilities(boolean adminBoundaries, boolean splitsFeatures) {}

  Capabilities capabilities();

  /** One pass over every feature. */
  void forEach(FeatureConsumer consumer) throws IOException;

  @FunctionalInterface
  interface FeatureConsumer {
    void accept(SourceFeature feature) throws IOException;
  }
}
