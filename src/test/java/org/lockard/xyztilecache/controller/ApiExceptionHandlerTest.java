package org.lockard.xyztilecache.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.util.NoSuchElementException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.lockard.xyztilecache.cache.TileNotFoundException;
import org.lockard.xyztilecache.cache.TileSourceException;
import org.lockard.xyztilecache.cache.UpstreamUnavailableException;
import org.lockard.xyztilecache.service.HttpFetcher;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** The status every exception type maps to. */
class ApiExceptionHandlerTest {

  @RestController
  static class Thrower {
    @GetMapping("/throw/{kind}")
    String fail(@PathVariable("kind") String kind) throws Exception {
      throw switch (kind) {
        case "iae" -> new IllegalArgumentException("bad input");
        case "nse" -> new NoSuchElementException("no such thing");
        case "tile" -> new TileNotFoundException("x");
        case "ise" -> new IllegalStateException("busy");
        case "source" -> new TileSourceException("source failed", null);
        case "fetch" -> new HttpFetcher.FetchException("upstream said 500", 500, null);
        case "offline" ->
            new HttpFetcher.OfflineException(java.net.URI.create("https://a.example/"));
        case "upstream" -> new UpstreamUnavailableException("blocked");
        case "denied" -> new AccessDeniedException("no");
        case "status" -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "later");
        default -> new IOException("disk");
      };
    }
  }

  private final MockMvc mvc =
      MockMvcBuilders.standaloneSetup(new Thrower())
          .setControllerAdvice(new ApiExceptionHandler())
          .build();

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  @ParameterizedTest
  @CsvSource({
    "iae, 400, bad input",
    "nse, 404, no such thing",
    "ise, 409, busy",
    "source, 502, source failed",
    "fetch, 502, upstream said 500",
    "offline, 409, Offline mode is enabled: no request to a.example is made.",
    "upstream, 503, blocked",
    "denied, 401, no",
    "status, 503, later",
    "io, 500, Internal Server Error"
  })
  void mapsExceptionsToStatusesWithOneErrorBody(String kind, int expected, String message)
      throws Exception {
    mvc.perform(get("/throw/" + kind))
        .andExpect(status().is(expected))
        .andExpect(content().contentType(MediaType.APPLICATION_JSON))
        .andExpect(content().json("{\"error\": \"" + message + "\"}", JsonCompareMode.STRICT));
  }

  @org.junit.jupiter.api.Test
  void noSuchTileIs404WithoutBody() throws Exception {
    mvc.perform(get("/throw/tile"))
        .andExpect(status().isNotFound())
        .andExpect(content().string(""));
  }

  @org.junit.jupiter.api.Test
  void deniedIs403ForSignedInCallers() throws Exception {
    SecurityContextHolder.getContext()
        .setAuthentication(new TestingAuthenticationToken("bob", "pw", "ROLE_USER"));
    mvc.perform(get("/throw/denied")).andExpect(status().isForbidden());
  }
}
