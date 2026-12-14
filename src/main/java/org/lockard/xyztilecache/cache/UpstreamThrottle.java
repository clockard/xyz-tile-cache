package org.lockard.xyztilecache.cache;

import java.net.URI;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.lockard.xyztilecache.XyzTileCacheApplication;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.LayerPolicy;
import org.springframework.stereotype.Component;

/**
 * Upstream politeness: per-layer and per-host request rates, per-layer concurrency, and the
 * User-Agent the cache identifies itself with.
 *
 * <p>Map requests wait at most {@code xyz.upstream.maxWaitMillis} for a slot and are then answered
 * as unavailable; bulk work (preloads, marked with {@link #bulk}) always waits, so a preload simply
 * runs at the allowed rate.
 */
@Component
public class UpstreamThrottle {

  private static final ThreadLocal<Boolean> BULK = ThreadLocal.withInitial(() -> false);

  private final XyzConfiguration configuration;
  private final String defaultUserAgent;
  private final Map<String, Limiter> layerRates = new ConcurrentHashMap<>();
  private final Map<String, Limiter> hostRates = new ConcurrentHashMap<>();
  private final Map<String, Gate> layerGates = new ConcurrentHashMap<>();

  public UpstreamThrottle(XyzConfiguration configuration) {
    this.configuration = configuration;
    this.defaultUserAgent = defaultUserAgent(configuration.getUpstream().getContact());
  }

  /** Runs {@code work} as bulk work: rate limits make it wait instead of failing. */
  public static <T> T bulk(Callable<T> work) throws Exception {
    boolean previous = BULK.get();
    BULK.set(true);
    try {
      return work.call();
    } finally {
      BULK.set(previous);
    }
  }

  /** True while the current thread runs bulk work. */
  public static boolean isBulk() {
    return BULK.get();
  }

  /** The User-Agent for upstream requests: configured, else {@code xyz-tile-cache/<version>}. */
  public String userAgent() {
    String configured = configuration.getUpstream().getUserAgent();
    return configured == null || configured.isBlank() ? defaultUserAgent : configured;
  }

  static String defaultUserAgent(String contact) {
    String version = XyzTileCacheApplication.class.getPackage().getImplementationVersion();
    String ua = "xyz-tile-cache/" + (version == null ? "dev" : version);
    return contact == null || contact.isBlank() ? ua : ua + " (+" + contact.trim() + ")";
  }

  /**
   * Waits for a request slot for {@code layer} at {@code uri}'s host. Close the returned permit
   * once the response has been read.
   *
   * @throws UpstreamUnavailableException when a map request would wait too long
   */
  public Permit acquire(Layer layer, URI uri)
      throws UpstreamUnavailableException, InterruptedException {
    long maxWaitNanos =
        isBulk()
            ? Long.MAX_VALUE
            : TimeUnit.MILLISECONDS.toNanos(
                Math.max(0, configuration.getUpstream().getMaxWaitMillis()));
    long deadline = saturatedAdd(System.nanoTime(), maxWaitNanos);
    LayerPolicy policy = layer.effectivePolicy();
    String layerId = layer.effectiveId();

    Gate gate = null;
    if (policy.maxConcurrentRequests() != null) {
      int size = policy.maxConcurrentRequests();
      gate =
          layerGates.compute(layerId, (k, g) -> g != null && g.size == size ? g : new Gate(size));
      if (!gate.semaphore.tryAcquire(remaining(deadline), TimeUnit.NANOSECONDS)) {
        throw throttled(layerId);
      }
    }
    try {
      String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
      Double hostRate = configuration.getUpstream().getHostLimits().get(host);
      if (hostRate != null && hostRate > 0) {
        reserve(hostRates, host, hostRate, deadline, layerId);
      }
      if (policy.maxRequestsPerSecond() != null) {
        reserve(layerRates, layerId, policy.maxRequestsPerSecond(), deadline, layerId);
      }
    } catch (UpstreamUnavailableException | InterruptedException | RuntimeException e) {
      if (gate != null) gate.semaphore.release();
      throw e;
    }
    Gate held = gate;
    return () -> {
      if (held != null) held.semaphore.release();
    };
  }

  private static void reserve(
      Map<String, Limiter> limiters, String key, double rate, long deadline, String layerId)
      throws UpstreamUnavailableException, InterruptedException {
    Limiter limiter =
        limiters.compute(key, (k, l) -> l != null && l.rate == rate ? l : new Limiter(rate));
    long wait = limiter.reserve(remaining(deadline));
    if (wait < 0) {
      throw throttled(layerId);
    }
    if (wait > 0) {
      TimeUnit.NANOSECONDS.sleep(wait);
    }
  }

  private static UpstreamUnavailableException throttled(String layerId) {
    return new UpstreamUnavailableException(
        "Source for layer %s is rate limited; try again shortly.".formatted(layerId));
  }

  private static long remaining(long deadline) {
    return Math.max(0, deadline - System.nanoTime());
  }

  private static long saturatedAdd(long a, long b) {
    long r = a + b;
    return ((a ^ r) & (b ^ r)) < 0 ? Long.MAX_VALUE : r;
  }

  /** Releases a request slot. */
  @FunctionalInterface
  public interface Permit extends AutoCloseable {
    @Override
    void close();
  }

  private static final class Gate {
    final int size;
    final Semaphore semaphore;

    Gate(int size) {
      this.size = size;
      this.semaphore = new Semaphore(size, true);
    }
  }

  /** Evenly spaced requests: each one reserves the next free slot, {@code 1/rate} apart. */
  static final class Limiter {
    final double rate;
    private final long intervalNanos;
    private long nextFree = System.nanoTime();

    Limiter(double rate) {
      this.rate = rate;
      this.intervalNanos = (long) (TimeUnit.SECONDS.toNanos(1) / rate);
    }

    /** Nanoseconds to wait before the reserved slot, or -1 (nothing reserved) past {@code max}. */
    synchronized long reserve(long maxWaitNanos) {
      long now = System.nanoTime();
      long start = Math.max(now, nextFree);
      long wait = start - now;
      if (wait > maxWaitNanos) {
        return -1;
      }
      nextFree = start + intervalNanos;
      return wait;
    }
  }
}
