package org.lockard.xyztilecache.geocoder;

import java.io.IOException;
import org.springframework.stereotype.Component;

/** Builds a gazetteer from the names in a vector layer's cached tiles. */
@Component
public class VectorTileGazetteerBuilder {

  /** Fails unless {@code area} names a usable vector layer. */
  public void validate(GeocoderArea area) {
    throw new IllegalArgumentException("VECTOR_TILES areas are not supported yet.");
  }

  public BuildResult build(GeocoderArea area, GeocoderIndex.Writer writer, BuildProgress progress)
      throws IOException {
    throw new IOException("VECTOR_TILES areas are not supported yet.");
  }
}
