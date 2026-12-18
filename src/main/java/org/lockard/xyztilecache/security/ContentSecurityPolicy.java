package org.lockard.xyztilecache.security;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** The Content-Security-Policy header value the UI is served with. */
public final class ContentSecurityPolicy {

  private ContentSecurityPolicy() {}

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
  public static String build(String issuerUri, Map<String, String> extra) {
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

  static String build(String issuerUri) {
    return build(issuerUri, Map.of());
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
}
