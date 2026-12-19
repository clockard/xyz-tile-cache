package org.lockard.xyztilecache.controller;

import java.io.IOException;
import java.util.Map;
import java.util.NoSuchElementException;
import org.lockard.xyztilecache.cache.TileNotFoundException;
import org.lockard.xyztilecache.cache.TileSourceException;
import org.lockard.xyztilecache.cache.UpstreamUnavailableException;
import org.lockard.xyztilecache.pmtilessource.PmtilesUploadService;
import org.lockard.xyztilecache.service.HttpFetcher;
import org.lockard.xyztilecache.service.LayerAccessService;
import org.lockard.xyztilecache.store.LayerAlreadyExistsException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

/**
 * The one mapping from exceptions to HTTP statuses for every controller. Controllers throw; they do
 * not catch to build error responses. Every error body is {@code {"error": "<message>"}} as JSON:
 * the exception's message, or the status reason phrase when it has none (always for 500, so
 * internal details stay in the log). The one exception is "no such tile" (404 with an empty body:
 * map clients only look at the status). APIs with their own error format (OpenTopoData, Nominatim)
 * keep a controller-local {@code @ExceptionHandler}, which takes precedence.
 *
 * <table>
 *   <tr><td>{@link IllegalArgumentException}, upload rejected</td><td>400</td></tr>
 *   <tr><td>{@link NoSuchElementException}, {@link TileNotFoundException}</td><td>404</td></tr>
 *   <tr><td>{@link IllegalStateException}, {@link LayerAlreadyExistsException}, {@link
 *   HttpFetcher.OfflineException} (offline mode refused an upstream request)</td><td>409</td></tr>
 *   <tr><td>{@link HttpFetcher.FetchException}, {@link TileSourceException} (an upstream or tile
 *   source failed)</td><td>502</td></tr>
 *   <tr><td>{@link UpstreamUnavailableException} (source blocked or throttled)</td><td>503</td></tr>
 *   <tr><td>any other {@link IOException}</td><td>500</td></tr>
 * </table>
 *
 * Read denials ({@code AccessDeniedException}, see {@link LayerAccessService#requireRead}) answer
 * 401 for anonymous callers and 403 otherwise.
 */
@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE)
public class ApiExceptionHandler {

  private static final Logger LOGGER = LoggerFactory.getLogger(ApiExceptionHandler.class);

  @ExceptionHandler({
    IllegalArgumentException.class,
    PmtilesUploadService.UploadRejectedException.class
  })
  ResponseEntity<Map<String, String>> badRequest(RuntimeException e) {
    return error(HttpStatus.BAD_REQUEST, e.getMessage());
  }

  @ExceptionHandler(NoSuchElementException.class)
  ResponseEntity<Map<String, String>> notFound(NoSuchElementException e) {
    return error(HttpStatus.NOT_FOUND, e.getMessage());
  }

  @ExceptionHandler(TileNotFoundException.class)
  ResponseEntity<Void> noTile() {
    return ResponseEntity.notFound().build();
  }

  /** 401 for anonymous callers (they may sign in), 403 for signed-in ones. */
  @ExceptionHandler(AccessDeniedException.class)
  ResponseEntity<Map<String, String>> denied(AccessDeniedException e) {
    return error(
        LayerAccessService.isAnonymous(LayerAccessService.currentAuthentication())
            ? HttpStatus.UNAUTHORIZED
            : HttpStatus.FORBIDDEN,
        e.getMessage());
  }

  /** For the odd status no exception type stands for; the reason is the message. */
  @ExceptionHandler(ResponseStatusException.class)
  ResponseEntity<Map<String, String>> status(ResponseStatusException e) {
    HttpStatus status = HttpStatus.resolve(e.getStatusCode().value());
    String message =
        e.getReason() != null ? e.getReason() : status != null ? status.getReasonPhrase() : null;
    return ResponseEntity.status(e.getStatusCode())
        .contentType(MediaType.APPLICATION_JSON)
        .body(Map.of("error", message != null ? message : "Error"));
  }

  @ExceptionHandler({IllegalStateException.class, LayerAlreadyExistsException.class})
  ResponseEntity<Map<String, String>> conflict(RuntimeException e) {
    return error(HttpStatus.CONFLICT, e.getMessage());
  }

  @ExceptionHandler(HttpFetcher.OfflineException.class)
  ResponseEntity<Map<String, String>> offline(HttpFetcher.OfflineException e) {
    return error(HttpStatus.CONFLICT, e.getMessage());
  }

  @ExceptionHandler({HttpFetcher.FetchException.class, TileSourceException.class})
  ResponseEntity<Map<String, String>> badGateway(IOException e) {
    return error(HttpStatus.BAD_GATEWAY, e.getMessage());
  }

  @ExceptionHandler(UpstreamUnavailableException.class)
  ResponseEntity<Map<String, String>> unavailable(UpstreamUnavailableException e) {
    LOGGER.debug("Upstream unavailable: {}", e.getMessage());
    return error(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage());
  }

  @ExceptionHandler(IOException.class)
  ResponseEntity<Map<String, String>> serverError(IOException e) {
    LOGGER.error("Request failed", e);
    return error(HttpStatus.INTERNAL_SERVER_ERROR, null);
  }

  /** The one error body: {@code {"error": message}}, the reason phrase when there is no message. */
  static ResponseEntity<Map<String, String>> error(HttpStatus status, String message) {
    return ResponseEntity.status(status)
        .contentType(MediaType.APPLICATION_JSON)
        .body(
            Map.of(
                "error",
                message == null || message.isBlank() ? status.getReasonPhrase() : message));
  }
}
