package org.lockard.xyztilecache.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ContentSecurityPolicyTest {

  @Test
  void allowsTheKeycloakOriginForTokenRequests() {
    String csp = ContentSecurityPolicy.build("http://localhost:8080/realms/xyz-tile-cache");
    assertThat(csp)
        .contains("connect-src 'self' http://localhost:8080;")
        .contains("default-src 'self'")
        .contains("script-src 'self' 'wasm-unsafe-eval';")
        .contains("worker-src 'self';")
        .contains("style-src 'self' 'unsafe-inline';")
        .doesNotContain("'unsafe-eval'");
  }

  @Test
  void tokenModeAllowsOnlyThisOrigin() {
    assertThat(ContentSecurityPolicy.build("")).contains("connect-src 'self';");
    assertThat(ContentSecurityPolicy.build(null)).contains("connect-src 'self';");
  }

  @Test
  void originOfKeepsSchemeHostAndPort() {
    assertThat(ContentSecurityPolicy.originOf("https://sso.example.com/realms/x"))
        .isEqualTo("https://sso.example.com");
    assertThat(ContentSecurityPolicy.originOf("https://sso.example.com:8443/r"))
        .isEqualTo("https://sso.example.com:8443");
    assertThat(ContentSecurityPolicy.originOf("not a url")).isEmpty();
    assertThat(ContentSecurityPolicy.originOf("/relative")).isEmpty();
  }

  @Test
  void extraSourcesAreAppendedPerDirective() {
    Map<String, String> extra = new LinkedHashMap<>();
    extra.put("frame-ancestors", "https://portal.example.com");
    extra.put("SCRIPT_SRC", "https://cdn.example.com  'self'");
    extra.put("frameAncestors", "https://other.example.com");
    extra.put("object-src", "https://plugins.example.com");
    extra.put("upgrade-insecure-requests", "");
    String csp = ContentSecurityPolicy.build("", extra);
    assertThat(csp)
        .contains("frame-ancestors 'self' https://portal.example.com https://other.example.com;")
        .contains("script-src 'self' 'wasm-unsafe-eval' https://cdn.example.com;")
        .contains("object-src https://plugins.example.com;")
        .endsWith("; upgrade-insecure-requests");
  }

  @Test
  void rejectsUnknownDirectivesAndInjectedDirectives() {
    assertThatThrownBy(() -> ContentSecurityPolicy.build("", Map.of("scripts", "x")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("unknown CSP directive");
    assertThatThrownBy(
            () ->
                ContentSecurityPolicy.build(
                    "", Map.of("img-src", "https://a.example; script-src *")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("img-src");
    assertThatThrownBy(() -> ContentSecurityPolicy.build("", Map.of("img-src", "a.example, b")))
        .isInstanceOf(IllegalStateException.class);
  }
}
