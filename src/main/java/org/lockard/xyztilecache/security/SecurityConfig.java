package org.lockard.xyztilecache.security;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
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

  private static final int MIN_ADMIN_TOKEN_LENGTH = 16;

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
        csp.isEnabled() ? ContentSecurityPolicy.build(issuerUri, csp.getExtra()) : null;
    if (!csp.isEnabled()) {
      LOGGER.info("Content-Security-Policy disabled (xyz.security.csp.enabled=false).");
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
                // Reads are public (per-layer ACLs apply in the services), except actuator.
                auth.requestMatchers("/actuator/health/**", "/actuator/info")
                    .permitAll()
                    // Metrics carry per-layer identifiers/volumes that would leak private layer
                    // names; gate prometheus (and any other actuator endpoint) behind admin.
                    .requestMatchers("/actuator/**")
                    .hasRole(Roles.name(configuration.getAdminRole()))
                    // Personal API tokens: any signed-in user manages their own.
                    .requestMatchers("/api-tokens", "/api-tokens/**")
                    .authenticated()
                    // Purge jobs of a layer are an admin view.
                    .requestMatchers(
                        HttpMethod.GET, "/layers/*/tiles/purges", "/layers/*/tiles/purges/*")
                    .hasRole(Roles.name(configuration.getAdminRole()))
                    .requestMatchers(HttpMethod.GET, "/**")
                    .permitAll()
                    // OpenTopoData-style elevation queries: POST is a read (long location lists);
                    // per-layer ACLs are applied by ElevationService.
                    .requestMatchers(HttpMethod.POST, "/v1/*")
                    .permitAll()
                    .requestMatchers(HttpMethod.POST, "/export")
                    .authenticated()
                    .requestMatchers(HttpMethod.POST, "/layers/geotiff")
                    .authenticated()
                    .requestMatchers(HttpMethod.POST, "/import")
                    .hasRole(Roles.name(configuration.getAdminRole()))
                    .anyRequest()
                    .hasRole(Roles.name(configuration.getAdminRole())));

    // Personal API tokens act as their user (any endpoint); ahead of the JWT / admin-token
    // filters, which leave xyz_ tokens alone.
    http.addFilterBefore(
        new ApiTokenAuthFilter(apiTokens), UsernamePasswordAuthenticationFilter.class);

    // The renderer sidecar's read-only token (query parameter; see RenderTokenAuthFilter).
    http.addFilterBefore(
        new RenderTokenAuthFilter(configuration.getRender().getServiceToken()),
        UsernamePasswordAuthenticationFilter.class);

    XyzConfiguration.Auth auth = configuration.getAuth();
    boolean tokenMode = auth.getMode() == XyzConfiguration.Auth.Mode.TOKEN;
    boolean hasAdminToken = auth.hasAdminToken();
    if (tokenMode && !hasAdminToken) {
      LOGGER.warn(
          "xyz.auth.mode=token but xyz.auth.adminToken is blank: no token can authenticate, so"
              + " every write request will be rejected 401. Set xyz.auth.adminToken (env"
              + " XYZ_AUTH_ADMIN_TOKEN).");
    }
    if (hasAdminToken && auth.getAdminToken().trim().length() < MIN_ADMIN_TOKEN_LENGTH) {
      LOGGER.warn(
          "xyz.auth.adminToken is shorter than {} characters: it grants the admin role, so use a"
              + " long random value.",
          MIN_ADMIN_TOKEN_LENGTH);
    }
    if (tokenMode || hasAdminToken) {
      // In token mode the admin token is the only bearer credential (besides API tokens), so the
      // filter rejects any other; next to Keycloak the others are left to the JWT decoder.
      http.addFilterBefore(
          new AdminTokenAuthFilter(auth.getAdminToken(), configuration.getAdminRole(), tokenMode),
          UsernamePasswordAuthenticationFilter.class);
    }
    if (tokenMode) {
      http.exceptionHandling(
          ex -> ex.authenticationEntryPoint(new BearerTokenAuthenticationEntryPoint()));
    } else {
      if (hasAdminToken) {
        LOGGER.info(
            "xyz.auth.adminToken is set: the static admin token is accepted alongside Keycloak"
                + " JWTs. Clear it to accept JWTs only.");
      }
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

  /**
   * Bearer tokens for the JWT decoder: everything but personal API tokens and the static admin
   * token. The admin token is recognized by its filter having authenticated the request, before the
   * header is parsed: it need not have the shape of a bearer token.
   */
  static BearerTokenResolver keycloakTokensOnly() {
    DefaultBearerTokenResolver delegate = new DefaultBearerTokenResolver();
    return request -> {
      if (AdminTokenAuthFilter.authenticated(request)) {
        return null;
      }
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
      Map<String, Object> realmAccess = jwt.getClaimAsMap(Roles.REALM_ACCESS_CLAIM);
      if (realmAccess != null && realmAccess.get(Roles.ROLES_KEY) instanceof List<?> roles) {
        for (Object role : roles) {
          if (role != null) {
            authorities.add(new SimpleGrantedAuthority(Roles.authority(role.toString())));
          }
        }
      }
      return authorities;
    }
  }
}
