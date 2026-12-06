package org.lockard.xyztilecache.model;

/**
 * A STYLE layer's style was re-imported in place (same layer settings, new files). Unlike a {@link
 * LayerChangedEvent} it leaves the layer's directory alone; it only tells caches of rendered output
 * to drop what they hold for the layer.
 */
public record StyleRefreshedEvent(String layerId) {}
