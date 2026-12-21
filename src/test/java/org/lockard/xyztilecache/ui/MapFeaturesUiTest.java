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

  /** A click used to re-insert every toolbar item, which closed the dropdown as it opened. */
  @Test
  void elevationPickerStaysOpenWhenClicked() {
    openApp();
    page.waitForTimeout(500); // the toolbar's first layouts
    page.evaluate(
        "() => { window.toolbarMoves = 0;"
            + " new MutationObserver((records) => { window.toolbarMoves += records.length; })"
            + ".observe(document.getElementById('toolbar'), {subtree: true, childList: true}); }");
    page.click("#elevation-select");
    page.waitForTimeout(500);
    assertThat(page.locator("#elevation-select")).isFocused();
    org.assertj.core.api.Assertions.assertThat(page.evaluate("() => window.toolbarMoves"))
        .isEqualTo(0);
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

  /** The 2D map is hidden in 3D: the search must ask and answer through the 3D camera. */
  @Test
  void placeSearchWorksInThe3dView() throws Exception {
    if (areas.find("springfield").isEmpty()) {
      GeocoderTestData.addBuiltArea(areas, geocoder, "springfield", List.of());
    }
    openApp();
    LocatorAssertions.IsVisibleOptions slow =
        new LocatorAssertions.IsVisibleOptions().setTimeout(60_000);
    for (String renderer : List.of("maplibre", "cesium")) {
      // Leaving MapLibre drops its WebGL context, which waits for every frame still queued. In
      // software GL (no GPU on CI) the pitched terrain frames of the first round take ~30 s on
      // two cores, and the page does not answer until they are done.
      page.selectOption(
          "#renderer-select",
          renderer,
          new com.microsoft.playwright.Page.SelectOptionOptions()
              .setForce(true)
              .setTimeout(120_000));
      if (!"true".equals(page.getAttribute("#view3d-btn", "aria-pressed"))) {
        clickToolbar("view3d-btn");
      }
      assertThat(page.locator("#map3d canvas").first()).isVisible(slow);
      page.waitForFunction("() => view3d.mlMap || view3d.widget");

      Locator input = page.locator("#geocode-input");
      input.fill("Springfield");
      input.press("Enter");
      Locator first = page.locator("#geocode-results .geocode-name").first();
      assertThat(first).hasText("Springfield");
      first.click();
      // The camera ends up over the place, and the place is marked.
      page.waitForFunction(
          "() => { const r = geocoder.lastResults[0], c = cameraFrom3d();"
              + " return Math.abs(c.lng - r.lon) < 0.01 && Math.abs(c.lat - r.lat) < 0.01"
              + " && view3d.placeMarker; }");
      Locator popup = page.locator("#map3d .geocode-popup");
      assertThat(popup.locator(".geocode-popup-title")).hasText("Springfield");
      String found = popup.locator(".geocode-popup-coords").textContent();

      // Right-click: "What's here?" moves the popup to that spot.
      page.waitForTimeout(2500); // the flight
      var box = page.locator("#map3d").boundingBox();
      page.mouse()
          .click(
              box.x + box.width / 2 + 150,
              box.y + box.height / 2 + 100,
              new com.microsoft.playwright.Mouse.ClickOptions()
                  .setButton(com.microsoft.playwright.options.MouseButton.RIGHT));
      assertThat(popup.locator(".geocode-popup-coords")).not().hasText(found);
      assertThat(popup).isVisible();

      popup.locator(".geocode-popup-close").click();
      assertThat(popup).hasCount(0);
      page.waitForFunction("() => !view3d.placeMarker && !geocoder.place");
    }
    assertThat(page.locator("#map3d .maplibregl-marker")).hasCount(0);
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
