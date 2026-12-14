package org.lockard.xyztilecache.controller;

import java.io.IOException;
import java.util.Map;
import java.util.NoSuchElementException;
import org.lockard.xyztilecache.security.ApiTokenService;
import org.lockard.xyztilecache.service.LayerAccessService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Personal API tokens of the signed-in user. Managing tokens needs an interactive login: a token
 * cannot create, list or revoke tokens, so a leaked one cannot extend itself.
 */
@RestController
@RequestMapping("/api-tokens")
class ApiTokenController {

  private static final Logger LOGGER = LoggerFactory.getLogger(ApiTokenController.class);

  private final ApiTokenService tokens;
  private final LayerAccessService access;

  ApiTokenController(ApiTokenService tokens, LayerAccessService access) {
    this.tokens = tokens;
    this.access = access;
  }

  record CreateRequest(String name, Integer lifetimeDays) {}

  @GetMapping
  ResponseEntity<?> list(@RequestParam(value = "all", defaultValue = "false") boolean all) {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    if (ApiTokenService.isApiToken(auth)) return viaToken();
    if (all && !access.isAdmin(auth)) {
      return ResponseEntity.status(HttpStatus.FORBIDDEN).body("all=true needs the admin role.");
    }
    return ResponseEntity.ok(tokens.list(auth, all));
  }

  /** Creates a token; the response is the only time its secret is shown. */
  @PostMapping
  ResponseEntity<?> create(@RequestBody CreateRequest request) {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    if (ApiTokenService.isApiToken(auth)) return viaToken();
    try {
      ApiTokenService.Created created =
          tokens.create(
              auth,
              request == null ? null : request.name(),
              request == null ? null : request.lifetimeDays());
      return ResponseEntity.status(HttpStatus.CREATED)
          .body(Map.of("token", created.token(), "info", created.info()));
    } catch (IllegalArgumentException e) {
      return ResponseEntity.badRequest().body(e.getMessage());
    } catch (IOException e) {
      LOGGER.error("Failed to persist API token.", e);
      return ResponseEntity.internalServerError().body("Failed to store the token.");
    }
  }

  /** Revokes one of the caller's tokens (an admin may revoke anyone's). */
  @DeleteMapping("/{id}")
  ResponseEntity<?> revoke(@PathVariable("id") String id) {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    if (ApiTokenService.isApiToken(auth)) return viaToken();
    try {
      tokens.revoke(auth, id, access.isAdmin(auth));
      return ResponseEntity.noContent().build();
    } catch (NoSuchElementException e) {
      return ResponseEntity.notFound().build();
    } catch (IOException e) {
      LOGGER.error("Failed to persist API token removal.", e);
      return ResponseEntity.internalServerError().body("Failed to revoke the token.");
    }
  }

  private static ResponseEntity<?> viaToken() {
    return ResponseEntity.status(HttpStatus.FORBIDDEN)
        .body("API tokens are managed with an interactive login, not with an API token.");
  }
}
