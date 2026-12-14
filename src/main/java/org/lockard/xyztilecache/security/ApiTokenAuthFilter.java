package org.lockard.xyztilecache.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.web.BearerTokenAuthenticationEntryPoint;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Authenticates personal API tokens ({@code xyz_...}, see {@link ApiTokenService}) from {@code
 * Authorization: Bearer}, an {@code X-API-Key} header, or a {@code key} query parameter (for tile
 * clients that cannot set headers). A presented token that is not valid is rejected with 401 rather
 * than treated as anonymous. Requests without a token pass through to the other authentication
 * (Keycloak JWT or the static admin token).
 */
public class ApiTokenAuthFilter extends OncePerRequestFilter {

  private static final Logger LOGGER = LoggerFactory.getLogger(ApiTokenAuthFilter.class);
  private static final String BEARER = "Bearer ";
  public static final String HEADER = "X-API-Key";
  public static final String QUERY_PARAM = "key";

  private final ApiTokenService tokens;
  private final BearerTokenAuthenticationEntryPoint entryPoint =
      new BearerTokenAuthenticationEntryPoint();

  public ApiTokenAuthFilter(ApiTokenService tokens) {
    this.tokens = tokens;
  }

  /** The API token a request presents, if any. */
  public static String presented(HttpServletRequest request) {
    String header = request.getHeader("Authorization");
    if (header != null && header.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
      String value = header.substring(BEARER.length()).trim();
      if (ApiTokenService.looksLikeToken(value)) return value;
    }
    String apiKey = request.getHeader(HEADER);
    if (ApiTokenService.looksLikeToken(apiKey)) return apiKey.trim();
    String query = request.getParameter(QUERY_PARAM);
    if (ApiTokenService.looksLikeToken(query)) return query.trim();
    return null;
  }

  /**
   * {@code ?key=<token>} to append to tile URLs handed out in this request (capabilities,
   * TileJSON), so clients that only take one URL keep authenticating; empty when the request did
   * not use a query key.
   */
  public static String keyQuery(HttpServletRequest request) {
    String query = request.getParameter(QUERY_PARAM);
    if (!ApiTokenService.looksLikeToken(query)) return "";
    return "?"
        + QUERY_PARAM
        + "="
        + java.net.URLEncoder.encode(query.trim(), java.nio.charset.StandardCharsets.UTF_8);
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    String token = presented(request);
    if (token == null) {
      chain.doFilter(request, response);
      return;
    }
    Optional<Authentication> auth = tokens.authenticate(token);
    if (auth.isEmpty()) {
      LOGGER.debug("Rejected API token for {} {}.", request.getMethod(), request.getRequestURI());
      entryPoint.commence(
          request, response, new InvalidBearerTokenException("Invalid or expired API token"));
      return;
    }
    SecurityContextHolder.getContext().setAuthentication(auth.get());
    chain.doFilter(request, response);
  }
}
