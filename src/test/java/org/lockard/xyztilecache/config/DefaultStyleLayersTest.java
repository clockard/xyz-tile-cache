package org.lockard.xyztilecache.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.lockard.xyztilecache.LayerProps;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.StyleLayer;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/** The STYLE layers shipped in application.yml, and the test profile that keeps them offline. */
class DefaultStyleLayersTest {

  private static Binder binder(String... resources) throws Exception {
    var env = new StandardEnvironment();
    for (String r : resources) {
      // Later resources win, as a profile file does over application.yml.
      new YamlPropertySourceLoader()
          .load(r, new ClassPathResource(r))
          .forEach(ps -> env.getPropertySources().addFirst(ps));
    }
    return new Binder(
        ConfigurationPropertySources.get(env), new PropertySourcesPlaceholdersResolver(env));
  }

  @Test
  void applicationYml_shipsOpenWatersStyleLayers() throws Exception {
    List<StyleLayer> styles =
        binder("application.yml")
            .bind("xyz.layers", Bindable.listOf(LayerProps.class))
            .get()
            .stream()
            .map(LayerProps::toLayer)
            .filter(l -> l.sourceType() == Layer.SourceType.STYLE)
            .map(l -> (StyleLayer) l)
            .toList();
    assertThat(styles).extracting(StyleLayer::id).containsExactly("seascape", "seamap");
    // The topo view is a named style of seascape, sharing its cached sources.
    assertThat(styles.get(0).styles())
        .containsEntry("topo", "?view=topo")
        .containsEntry("feet", "?unit=ft")
        .containsKeys("fathoms", "bands", "safety-5m", "hillshade", "relief")
        .hasSize(7);
    assertThat(styles.get(1).styles()).isEmpty();
    // OSM's tile servers block caches: Seascape's OSM base layer is left out.
    assertThat(styles.get(0).excludedSources()).containsExactly("osm");
    assertThat(styles).allMatch(s -> s.format().equals("png") && s.tileSize() == 256);
    var styleSettings =
        binder("application.yml").bind("xyz.styles", XyzConfiguration.Styles.class).get();
    assertThat(styleSettings.isImportOnStartup()).isTrue();
    assertThat(styleSettings.getExcludedSourceHosts()).isEmpty();
  }

  @Test
  void testProfile_disablesStartupImport() throws Exception {
    assertThat(
            binder("application.yml", "application-test.yml")
                .bind("xyz.styles", XyzConfiguration.Styles.class)
                .get()
                .isImportOnStartup())
        .isFalse();
  }
}
