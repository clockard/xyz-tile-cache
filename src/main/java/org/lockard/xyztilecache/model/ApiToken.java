package org.lockard.xyztilecache.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.List;

/**
 * A personal API token: acts as the user who created it, on every endpoint, with the identity
 * (subject, username, groups, roles) they had at creation. Only a SHA-256 of the secret is stored.
 *
 * @param id public part of the token, shown in listings ({@code xyz_<id>_<secret>})
 * @param subject the creator's principal name (JWT {@code sub}), which owns their exports
 * @param username the creator's {@code preferred_username}, used by layer ACLs
 * @param authorities granted authorities at creation, e.g. {@code ROLE_ADMIN}
 * @param expiresAt null = never
 * @param lastUsedAt last successful use (recorded in batches)
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ApiToken(
    @JsonProperty("id") String id,
    @JsonProperty("name") String name,
    @JsonProperty("subject") String subject,
    @JsonProperty("username") String username,
    @JsonProperty("groups") List<String> groups,
    @JsonProperty("authorities") List<String> authorities,
    @JsonProperty("secretHash") String secretHash,
    @JsonProperty("createdAt") Instant createdAt,
    @JsonProperty("expiresAt") Instant expiresAt,
    @JsonProperty("lastUsedAt") Instant lastUsedAt) {

  public ApiToken {
    groups = groups == null ? List.of() : List.copyOf(groups);
    authorities = authorities == null ? List.of() : List.copyOf(authorities);
  }

  @JsonIgnore
  public boolean isExpired(Instant now) {
    return expiresAt != null && !now.isBefore(expiresAt);
  }

  public ApiToken withLastUsedAt(Instant when) {
    return new ApiToken(
        id, name, subject, username, groups, authorities, secretHash, createdAt, expiresAt, when);
  }

  /** What listings show: everything but the secret's hash. */
  public record Info(
      String id,
      String name,
      String username,
      List<String> groups,
      List<String> authorities,
      Instant createdAt,
      Instant expiresAt,
      Instant lastUsedAt) {}

  public Info info() {
    return new Info(id, name, username, groups, authorities, createdAt, expiresAt, lastUsedAt);
  }
}
