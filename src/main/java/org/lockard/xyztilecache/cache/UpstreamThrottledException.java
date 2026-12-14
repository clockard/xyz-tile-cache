package org.lockard.xyztilecache.cache;

import java.time.Duration;

/** The source asked us to slow down (HTTP 429, or 503 with Retry-After). */
public class UpstreamThrottledException extends UpstreamUnavailableException {
  private final int status;
  private final Duration retryAfter;

  public UpstreamThrottledException(String message, int status, Duration retryAfter) {
    super(message);
    this.status = status;
    this.retryAfter = retryAfter;
  }

  public int status() {
    return status;
  }

  /** How long the source asked us to wait (capped by {@code xyz.upstream.maxRetryAfterSeconds}). */
  public Duration retryAfter() {
    return retryAfter;
  }
}
