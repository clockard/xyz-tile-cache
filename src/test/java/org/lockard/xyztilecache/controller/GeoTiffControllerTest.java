package org.lockard.xyztilecache.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lockard.xyztilecache.LayerProps;
import org.lockard.xyztilecache.geotiff.GeoTiffTiler;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class GeoTiffControllerTest {

  @TempDir static File tileDir;

  static org.springframework.test.web.servlet.request.RequestPostProcessor userJwt() {
    return jwt().jwt(j -> j.subject("alice").claim("preferred_username", "alice"));
  }

  @DynamicPropertySource
  static void testProperties(DynamicPropertyRegistry registry) {
    registry.add("xyz.baseTileDirectory", () -> tileDir.getAbsolutePath());
    registry.add(
        "xyz.layers",
        () -> {
          LayerProps existing = new LayerProps();
          existing.setName("existing");
          existing.setUrlTemplate("https://example.com/{z}/{x}/{y}.png");
          return List.of(existing);
        });
  }

  @TestConfiguration
  static class MockTilerConfig {
    @Bean
    @Primary
    GeoTiffTiler stubTiler() {
      return Mockito.mock(GeoTiffTiler.class);
    }
  }

  @Autowired GeoTiffTiler tiler;

  /** What the real tiler reports for an ordinary image; tests that reset the mock re-apply it. */
  private void stubImageryDetection() throws Exception {
    Mockito.when(tiler.detect(any(Path.class), Mockito.nullable(String.class)))
        .thenReturn(new org.lockard.xyztilecache.geotiff.DemDetector.Detection(false, "3 bands"));
  }

  @BeforeEach
  void resetTilerStub() throws Exception {
    Mockito.reset(tiler);
    stubImageryDetection();
    Mockito.when(tiler.tile(any(Path.class), any(Path.class)))
        .thenAnswer(
            inv -> {
              Path output = inv.getArgument(1);
              Files.createDirectories(output.resolve("0").resolve("0"));
              Files.write(output.resolve("0").resolve("0").resolve("0.png"), new byte[] {1, 2});
              return new GeoTiffTiler.Result(0, 2L, 1L);
            });
  }

  @Test
  void uploadGeoTiff_withoutJwt_returns401(@Autowired MockMvc mvc) throws Exception {
    MockMultipartFile file =
        new MockMultipartFile("file", "input.tif", "image/tiff", new byte[] {1, 2, 3});
    mvc.perform(multipart("/layers/geotiff").file(file).param("name", "no-auth"))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void uploadGeoTiff_withInvalidName_returns400(@Autowired MockMvc mvc) throws Exception {
    MockMultipartFile file =
        new MockMultipartFile("file", "input.tif", "image/tiff", new byte[] {1, 2, 3});
    mvc.perform(multipart("/layers/geotiff").file(file).param("name", "../bad").with(userJwt()))
        .andExpect(status().isBadRequest());
  }

  @Test
  void uploadGeoTiff_withEmptyFile_returns400(@Autowired MockMvc mvc) throws Exception {
    MockMultipartFile empty = new MockMultipartFile("file", "input.tif", "image/tiff", new byte[0]);
    mvc.perform(multipart("/layers/geotiff").file(empty).param("name", "ok-name").with(userJwt()))
        .andExpect(status().isBadRequest());
  }

  @Test
  void uploadGeoTiff_whenLayerExists_returns409(@Autowired MockMvc mvc) throws Exception {
    MockMultipartFile file =
        new MockMultipartFile("file", "input.tif", "image/tiff", new byte[] {1, 2, 3});
    mvc.perform(multipart("/layers/geotiff").file(file).param("name", "existing").with(userJwt()))
        .andExpect(status().isConflict());
  }

  @Test
  void uploadGeoTiff_whenOutputDirAlreadyExists_returns409(@Autowired MockMvc mvc)
      throws Exception {
    Files.createDirectories(Paths.get(tileDir.getAbsolutePath(), "stale-dir"));
    MockMultipartFile file =
        new MockMultipartFile("file", "input.tif", "image/tiff", new byte[] {1, 2, 3});
    mvc.perform(multipart("/layers/geotiff").file(file).param("name", "stale-dir").with(userJwt()))
        .andExpect(status().isConflict());
  }

  @Test
  void uploadGeoTiff_whenTilerFails_returns422AndCleansUp(@Autowired MockMvc mvc) throws Exception {
    Mockito.reset(tiler);
    stubImageryDetection();
    Mockito.when(tiler.tile(any(Path.class), any(Path.class)))
        .thenThrow(new IOException("gdal2tiles boom"));
    MockMultipartFile file =
        new MockMultipartFile("file", "input.tif", "image/tiff", new byte[] {1, 2, 3});
    mvc.perform(
            multipart("/layers/geotiff").file(file).param("name", "fails-tiling").with(userJwt()))
        .andExpect(status().isUnprocessableContent());
    // Output dir should have been cleaned up so a retry doesn't 409 on dir-exists.
    org.assertj.core.api.Assertions.assertThat(Paths.get(tileDir.getAbsolutePath(), "fails-tiling"))
        .doesNotExist();
  }

  @Test
  void uploadGeoTiff_whenTilerInterrupted_returns500AndCleansUp(@Autowired MockMvc mvc)
      throws Exception {
    Mockito.reset(tiler);
    stubImageryDetection();
    Mockito.when(tiler.tile(any(Path.class), any(Path.class)))
        .thenThrow(new InterruptedException("interrupted"));
    MockMultipartFile file =
        new MockMultipartFile("file", "input.tif", "image/tiff", new byte[] {1, 2, 3});
    mvc.perform(
            multipart("/layers/geotiff")
                .file(file)
                .param("name", "interrupted-tiling")
                .with(userJwt()))
        .andExpect(status().isInternalServerError());
    org.assertj.core.api.Assertions.assertThat(
            Paths.get(tileDir.getAbsolutePath(), "interrupted-tiling"))
        .doesNotExist();
  }

  @Test
  void uploadGeoTiff_happyPath_returns201AndRegistersLayer(@Autowired MockMvc mvc)
      throws Exception {
    MockMultipartFile file =
        new MockMultipartFile("file", "input.tif", "image/tiff", new byte[] {1, 2, 3, 4});
    mvc.perform(multipart("/layers/geotiff").file(file).param("name", "uploaded").with(userJwt()))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.name").value("uploaded"))
        .andExpect(jsonPath("$.sourceType").value("LOCAL"))
        .andExpect(jsonPath("$.maxZoom").value(0));
  }

  @Test
  void uploadGeoTiff_withIdAndDisplayName_usesIdForLayerAndTiles(@Autowired MockMvc mvc)
      throws Exception {
    MockMultipartFile file =
        new MockMultipartFile("file", "input.tif", "image/tiff", new byte[] {1, 2, 3, 4});
    mvc.perform(
            multipart("/layers/geotiff")
                .file(file)
                .param("id", "ortho-2026")
                .param("name", "Orthophoto 2026 (spring)")
                .with(userJwt()))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.id").value("ortho-2026"))
        .andExpect(jsonPath("$.name").value("Orthophoto 2026 (spring)"));
    assertThat(Paths.get(tileDir.getAbsolutePath(), "ortho-2026", "0", "0", "0.png")).exists();
    mvc.perform(get("/layers/ortho-2026/tilejson")).andExpect(status().isOk());
  }

  @Test
  void uploadGeoTiff_withBlankId_usesName(@Autowired MockMvc mvc) throws Exception {
    MockMultipartFile file =
        new MockMultipartFile("file", "input.tif", "image/tiff", new byte[] {1, 2, 3, 4});
    mvc.perform(
            multipart("/layers/geotiff")
                .file(file)
                .param("id", " ")
                .param("name", "blank-id")
                .with(userJwt()))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.id").value("blank-id"))
        .andExpect(jsonPath("$.name").value("blank-id"));
  }

  @Test
  void uploadGeoTiff_withUnsafeId_returns400(@Autowired MockMvc mvc) throws Exception {
    MockMultipartFile file =
        new MockMultipartFile("file", "input.tif", "image/tiff", new byte[] {1, 2, 3});
    mvc.perform(
            multipart("/layers/geotiff")
                .file(file)
                .param("id", "../bad")
                .param("name", "Fine name")
                .with(userJwt()))
        .andExpect(status().isBadRequest());
  }

  @Test
  void uploadGeoTiff_withIdOfExistingLayer_returns409(@Autowired MockMvc mvc) throws Exception {
    MockMultipartFile file =
        new MockMultipartFile("file", "input.tif", "image/tiff", new byte[] {1, 2, 3});
    mvc.perform(
            multipart("/layers/geotiff")
                .file(file)
                .param("id", "existing")
                .param("name", "Something new")
                .with(userJwt()))
        .andExpect(status().isConflict());
  }

  @Test
  void uploadGeoTiff_nameWithSpacesAndNoId_returns400(@Autowired MockMvc mvc) throws Exception {
    MockMultipartFile file =
        new MockMultipartFile("file", "input.tif", "image/tiff", new byte[] {1, 2, 3});
    mvc.perform(multipart("/layers/geotiff").file(file).param("name", "My Layer").with(userJwt()))
        .andExpect(status().isBadRequest());
  }

  @Test
  void uploadGeoTiff_withIdAndTooLongName_returns400(@Autowired MockMvc mvc) throws Exception {
    MockMultipartFile file =
        new MockMultipartFile("file", "input.tif", "image/tiff", new byte[] {1, 2, 3});
    mvc.perform(
            multipart("/layers/geotiff")
                .file(file)
                .param("id", "long-name")
                .param("name", "x".repeat(201))
                .with(userJwt()))
        .andExpect(status().isBadRequest());
  }

  @Test
  void uploadGeoTiff_happyPath_reportsPyramidToInventory(
      @Autowired MockMvc mvc,
      @Autowired org.lockard.xyztilecache.store.TileInventoryStore inventory)
      throws Exception {
    MockMultipartFile file =
        new MockMultipartFile("file", "input.tif", "image/tiff", new byte[] {1, 2, 3, 4});

    mvc.perform(multipart("/layers/geotiff").file(file).param("name", "counted").with(userJwt()))
        .andExpect(status().isCreated());

    // gdal2tiles writes the pyramid outside the TileWriter path, so the controller reports the
    // totals the tiler measured.
    assertThat(inventory.tiles("counted")).isEqualTo(1);
    assertThat(inventory.bytes("counted")).isEqualTo(2);
  }

  @Test
  void uploadGeoTiff_withAcl_setsAllowedUsersAndGroups(@Autowired MockMvc mvc) throws Exception {
    MockMultipartFile file =
        new MockMultipartFile("file", "input.tif", "image/tiff", new byte[] {1, 2, 3, 4});
    mvc.perform(
            multipart("/layers/geotiff")
                .file(file)
                .param("name", "acl-layer")
                .param("allowedUsers", "alice, bob")
                .param("allowedGroups", "team-foresters")
                .with(userJwt()))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.allowedUsers[0]").value("alice"))
        .andExpect(jsonPath("$.allowedUsers[1]").value("bob"))
        .andExpect(jsonPath("$.allowedGroups[0]").value("team-foresters"));
  }

  @Test
  void uploadGeoTiff_elevation_tilesDemAndMarksEncoding(@Autowired MockMvc mvc) throws Exception {
    Mockito.when(
            tiler.tileElevation(
                any(Path.class),
                any(Path.class),
                Mockito.eq(org.lockard.xyztilecache.elevation.DemEncoding.MAPBOX)))
        .thenAnswer(
            inv -> {
              Path output = inv.getArgument(1);
              Files.createDirectories(output.resolve("3").resolve("1"));
              Files.write(output.resolve("3").resolve("1").resolve("2.png"), new byte[] {1});
              return new GeoTiffTiler.Result(3, 1L, 1L, 1.234);
            });
    MockMultipartFile file =
        new MockMultipartFile("file", "dem.tif", "image/tiff", new byte[] {1, 2, 3, 4});
    mvc.perform(
            multipart("/layers/geotiff")
                .file(file)
                .param("name", "dem-upload")
                .param("elevation", "true")
                .param("encoding", "mapbox")
                .with(userJwt()))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.encoding").value("mapbox"))
        .andExpect(jsonPath("$.maxZoom").value(3))
        // The DEM's native resolution, recorded as a uniform range.
        .andExpect(jsonPath("$.sourceResolution.min").value(1.23))
        .andExpect(jsonPath("$.sourceResolution.max").value(1.23));
    Mockito.verify(tiler, Mockito.never()).tile(any(Path.class), any(Path.class));
  }

  @Test
  void uploadGeoTiff_elevationDefaultsToTerrarium(@Autowired MockMvc mvc) throws Exception {
    Mockito.when(tiler.tileElevation(any(Path.class), any(Path.class), any()))
        .thenAnswer(
            inv -> {
              Path output = inv.getArgument(1);
              Files.createDirectories(output.resolve("0").resolve("0"));
              Files.write(output.resolve("0").resolve("0").resolve("0.png"), new byte[] {1});
              return new GeoTiffTiler.Result(0, 1L, 1L);
            });
    MockMultipartFile file =
        new MockMultipartFile("file", "dem.tif", "image/tiff", new byte[] {1, 2, 3, 4});
    mvc.perform(
            multipart("/layers/geotiff")
                .file(file)
                .param("name", "dem-default")
                .param("elevation", "true")
                .with(userJwt()))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.encoding").value("terrarium"));
  }

  @Test
  void uploadGeoTiff_elevationWithBadEncoding_returns400(@Autowired MockMvc mvc) throws Exception {
    MockMultipartFile file =
        new MockMultipartFile("file", "dem.tif", "image/tiff", new byte[] {1, 2, 3, 4});
    mvc.perform(
            multipart("/layers/geotiff")
                .file(file)
                .param("name", "dem-bad")
                .param("elevation", "true")
                .param("encoding", "rgb")
                .with(userJwt()))
        .andExpect(status().isBadRequest());
  }

  @Test
  void uploadGeoTiff_auto_detectsElevationAndReportsIt(@Autowired MockMvc mvc) throws Exception {
    Mockito.when(tiler.detect(any(Path.class), Mockito.eq("lidar.tif")))
        .thenReturn(
            new org.lockard.xyztilecache.geotiff.DemDetector.Detection(
                true, "single-band Float32, 788 to 1501"));
    Mockito.when(tiler.tileElevation(any(Path.class), any(Path.class), any()))
        .thenAnswer(
            inv -> {
              Path output = inv.getArgument(1);
              Files.createDirectories(output.resolve("0").resolve("0"));
              Files.write(output.resolve("0").resolve("0").resolve("0.png"), new byte[] {1});
              return new GeoTiffTiler.Result(0, 1L, 1L);
            });
    MockMultipartFile file =
        new MockMultipartFile("file", "lidar.tif", "image/tiff", new byte[] {1, 2, 3, 4});
    mvc.perform(multipart("/layers/geotiff").file(file).param("name", "auto-dem").with(userJwt()))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.encoding").value("terrarium"))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                .string("X-GeoTIFF-Detected", "elevation; single-band Float32, 788 to 1501"));
    Mockito.verify(tiler, Mockito.never()).tile(any(Path.class), any(Path.class));
  }

  @Test
  void uploadGeoTiff_auto_imageryIsTiledAsBefore(@Autowired MockMvc mvc) throws Exception {
    MockMultipartFile file =
        new MockMultipartFile("file", "photo.tif", "image/tiff", new byte[] {1, 2, 3, 4});
    mvc.perform(multipart("/layers/geotiff").file(file).param("name", "auto-img").with(userJwt()))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.encoding").doesNotExist())
        .andExpect(jsonPath("$.sourceResolution").doesNotExist())
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                .string("X-GeoTIFF-Detected", "imagery; 3 bands"));
  }

  @Test
  void uploadGeoTiff_explicitChoiceSkipsDetection(@Autowired MockMvc mvc) throws Exception {
    MockMultipartFile file =
        new MockMultipartFile("file", "x.tif", "image/tiff", new byte[] {1, 2, 3, 4});
    mvc.perform(
            multipart("/layers/geotiff")
                .file(file)
                .param("name", "forced-img")
                .param("elevation", "false")
                .with(userJwt()))
        .andExpect(status().isCreated())
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                .string("X-GeoTIFF-Detected", "imagery; requested"));
    Mockito.verify(tiler, Mockito.never()).detect(any(Path.class), any());
  }

  @Test
  void uploadGeoTiff_badElevationValue_returns400(@Autowired MockMvc mvc) throws Exception {
    MockMultipartFile file =
        new MockMultipartFile("file", "x.tif", "image/tiff", new byte[] {1, 2, 3, 4});
    mvc.perform(
            multipart("/layers/geotiff")
                .file(file)
                .param("name", "bad-flag")
                .param("elevation", "maybe")
                .with(userJwt()))
        .andExpect(status().isBadRequest());
  }

  @Test
  void uploadGeoTiff_unreadableFile_returns422(@Autowired MockMvc mvc) throws Exception {
    Mockito.when(tiler.detect(any(Path.class), any()))
        .thenThrow(new IOException("gdalinfo exited 1."));
    MockMultipartFile file =
        new MockMultipartFile("file", "x.tif", "image/tiff", new byte[] {1, 2, 3, 4});
    mvc.perform(multipart("/layers/geotiff").file(file).param("name", "unreadable").with(userJwt()))
        .andExpect(status().isUnprocessableContent());
    assertThat(Paths.get(tileDir.getAbsolutePath(), "unreadable")).doesNotExist();
  }
}
