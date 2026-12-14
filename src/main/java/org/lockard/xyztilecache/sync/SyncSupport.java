package org.lockard.xyztilecache.sync;

import java.util.EnumSet;
import java.util.Set;
import java.util.regex.Pattern;
import org.lockard.xyztilecache.model.Layer;

/** What both ends of a sync agree on. */
public final class SyncSupport {
  private SyncSupport() {}

  /** Response header: the HQ clock when the manifest walk started (epoch ms), the next since. */
  public static final String SERVER_TIME_HEADER = "X-Sync-Server-Time";

  /** Most tiles one {@code /sync/tiles} request may ask for. */
  public static final int MAX_BATCH = 2000;

  /** A tile path inside a layer directory, as manifests list them. */
  public static final Pattern TILE_PATH =
      Pattern.compile("(\\d{1,2})/(\\d{1,8})/(\\d{1,8})\\.(png|jpg|webp|gif|pbf)");

  /**
   * Layer types whose tiles are individual files a field node can hold: not PMTILES (archives: use
   * an export) and not STYLE (its style import needs the internet).
   */
  private static final Set<Layer.SourceType> SYNCABLE =
      EnumSet.of(
          Layer.SourceType.XYZ,
          Layer.SourceType.WMTS_REST,
          Layer.SourceType.WMTS_KVP,
          Layer.SourceType.WMS,
          Layer.SourceType.LOCAL);

  public static boolean isSyncable(Layer layer) {
    return layer != null && SYNCABLE.contains(layer.sourceType());
  }
}
