package org.lockard.xyztilecache.security;

import java.util.Locale;

/**
 * Maps realm role names to Spring authorities (one rule, locale-independent), and names the
 * Keycloak JWT claims identity is read from.
 */
public final class Roles {

  /** Username claim. */
  public static final String USERNAME_CLAIM = "preferred_username";

  /** Group membership claim (a list). */
  public static final String GROUPS_CLAIM = "groups";

  /** Realm roles: {@code {"realm_access": {"roles": [...]}}}. */
  public static final String REALM_ACCESS_CLAIM = "realm_access";

  public static final String ROLES_KEY = "roles";

  private Roles() {}

  /** {@code admin} → {@code ADMIN}, as {@code hasRole(...)} expects it. */
  public static String name(String role) {
    return role.toUpperCase(Locale.ROOT);
  }

  /** {@code admin} → {@code ROLE_ADMIN}. */
  public static String authority(String role) {
    return "ROLE_" + name(role);
  }
}
