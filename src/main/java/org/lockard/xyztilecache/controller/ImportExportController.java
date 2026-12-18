package org.lockard.xyztilecache.controller;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.lockard.xyztilecache.export.ExportService;
import org.lockard.xyztilecache.export.ZipPackageReader;
import org.lockard.xyztilecache.model.ExportJob;
import org.lockard.xyztilecache.model.ExportRequest;
import org.lockard.xyztilecache.model.ImportSummary;
import org.lockard.xyztilecache.model.JobStatus;
import org.lockard.xyztilecache.service.LayerAccessService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
class ImportExportController {

  private static final Logger LOGGER = LoggerFactory.getLogger(ImportExportController.class);

  private final ZipPackageReader zipReader;
  private final ExportService exportService;

  ImportExportController(ZipPackageReader zipReader, ExportService exportService) {
    this.zipReader = zipReader;
    this.exportService = exportService;
  }

  @PostMapping(value = "/export", consumes = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> submitExport(@RequestBody ExportRequest request) throws IOException {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    return ResponseEntity.accepted().body(exportService.submit(request, auth));
  }

  @GetMapping("/exports")
  ResponseEntity<?> listExports() {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    if (!isRealUser(auth)) {
      return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
    }
    return ResponseEntity.ok(exportService.listForOwner(auth.getName()));
  }

  @GetMapping("/exports/{id}")
  ResponseEntity<?> getExportStatus(@PathVariable("id") String id) {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    if (!isRealUser(auth)) {
      return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
    }
    return ResponseEntity.ok(exportService.statusFor(exportService.findOwned(id, auth)));
  }

  @GetMapping("/exports/{id}/download")
  void downloadExport(@PathVariable("id") String id, HttpServletResponse response)
      throws IOException {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    if (!isRealUser(auth)) {
      writeError(response, HttpStatus.UNAUTHORIZED, "Authentication required");
      return;
    }
    Optional<ExportJob> jobOpt = exportService.getJob(id);
    if (jobOpt.isEmpty()) {
      writeError(response, HttpStatus.NOT_FOUND, "Export job not found");
      return;
    }
    ExportJob job = jobOpt.get();
    if (!job.getOwnerName().equals(auth.getName())) {
      writeError(response, HttpStatus.FORBIDDEN, "Access denied");
      return;
    }
    if (job.getStatus() != JobStatus.DONE) {
      writeError(response, HttpStatus.CONFLICT, "Export not ready: " + job.getStatus());
      return;
    }
    Path tempFile = exportService.fileOf(job);
    long size;
    try {
      size = Files.size(tempFile);
    } catch (IOException e) {
      // Measured before a single header is written. Doing it afterwards leaves the response
      // committed with a 200 and no way to report the problem, so the connection simply dies and
      // the client reports a failed transfer against a successful status.
      LOGGER.warn("Export file for job {} is missing: {}", id, tempFile);
      writeError(response, HttpStatus.NOT_FOUND, "Export file is no longer available");
      return;
    }

    response.setStatus(HttpServletResponse.SC_OK);
    response.setContentType(contentTypeOf(job.getFilename()));
    response.setHeader(
        HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + job.getFilename() + "\"");
    // Declare the length so the response is fixed-length rather than chunked; chunked attachment
    // bodies are prone to being reset by intermediary proxies/AV scanners, and a known length also
    // gives clients a real download progress bar.
    response.setContentLengthLong(size);
    try {
      Files.copy(tempFile, response.getOutputStream());
    } catch (IOException e) {
      // A transfer that dies partway used to take the export with it: the job was already claimed
      // and the file deleted in a finally, so every retry answered 404. Leave both in place and
      // let the caller try again; the sweeper still clears it at its expiry.
      LOGGER.warn("Export download for job {} did not complete; keeping it for a retry.", id, e);
      return;
    }

    // Consumed only once the bytes are actually out.
    exportService.claimDownload(id);
    try {
      Files.deleteIfExists(tempFile);
    } catch (IOException e) {
      LOGGER.warn("Failed to delete export temp file {}", tempFile, e);
    }
  }

  @PostMapping(value = "/import", consumes = "multipart/form-data")
  ResponseEntity<?> importZip(@RequestParam("file") MultipartFile file) throws IOException {
    if (file == null || file.isEmpty()) {
      return ResponseEntity.badRequest().body("file is required");
    }
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    try (var in = file.getInputStream()) {
      ImportSummary summary = zipReader.importZip(in, auth);
      return ResponseEntity.ok(summary);
    }
  }

  static String contentTypeOf(String filename) {
    if (filename.endsWith(".mbtiles")) return "application/vnd.sqlite3";
    if (filename.endsWith(".pmtiles")) return "application/vnd.pmtiles";
    return "application/zip";
  }

  private static boolean isRealUser(Authentication auth) {
    return !LayerAccessService.isAnonymous(auth);
  }

  private static void writeError(HttpServletResponse response, HttpStatus status, String message)
      throws IOException {
    response.setStatus(status.value());
    response.setContentType(MediaType.TEXT_PLAIN_VALUE);
    response.getWriter().write(message);
  }
}
