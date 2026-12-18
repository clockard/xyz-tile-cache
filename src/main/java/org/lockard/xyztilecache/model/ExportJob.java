package org.lockard.xyztilecache.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;

/**
 * One export, as recorded in {@code exports.json} so that every instance on the shared directory
 * can report it and serve its file.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ExportJob {

  private final String id;
  private volatile JobStatus status;
  private final String filename;
  private final String file;
  private final String ownerName;
  private volatile String error;
  private final Instant createdAt;
  private final String instanceId;

  /**
   * @param filename the name the download is offered under
   * @param file where the export is staged, relative to {@code {base}/.exports}
   * @param ownerName the user who asked for it
   * @param instanceId the instance that runs the job and keeps its file ({@code
   *     InstanceRegistry.id()})
   */
  @JsonCreator
  public ExportJob(
      @JsonProperty("id") String id,
      @JsonProperty("status") JobStatus status,
      @JsonProperty("filename") String filename,
      @JsonProperty("file") String file,
      @JsonProperty("ownerName") String ownerName,
      @JsonProperty("error") String error,
      @JsonProperty("createdAt") Instant createdAt,
      @JsonProperty("instanceId") String instanceId) {
    this.id = id;
    this.status = status == null ? JobStatus.PENDING : status;
    this.filename = filename;
    this.file = file;
    this.ownerName = ownerName;
    this.error = error;
    this.createdAt = createdAt;
    this.instanceId = instanceId;
  }

  public String getId() {
    return id;
  }

  public JobStatus getStatus() {
    return status;
  }

  public void setStatus(JobStatus status) {
    this.status = status;
  }

  public String getFilename() {
    return filename;
  }

  public String getFile() {
    return file;
  }

  public String getOwnerName() {
    return ownerName;
  }

  public String getError() {
    return error;
  }

  public void setError(String error) {
    this.error = error;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }

  public String getInstanceId() {
    return instanceId;
  }
}
