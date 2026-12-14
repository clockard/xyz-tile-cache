package org.lockard.xyztilecache.security;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.oauth2.server.resource.web.BearerTokenAuthenticationEntryPoint;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

  private static final Logger LOGGER = LoggerFactory.getLogger(SecurityConfig.class);

  private final XyzConfiguration configuration;
  private final String contentSecurityPolicy;
  private final ApiTokenService apiTokens;

  public SecurityConfig(
      XyzConfiguration configuration,
      @Value("${spring.security.oauth2.resourceserver.jwt.issuer-uri:}") String issuerUri,
      ApiTokenService apiTokens) {
    this.configuration = configuration;
    this.apiTokens = apiTokens;
    XyzConfiguration.Csp csp = configuration.getSecurity().getCsp();
    this.contentSecurityPolicy =
        csp.isEnabled() ? contentSecurityPolicy(issuerUri, csp.getExtra()) : null;
    if (!csp.isEnabled()) {
      LOGGER.info("Content-Security-Policy disabled (xyz.security.csp.enabled=false).");
    }
  }

  /**
   * Content-Security-Policy for the UI: scripts and workers only from this origin, so an injected
   * script (e.g. through a bug in a vendored map library) cannot run or exfiltrate the tokens the
   * UI keeps in localStorage. The browser fetches nothing else cross-origin except the Keycloak
   * token endpoint (PKCE code exchange and refresh), whose origin is allowed in {@code
   * connect-src}. {@code blob:}/{@code data:} images are what OpenLayers, MapLibre and Cesium
   * create at runtime. {@code 'wasm-unsafe-eval'} lets Cesium compile its WebAssembly mesh
   * decoders; it does not allow evaluating JavaScript strings. Workers must be files on this origin
   * (see view3d.js for Cesium's). Inline styles are allowed: Cesium injects a style element and
   * style attributes, and CSS cannot run script or read localStorage. Applies to every response,
   * workers included.
   *
   * <p>{@code extra} ({@code xyz.security.csp.extra}) appends sources per directive, e.g. a portal
   * that frames the UI in {@code frame-ancestors}.
   *
   * @throws IllegalStateException for an unknown directive, or a value that would inject another
   *     directive
   */
  static String contentSecurityPolicy(String issuerUri, Map<String, String> extra) {
    Map<String, List<String>> policy = new LinkedHashMap<>();
    policy.put("default-src", list("'self'"));
    policy.put("script-src", list("'self'", "'wasm-unsafe-eval'"));
    policy.put("style-src", list("'self'", "'unsafe-inline'"));
    policy.put("img-src", list("'self'", "data:", "blob:"));
    policy.put("font-src", list("'self'", "data:"));
    String issuerOrigin = originOf(issuerUri);
    policy.put(
        "connect-src", issuerOrigin.isEmpty() ? list("'self'") : list("'self'", issuerOrigin));
    policy.put("worker-src", list("'self'"));
    policy.put("child-src", list("'self'"));
    policy.put("object-src", list("'none'"));
    policy.put("base-uri", list("'self'"));
    policy.put("form-action", list("'self'"));
    policy.put("frame-ancestors", list("'self'"));
    if (extra != null) {
      extra.forEach((key, value) -> addExtra(policy, key, value));
    }
    List<String> parts = new ArrayList<>();
    policy.forEach(
        (directive, sources) ->
            parts.add(sources.isEmpty() ? directive : directive + " " + String.join(" ", sources)));
    return String.join("; ", parts);
  }

  static String contentSecurityPolicy(String issuerUri) {
    return contentSecurityPolicy(issuerUri, Map.of());
  }

  /** Directives {@code xyz.security.csp.extra} may name (CSP Level 3). */
  private static final List<String> KNOWN_DIRECTIVES =
      List.of(
          "default-src",
          "script-src",
          "script-src-elem",
          "script-src-attr",
          "style-src",
          "style-src-elem",
          "style-src-attr",
          "img-src",
          "font-src",
          "connect-src",
          "media-src",
          "object-src",
          "frame-src",
          "child-src",
          "worker-src",
          "manifest-src",
          "base-uri",
          "form-action",
          "frame-ancestors",
          "sandbox",
          "report-uri",
          "report-to",
          "upgrade-insecure-requests");

  private static void addExtra(Map<String, List<String>> policy, String key, String value) {
    String normalized = key == null ? "" : key.toLowerCase(Locale.ROOT).replaceAll("[^a-z]", "");
    String directive =
        KNOWN_DIRECTIVES.stream()
            .filter(d -> d.replace("-", "").equals(normalized))
            .findFirst()
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "xyz.security.csp.extra: unknown CSP directive '%s'".formatted(key)));
    String sources = value == null ? "" : value.trim();
    if (sources.contains(";") || sources.contains(",") || sources.contains("\n")) {
      throw new IllegalStateException(
          "xyz.security.csp.extra.%s: sources must be space-separated, without ';' or ','"
              .formatted(directive));
    }
    List<String> current = policy.computeIfAbsent(directive, d -> new ArrayList<>());
    for (String source : sources.split("\\s+")) {
      if (source.isEmpty() || current.contains(source)) {
        continue;
      }
      current.remove("'none'"); // 'none' cannot be combined with other sources
      current.add(source);
    }
  }

  private static List<String> list(String... sources) {
    return new ArrayList<>(List.of(sources));
  }

  /** {@code scheme://host[:port]} of a URL, or empty when it is blank or unparsable. */
  static String originOf(String url) {
    if (url == null || url.isBlank()) {
      return "";
    }
    try {
      URI uri = URI.create(url.trim());
      if (uri.getScheme() == null || uri.getHost() == null) {
        return "";
      }
      return uri.getScheme()
          + "://"
          + uri.getHost()
          + (uri.getPort() > 0 ? ":" + uri.getPort() : "");
    } catch (IllegalArgumentException e) {
      return "";
    }
  }

  @Bean
  public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
    http.csrf(
            csrf ->
                csrf.ignoringRequestMatchers(
                    PathPatternRequestMatcher.withDefaults().matcher("/**")))
        // Spring Security's CorsFilter runs ahead of the authorization filters and answers
        // preflights itself. Without it, the OPTIONS preflight a browser sends before any
        // DELETE/PUT (or JSON POST) falls through to anyRequest().hasRole(...) and is rejected
        // 401 — preflights never carry an Authorization header — so the real request is never sent.
        .cors(Customizer.withDefaults())
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .headers(
            h -> {
              if (contentSecurityPolicy != null) {
                h.contentSecurityPolicy(csp -> csp.policyDirectives(contentSecurityPolicy));
              }
            })
        .authorizeHttpRequests(
            auth ->
                auth.requestMatchers(
                        "/",
                        "/index.html",
                        "/app.js",
                        "/style.css",
                        "/favicon.ico",
                        "/static/**",
                        "/auth/config",
                        "/actuator/health/**",
                        "/actuator/info")
                    .permitAll()
                    // Metrics carry per-layer identifiers/volumes that would leak private layer
                    // names; gate prometheus (and any other actuator endpoint) behind admin.
                    .requestMatchers("/actuator/**")
                    .hasRole(configuration.getAdminRole().toUpperCase())
                    // Personal API tokens: any signed-in user manages their own.
                    .requestMatchers("/api-tokens", "/api-tokens/**")
                    .authenticated()
                    .requestMatchers(HttpMethod.GET, "/**")
                    .permitAll()
                    // OpenTopoData-style elevation queries: POST is a read (long location lists);
                    // per-layer ACLs are applied by ElevationService.
                    .requestMatchers(HttpMethod.POST, "/v1/*")
                    .permitAll()
                    // Sync batches are reads (a POST only for the long path list); the layer ACL
                    // is applied by SyncController.
                    .requestMatchers(HttpMethod.POST, "/sync/tiles")
                    .permitAll()
                    .requestMatchers(HttpMethod.POST, "/export")
                    .authenticated()
                    .requestMatchers(HttpMethod.POST, "/layers/geotiff")
                    .authenticated()
                    .requestMatchers(HttpMethod.POST, "/import")
                    .hasRole(configuration.getAdminRole().toUpperCase())
                    .anyRequest()
                    .hasRole(configuration.getAdminRole().toUpperCase()));

    // Personal API tokens act as their user (any endpoint); ahead of the JWT / admin-token
    // filters, which leave xyz_ tokens alone.
    http.addFilterBefore(
        new ApiTokenAuthFilter(apiTokens), UsernamePasswordAuthenticationFilter.class);

    // The renderer sidecar's read-only token (query parameter; see RenderTokenAuthFilter).
    http.addFilterBefore(
        new RenderTokenAuthFilter(configuration.getRender().getServiceToken()),
        UsernamePasswordAuthenticationFilter.class);

    if (configuration.getAuth().getMode() == XyzConfiguration.Auth.Mode.TOKEN) {
      String adminToken = configuration.getAuth().getAdminToken();
      if (adminToken == null || adminToken.isBlank()) {
        LOGGER.warn(
            "xyz.auth.mode=token but xyz.auth.adminToken is blank: no token can authenticate, so"
                + " every write request will be rejected 401. Set xyz.auth.adminToken (env"
                + " XYZ_AUTH_ADMIN_TOKEN).");
      }
      http.addFilterBefore(
              new AdminTokenAuthFilter(
                  configuration.getAuth().getAdminToken(), configuration.getAdminRole()),
              UsernamePasswordAuthenticationFilter.class)
          .exceptionHandling(
              ex -> ex.authenticationEntryPoint(new BearerTokenAuthenticationEntryPoint()));
    } else {
      http.oauth2ResourceServer(
          oauth2 ->
              oauth2
                  .bearerTokenResolver(keycloakTokensOnly())
                  .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter())));
    }
    return http.build();
  }

  /**
   * Permissive CORS matching the {@code Access-Control-Allow-Origin: *} the read endpoints used to
   * set by hand. Credentials stay disabled, which is what allows the {@code *} wildcard origin;
   * tokens travel in the Authorization header, not cookies, so nothing depends on them.
   */
  @Bean
  public CorsConfigurationSource corsConfigurationSource() {
    CorsConfiguration config = new CorsConfiguration();
    config.setAllowedOrigins(List.of("*"));
    config.setAllowedMethods(List.of("GET", "HEAD", "POST", "PUT", "DELETE", "OPTIONS"));
    config.setAllowedHeaders(List.of("*"));
    config.setAllowCredentials(false);
    config.setMaxAge(3600L);
    UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
    source.registerCorsConfiguration("/**", config);
    return source;
  }

  /** Bearer tokens for the JWT decoder: everything but personal API tokens. */
  static BearerTokenResolver keycloakTokensOnly() {
    DefaultBearerTokenResolver delegate = new DefaultBearerTokenResolver();
    return request -> {
      String token = delegate.resolve(request);
      return ApiTokenService.looksLikeToken(token) ? null : token;
    };
  }

  static Converter<Jwt, AbstractAuthenticationToken> jwtAuthenticationConverter() {
    JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
    converter.setJwtGrantedAuthoritiesConverter(new RealmRolesConverter());
    return converter;
  }

  public static final class RealmRolesConverter
      implements Converter<Jwt, Collection<GrantedAuthority>> {
    private final JwtGrantedAuthoritiesConverter scopeConverter =
        new JwtGrantedAuthoritiesConverter();

    @Override
    public Collection<GrantedAuthority> convert(Jwt jwt) {
      Collection<GrantedAuthority> authorities = new ArrayList<>(scopeConverter.convert(jwt));
      Map<String, Object> realmAccess = jwt.getClaimAsMap("realm_access");
      if (realmAccess != null && realmAccess.get("roles") instanceof List<?> roles) {
        for (Object role : roles) {
          if (role != null) {
            authorities.add(new SimpleGrantedAuthority("ROLE_" + role.toString().toUpperCase()));
          }
        }
      }
      return authorities;
    }
  }
}
