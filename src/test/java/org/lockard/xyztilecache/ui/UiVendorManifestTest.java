package org.lockard.xyztilecache.ui;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The browser libraries in {@code src/main/resources/static} must be exactly what {@code
 * ui-vendor/package.json} pins (and {@code scripts/vendor-ui.sh} copied): a version bump without
 * re-vendoring, or a hand-edited vendored file, fails here.
 */
class UiVendorManifestTest {

  private static final Path STATIC = Path.of("src/main/resources/static");
  private static final Map<String, String> ROOTS =
      Map.of("ol", "ol", "maplibre-gl", "vendor/maplibre-gl", "cesium", "vendor/cesium");

  private final JsonMapper json = JsonMapper.builder().build();

  @Test
  void vendoredVersionsMatchPackageJson() throws IOException {
    JsonNode pinned =
        json.readTree(Path.of("ui-vendor/package.json").toFile()).path("dependencies");
    JsonNode manifest = manifest().path("packages");
    assertThat(names(manifest)).isEqualTo(names(pinned)).isEqualTo(new TreeSet<>(ROOTS.keySet()));
    for (String name : ROOTS.keySet()) {
      assertThat(manifest.path(name).path("version").asString())
          .as("vendored %s version (re-run scripts/vendor-ui.sh)", name)
          .isEqualTo(pinned.path(name).asString());
    }
  }

  @Test
  void vendoredFilesMatchManifestHashes() throws Exception {
    JsonNode packages = manifest().path("packages");
    for (var entry : ROOTS.entrySet()) {
      Map<String, String> expected = new TreeMap<>();
      packages
          .path(entry.getKey())
          .path("files")
          .properties()
          .forEach(e -> expected.put(e.getKey(), e.getValue().asString()));
      Map<String, String> actual = new TreeMap<>();
      try (Stream<Path> files = Files.walk(STATIC.resolve(entry.getValue()))) {
        for (Path f : files.filter(Files::isRegularFile).toList()) {
          actual.put(STATIC.relativize(f).toString().replace('\\', '/'), sha256(f));
        }
      }
      assertThat(actual)
          .as("files under static/%s (re-run scripts/vendor-ui.sh)", entry.getValue())
          .isEqualTo(expected);
    }
  }

  private JsonNode manifest() throws IOException {
    return json.readTree(STATIC.resolve("vendor/manifest.json").toFile());
  }

  private static Set<String> names(JsonNode object) {
    Set<String> names = new TreeSet<>();
    object.propertyNames().forEach(names::add);
    return names;
  }

  private static String sha256(Path file) throws IOException, NoSuchAlgorithmException {
    return HexFormat.of()
        .formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
  }
}
