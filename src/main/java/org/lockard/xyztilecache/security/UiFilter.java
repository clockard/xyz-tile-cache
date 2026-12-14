package org.lockard.xyztilecache.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
public class UiFilter extends OncePerRequestFilter {

  private static final Set<String> UI_PATHS =
      Set.of(
          "/",
          "/index.html",
          "/app.js",
          "/view3d.js",
          "/toolbar.js",
          "/geocoder.js",
          "/style.css",
          "/favicon.ico");

  /** Vendored browser libraries (scripts/vendor-ui.sh) that only the UI uses. */
  private static final List<String> UI_PREFIXES = List.of("/ol/", "/vendor/");

  private final XyzConfiguration configuration;

  public UiFilter(XyzConfiguration configuration) {
    this.configuration = configuration;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    String path = pathWithinApp(request);
    if (!configuration.isUiEnabled()
        && (UI_PATHS.contains(path) || UI_PREFIXES.stream().anyMatch(path::startsWith))) {
      response.sendError(HttpServletResponse.SC_NOT_FOUND);
      return;
    }
    chain.doFilter(request, response);
  }

  private static String pathWithinApp(HttpServletRequest request) {
    String uri = request.getRequestURI();
    String context = request.getContextPath();
    return context != null && !context.isEmpty() && uri.startsWith(context)
        ? uri.substring(context.length())
        : uri;
  }
}
