package org.lockard.xyztilecache.controller;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.lockard.xyztilecache.geotiff.GeoTiffUploadService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
class GeoTiffController {

  private final GeoTiffUploadService uploads;

  GeoTiffController(GeoTiffUploadService uploads) {
    this.uploads = uploads;
  }

  @PostMapping(value = "/layers/geotiff", consumes = "multipart/form-data")
  ResponseEntity<?> uploadGeoTiff(
      @Nullable @RequestParam(value = "id", required = false) String id,
      @RequestParam("name") String name,
      @RequestParam("file") MultipartFile file,
      @Nullable @RequestParam(value = "allowedUsers", required = false) String allowedUsers,
      @Nullable @RequestParam(value = "allowedGroups", required = false) String allowedGroups,
      @RequestParam(value = "elevation", defaultValue = "auto") String elevation,
      @Nullable @RequestParam(value = "encoding", required = false) String encoding)
      throws IOException {
    if (file == null || file.isEmpty()) {
      throw new IllegalArgumentException("file is required");
    }
    GeoTiffUploadService.Uploaded uploaded =
        uploads.upload(
            new GeoTiffUploadService.Request(
                id,
                name,
                file.getOriginalFilename(),
                target -> file.transferTo(target.toFile()),
                commaSeparated(allowedUsers),
                commaSeparated(allowedGroups),
                elevation,
                encoding));
    // ASCII only: the reason can quote the uploaded file name, and header values must be ASCII.
    return ResponseEntity.status(HttpStatus.CREATED)
        .header("X-GeoTIFF-Detected", uploaded.detected().replaceAll("[^\\x20-\\x7e]", "?"))
        .body(uploaded.layer());
  }

  static List<String> commaSeparated(@Nullable String raw) {
    if (raw == null || raw.isBlank()) return List.of();
    return Arrays.stream(raw.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
  }
}
