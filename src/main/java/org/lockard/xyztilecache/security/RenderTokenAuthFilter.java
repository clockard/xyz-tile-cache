package org.lockard.xyztilecache.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import org.lockard.xyztilecache.service.LayerAccessService;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Authenticates the renderer sidecar. The renderer cannot send headers, so the internal style it
 * loads carries {@code renderToken=<xyz.render.serviceToken>} on every URL; a GET or HEAD request
 * presenting that token gets a read-only {@code ROLE_RENDERER} principal that may read every layer
 * and style. Any other method, or a wrong or missing token, is left untouched.
 */
public class RenderTokenAuthFilter extends OncePerRequestFilter {

  public static final String PARAM = "renderToken";
  public static final String PRINCIPAL = "renderer";

  private final byte[] expected;

  public RenderTokenAuthFilter(String serviceToken) {
    this.expected =
        serviceToken == null || serviceToken.isBlank()
            ? null
            : serviceToken.getBytes(StandardCharsets.UTF_8);
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    String presented = request.getParameter(PARAM);
    if (expected != null
        && presented != null
        && ("GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod()))
        && MessageDigest.isEqual(expected, presented.getBytes(StandardCharsets.UTF_8))) {
      var auth =
          new UsernamePasswordAuthenticationToken(
              PRINCIPAL,
              null,
              List.of(new SimpleGrantedAuthority(LayerAccessService.RENDERER_AUTHORITY)));
      SecurityContextHolder.getContext().setAuthentication(auth);
    }
    chain.doFilter(request, response);
  }
}
