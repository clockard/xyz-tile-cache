package org.lockard.xyztilecache.ui;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;

import com.microsoft.playwright.Locator;
import org.junit.jupiter.api.Test;

/** The layer manager: create, edit and delete a layer; DEM layers show their API links. */
class LayerManagerUiTest extends UiTestBase {

  @Test
  void createEditAndDeleteAnXyzLayer() {
    openAppAsAdmin();
    clickToolbar("manage-layers-btn");
    page.click("#lm-add-btn");
    page.fill("#lf-id", "ui-made");
    page.fill("#lf-name", "Made in the UI");
    page.selectOption("#lf-source-type", "XYZ");
    page.fill("#lf-url", UPSTREAM.baseUrl() + "/tiles/{z}/{x}/{y}.png");
    page.click("#lm-save-btn");

    Locator row = page.locator(".lm-layer-row[data-name=ui-made]");
    assertThat(row.locator(".lm-row-name")).hasText("Made in the UI");
    assertThat(page.locator("#layer-select option[value=ui-made]")).hasCount(1);

    row.locator(".lm-edit-btn").click();
    assertThat(page.locator("#lf-name")).hasValue("Made in the UI");
    page.fill("#lf-name", "Renamed");
    page.click("#lm-save-btn");
    assertThat(row.locator(".lm-row-name")).hasText("Renamed");

    row.locator(".lm-delete-btn").click();
    row.locator(".lm-confirm-del").click();
    assertThat(row).hasCount(0);
    assertThat(page.locator("#layer-select option[value=ui-made]")).hasCount(0);
  }

  @Test
  void demLayerShowsBadgeAndApiLinks() {
    openAppAsAdmin();
    clickToolbar("manage-layers-btn");
    Locator row = page.locator(".lm-layer-row[data-name=terrain]");
    assertThat(row.locator(".lm-dem-badge")).containsText("terrarium");
    assertThat(row.locator(".lm-copy-url")).not().hasCount(0);
  }
}
