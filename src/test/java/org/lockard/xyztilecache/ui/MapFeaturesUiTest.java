package org.lockard.xyztilecache.ui;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.assertions.LocatorAssertions;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.lockard.xyztilecache.geocoder.GeocoderAreaStore;
import org.lockard.xyztilecache.geocoder.GeocoderService;
import org.lockard.xyztilecache.geocoder.GeocoderTestData;
import org.springframework.beans.factory.annotation.Autowired;

/** Elevation readout, 3D view, place search and the toolbar's overflow menu. */
class MapFeaturesUiTest extends UiTestBase {

  @Autowired GeocoderAreaStore areas;
  @Autowired GeocoderService geocoder;

  @Test
  void elevationReadoutShowsTheHeightUnderTheCursor() {
    openApp();
    page.selectOption("#elevation-select", "terrain");
    var box = page.locator("#map").boundingBox();
    page.mouse().move(box.x + box.width / 2, box.y + box.height / 2);
    page.mouse().move(box.x + box.width / 2 + 5, box.y + box.height / 2 + 5);
    assertThat(page.locator("#elevation-readout"))
        .containsText(java.util.regex.Pattern.compile("1[,.]?234"));
  }

  @Test
  void threeDimensionalViewInMapLibreAndCesium() {
    openApp();
    page.selectOption("#elevation-select", "terrain");
    page.selectOption(
        "#renderer-select",
        "maplibre",
        new com.microsoft.playwright.Page.SelectOptionOptions().setForce(true));
    clickToolbar("view3d-btn");
    LocatorAssertions.IsVisibleOptions slow =
        new LocatorAssertions.IsVisibleOptions().setTimeout(60_000);
    assertThat(page.locator("#map3d canvas").first()).isVisible(slow);

    page.selectOption("#renderer-select", "cesium");
    assertThat(page.locator("#map3d .cesium-widget canvas").first()).isVisible(slow);

    clickToolbar("view3d-btn");
    assertThat(page.locator("#map3d")).isHidden();
  }

  @Test
  void placeSearchAnswersOnEnter() throws Exception {
    if (areas.find("springfield").isEmpty()) {
      GeocoderTestData.addBuiltArea(areas, geocoder, "springfield", List.of());
    }
    openApp();
    Locator input = page.locator("#geocode-input");
    input.fill("Springfield");
    input.press("Enter");
    assertThat(page.locator("#geocode-results .geocode-name").first()).hasText("Springfield");
  }

  @Test
  void narrowToolbarMovesItemsIntoTheMenu() {
    page.setViewportSize(700, 800);
    openAppAsAdmin();
    Locator more = page.locator("#toolbar-more-btn");
    assertThat(more).isVisible();
    more.click();
    Locator menu = page.locator("#toolbar-menu");
    assertThat(menu.locator("#manage-layers-btn")).isVisible();
    menu.locator("#manage-layers-btn").click();
    assertThat(page.locator("#layer-manager-overlay")).isVisible();
  }
}
