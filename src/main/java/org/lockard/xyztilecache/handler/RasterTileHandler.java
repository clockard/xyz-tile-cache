package org.lockard.xyztilecache.handler;

import com.github.benmanes.caffeine.cache.LoadingCache;
import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import org.lockard.xyztilecache.cache.StaleTileException;
import org.lockard.xyztilecache.cache.TileAccessRecorder;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.LayerChangedEvent;
import org.lockard.xyztilecache.model.Tile;
import org.lockard.xyztilecache.model.TileFormat;
import org.lockard.xyztilecache.model.TileResult;
import org.lockard.xyztilecache.style.StyleSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
public class RasterTileHandler {

  private static final Logger LOGGER = LoggerFactory.getLogger(RasterTileHandler.class);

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
      // No tile is TileNotFoundException (unchecked, so Caffeine does not wrap it); a failed source
      // is TileSourceException, a blocked one UpstreamUnavailableException.
      if (cause instanceof IOException io) {
        throw io;
      }
      throw new IOException(
          "Failed to load tile %d/%d/%d of layer %s".formatted(z, x, y, layer.effectiveId()),
          cause);
    }
  }

  private static final String MVT_CONTENT_TYPE = TileFormat.MVT.contentType();

  /**
   * Wraps cached bytes with their content type and compression. Vector layers serve MVT, gzipped
   * when the upstream stored them that way (the controller then sets {@code Content-Encoding});
   * image layers are sniffed from their magic bytes.
   */
  static TileResult toResult(Layer layer, byte[] data) {
    if (TileFormat.isGzip(data)) {
      return new TileResult(data, true, MVT_CONTENT_TYPE);
    }
    if (layer.isVectorTiles()) {
      return new TileResult(data, false, MVT_CONTENT_TYPE);
    }
    return new TileResult(data, false, detectContentType(data));
  }

  static String detectContentType(byte[] data) {
    return TileFormat.sniffImage(data).orElse(TileFormat.PNG).contentType();
  }

  /** Tiles of a layer whose content changed (and of its STYLE sub-sources) leave memory. */
  @EventListener
  void onLayerChanged(LayerChangedEvent event) {
    if (!event.contentChanged()) {
      return;
    }
    // A STYLE layer's sub-source tiles are keyed "{layerId}/sources/{dir}".
    String subSources = event.layerId() + StyleSource.SEPARATOR;
    tileCache
        .asMap()
        .keySet()
        .removeIf(t -> t.layerId().equals(event.layerId()) || t.layerId().startsWith(subSources));
  }
}
