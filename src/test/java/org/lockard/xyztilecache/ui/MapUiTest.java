package org.lockard.xyztilecache.ui;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;

import org.junit.jupiter.api.Test;

/** Loading the map, picking layers, signing in and out. */
class MapUiTest extends UiTestBase {

  @Test
  void anonymousPageLoadsAndShowsTilesOfThePickedLayer() {
    page.waitForResponse(
        r -> r.url().contains("/tilesZYX/streets/") && r.status() == 200, this::openApp);
    // DEM layers are raw data: they stay out of the base-map picker.
    assertThat(page.locator("#layer-select option[value=streets]")).hasCount(1);
    assertThat(page.locator("#layer-select option[value=terrain]")).hasCount(0);
    // Admin controls stay hidden for anonymous users.
    assertThat(page.locator("#manage-layers-btn")).isHidden();
    assertThat(page.locator("#login-btn")).isVisible();
  }

  @Test
  void tokenLoginShowsAdminControlsAndLogoutHidesThem() {
    openAppAsAdmin();
    assertThat(page.locator("#user-display")).containsText("Admin");
    assertThat(page.locator("#manage-layers-btn")).isVisible();

    clickToolbar("logout-btn");
    assertThat(page.locator("#login-btn")).isVisible();
    assertThat(page.locator("#manage-layers-btn")).isHidden();
  }

  @Test
  void wrongTokenIsRejected() {
    allowHttpError(401);
    openApp();
    clickToolbar("login-btn");
    page.fill("#login-token-input", "not-the-token");
    page.click("#submit-login");
    assertThat(page.locator("#login-status")).hasText("Invalid token.");
  }
}
