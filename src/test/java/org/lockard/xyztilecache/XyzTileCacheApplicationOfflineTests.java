package org.lockard.xyztilecache;

import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.junit.jupiter.api.Assertions.fail;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.io.File;
import java.nio.file.Files;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.config.LayerProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;

@SpringBootTest
@AutoConfigureMockMvc
class XyzTileCacheApplicationOfflineTests {

  @TempDir static File tileDir;

  @RegisterExtension
  static WireMockExtension wireMock =
      WireMockExtension.newInstance()
          .options(wireMockConfig().dynamicPort().gzipDisabled(true))
          .build();

  @DynamicPropertySource
  static void testProperties(final DynamicPropertyRegistry registry) {
    registry.add("xyz.offline", () -> true);
    registry.add("xyz.baseTileDirectory", () -> tileDir.getAbsolutePath());
    registry.add(
        "xyz.layers",
        () -> {
          final var layer = new LayerProperties();
          layer.setName("test");
          layer.setUrlTemplate("http://localhost/{z}/{y}/{x}");
          final var expiring = new LayerProperties();
          expiring.setName("exp");
          expiring.setUrlTemplate("http://localhost/{z}/{y}/{x}");
          expiring.setTileExpirationMinutes(1);
          final var live = new LayerProperties();
          live.setName("live");
          live.setUrlTemplate(wireMock.baseUrl() + "/{z}/{y}/{x}");
          return List.of(layer, expiring, live);
        });
  }

  @Test
  void loadTileFromCache(@Autowired final MockMvc mvc) throws Exception {
    final var xFolder = tileDir.toPath().resolve("test/3/1");
    if (!xFolder.toFile().mkdirs()) {
      fail("Unable to create the tile directory.");
    }
    Files.write(xFolder.resolve("2.png"), new byte[] {3, 2, 1});
    mvc.perform(MockMvcRequestBuilders.get("/tilesZYX/test/3/2/1.png"))
        .andExpect(MockMvcResultMatchers.status().isOk())
        .andExpect(MockMvcResultMatchers.content().bytes(new byte[] {3, 2, 1}));
  }

  @Test
  void return404WhenTileNotCached(@Autowired final MockMvc mvc) throws Exception {
    mvc.perform(MockMvcRequestBuilders.get("/tilesZYX/test/9/8/7.png"))
        .andExpect(MockMvcResultMatchers.status().isNotFound());
  }

  @Test
  void expiredTileStillServedInOfflineMode(@Autowired final MockMvc mvc) throws Exception {
    // Offline mode has no source to refresh from: a stale tile beats a 404, so the
    // tileExpirationMinutes check must be skipped.
    final var xFolder = tileDir.toPath().resolve("exp/3/1");
    if (!xFolder.toFile().mkdirs()) {
      fail("Unable to create the tile directory.");
    }
    final var tileFile = xFolder.resolve("2.png");
    Files.write(tileFile, new byte[] {4, 5, 6});
    if (!tileFile.toFile().setLastModified(System.currentTimeMillis() - 10 * 60_000L)) {
      fail("Unable to age the tile file.");
    }
    mvc.perform(MockMvcRequestBuilders.get("/tilesZYX/exp/3/2/1.png"))
        .andExpect(MockMvcResultMatchers.status().isOk())
        .andExpect(MockMvcResultMatchers.content().bytes(new byte[] {4, 5, 6}));
  }

  @Test
  void switchingOnlineAtRuntimeFetchesFromSource(@Autowired final MockMvc mvc) throws Exception {
    // The offline flag is a runtime toggle (PUT /config/offline), so the loader must not be chosen
    // once at startup: after switching online a missing tile is fetched from the source.
    wireMock.stubFor(WireMock.get("/4/5/6").willReturn(ok().withBody(new byte[] {7, 7, 7})));
    mvc.perform(MockMvcRequestBuilders.get("/tilesZYX/live/4/5/6.png"))
        .andExpect(MockMvcResultMatchers.status().isNotFound());
    try {
      setOffline(mvc, false);
      mvc.perform(MockMvcRequestBuilders.get("/tilesZYX/live/4/5/6.png"))
          .andExpect(MockMvcResultMatchers.status().isOk())
          .andExpect(MockMvcResultMatchers.content().bytes(new byte[] {7, 7, 7}));
    } finally {
      setOffline(mvc, true);
    }
  }

  private static void setOffline(final MockMvc mvc, final boolean offline) throws Exception {
    mvc.perform(
            MockMvcRequestBuilders.put("/config/offline")
                .with(
                    jwt()
                        .jwt(j -> j.subject("admin"))
                        .authorities(new SimpleGrantedAuthority("ROLE_ADMIN")))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"offline\":" + offline + "}"))
        .andExpect(MockMvcResultMatchers.status().isOk());
  }
}
