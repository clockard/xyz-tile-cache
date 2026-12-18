package org.lockard.xyztilecache.style;

import java.net.URI;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.springframework.stereotype.Component;

/**
 * What a style import accepts: style URLs, tile URL templates and source hosts. The preview and the
 * import both ask here, so a source the preview shows as available is one the import keeps.
 */
@Component
public class StyleSourceRules {

  // [^{}] rather than [^}]: linear time on unclosed input like "{{{{...", which an untrusted style
  // or TileJSON could otherwise use to stall the import (polynomial backtracking).
  static final Pattern PLACEHOLDER = Pattern.compile("\\{([^{}]*)}");
  private static final Set<String> SUPPORTED_PLACEHOLDERS = Set.of("z", "x", "y");
  private static final Pattern HOST = Pattern.compile("^[a-zA-Z][a-zA-Z0-9+.-]*://([^/:?#]+)");
  private static final Pattern HTTP = Pattern.compile("(?i)^https?://.+");

  private final XyzConfiguration configuration;

  public StyleSourceRules(XyzConfiguration configuration) {
    this.configuration = configuration;
  }

  static boolean isHttp(String url) {
    return url != null && HTTP.matcher(url).matches();
  }

  /** {@code styleUrl}, if it can be imported. */
  static String checkedStyleUrl(String styleUrl) {
    if (styleUrl == null || styleUrl.isBlank()) {
      throw new IllegalArgumentException("Style URL (urlTemplate) must not be blank.");
    }
    if (styleUrl.startsWith("mapbox://")) {
      throw new IllegalArgumentException("mapbox:// styles are not supported.");
    }
    if (!isHttp(styleUrl)) {
      throw new IllegalArgumentException("Style URL must be an http(s) URL: " + styleUrl);
    }
    return styleUrl;
  }

  /** Whether {@code url}'s host is in {@code xyz.styles.excludedSourceHosts} (or under one). */
  boolean isExcluded(String url) {
    Matcher m = HOST.matcher(url);
    if (!m.find()) return false;
    String host = m.group(1).toLowerCase(Locale.ROOT);
    for (String excluded : configuration.getStyles().getExcludedSourceHosts()) {
      String e = excluded.toLowerCase(Locale.ROOT).trim();
      if (!e.isEmpty() && (host.equals(e) || host.endsWith("." + e))) return true;
    }
    return false;
  }

  /**
   * Why a tile URL template cannot be cached, or empty when it can: only {@code {z}}, {@code {x}}
   * and {@code {y}} are substituted, and all three are needed.
   */
  static Optional<String> templateProblem(String template) {
    Set<String> unsupported = new TreeSet<>();
    Matcher m = PLACEHOLDER.matcher(template);
    while (m.find()) {
      if (!SUPPORTED_PLACEHOLDERS.contains(m.group(1))) unsupported.add(m.group(1));
    }
    if (!unsupported.isEmpty()) {
      return Optional.of(
          "tile URL placeholder "
              + String.join(", ", unsupported.stream().map(p -> "{" + p + "}").toList())
              + " is not supported");
    }
    if (!(template.contains("{z}") && template.contains("{x}") && template.contains("{y}"))) {
      return Optional.of("tile URL placeholders {z}/{x}/{y} are missing");
    }
    return Optional.empty();
  }

  /**
   * Resolves {@code ref} against {@code base}. Tile templates contain braces, which {@link URI}
   * rejects, so they are escaped for the resolution and restored afterwards.
   */
  static String resolve(String base, String ref) {
    if (ref.matches("^[a-zA-Z][a-zA-Z0-9+.-]*://.*")) return ref;
    if (ref.startsWith("?")) {
      // Query-only reference (RFC 3986 5.2.2): same path, new query. URI.resolve drops the path's
      // last segment here.
      int cut = base.indexOf('?');
      int hash = base.indexOf('#');
      if (cut < 0 || (hash >= 0 && hash < cut)) cut = hash;
      return (cut < 0 ? base : base.substring(0, cut)) + ref;
    }
    String escaped = ref.replace("{", "%7B").replace("}", "%7D");
    String resolved =
        URI.create(base.replace("{", "%7B").replace("}", "%7D")).resolve(escaped).toString();
    return resolved.replace("%7B", "{").replace("%7D", "}");
  }
}
