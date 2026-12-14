package org.lockard.xyztilecache.model;

import java.time.Instant;

/**
 * A layer's world-wide startup download ({@code initZoom}) is on disk: finished now, or found from
 * an earlier start.
 *
 * @param dataTime when the downloaded data was written (to tell whether derived data is stale)
 */
public record InitDownloadFinishedEvent(Layer layer, int zoom, Instant dataTime) {}
