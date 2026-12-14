package org.lockard.xyztilecache.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * How a layer may use its upstream source and the disk. Every field is optional; null means "use
 * the default" (no limit, preloads allowed, the global cache quota).
 *
 * @param preloadAllowed false forbids bulk downloads (preloads, startup bounding boxes) of the
 *     layer, e.g. for {@code tile.openstreetmap.org}, whose tile usage policy forbids them. Tiles
 *     viewed on the map are still fetched and cached.
 * @param maxRequestsPerSecond most upstream tile requests per second for this layer
 * @param maxConcurrentRequests most upstream tile requests in flight at once for this layer
 * @param maxCacheBytes disk quota for this layer's cached tiles; the least recently used tiles are
 *     evicted past it. 0 = unlimited; null = {@code xyz.cache.defaultLayerMaxBytes}
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record LayerPolicy(
    @JsonProperty("preloadAllowed") Boolean preloadAllowed,
    @JsonProperty("maxRequestsPerSecond") Double maxRequestsPerSecond,
    @JsonProperty("maxConcurrentRequests") Integer maxConcurrentRequests,
    @JsonProperty("maxCacheBytes") Long maxCacheBytes) {

  public static final LayerPolicy DEFAULT = new LayerPolicy(null, null, null, null);

  public LayerPolicy {
    if (maxRequestsPerSecond != null && !(maxRequestsPerSecond > 0)) {
      throw new IllegalArgumentException("policy.maxRequestsPerSecond must be greater than 0.");
    }
    if (maxConcurrentRequests != null && maxConcurrentRequests < 1) {
      throw new IllegalArgumentException("policy.maxConcurrentRequests must be at least 1.");
    }
    if (maxCacheBytes != null && maxCacheBytes < 0) {
      throw new IllegalArgumentException("policy.maxCacheBytes must not be negative.");
    }
  }

  /** {@code policy} itself, or {@link #DEFAULT} when null. */
  public static LayerPolicy orDefault(LayerPolicy policy) {
    return policy == null ? DEFAULT : policy;
  }

  /** Null when every field is unset, so layers without a policy keep writing no "policy" key. */
  public static LayerPolicy orNull(LayerPolicy policy) {
    return policy == null || policy.equals(DEFAULT) ? null : policy;
  }

  @JsonIgnore
  public boolean isPreloadAllowed() {
    return preloadAllowed == null || preloadAllowed;
  }

  /** Copy with {@code maxCacheBytes} replaced. */
  public LayerPolicy withMaxCacheBytes(Long bytes) {
    return new LayerPolicy(preloadAllowed, maxRequestsPerSecond, maxConcurrentRequests, bytes);
  }
}
