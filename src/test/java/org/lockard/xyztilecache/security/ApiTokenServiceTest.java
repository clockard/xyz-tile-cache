package org.lockard.xyztilecache.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.store.ApiTokenStore;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import tools.jackson.databind.json.JsonMapper;

class ApiTokenServiceTest {

  @TempDir Path dir;

  private XyzConfiguration configuration;
  private ApiTokenStore store;
  private MutableClock clock;
  private ApiTokenService service;

  @BeforeEach
  void setUp() throws Exception {
    configuration = new XyzConfiguration();
    configuration.setBaseTileDirectory(dir.toString());
    store = new ApiTokenStore(configuration, JsonMapper.builder().build());
    store.init();
    clock = new MutableClock(Instant.parse("2026-12-13T00:00:00Z"));
    service = new ApiTokenService(configuration, store, clock);
  }

  @AfterEach
  void tearDown() throws Exception {
    store.close();
  }

  private static Authentication user(String name, String... roles) {
    Jwt jwt =
        Jwt.withTokenValue("t")
            .header("alg", "none")
            .subject("sub-" + name)
            .claim("preferred_username", name)
            .claim("groups", List.of("g1"))
            .build();
    return new JwtAuthenticationToken(
        jwt,
        java.util.Arrays.stream(roles).map(SimpleGrantedAuthority::new).toList(),
        "sub-" + name);
  }

  @Test
  void expiresAndRecordsLastUse() throws Exception {
    String token = service.create(user("ann", "ROLE_ADMIN"), "t", 2).token();
    Authentication auth = service.authenticate(token).orElseThrow();
    assertThat(auth.getName()).isEqualTo("sub-ann");
    assertThat(ApiTokenService.isApiToken(auth)).isTrue();
    assertThat(auth.getAuthorities()).extracting(Object::toString).containsExactly("ROLE_ADMIN");
    Jwt jwt = ((JwtAuthenticationToken) auth).getToken();
    assertThat(jwt.getClaimAsString("preferred_username")).isEqualTo("ann");
    assertThat(jwt.getClaimAsStringList("groups")).containsExactly("g1");
    assertThat(jwt.getClaimAsMap("realm_access")).isEqualTo(Map.of("roles", List.of("admin")));

    service.flushLastUsed();
    assertThat(store.list().getFirst().lastUsedAt()).isEqualTo(clock.instant());

    clock.advance(Duration.ofDays(2));
    assertThat(service.authenticate(token)).isEmpty();
    assertThat(ApiTokenService.isApiToken(user("x"))).isFalse();
  }

  @Test
  void neverExpiringTokensOnlyWithoutAMaximum() throws Exception {
    assertThatThrownBy(() -> service.create(user("b"), "t", 0))
        .isInstanceOf(IllegalArgumentException.class);
    configuration.getAuth().getApiTokens().setMaxLifetimeDays(0);
    String token = service.create(user("b"), "t", 0).token();
    clock.advance(Duration.ofDays(5000));
    assertThat(service.authenticate(token)).isPresent();
  }

  @Test
  void perUserLimitAndDisabling() throws Exception {
    configuration.getAuth().getApiTokens().setMaxPerUser(1);
    String token = service.create(user("c"), "one", null).token();
    assertThatThrownBy(() -> service.create(user("c"), "two", null))
        .hasMessageContaining("revoke one first");
    service.create(user("d"), "other user", null);
    configuration.getAuth().getApiTokens().setEnabled(false);
    assertThat(service.authenticate(token)).isEmpty();
  }

  private static final class MutableClock extends Clock {
    private Instant now;

    MutableClock(Instant now) {
      this.now = now;
    }

    void advance(Duration d) {
      now = now.plus(d);
    }

    @Override
    public java.time.ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }
}
