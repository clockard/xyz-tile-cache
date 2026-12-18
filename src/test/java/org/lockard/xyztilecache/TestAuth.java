package org.lockard.xyztilecache;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;

import java.util.List;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/** Signed-in callers for MockMvc requests: a Keycloak JWT with the given identity. */
public final class TestAuth {

  private TestAuth() {}

  /** An admin called {@code admin}. */
  public static RequestPostProcessor admin() {
    return admin("admin");
  }

  /** An admin with the given username (also the JWT subject). */
  public static RequestPostProcessor admin(String username) {
    return jwt()
        .jwt(j -> j.subject(username).claim("preferred_username", username))
        .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"));
  }

  /** A non-admin user in the given groups. */
  public static RequestPostProcessor user(String username, String... groups) {
    return jwt()
        .jwt(
            j -> {
              j.subject(username).claim("preferred_username", username);
              if (groups.length > 0) {
                j.claim("groups", List.of(groups));
              }
            });
  }
}
