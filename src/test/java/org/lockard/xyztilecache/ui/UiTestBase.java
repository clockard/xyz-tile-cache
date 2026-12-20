package org.lockard.xyztilecache.ui;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.options.ViewportSize;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestInfo;
import org.lockard.xyztilecache.elevation.DemEncoding;
import org.lockard.xyztilecache.elevation.DemTestTiles;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.store.LayerStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

/**
 * Browser tests of the web UI: the real app on a random port, upstream tile sources on WireMock,
 * headless Chromium driven by Playwright. Run with {@code mvn verify -Pui}.
 *
 * <p>Every UI test class shares one Spring context (same properties) and one browser. Each test
 * gets a fresh browser context and fails on any console error, uncaught page error or Content
 * Security Policy violation — that last part replaces checking the console by hand.
 */
@Tag("ui")
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    // Not dynamic properties: a subclass that needs another auth set-up redeclares the annotation
    // (a superclass's @DynamicPropertySource wins over a subclass's).
    properties = {"xyz.auth.mode=token", "xyz.auth.adminToken=" + UiTestBase.ADMIN_TOKEN})
public abstract class UiTestBase {

  static final String ADMIN_TOKEN = "ui-test-admin-token";
  static final Path BASE_DIR;
  static final WireMockServer UPSTREAM =
      new WireMockServer(wireMockConfig().dynamicPort().gzipDisabled(true));

  private static Playwright playwright;
  private static Browser browser;

