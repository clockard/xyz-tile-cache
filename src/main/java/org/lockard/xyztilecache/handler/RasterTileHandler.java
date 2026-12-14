package org.lockard.xyztilecache.handler;

import com.github.benmanes.caffeine.cache.LoadingCache;
import java.io.IOException;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionException;
import org.lockard.xyztilecache.cache.StaleTileException;
import org.lockard.xyztilecache.cache.TileAccessRecorder;
import org.lockard.xyztilecache.cache.UpstreamUnavailableException;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.Tile;
import org.lockard.xyztilecache.model.TileResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class RasterTileHandler implements TileSourceHandler {

  private static final Logger LOGGER = LoggerFactory.getLogger(RasterTileHandler.class);
  private static final Set<Layer.SourceType> RASTER_TYPES =
      EnumSet.of(
          Layer.SourceType.XYZ,
          Layer.SourceType.WMTS_REST,
          Layer.SourceType.WMTS_KVP,
          Layer.SourceType.WMS,
          Layer.SourceType.LOCAL);

  private final LoadingCache<Tile, byte[]> tileCache;
  private final TileAccessRecorder accessRecorder;

  public RasterTileHandler(LoadingCache<Tile, byte[]> tileCache) {
    this(tileCache, null);
  }

  @Autowired
  public RasterTileHandler(
      LoadingCache<Tile, byte[]> tileCache, TileAccessRecorder accessRecorder) {
    this.tileCache = tileCache;
    this.accessRecorder = accessRecorder;
  }

  @Override
  public Set<Layer.SourceType> sourceTypes() {
    return RASTER_TYPES;
  }

  @Override
  public Optional<TileResult> getTile(Layer layer, int z, int x, int y) throws IOException {
    try {
      Tile tile = new Tile(layer.effectiveId(), x, y, z);
      byte[] data = tileCache.get(tile);
      if (accessRecorder != null) accessRecorder.record(tile);
      return Optional.of(toResult(layer, data));
    } catch (CompletionException e) {
      Throwable cause = e.getCause();
      if (cause instanceof StaleTileException stale) {
        // Upstream is down but an expired disk tile exists; serve it without promoting the
        // stale bytes into the in-memory cache so the next request retries the source.
        LOGGER.debug(
            "Serving stale tile {}/{}/{} for layer {} (upstream unavailable).",
            z,
            x,
            y,
            layer.effectiveId());
        return Optional.of(toResult(layer, stale.staleData()));
      }
      if (cause instanceof UpstreamUnavailableException uu) {
        throw uu;
      }
      LOGGER.debug(
          "Failed to retrieve tile {}/{}/{} for layer {}", z, x, y, layer.effectiveId(), cause);
      throw new TileNotFoundException(cause);
    }
  }

  private static final int COMPRESSION_NONE = 0;
  private static final int COMPRESSION_GZIP = 2;
  private static final String MVT_CONTENT_TYPE = "application/x-protobuf";

  /**
   * Wraps cached bytes with their content type and compression. Vector layers serve MVT, gzipped
   * when the upstream stored them that way (the controller then sets {@code Content-Encoding});
   * image layers are sniffed from their magic bytes.
   */
  static TileResult toResult(Layer layer, byte[] data) {
    if (isGzip(data)) {
      return new TileResult(data, COMPRESSION_GZIP, MVT_CONTENT_TYPE);
    }
    if (layer.isVectorTiles()) {
      return new TileResult(data, COMPRESSION_NONE, MVT_CONTENT_TYPE);
    }
    return new TileResult(data, COMPRESSION_NONE, detectContentType(data));
  }

  static boolean isGzip(byte[] data) {
    return data.length >= 2 && (data[0] & 0xff) == 0x1f && (data[1] & 0xff) == 0x8b;
  }

  static String detectContentType(byte[] data) {
    if (data.length >= 3
        && (data[0] & 0xff) == 0xff
        && (data[1] & 0xff) == 0xd8
        && (data[2] & 0xff) == 0xff) {
      return "image/jpeg";
    }
    if (data.length >= 6
        && data[0] == 'G'
        && data[1] == 'I'
        && data[2] == 'F'
        && data[3] == '8'
        && (data[4] == '7' || data[4] == '9')
        && data[5] == 'a') {
      return "image/gif";
    }
    if (data.length >= 12
        && data[0] == 'R'
        && data[1] == 'I'
        && data[2] == 'F'
        && data[3] == 'F'
        && data[8] == 'W'
        && data[9] == 'E'
        && data[10] == 'B'
        && data[11] == 'P') {
      return "image/webp";
    }
    return "image/png";
  }
}
