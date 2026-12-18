package org.lockard.xyztilecache.cache;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * Evenly spaced requests: each caller reserves the next free slot, one interval after the last.
 * Used for per-layer and per-host tile rates ({@link UpstreamThrottle}) and the geocoder's upstream
 * services (Nominatim, Overpass).
 */
public final class RateLimiter {

  private final long intervalNanos;
  private long nextFree = System.nanoTime();

  private RateLimiter(long intervalNanos) {
    this.intervalNanos = Math.max(0, intervalNanos);
  }

  /** {@code rate} requests per second. */
  public static RateLimiter perSecond(double rate) {
    return new RateLimiter((long) (TimeUnit.SECONDS.toNanos(1) / rate));
  }

  /** One request per {@code interval}. */
  public static RateLimiter every(Duration interval) {
    return new RateLimiter(interval.toNanos());
  }

  long intervalNanos() {
    return intervalNanos;
  }

  /** Nanoseconds to wait before the reserved slot, or -1 (nothing reserved) past {@code max}. */
  public synchronized long reserve(long maxWaitNanos) {
    long now = System.nanoTime();
    long start = Math.max(now, nextFree);
    long wait = start - now;
    if (wait > maxWaitNanos) {
      return -1;
    }
    nextFree = start + intervalNanos;
    return wait;
  }

  /**
   * Waits for a slot at most {@code maxWait}; false (without waiting or reserving) if the next one
   * is further away.
   */
  public boolean await(Duration maxWait) throws InterruptedException {
    long wait = reserve(maxWait.toNanos());
    if (wait < 0) return false;
    if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait);
    return true;
  }
}
