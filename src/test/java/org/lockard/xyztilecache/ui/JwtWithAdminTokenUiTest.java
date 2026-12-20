package org.lockard.xyztilecache.ui;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;

import com.microsoft.playwright.Route;
import java.net.URI;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Signing in when the server takes Keycloak JWTs and the static admin token (xyz.auth.mode=jwt with
 * xyz.auth.adminToken). Keycloak is not running: the browser's requests to its login page are
 * answered here. Its application is a second instance on the UI tests' tile directory.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "xyz.auth.mode=jwt",
      "xyz.auth.adminToken=" + UiTestBase.ADMIN_TOKEN,
      "spring.security.oauth2.resourceserver.jwt.issuer-uri=" + JwtWithAdminTokenUiTest.ISSUER
    })
class JwtWithAdminTokenUiTest extends UiTestBase {

  static final String ISSUER = "http://keycloak.test/realms/xyz";

  /** Requests for Keycloak's login page, in order. */
  private final List<String> loginRequests = new CopyOnWriteArrayList<>();

  @BeforeEach
  void stubKeycloak() {
    page.route(
        ISSUER + "/protocol/openid-connect/auth**",
        route -> {
          String url = route.request().url();
          loginRequests.add(url);
          var query = UriComponentsBuilder.fromUri(URI.create(url)).build().getQueryParams();
          if ("none".equals(query.getFirst("prompt"))) {
            // The silent check on page load: nobody is signed in to Keycloak.
            String back =
                java.net.URLDecoder.decode(
                        query.getFirst("redirect_uri"), java.nio.charset.StandardCharsets.UTF_8)
                    + "?error=login_required&state="
                    + query.getFirst("state");
            route.fulfill(html("<meta http-equiv=\"refresh\" content=\"0;url=" + back + "\">"));
          } else {
            route.fulfill(html("<title>Keycloak</title><h1 id=\"kc\">Keycloak sign-in</h1>"));
          }
        });
  }

  private static Route.FulfillOptions html(String body) {
    return new Route.FulfillOptions().setStatus(200).setContentType("text/html").setBody(body);
  }

  @Test
  void loginOffersKeycloakAndTheAdminToken() {
    openApp();
    clickToolbar("login-btn");
    assertThat(page.locator("#login-keycloak-btn")).isVisible();
    assertThat(page.locator("#login-token-input")).isVisible();

    page.click("#login-keycloak-btn");
    assertThat(page.locator("#kc")).isVisible();
    org.assertj.core.api.Assertions.assertThat(loginRequests)
        .last()
        .asString()
        .contains("code_challenge=")
        .doesNotContain("prompt=none");
  }

  @Test
  void adminTokenSignsInStaysOverReloadAndSignsOutWithoutKeycloak() {
    openAppAsAdmin();
    assertThat(page.locator("#user-display")).containsText("Admin");
    assertThat(page.locator("#manage-layers-btn")).isVisible();
    int before = loginRequests.size();

    // The stored token is the session: no silent Keycloak check on the next load.
    page.reload();
    page.waitForSelector("#logout-btn:not(.hidden)");
    assertThat(page.locator("#manage-layers-btn")).isVisible();

    clickToolbar("logout-btn");
    assertThat(page.locator("#login-btn")).isVisible();
    assertThat(page.locator("#manage-layers-btn")).isHidden();
    org.assertj.core.api.Assertions.assertThat(loginRequests).hasSize(before);
    org.assertj.core.api.Assertions.assertThat(page.url()).startsWith(url("/"));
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
