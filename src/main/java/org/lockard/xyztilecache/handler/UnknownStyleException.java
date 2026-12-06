package org.lockard.xyztilecache.handler;

import java.util.Collection;

/** A tile request named a {@code ?style=} the layer does not have. */
public class UnknownStyleException extends IllegalArgumentException {

  public UnknownStyleException(String layerId, String style, Collection<String> available) {
    super(
        available.isEmpty()
            ? "Layer '" + layerId + "' has no predefined styles."
            : "Layer '"
                + layerId
                + "' has no style '"
                + style
                + "'. Available: "
                + String.join(", ", available)
                + ".");
  }
}
