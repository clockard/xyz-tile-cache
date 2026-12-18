package org.lockard.xyztilecache.geocoder;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.cache.UpstreamThrottle;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.service.LayerAccessService;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;

class NominatimProxyTest {

  @TempDir Path dir;

  NominatimProxy proxy(XyzConfiguration config) {
    config.setBaseTileDirectory(dir.toString());
    GeocoderService geocoder = new GeocoderService(config, null, new LayerAccessService(config));
    return new NominatimProxy(
        config,
        new org.lockard.xyztilecache.service.HttpFetcher(config, new UpstreamThrottle(config)),
        geocoder);
  }

  @Test
  void disabledWithoutUrl() {
    NominatimProxy p = proxy(new XyzConfiguration());
    assertThat(p.enabled()).isFalse();
    assertThat(p.allowedFor(new TestingAuthenticationToken("u", "p", "ROLE_X"))).isFalse();
    assertThat(p.answer("search", Map.of("q", List.of("x")), "json", null)).isEmpty();
  }

  @Test
  void whoMayUseIt() {
    XyzConfiguration config = new XyzConfiguration();
    config.getGeocoder().getUpstream().setUrl("http://127.0.0.1:9");
    config.getGeocoder().getUpstream().setTimeoutSeconds(1);
    NominatimProxy p = proxy(config);
    TestingAuthenticationToken user = new TestingAuthenticationToken("u", "p", "ROLE_X");
    user.setAuthenticated(true);
    assertThat(p.allowedFor(user)).isTrue();
    assertThat(p.allowedFor(null)).isFalse();
    assertThat(
            p.allowedFor(
                new AnonymousAuthenticationToken(
                    "k", "anonymousUser", AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS"))))
        .isFalse();
    config.getGeocoder().getUpstream().setAnonymous(true);
    assertThat(p.allowedFor(null)).isTrue();
    // Unknown endpoints and an unreachable upstream give no answer.
    assertThat(p.answer("details", Map.of(), "json", null)).isEmpty();
    assertThat(p.answer("search", Map.of("q", List.of("x")), "json", "de")).isEmpty();
  }

  @Test
  void forwardsOnlyNominatimParametersInAStableOrder() {
    String q =
        NominatimProxy.query(
            Map.of(
                "q", List.of("Main St"),
                "key", List.of("xyz_secret"),
                "limit", List.of(" 5 "),
                "viewbox", List.of(""),
                "countrycodes", List.of()),
            "jsonv2",
            "fr");
    assertThat(q).isEqualTo("accept-language=fr&format=jsonv2&limit=5&q=Main+St");
    assertThat(NominatimProxy.query(Map.of("accept-language", List.of("de")), "json", "fr"))
        .isEqualTo("accept-language=de&format=json");
  }

  @Test
  void rateLimitRefusesLongWaits() {
    XyzConfiguration config = new XyzConfiguration();
    config.getGeocoder().getUpstream().setUrl("http://127.0.0.1:9");
    config.getGeocoder().getUpstream().setMinIntervalMs(60_000);
    config.getGeocoder().getUpstream().setMaxWaitMs(0);
    NominatimProxy p = proxy(config);
    assertThat(p.awaitSlot()).isTrue();
    assertThat(p.awaitSlot()).isFalse();
    config.getGeocoder().getUpstream().setMinIntervalMs(100);
    config.getGeocoder().getUpstream().setMaxWaitMs(120_000);
    NominatimProxy q = proxy(config);
    long start = System.nanoTime();
    assertThat(q.awaitSlot()).isTrue();
    assertThat(q.awaitSlot()).isTrue();
    assertThat((System.nanoTime() - start) / 1_000_000).isGreaterThanOrEqualTo(90);
  }
}
