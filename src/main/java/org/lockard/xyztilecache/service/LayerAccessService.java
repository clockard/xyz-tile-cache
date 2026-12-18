package org.lockard.xyztilecache.service;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.Layer;
import org.lockard.xyztilecache.model.Preload;
import org.lockard.xyztilecache.security.Roles;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;

@Service
public class LayerAccessService {

  static final String USERNAME_CLAIM = "preferred_username";
  static final String GROUPS_CLAIM = "groups";

  /** Granted to the renderer sidecar by {@code RenderTokenAuthFilter}: read-only, every layer. */
  public static final String RENDERER_AUTHORITY = "ROLE_RENDERER";

  private final String adminAuthority;

  public LayerAccessService(XyzConfiguration configuration) {
    this.adminAuthority = Roles.authority(configuration.getAdminRole());
  }

  public boolean canRead(Layer layer, Authentication auth) {
    return checkAccess(layer.isPublic(), layer.allowedUsers(), layer.allowedGroups(), auth);
  }

  /**
   * Throws {@link AccessDeniedException} unless the current caller may read {@code layer}; answered
   * with 401 for anonymous callers and 403 otherwise.
   */
  public void requireRead(Layer layer) {
    if (!canRead(layer, currentAuthentication())) {
      throw new AccessDeniedException("Access denied to layer " + layer.effectiveId());
    }
  }

  /** The caller of the current request (may be anonymous or null). */
  public static Authentication currentAuthentication() {
    return SecurityContextHolder.getContext().getAuthentication();
  }

  /** Read check for anything carrying a user/group ACL (empty lists = public). */
  public boolean canRead(
      List<String> allowedUsers, List<String> allowedGroups, Authentication auth) {
    return checkAccess(
        allowedUsers.isEmpty() && allowedGroups.isEmpty(), allowedUsers, allowedGroups, auth);
  }

  public boolean canViewPreload(Preload preload, Authentication auth) {
    return checkAccess(
        preload.isPublic(), preload.getAllowedUsers(), preload.getAllowedGroups(), auth);
  }

  private boolean checkAccess(
      boolean isPublic,
      List<String> allowedUsers,
      List<String> allowedGroups,
      Authentication auth) {
    if (isPublic) {
      return true;
    }
    if (!isAuthenticated(auth)) {
      return false;
    }
    if (hasAdminRole(auth) || isRenderer(auth)) {
      return true;
    }
    if (!(auth.getPrincipal() instanceof Jwt jwt)) {
      return false;
    }
    String username = jwt.getClaimAsString(USERNAME_CLAIM);
    if (username != null && allowedUsers.contains(username)) {
      return true;
    }
    List<String> groups = jwt.getClaimAsStringList(GROUPS_CLAIM);
    if (groups == null) {
      return false;
    }
    for (String group : groups) {
      if (allowedGroups.contains(group)) {
        return true;
      }
    }
    return false;
  }

  /** No caller, or Spring Security's anonymous user. */
  public static boolean isAnonymous(Authentication auth) {
    return !isAuthenticated(auth);
  }

  private static boolean isAuthenticated(Authentication auth) {
    return auth != null
        && auth.isAuthenticated()
        && !"anonymousUser".equals(String.valueOf(auth.getPrincipal()));
  }

  /** True for the renderer sidecar's service token (read-only access to every layer). */
  public boolean isRenderer(Authentication auth) {
    if (auth == null || auth.getAuthorities() == null) return false;
    for (GrantedAuthority authority : auth.getAuthorities()) {
      if (RENDERER_AUTHORITY.equals(authority.getAuthority())) return true;
    }
    return false;
  }

  public boolean isAdmin(Authentication auth) {
    return hasAdminRole(auth);
  }

  private boolean hasAdminRole(Authentication auth) {
    Collection<? extends GrantedAuthority> authorities =
        auth.getAuthorities() == null ? Collections.emptyList() : auth.getAuthorities();
    for (GrantedAuthority authority : authorities) {
      if (adminAuthority.equals(authority.getAuthority())) {
        return true;
      }
    }
    return false;
  }
}
