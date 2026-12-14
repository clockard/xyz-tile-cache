package org.lockard.xyztilecache.sync;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * How far a layer has been pulled from a source: tiles the source changed after {@code since} (its
 * own clock, epoch ms) are still to come.
 */
public record SyncCursor(
    @JsonProperty("source") String source,
    @JsonProperty("layer") String layer,
    @JsonProperty("since") long since) {}
