package org.lockard.xyztilecache.model;

import java.time.Clock;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Holds in-memory-only runtime state for a layer: request statistics and circuit-breaker.
 *
 * <p>What a layer holds <em>on disk</em> is not here — that outlives the process and belongs to
 * {@link org.lockard.xyztilecache.store.TileInventoryStore}.
 */
public class LayerRuntimeState {

  private static final Logger LOGGER = LoggerFactory.getLogger(LayerRuntimeState.class);

  private final AtomicLong tilesServed = new AtomicLong();
  private final AtomicLong upstreamRequests = new AtomicLong();
  private final AtomicLong upstreamThrottled = new AtomicLong();
  private final AtomicReference<Block> sourceBlock = new AtomicReference<>();

  // ── Stats ─────────────────────────────────────────────────────────────────

  public long getTilesServed() {
    return tilesServed.get();
  }

  public void incrementTilesServed() {
    tilesServed.incrementAndGet();
  }

  /** Requests sent to the layer's source by this instance. */
  public long getUpstreamRequests() {
    return upstreamRequests.get();
  }

  public void incrementUpstreamRequests() {
    upstreamRequests.incrementAndGet();
  }

  /** Responses where the source asked us to slow down (HTTP 429, or 503 with Retry-After). */
  public long getUpstreamThrottled() {
    return upstreamThrottled.get();
  }

  // ── Circuit breaker ───────────────────────────────────────────────────────

  public void sourceFailed() {
    sourceFailed(Clock.systemUTC());
  }

  public void sourceFailed(Clock clock) {
    sourceBlock.updateAndGet(b -> b == null ? Block.defaultBlock(clock) : b.increase(clock));
  }

  /**
   * The source asked us to back off ({@code Retry-After}): block it for that long. A failure after
   * the block doubles from there, as usual.
   */
  public void sourceThrottled(java.time.Duration retryAfter) {
    sourceThrottled(retryAfter, Clock.systemUTC());
  }

  public void sourceThrottled(java.time.Duration retryAfter, Clock clock) {
    upstreamThrottled.incrementAndGet();
    long ms = Math.max(Block.DEFAULT_BLOCK_MS, retryAfter.toMillis());
    sourceBlock.updateAndGet(
        b -> b != null && b.expiration() > clock.millis() + ms ? b : new Block(clock.millis(), ms));
  }

  public void sourceSucceeded() {
    sourceBlock.set(null);
  }

  /** Forgets the block: the layer now has a different source, which has not failed yet. */
  public void resetBreaker() {
    sourceBlock.set(null);
  }

  public Layer.RequestStrategy requestStrategy() {
    return requestStrategy(Clock.systemUTC());
  }

  public Layer.RequestStrategy requestStrategy(Clock clock) {
    Block block = sourceBlock.get();
    if (block == null) {
      return Layer.RequestStrategy.PROCEED;
    } else if (clock.millis() < block.expiration()) {
      LOGGER.debug("Source is blocked for {} ms.", block.expiration() - clock.millis());
      return Layer.RequestStrategy.BLOCK;
    } else {
      return Layer.RequestStrategy.RETRY;
    }
  }

  private record Block(long start, long duration) {
    private static final int DEFAULT_BLOCK_MS = 100;
    private static final int MAX_BLOCK_MS = 60_000;

    static Block defaultBlock(Clock clock) {
      return new Block(clock.millis(), DEFAULT_BLOCK_MS);
    }

    Block increase(Clock clock) {
      // A Retry-After block may already be longer than the exponential cap; never shorten it.
      return new Block(clock.millis(), Math.max(duration, Math.min(duration * 2, MAX_BLOCK_MS)));
    }

    long expiration() {
      return start + duration;
    }
  }
}
