package org.lockard.xyztilecache.cache;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class RetryAfterTest {

  @Test
  void parsesSecondsAndHttpDates() {
    Instant now = Instant.parse("2026-12-13T10:00:00Z");
    assertThat(RetryAfter.parse("120", now)).contains(Duration.ofSeconds(120));
    assertThat(RetryAfter.parse("Sun, 13 Dec 2026 10:01:00 GMT", now))
        .contains(Duration.ofSeconds(60));
    assertThat(RetryAfter.parse("Sun, 13 Dec 2026 09:00:00 GMT", now)).contains(Duration.ZERO);
    assertThat(RetryAfter.parse("soon", now)).isEmpty();
    assertThat(RetryAfter.parse(null, now)).isEmpty();
    assertThat(RetryAfter.parse("-5", now)).isEmpty();
  }

  @Test
  void limiterSpacesReservations() {
    UpstreamThrottle.Limiter limiter = new UpstreamThrottle.Limiter(10);
    assertThat(limiter.reserve(0)).isZero();
    // The next slot is ~100 ms away: refused within 10 ms, granted within a second.
    assertThat(limiter.reserve(Duration.ofMillis(10).toNanos())).isEqualTo(-1);
    assertThat(limiter.reserve(Duration.ofSeconds(1).toNanos()))
        .isBetween(Duration.ofMillis(50).toNanos(), Duration.ofMillis(100).toNanos());
  }
}
