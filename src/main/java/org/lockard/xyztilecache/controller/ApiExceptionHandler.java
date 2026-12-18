package org.lockard.xyztilecache.controller;

import java.io.IOException;
import java.util.NoSuchElementException;
import org.lockard.xyztilecache.cache.UpstreamUnavailableException;
import org.lockard.xyztilecache.handler.TileNotFoundException;
import org.lockard.xyztilecache.service.HttpFetcher;
import org.lockard.xyztilecache.service.LayerAccessService;
import org.lockard.xyztilecache.service.PmtilesUploadService;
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
 * not catch to build error responses. Error bodies are the exception message as plain text (none
 * for 404/503 and server errors). APIs with their own error format (OpenTopoData, Nominatim) keep a
 * controller-local {@code @ExceptionHandler}, which takes precedence.
 *
 * <table>
 *   <tr><td>{@link IllegalArgumentException}, upload rejected</td><td>400</td></tr>
 *   <tr><td>{@link NoSuchElementException}, {@link TileNotFoundException}</td><td>404</td></tr>
 *   <tr><td>{@link IllegalStateException}, {@link LayerAlreadyExistsException}</td><td>409</td></tr>
 *   <tr><td>a required external tool is missing</td><td>422</td></tr>
 *   <tr><td>{@link HttpFetcher.FetchException} (an upstream we read from failed)</td><td>502</td></tr>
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
  ResponseEntity<String> badRequest(RuntimeException e) {
    return text(HttpStatus.BAD_REQUEST, e.getMessage());
  }

  @ExceptionHandler(NoSuchElementException.class)
  ResponseEntity<String> notFound(NoSuchElementException e) {
    return e.getMessage() == null
        ? ResponseEntity.notFound().build()
        : text(HttpStatus.NOT_FOUND, e.getMessage());
  }

  @ExceptionHandler(TileNotFoundException.class)
  ResponseEntity<String> noTile() {
    return ResponseEntity.notFound().build();
  }

  /** 401 for anonymous callers (they may sign in), 403 for signed-in ones. */
  @ExceptionHandler(AccessDeniedException.class)
  ResponseEntity<String> denied() {
    return ResponseEntity.status(
            LayerAccessService.isAnonymous(LayerAccessService.currentAuthentication())
                ? HttpStatus.UNAUTHORIZED
                : HttpStatus.FORBIDDEN)
        .build();
  }

  /** For the odd status no exception type stands for; the reason is the body. */
  @ExceptionHandler(ResponseStatusException.class)
  ResponseEntity<String> status(ResponseStatusException e) {
    return e.getReason() == null
        ? ResponseEntity.status(e.getStatusCode()).build()
        : ResponseEntity.status(e.getStatusCode())
            .contentType(MediaType.TEXT_PLAIN)
            .body(e.getReason());
  }

  @ExceptionHandler({IllegalStateException.class, LayerAlreadyExistsException.class})
  ResponseEntity<String> conflict(RuntimeException e) {
    return text(HttpStatus.CONFLICT, e.getMessage());
  }

  @ExceptionHandler(PmtilesUploadService.ConverterUnavailableException.class)
  ResponseEntity<String> toolMissing(RuntimeException e) {
    return text(HttpStatus.UNPROCESSABLE_CONTENT, e.getMessage());
  }

  @ExceptionHandler(HttpFetcher.FetchException.class)
  ResponseEntity<String> badGateway(HttpFetcher.FetchException e) {
    return text(HttpStatus.BAD_GATEWAY, e.getMessage());
  }

  @ExceptionHandler(UpstreamUnavailableException.class)
  ResponseEntity<String> unavailable(UpstreamUnavailableException e) {
    LOGGER.debug("Upstream unavailable: {}", e.getMessage());
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
  }

  @ExceptionHandler(IOException.class)
  ResponseEntity<String> serverError(IOException e) {
    LOGGER.error("Request failed", e);
    return ResponseEntity.internalServerError().build();
  }

  private static ResponseEntity<String> text(HttpStatus status, String message) {
    return ResponseEntity.status(status)
        .contentType(MediaType.TEXT_PLAIN)
        .body(message == null ? status.getReasonPhrase() : message);
  }
}
