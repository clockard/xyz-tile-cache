package org.lockard.xyztilecache.elevation;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.lockard.xyztilecache.cache.UpstreamTileNotFoundException;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.handler.TileNotFoundException;
import org.lockard.xyztilecache.handler.TileSourceHandler;
import org.lockard.xyztilecache.handler.TileSourceHandlerRegistry;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.LayerChangedEvent;
import org.lockard.xyztilecache.model.LocalLayer;
import org.lockard.xyztilecache.model.TileResult;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/**
 * Decoded DEM tiles for elevation queries and terrain meshes. Tile bytes come through the layer's
 * normal {@link TileSourceHandler}, so they are fetched, cached on disk, preloaded, exported and
 * served offline exactly like the PNG/WebP tiles a map client would request; this service only
 * keeps a byte-bounded memory cache of the decoded float grids on top.
 */
@Service
public class DemTileService {

  /** Missing tiles are remembered briefly so a burst of queries does not hammer the source. */
  private static final Duration MISSING_TTL = Duration.ofMinutes(5);

  private static final Duration GRID_TTL = Duration.ofHours(6);

  private final TileSourceHandlerRegistry registry;
  private final XyzConfiguration configuration;
  private final Cache<String, Optional<DemGrid>> grids;

  /** Edge length in pixels of each layer's tiles, learned from the tiles decoded so far. */
  private final Map<String, Integer> tileSizes = new ConcurrentHashMap<>();

  public DemTileService(TileSourceHandlerRegistry registry, XyzConfiguration configuration) {
    this.registry = registry;
    this.configuration = configuration;
    this.grids =
        Caffeine.newBuilder()
            .maximumWeight(Math.max(1, configuration.getElevation().getDecodedCacheBytes()))
            .<String, Optional<DemGrid>>weigher(
                (k, v) -> v.map(DemGrid::bytes).orElse(64) + k.length() * 2)
            .expireAfter(
                new Expiry<String, Optional<DemGrid>>() {
                  @Override
                  public long expireAfterCreate(String key, Optional<DemGrid> value, long now) {
                    return (value.isPresent() ? GRID_TTL : MISSING_TTL).toNanos();
                  }

                  @Override
                  public long expireAfterUpdate(
                      String key, Optional<DemGrid> value, long now, long current) {
                    return expireAfterCreate(key, value, now);
                  }

                  @Override
                  public long expireAfterRead(
                      String key, Optional<DemGrid> value, long now, long current) {
                    return current;
                  }
                })
            .build();
  }

  /**
   * Decoded heights of tile {@code z/x/y} (XYZ order) of a DEM layer; empty when the source has no
   * such tile.
   *
   * @throws IllegalArgumentException if {@code layer} has no elevation encoding
   * @throws IOException if the source is unreachable or the tile is not a readable DEM image
   */
  public Optional<DemGrid> grid(Layer layer, int z, int x, int y) throws IOException {
    DemEncoding encoding =
        layer
            .demEncoding()
            .orElseThrow(
                () -> new IllegalArgumentException(layer.effectiveId() + " is not a DEM layer."));
    int n = 1 << z;
    if (z < 0 || x < 0 || y < 0 || x >= n || y >= n) {
      return Optional.empty();
    }
    String key = layer.effectiveId() + "/" + z + "/" + x + "/" + y;
    try {
      return grids.get(key, k -> load(layer, encoding, z, x, y));
    } catch (UncheckedIOException e) {
      throw e.getCause();
    }
  }

  private Optional<DemGrid> load(Layer layer, DemEncoding encoding, int z, int x, int y) {
    TileSourceHandler handler =
        registry
            .getHandler(layer.sourceType())
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        "No tile handler for " + layer.sourceType() + " layers."));
    Optional<TileResult> tile;
    try {
      tile = handler.getTile(layer, z, x, y);
    } catch (TileNotFoundException e) {
      if (isAbsent(layer, e)) {
        return Optional.empty();
      }
      // A timeout or upstream error is not "no terrain here": fail the request instead of caching
      // a hole (or a flat sea-level mesh) for the tile.
      throw new UncheckedIOException(
          new IOException(
              "DEM tile %d/%d/%d of %s unavailable.".formatted(z, x, y, layer.effectiveId()), e));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    if (tile.isEmpty() || tile.get().data() == null || tile.get().data().length == 0) {
      return Optional.empty();
    }
    try {
      DemGrid grid = DemTileDecoder.decode(tile.get().data(), encoding);
      tileSizes.put(layer.effectiveId(), grid.size());
      return Optional.of(grid);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Whether a failed tile load means the tile does not exist: the source answered 404, the layer is
   * disk-only, or offline mode only has what is on disk.
   */
  private boolean isAbsent(Layer layer, TileNotFoundException e) {
    if (layer instanceof LocalLayer || configuration.isOffline()) {
      return true;
    }
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof UpstreamTileNotFoundException) {
        return true;
      }
    }
    return e.getCause() == null;
  }

  /** Drops a layer's decoded tiles when its source, encoding or contents change. */
  @EventListener
  public void onLayerChanged(LayerChangedEvent event) {
    if (event.kind() == LayerChangedEvent.Kind.UPDATED_METADATA) {
      return;
    }
    String prefix = event.layerName() + "/";
    grids.asMap().keySet().removeIf(k -> k.startsWith(prefix));
    tileSizes.remove(event.layerName());
  }

  /** The tile size of a layer as seen in decoded tiles; empty until one has been decoded. */
  public Optional<Integer> knownTileSize(String layerId) {
    return Optional.ofNullable(tileSizes.get(layerId));
  }
}
