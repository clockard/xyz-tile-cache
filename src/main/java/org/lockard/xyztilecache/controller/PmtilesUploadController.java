package org.lockard.xyztilecache.controller;

import java.io.IOException;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.lockard.xyztilecache.pmtilessource.PmtilesUploadService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
class PmtilesUploadController {

  private final PmtilesUploadService uploads;

  PmtilesUploadController(PmtilesUploadService uploads) {
    this.uploads = uploads;
  }

  /** Creates a PMTiles layer whose archives are the uploaded files. */
  @PostMapping(value = "/layers/pmtiles", consumes = "multipart/form-data")
  ResponseEntity<?> createFromUpload(
      @RequestParam("id") String rawId,
      @RequestParam("files") List<MultipartFile> files,
      @Nullable @RequestParam(value = "name", required = false) String name,
      @Nullable @RequestParam(value = "maxZoom", required = false) Integer maxZoom,
      @Nullable @RequestParam(value = "attribution", required = false) String attribution,
      @Nullable @RequestParam(value = "allowedUsers", required = false) String allowedUsers,
      @Nullable @RequestParam(value = "allowedGroups", required = false) String allowedGroups)
      throws IOException {
    String id = rawId == null ? "" : rawId.trim();
    var installed =
        uploads.createLayer(
            id,
            name,
            maxZoom,
            attribution,
            GeoTiffController.commaSeparated(allowedUsers),
            GeoTiffController.commaSeparated(allowedGroups),
            files);
    return ResponseEntity.status(HttpStatus.CREATED).body(uploads.summary(id, installed));
  }

  /** Adds archives to an existing PMTiles layer. */
  @PostMapping(value = "/layers/{id}/pmtiles", consumes = "multipart/form-data")
  ResponseEntity<?> addToExisting(
      @PathVariable("id") String id, @RequestParam("files") List<MultipartFile> files)
      throws IOException {
    return ResponseEntity.ok(uploads.summary(id, uploads.addArchives(id, files)));
  }
}
