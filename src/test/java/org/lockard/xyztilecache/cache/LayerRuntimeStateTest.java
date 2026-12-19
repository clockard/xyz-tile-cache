package org.lockard.xyztilecache.cache;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/** The per-layer circuit breaker. */
class LayerRuntimeStateTest {

  @Test
  void sourceNotBlocked() {
    final var state = new LayerRuntimeState();
    assertThat(state.requestStrategy()).isEqualTo(RequestStrategy.PROCEED);
  }

  @Test
  void sourceBlocked() {
    final var state = new LayerRuntimeState();
    final Clock now = Clock.fixed(Instant.ofEpochMilli(1000), ZoneOffset.UTC);
    state.sourceFailed(now);
    assertThat(state.requestStrategy(now)).isEqualTo(RequestStrategy.BLOCK);
  }

  @Test
  void sourceUnblockedAfterSuccess() {
    final var state = new LayerRuntimeState();
    final Clock now = Clock.fixed(Instant.ofEpochMilli(1000), ZoneOffset.UTC);
    state.sourceFailed(now);
    state.sourceSucceeded();
    assertThat(state.requestStrategy(now)).isEqualTo(RequestStrategy.PROCEED);
  }

  @Test
  void retrySourceAfterBlockExpires() {
    final var state = new LayerRuntimeState();
    final Clock now = Clock.fixed(Instant.ofEpochMilli(1000), ZoneOffset.UTC);
    state.sourceFailed(now);
    final Clock later = Clock.fixed(Instant.ofEpochMilli(1200), ZoneOffset.UTC);
    assertThat(state.requestStrategy(later)).isEqualTo(RequestStrategy.RETRY);
  }

  @Test
  void consecutiveFailuresIncreaseBlockDuration() {
    final var state = new LayerRuntimeState();
    final Clock now = Clock.fixed(Instant.ofEpochMilli(1000), ZoneOffset.UTC);
    state.sourceFailed(now);
    state.sourceFailed(now);
    state.sourceFailed(now);
    final Clock later = Clock.fixed(Instant.ofEpochMilli(1250), ZoneOffset.UTC);
    assertThat(state.requestStrategy(later)).isEqualTo(RequestStrategy.BLOCK);
  }
}