  static {
    try {
      BASE_DIR = Files.createTempDirectory("xyz-ui-test");
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    UPSTREAM.start();
    UPSTREAM.stubFor(
        get(urlPathMatching("/tiles/.*"))
            .willReturn(aResponse().withHeader("Content-Type", "image/png").withBody(png())));
    UPSTREAM.stubFor(
        get(urlPathMatching("/dem/.*"))
            .willReturn(aResponse().withHeader("Content-Type", "image/png").withBody(demTile())));
    Runtime.getRuntime().addShutdownHook(new Thread(UPSTREAM::stop));
  }

  @DynamicPropertySource
  static void uiProperties(DynamicPropertyRegistry registry) {
    registry.add("xyz.baseTileDirectory", BASE_DIR::toString);
    registry.add("xyz.layers", List::of);
  }

  @LocalServerPort protected int port;
  @Autowired protected LayerStore layerStore;
  @Autowired protected JsonMapper jsonMapper;

  protected BrowserContext context;
  protected Page page;
  protected final List<String> pageErrors = new CopyOnWriteArrayList<>();

  @BeforeEach
  void openBrowser() throws Exception {
    ensureLayer(
        """
        {"id":"streets","name":"Streets","sourceType":"XYZ",
         "urlTemplate":"%s/tiles/{z}/{x}/{y}.png"}"""
            .formatted(UPSTREAM.baseUrl()));
    ensureLayer(
        """
        {"id":"terrain","name":"Terrain","sourceType":"XYZ","maxZoom":12,
         "urlTemplate":"%s/dem/{z}/{x}/{y}.png","sourceInfo":{"encoding":"terrarium"}}"""
            .formatted(UPSTREAM.baseUrl()));

    if (browser == null) {
      playwright = Playwright.create();
      browser =
          playwright
              .chromium()
              .launch(
                  new BrowserType.LaunchOptions()
                      .setArgs(List.of("--use-angle=swiftshader", "--enable-unsafe-swiftshader")));
      Runtime.getRuntime().addShutdownHook(new Thread(playwright::close));
    }
    context =
        browser.newContext(
            new Browser.NewContextOptions()
                .setViewportSize(new ViewportSize(1920, 1000))
                .setAcceptDownloads(true));
    context.addInitScript(
        "document.addEventListener('securitypolicyviolation', e => console.error("
            + "'CSP violation: ' + e.violatedDirective + ' ' + e.blockedURI));");
    page = context.newPage();
    page.setDefaultTimeout(15_000);
    page.onConsoleMessage(
        msg -> {
          if ("error".equals(msg.type()) && !isExpectedNoise(msg.text())) {
            pageErrors.add("console: " + msg.text());
          }
        });
    page.onPageError(error -> pageErrors.add("page error: " + error));
  }

  @AfterEach
  void closeBrowser(TestInfo info) throws IOException {
    Path shots = Path.of("target", "ui-artifacts");
    Files.createDirectories(shots);
    String name =
        info.getTestClass().map(Class::getSimpleName).orElse("ui")
            + "-"
            + info.getTestMethod().map(m -> m.getName()).orElse("test");
    try {
      page.screenshot(new Page.ScreenshotOptions().setPath(shots.resolve(name + ".png")));
    } finally {
      context.close();
    }
    assertThat(pageErrors).as("browser console errors").isEmpty();
  }

  /**
   * Browser messages a test expects. By default only 404s, the normal answer for a tile the source
   * does not have; a test that provokes an error status allows it with {@link #allowHttpError}.
   */
  private final List<String> expectedConsole = new CopyOnWriteArrayList<>(List.of(httpError(404)));

  protected void allowHttpError(int status) {
    expectedConsole.add(httpError(status));
  }

  private static String httpError(int status) {
    return "Failed to load resource: the server responded with a status of " + status;
  }

  private boolean isExpectedNoise(String text) {
    return expectedConsole.stream().anyMatch(text::startsWith);
  }

  protected String url(String path) {
    return "http://localhost:" + port + path;
  }

  /** Opens the app anonymously and waits until the layers are loaded. */
  protected void openApp() {
    page.navigate(url("/"));
    page.waitForFunction("() => document.querySelectorAll('#layer-select option').length > 0");
  }

  /** Opens the app signed in with the admin token. */
  protected void openAppAsAdmin() {
    openApp();
    clickToolbar("login-btn");
    page.fill("#login-token-input", ADMIN_TOKEN);
    page.click("#submit-login");
    page.waitForSelector("#logout-btn:not(.hidden)");
  }

  /** Clicks a toolbar button, opening the overflow menu first if the button moved into it. */
  protected void clickToolbar(String id) {
    if (page.locator("#toolbar-menu #" + id).count() > 0) {
      page.click("#toolbar-more-btn");
    }
    page.click("#" + id);
  }

  /** Draws a rectangle on the 2D map from 40%/40% to 60%/60% of its size (two clicks). */
  protected void drawBoxOnMap() {
    var box = page.locator("#map").boundingBox();
    double x1 = box.x + box.width * 0.4, y1 = box.y + box.height * 0.4;
    double x2 = box.x + box.width * 0.6, y2 = box.y + box.height * 0.6;
    page.mouse().click(x1, y1);
    page.mouse().move(x2, y2, new com.microsoft.playwright.Mouse.MoveOptions().setSteps(5));
    page.mouse().click(x2, y2);
  }

  /** Sets a range or text input and fires the events the page listens to. */
  protected void setValue(String selector, String value) {
    page.locator(selector)
        .evaluate(
            "(el, v) => { el.value = v; el.dispatchEvent(new Event('input', {bubbles: true}));"
                + " el.dispatchEvent(new Event('change', {bubbles: true})); }",
            value);
  }

  protected void ensureLayer(String json) throws Exception {
    Layer layer = jsonMapper.readValue(json, Layer.class);
    if (layerStore.getLayer(layer.effectiveId()).isEmpty()) {
      layerStore.addLayer(layer);
    }
  }

  /** The plain tile every upstream /tiles/ request answers with. */
  protected static byte[] tilePng() {
    return png();
  }

  private static byte[] png() {
    try {
      BufferedImage image = new BufferedImage(256, 256, BufferedImage.TYPE_INT_RGB);
      var g = image.createGraphics();
      g.setColor(new java.awt.Color(0xcfe3c1));
      g.fillRect(0, 0, 256, 256);
      g.dispose();
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      ImageIO.write(image, "png", out);
      return out.toByteArray();
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static byte[] demTile() {
    try {
      return DemTestTiles.flat(256, DemEncoding.TERRARIUM, 1234.0);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }
}
