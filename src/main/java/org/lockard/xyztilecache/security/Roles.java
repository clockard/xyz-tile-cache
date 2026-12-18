package org.lockard.xyztilecache.security;

import java.util.Locale;

/** Maps realm role names to Spring authorities: one rule, locale-independent. */
public final class Roles {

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
