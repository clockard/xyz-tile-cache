package org.lockard.xyztilecache.model;

import java.util.Objects;
import org.springframework.core.Ordered;

/**
 * A layer was added, changed or removed, or its files changed. Listeners ask the event what the
 * change means for them ({@link #contentChanged()}, {@link #filesObsolete()}, {@link
 * #sourceChanged()}, {@link #removed()}) instead of listing kinds.
 *
 * @param layerId the layer's id
 * @param before the layer before the change; null when it was added
 * @param after the layer after the change; null when it was removed
 * @param remote true when another instance on the shared directory made the change and this one
 *     learned of it from the shared files. That instance did the work on disk; here only what is
 *     held in memory follows.
 */
public record LayerChangedEvent(
    String layerId, Kind kind, Layer before, Layer after, boolean remote) {

  /**
   * Listener order for the listener that deletes a layer's files: before every other listener, so
   * that none of them reopens a file that is about to go.
   */
  public static final int DELETES_FILES = Ordered.HIGHEST_PRECEDENCE;

  /**
   * Listener order for caches of what a layer's files say: after the files are deleted, before the
   * listeners (default order) that read the files again.
   */
  public static final int FORGETS_FILES = DELETES_FILES + 1;

  public enum Kind {
    ADDED,
    /** The upstream request changed ({@link Layer#sourceKey()}): the layer's data is replaced. */
    UPDATED_SOURCE,
    /** Name, ACL, policy, zoom, ...: the source and the layer's data are unchanged. */
    UPDATED_METADATA,
    REMOVED,
    /**
     * The layer's files changed while its definition did not: tiles purged or imported, a style
     * re-imported, a PMTiles archive added.
     */
    CONTENT_CHANGED
  }

  public static LayerChangedEvent added(Layer layer) {
    return new LayerChangedEvent(layer.effectiveId(), Kind.ADDED, null, layer, false);
  }

  /** {@code UPDATED_SOURCE} when the source key differs, else {@code UPDATED_METADATA}. */
  public static LayerChangedEvent updated(Layer before, Layer after) {
    Kind kind =
        Objects.equals(before.sourceKey(), after.sourceKey())
            ? Kind.UPDATED_METADATA
            : Kind.UPDATED_SOURCE;
    return new LayerChangedEvent(after.effectiveId(), kind, before, after, false);
  }

  public static LayerChangedEvent removed(Layer layer) {
    return new LayerChangedEvent(layer.effectiveId(), Kind.REMOVED, layer, null, false);
  }

  public static LayerChangedEvent contentChanged(Layer layer) {
    return new LayerChangedEvent(layer.effectiveId(), Kind.CONTENT_CHANGED, layer, layer, false);
  }

  /** The same change, as the other instances see it. */
  public LayerChangedEvent remotely() {
    return new LayerChangedEvent(layerId, kind, before, after, true);
  }

  /**
   * What this instance holds of the layer's content may no longer be what is on disk or at the
   * source: drop memory copies, close and reopen archives. True for everything but a metadata edit
   * (a new layer has content that nothing here has opened yet).
   */
  public boolean contentChanged() {
    return kind != Kind.UPDATED_METADATA;
  }

  /** The upstream request changed: what was learned about the old source no longer applies. */
  public boolean sourceChanged() {
    return kind == Kind.UPDATED_SOURCE;
  }

  /** The layer no longer exists. */
  public boolean removed() {
    return after == null;
  }

  /**
   * Files of the layer must be deleted, by this instance. Never true for a remote change: the
   * instance that made it deleted them, and has since been putting new ones in the same directory.
   */
  public boolean filesObsolete() {
    return !remote && (removed() || sourceChanged());
  }
}
