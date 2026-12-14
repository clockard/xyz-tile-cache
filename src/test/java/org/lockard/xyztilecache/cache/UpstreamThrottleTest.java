package org.lockard.xyztilecache.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.lockard.xyztilecache.TestLayers;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.LayerPolicy;
import org.lockard.xyztilecache.model.XyzLayer;

class UpstreamThrottleTest {

  private static XyzLayer layer(LayerPolicy policy) {
    return new XyzLayer(
        "l",
        "l",
        "https://t.example/{z}/{x}/{y}.png",
        null,
        22,
        0,
        0,
        List.of(),
        List.of(),
        Map.of(),
        null,
        null,
        policy);
  }

  private static final URI URI_ = URI.create("https://T.example/1/2/3.png");

  @Test
  void concurrencyGateRefusesMapRequestsButBulkWaits() throws Exception {
    XyzConfiguration config = new XyzConfiguration();
    config.getUpstream().setMaxWaitMillis(20);
    UpstreamThrottle throttle = new UpstreamThrottle(config);
    XyzLayer one = layer(new LayerPolicy(null, null, 1, null));

    UpstreamThrottle.Permit held = throttle.acquire(one, URI_);
    assertThatThrownBy(() -> throttle.acquire(one, URI_))
        .isInstanceOf(UpstreamUnavailableException.class)
        .hasMessageContaining("rate limited");

    Thread releaser =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    Thread.sleep(100);
                  } catch (InterruptedException ignored) {
                  }
                  held.close();
                });
    UpstreamThrottle.Permit bulk = UpstreamThrottle.bulk(() -> throttle.acquire(one, URI_));
    assertThat(UpstreamThrottle.isBulk()).isFalse();
    bulk.close();
    releaser.join();
  }

  @Test
  void hostLimitIsSharedAndCaseInsensitive() throws Exception {
    XyzConfiguration config = new XyzConfiguration();
    config.getUpstream().setMaxWaitMillis(0);
    config.getUpstream().setHostLimits(Map.of("t.example", 1.0));
    UpstreamThrottle throttle = new UpstreamThrottle(config);

    throttle.acquire(TestLayers.xyz("x", "https://t.example/{z}/{x}/{y}.png"), URI_).close();
    // A second layer on the same host shares the slot: refused within the second.
    assertThatThrownBy(
            () -> throttle.acquire(TestLayers.xyz("y", "https://t.example/{z}/{x}/{y}.png"), URI_))
        .isInstanceOf(UpstreamUnavailableException.class);
    // Another host is unaffected.
    throttle
        .acquire(
            TestLayers.xyz("z", "https://o.example/{z}/{x}/{y}.png"),
            URI.create("https://o.example/1/1/1.png"))
        .close();
  }

  @Test
  void userAgentDefaultsAndOverrides() {
    XyzConfiguration config = new XyzConfiguration();
    assertThat(new UpstreamThrottle(config).userAgent()).startsWith("xyz-tile-cache/");
    config.getUpstream().setContact("ops@example.org");
    assertThat(new UpstreamThrottle(config).userAgent()).endsWith("(+ops@example.org)");
    config.getUpstream().setUserAgent("custom/1");
    assertThat(new UpstreamThrottle(config).userAgent()).isEqualTo("custom/1");
  }

  @Test
  void policyValidation() {
    assertThatThrownBy(() -> new LayerPolicy(null, 0.0, null, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new LayerPolicy(null, null, 0, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new LayerPolicy(null, null, null, -1L))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(LayerPolicy.orNull(LayerPolicy.DEFAULT)).isNull();
    assertThat(LayerPolicy.DEFAULT.isPreloadAllowed()).isTrue();
  }
}
