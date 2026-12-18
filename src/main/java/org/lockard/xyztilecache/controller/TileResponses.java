package org.lockard.xyztilecache.controller;

import java.util.Optional;
import org.lockard.xyztilecache.cache.LayerRuntimeRegistry;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.TileResult;
import org.lockard.xyztilecache.style.StyleSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

/**
 * How every tile endpoint checks coordinates and answers: {@code /tilesZYX}, {@code /tilesZXY} and
 * a STYLE layer's {@code /layers/{id}/sources/{dir}/...}. One place for the range rules, the
 * headers, the cache policy and the served-tile count.
 */
@Component
class TileResponses {

  private static final long IMMUTABLE_MAX_AGE_SECONDS = 31_536_000L;
  private static final int MAX_SUPPORTED_ZOOM = 30;

  private final LayerRuntimeRegistry runtime;
  private final XyzConfiguration configuration;

  TileResponses(LayerRuntimeRegistry runtime, XyzConfiguration configuration) {
    this.runtime = runtime;
    this.configuration = configuration;
  }

  /**
   * True when {@code z/x/y} is not a tile of the world grid. Such requests are answered 404 before
   * they reach a handler: garbage must not cause upstream fetches, whose failures would feed the
   * layer's circuit breaker.
   */
  static boolean isOutsideGrid(int z, int x, int y) {
    return z < 0 || z > MAX_SUPPORTED_ZOOM || x < 0 || y < 0 || x >= (1L << z) || y >= (1L << z);
  }

  /** 204 for no content, else the tile with its content type, encoding and cache policy. */
  ResponseEntity<byte[]> respond(Layer layer, Optional<TileResult> result, boolean rendered) {
    if (result.isEmpty()) {
      return ResponseEntity.noContent().build();
    }
    runtime.state(layer.effectiveId()).incrementTilesServed();
    TileResult tile = result.get();
    HttpHeaders headers = new HttpHeaders();
    headers.add(HttpHeaders.CONTENT_TYPE, tile.contentType());
    headers.add(HttpHeaders.CACHE_CONTROL, cacheControl(layer, rendered));
    if (tile.gzipped()) {
      headers.add(HttpHeaders.CONTENT_ENCODING, "gzip");
    }
    return new ResponseEntity<>(tile.data(), headers, HttpStatus.OK);
  }

  private String cacheControl(Layer layer, boolean rendered) {
    String visibility = layer.isPublic() ? "public" : "private";
    if (rendered) {
      // Short-lived: rendered tiles change as soon as their style or source data does.
      return visibility + ", max-age=" + Math.max(0, configuration.getRender().getMaxAgeSeconds());
    }
    int expirationMinutes = layer.tileExpirationMinutes();
    // A STYLE layer's PMTiles sub-source is a cache of the style's source, which a refresh may
    // change: only a layer's own data is immutable.
    boolean ownData =
        layer.storesOwnTiles() && StyleSource.parseCompositeId(layer.effectiveId()).isEmpty();
    if (expirationMinutes == 0 && ownData) {
      return visibility + ", immutable, max-age=" + IMMUTABLE_MAX_AGE_SECONDS;
    }
    long maxAge =
        expirationMinutes > 0
            ? expirationMinutes * 60L
            : configuration.getDefaultCacheMaxAgeSeconds();
    return visibility + ", max-age=" + maxAge;
  }
}
