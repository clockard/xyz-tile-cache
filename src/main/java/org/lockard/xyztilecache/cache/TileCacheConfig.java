package org.lockard.xyztilecache.cache;

import com.github.benmanes.caffeine.cache.CacheLoader;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.cache.CaffeineCacheMetrics;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.Tile;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The in-memory tile cache: byte-bounded ({@code xyz.tileCacheBytes}), loaded from disk or source.
 */
@Configuration
public class TileCacheConfig {

  @Bean
  static LoadingCache<Tile, CachedTile> tileCache(
      CacheLoader<Tile, CachedTile> cacheLoader,
      XyzConfiguration configuration,
      MeterRegistry meterRegistry) {
    LoadingCache<Tile, CachedTile> cache =
        Caffeine.newBuilder()
            .maximumWeight(configuration.getTileCacheBytes())
            .<Tile, CachedTile>weigher((k, v) -> v.data().length)
            .recordStats()
            .build(cacheLoader);
    CaffeineCacheMetrics.monitor(meterRegistry, cache, "xyz_tile_cache");
    return cache;
  }
}
