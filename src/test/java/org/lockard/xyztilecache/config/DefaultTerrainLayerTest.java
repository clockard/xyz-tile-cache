package org.lockard.xyztilecache.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.lockard.xyztilecache.LayerProps;
import org.lockard.xyztilecache.elevation.DemEncoding;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.ResolutionRange;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/** The elevation layer shipped in application.yml, bound the way Spring binds xyz.layers. */
class DefaultTerrainLayerTest {

  @Test
  void terrainLayerIsATerrariumDemWithASourceResolutionRange() throws Exception {
    var env = new StandardEnvironment();
    new YamlPropertySourceLoader()
        .load("application.yml", new ClassPathResource("application.yml"))
        .forEach(ps -> env.getPropertySources().addFirst(ps));
    Layer terrain =
        new Binder(
                ConfigurationPropertySources.get(env), new PropertySourcesPlaceholdersResolver(env))
            .bind("xyz.layers", Bindable.listOf(LayerProps.class)).get().stream()
                .map(LayerProps::toLayer)
                .filter(l -> "terrain".equals(l.effectiveId()))
                .findFirst()
                .orElseThrow();
    assertThat(terrain.demEncoding()).contains(DemEncoding.TERRARIUM);
    assertThat(terrain.maxZoom()).isEqualTo(15);
    // A nested YAML map binds to the record, and lands in sourceInfo for an XYZ layer.
    assertThat(terrain.demSourceResolution()).isEqualTo(new ResolutionRange(3, 90));
  }
}
