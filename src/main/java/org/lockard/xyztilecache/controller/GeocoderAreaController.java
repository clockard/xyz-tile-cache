package org.lockard.xyztilecache.controller;

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import org.lockard.xyztilecache.geocoder.GeocoderArea;
import org.lockard.xyztilecache.geocoder.GeocoderAreaStore;
import org.lockard.xyztilecache.geocoder.GeocoderBuildService;
import org.lockard.xyztilecache.geocoder.GeocoderService;
import org.lockard.xyztilecache.geocoder.GeocoderSources;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.ObjectMapper;

/**
 * Geocoder areas: list and read them (filtered by ACL), and (admin) create, change, build, upload
 * an extract for, and delete them.
 */
@RestController
@RequestMapping("/geocoder")
@ConditionalOnProperty(
    prefix = "xyz.geocoder",
    name = "enabled",
    havingValue = "true",
    matchIfMissing = true)
class GeocoderAreaController {

  private final GeocoderAreaStore store;
  private final GeocoderService geocoder;
  private final GeocoderBuildService builds;
  private final ObjectMapper objectMapper;
  private final GeocoderSources sources;

  GeocoderAreaController(
      GeocoderAreaStore store,
      GeocoderService geocoder,
      GeocoderBuildService builds,
      ObjectMapper objectMapper,
      GeocoderSources sources) {
    this.sources = sources;
    this.store = store;
    this.geocoder = geocoder;
    this.builds = builds;
    this.objectMapper = objectMapper;
  }

  /** The sources an area can be built from, with what each needs; drives the UI's form. */
  @GetMapping("/sources")
  List<Map<String, Object>> sources() {
    return sources.all().stream()
        .filter(c -> c.enabled())
        .sorted(java.util.Comparator.comparing(c -> c.id().ordinal()))
        .map(
            c -> {
              Map<String, Object> m = new LinkedHashMap<>();
              m.put("id", c.id());
              m.put("label", c.label());
              m.put("inputs", c.inputs());
              m.put("rebuildable", c.rebuildable());
              m.put("layers", c.layers());
              return m;
            })
        .toList();
  }

  /** What creating this area would do (or why it cannot be created); creates nothing. */
  @PostMapping(value = "/areas/preview", consumes = MediaType.APPLICATION_JSON_VALUE)
  GeocoderBuildService.Preview preview(@RequestBody GeocoderBuildService.AreaRequest request) {
    return builds.preview(request);
  }

  @GetMapping("/areas")
  List<Map<String, Object>> list() {
    Authentication auth = auth();
    return store.list().stream().filter(a -> geocoder.canRead(a, auth)).map(this::view).toList();
  }

  /** Unknown and unreadable areas are both 404, so private ones do not reveal themselves. */
  @GetMapping("/areas/{id}")
  Map<String, Object> get(@PathVariable("id") String id) {
    return view(readable(id));
  }

  @PostMapping(value = "/areas", consumes = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<Map<String, Object>> create(@RequestBody GeocoderBuildService.AreaRequest request)
      throws IOException {
    GeocoderArea area = builds.create(request);
    return ResponseEntity.status(HttpStatus.CREATED).body(view(area));
  }

  @PutMapping(value = "/areas/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
  Map<String, Object> update(
      @PathVariable("id") String id, @RequestBody GeocoderBuildService.AreaRequest request)
      throws IOException {
    return view(builds.update(id, request));
  }

  @DeleteMapping("/areas/{id}")
  ResponseEntity<Void> delete(@PathVariable("id") String id) throws IOException {
    builds.delete(id);
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/areas/{id}/build")
  ResponseEntity<Map<String, Object>> build(@PathVariable("id") String id) throws IOException {
    return ResponseEntity.accepted().body(view(builds.build(id)));
  }

  /** An OSM extract ({@code .osm.pbf} or {@code .osm}) as multipart field {@code file}. */
  @PostMapping(value = "/areas/{id}/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  ResponseEntity<Map<String, Object>> upload(
      @PathVariable("id") String id, @RequestParam("file") MultipartFile file) throws IOException {
    if (file.isEmpty()) {
      throw new IllegalArgumentException("The uploaded file is empty.");
    }
    try (InputStream in = file.getInputStream()) {
      return ResponseEntity.accepted().body(view(builds.upload(id, in)));
    }
  }

  private GeocoderArea readable(String id) {
    return store
        .find(id)
        .filter(a -> geocoder.canRead(a, auth()))
        .orElseThrow(() -> new NoSuchElementException("Geocoder area '" + id + "' not found."));
  }

  /** The stored area plus its live build progress, if building. */
  @SuppressWarnings("unchecked")
  private Map<String, Object> view(GeocoderArea area) {
    Map<String, Object> out = new LinkedHashMap<>(objectMapper.convertValue(area, Map.class));
    builds.progress(area.id()).ifPresent(p -> out.put("progress", p));
    return out;
  }

  private static Authentication auth() {
    return SecurityContextHolder.getContext().getAuthentication();
  }

  @ExceptionHandler(IllegalArgumentException.class)
  ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException e) {
    return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
  }

  @ExceptionHandler(NoSuchElementException.class)
  ResponseEntity<Map<String, String>> notFound(NoSuchElementException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
  }

  @ExceptionHandler(IllegalStateException.class)
  ResponseEntity<Map<String, String>> conflict(IllegalStateException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
  }
}
