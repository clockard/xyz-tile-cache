package org.lockard.xyztilecache.model;

import java.nio.file.Path;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Names a tile layer: a configured layer ({@code sub == null}), or one of a STYLE layer's tile
 * sources ({@code owner} the STYLE layer, {@code sub} the source's directory under {@code
 * sources/}). Methods that want the configured layer (inventory, quotas, change events) take its
 * {@code String} id; methods that want the tile layer (resolution, tile files, breakers, PMTiles
 * readers) take this.
 *
 * @param owner the configured layer's id
 * @param sub the sub-source's directory name, or null
 */
public record TileLayerId(String owner, String sub) {

  /** Between the owner and the sub-source in {@link #toString()}; also the on-disk layout. */
  private static final String SEPARATOR = "/sources/";

  /** Path-safe sub-source names (never empty, no dots-only names). */
  public static final Pattern SAFE_SUB = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

  public TileLayerId {
    Objects.requireNonNull(owner, "owner");
    if (sub != null && !SAFE_SUB.matcher(sub).matches()) {
      throw new IllegalArgumentException("Not a valid sub-source name: " + sub);
    }
  }

  /** A configured layer. */
  public static TileLayerId of(String layerId) {
    return new TileLayerId(layerId, null);
  }

  /** {@code owner}'s sub-source {@code sub}. */
  public static TileLayerId of(String owner, String sub) {
    return new TileLayerId(owner, Objects.requireNonNull(sub, "sub"));
  }

  /**
   * Reads {@link #toString()}'s form back. A string with no valid sub-source part is a plain layer
   * id.
   */
  public static TileLayerId parse(String id) {
    int i = id.indexOf(SEPARATOR);
    if (i > 0) {
      String sub = id.substring(i + SEPARATOR.length());
      if (SAFE_SUB.matcher(sub).matches()) {
        return new TileLayerId(id.substring(0, i), sub);
      }
    }
    return of(id);
  }

  public boolean isSubSource() {
    return sub != null;
  }

  /** Whether this is configured layer {@code layerId} or one of its sub-sources. */
  public boolean belongsTo(String layerId) {
    return owner.equals(layerId);
  }

  /**
   * This tile layer's directory under {@code base}: {@code {owner}[/sources/{sub}]}.
   *
   * @throws IllegalArgumentException if the owner id would lead out of {@code base}
   */
  public Path dirIn(Path base) {
    Path root = base.normalize();
    Path ownerDir = root.resolve(owner).normalize();
    if (!ownerDir.startsWith(root)) {
      throw new IllegalArgumentException("Not a valid layer id: " + owner);
    }
    return sub == null ? ownerDir : ownerDir.resolve("sources").resolve(sub);
  }

  /** {@code {owner}} or {@code {owner}/sources/{sub}}: a sub-source layer's id, a metric tag. */
  @Override
  public String toString() {
    return sub == null ? owner : owner + SEPARATOR + sub;
  }
}
