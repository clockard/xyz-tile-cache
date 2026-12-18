package org.lockard.xyztilecache.handler;

import java.io.IOException;
import java.util.Optional;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.TileResult;

/**
 * Where tiles come from. {@link TileService} is the implementation: it serves any layer the way its
 * type needs (cached and fetched, read from archives, or rendered).
 */
@FunctionalInterface
public interface TileSourceHandler {

  /** Tile {@code z/x/y} of {@code layer}; empty for no content (served as 204). */
  Optional<TileResult> getTile(Layer layer, int z, int x, int y) throws IOException;
}
