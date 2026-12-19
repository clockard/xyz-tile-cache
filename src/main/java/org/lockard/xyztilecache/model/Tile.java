package org.lockard.xyztilecache.model;

/**
 * Cache key for the in-memory tile cache. Keyed by the tile layer's id — not the {@link Layer}
 * record itself — so layer updates (ACLs, attribution, …) don't orphan existing cache entries.
 * Consumers resolve the current {@link Layer} through {@code TileLayerResolver} at load time.
 */
public record Tile(TileLayerId layerId, int x, int y, int z) {}
