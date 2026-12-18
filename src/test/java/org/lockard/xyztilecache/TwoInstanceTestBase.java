package org.lockard.xyztilecache;

import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/**
 * Several instances of the application on one shared {@code baseTileDirectory}, as behind a load
 * balancer with a shared volume. Each instance is a full application context of its own (own
 * caches, own stores, own scheduled sync every {@link #SYNC}) with its own MockMvc; all that they
 * share is the directory, which is new for every test, and the WireMock upstream.
 *
 * <p>Instances start when a test asks for one, so a test can also check what a starting instance
 * does to one that is already running.
 */
@Tag("multi")
public abstract class TwoInstanceTestBase {

  /** How often an instance re-reads the shared files ({@code xyz.layerSyncSeconds}). */
  protected static final Duration SYNC = Duration.ofSeconds(1);

  /** Long enough for every running instance to have synced at least once. */
  protected static final Duration SYNCED = SYNC.multipliedBy(2).plusMillis(500);

  @RegisterExtension
  protected static final WireMockExtension UPSTREAM =
      WireMockExtension.newInstance()
          .options(wireMockConfig().dynamicPort().gzipDisabled(true))
          .build();

  @TempDir protected Path baseDir;

  private final List<Instance> instances = new ArrayList<>();

  /** One running instance. */
  protected static final class Instance {
    public final ConfigurableApplicationContext context;
    public final MockMvc mvc;

    private Instance(ConfigurableApplicationContext context) {
      this.context = context;
      this.mvc =
          MockMvcBuilders.webAppContextSetup((WebApplicationContext) context)
              .apply(springSecurity())
              .build();
    }

    public <T> T bean(Class<T> type) {
      return context.getBean(type);
    }
  }

  /** Starts another instance on the shared directory; it is stopped after the test. */
  protected Instance start() {
    // Command-line arguments, so they win over application.yml.
    Instance instance =
        new Instance(
            new SpringApplicationBuilder(XyzTileCacheApplication.class)
                .profiles("test")
                .run(
                    "--xyz.baseTileDirectory=" + baseDir,
                    "--xyz.layerSyncSeconds=" + SYNC.toSeconds(),
                    // No seeded layers: tests add theirs through the API of one instance.
                    "--xyz.layers=",
                    "--server.port=0",
                    "--spring.main.banner-mode=off"));
    instances.add(instance);
    return instance;
  }

  /** Stops an instance as a clean shutdown does; the others keep running. */
  protected void stop(Instance instance) {
    instances.remove(instance);
    instance.context.close();
  }

  /** Waits until every running instance has had time to pick up the others' changes. */
  protected static void letInstancesSync() throws InterruptedException {
    Thread.sleep(SYNCED.toMillis());
  }

  @AfterEach
  void stopInstances() {
    instances.reversed().forEach(i -> i.context.close());
    instances.clear();
  }
}
