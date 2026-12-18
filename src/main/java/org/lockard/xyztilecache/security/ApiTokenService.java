package org.lockard.xyztilecache.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.lockard.xyztilecache.config.XyzConfiguration;
import org.lockard.xyztilecache.model.ApiToken;
import org.lockard.xyztilecache.store.ApiTokenStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;

/**
 * Personal API tokens for clients that cannot do the Keycloak login: desktop GIS, scripts, field
 * sync. A token is created by a signed-in user and afterwards <em>is</em> that user on every
 * endpoint: it authenticates as a {@link JwtAuthenticationToken} carrying the user's subject,
 * {@code preferred_username}, {@code groups} and roles as they were when the token was created, so
 * layer ACLs, admin checks and export ownership treat it exactly like the user's own login.
 *
 * <p>Tokens look like {@code xyz_<id>_<secret>}. Only a SHA-256 of the 256-bit secret is stored; a
 * fast hash is right here because the secret is random (no dictionary to guess from) and is checked
 * on every tile request.
 */
@Service
public class ApiTokenService {

  private static final Logger LOGGER = LoggerFactory.getLogger(ApiTokenService.class);

  public static final String PREFIX = "xyz_";

  /** Claim marking an authentication as coming from an API token (its id). */
  public static final String TOKEN_CLAIM = "xyz_api_token";

  private static final Pattern FORMAT = Pattern.compile("xyz_([0-9a-f]{16})_([A-Za-z0-9_-]{43})");
  private static final SecureRandom RANDOM = new SecureRandom();

  private final XyzConfiguration configuration;
  private final ApiTokenStore store;
  private final Clock clock;
  private final Map<String, Instant> pendingLastUsed = new ConcurrentHashMap<>();

  @Autowired
  public ApiTokenService(XyzConfiguration configuration, ApiTokenStore store) {
    this(configuration, store, Clock.systemUTC());
  }

  ApiTokenService(XyzConfiguration configuration, ApiTokenStore store, Clock clock) {
    this.configuration = configuration;
    this.store = store;
    this.clock = clock;
  }

  /** A new token: the secret is in {@code token} and is never shown again. */
  public record Created(String token, ApiToken.Info info) {}

  public static boolean looksLikeToken(String value) {
    return value != null && value.startsWith(PREFIX);
  }

  /** True when {@code auth} came from an API token rather than an interactive login. */
  public static boolean isApiToken(Authentication auth) {
    return auth instanceof JwtAuthenticationToken jwt
        && jwt.getToken().getClaims().containsKey(TOKEN_CLAIM);
  }

  /**
   * Creates a token acting as {@code auth}'s user.
   *
   * @param lifetimeDays null for the default; 0 for none (only when no maximum is set)
   * @throws IllegalArgumentException for a bad name or lifetime, or too many tokens
   */
  public Created create(Authentication auth, String name, Integer lifetimeDays) throws IOException {
    XyzConfiguration.ApiTokens settings = configuration.getAuth().getApiTokens();
    String label = name == null ? "" : name.trim();
    if (label.isEmpty() || label.length() > 100) {
      throw new IllegalArgumentException("name is required (at most 100 characters).");
    }
    int days = lifetimeDays == null ? settings.getDefaultLifetimeDays() : lifetimeDays;
    int max = settings.getMaxLifetimeDays();
    if (days < 0 || (max > 0 && (days == 0 || days > max))) {
      throw new IllegalArgumentException(
          max > 0
              ? "lifetimeDays must be between 1 and " + max + "."
              : "lifetimeDays must not be negative.");
    }
    Identity who = Identity.of(auth);
    long owned = store.list().stream().filter(t -> t.subject().equals(who.subject)).count();
    if (owned >= settings.getMaxPerUser()) {
      throw new IllegalArgumentException(
          "You already have " + owned + " tokens; revoke one first.");
    }

    byte[] idBytes = new byte[8];
    byte[] secretBytes = new byte[32];
    RANDOM.nextBytes(idBytes);
    RANDOM.nextBytes(secretBytes);
    String id = HexFormat.of().formatHex(idBytes);
    String secret = Base64.getUrlEncoder().withoutPadding().encodeToString(secretBytes);
    Instant now = clock.instant();
    ApiToken token =
        new ApiToken(
            id,
            label,
            who.subject,
            who.username,
            who.groups,
            who.authorities,
            hash(secret),
            now,
            days == 0 ? null : now.plus(Duration.ofDays(days)),
            null);
    store.add(token);
    LOGGER.info("User '{}' created API token {} ('{}').", who.username, id, label);
    return new Created(PREFIX + id + "_" + secret, token.info());
  }

  /** The caller's own tokens; an admin passing {@code all} sees everyone's. */
  public List<ApiToken.Info> list(Authentication auth, boolean all) {
    String subject = Identity.of(auth).subject;
    return store.list().stream()
        .filter(t -> all || t.subject().equals(subject))
        .map(t -> withPendingUse(t).info())
        .sorted((a, b) -> b.createdAt().compareTo(a.createdAt()))
        .toList();
  }

  /**
   * Revokes a token of the caller's, or anyone's for an admin.
   *
   * @throws NoSuchElementException when there is no such token the caller may revoke
   */
  public void revoke(Authentication auth, String id, boolean admin) throws IOException {
    String subject = Identity.of(auth).subject;
    ApiToken token =
        store
            .find(id)
            .filter(t -> admin || t.subject().equals(subject))
            .orElseThrow(() -> new NoSuchElementException("Token not found."));
    store.remove(token.id());
    pendingLastUsed.remove(token.id());
    LOGGER.info("API token {} of '{}' revoked by '{}'.", id, token.username(), auth.getName());
  }

  /**
   * The authentication {@code presented} stands for, or empty when it is not a valid, unexpired
   * token.
   */
  public Optional<Authentication> authenticate(String presented) {
    if (!configuration.getAuth().getApiTokens().isEnabled() || presented == null) {
      return Optional.empty();
    }
    Matcher m = FORMAT.matcher(presented.trim());
    if (!m.matches()) return Optional.empty();
    Optional<ApiToken> found = store.find(m.group(1));
    if (found.isEmpty()) return Optional.empty();
    ApiToken token = found.get();
    byte[] expected = HexFormat.of().parseHex(token.secretHash());
    if (!MessageDigest.isEqual(expected, sha256(m.group(2)))) return Optional.empty();
    Instant now = clock.instant();
    if (token.isExpired(now)) return Optional.empty();
    pendingLastUsed.put(token.id(), now);
    return Optional.of(toAuthentication(token, now));
  }

  /** The token's user, as the JWT their login would carry. */
  static Authentication toAuthentication(ApiToken token, Instant now) {
    Map<String, Object> claims = new LinkedHashMap<>();
    claims.put("sub", token.subject());
    claims.put(Roles.USERNAME_CLAIM, token.username());
    claims.put(Roles.GROUPS_CLAIM, token.groups());
    List<String> roles = new ArrayList<>();
    for (String a : token.authorities()) {
      if (a.startsWith("ROLE_")) roles.add(a.substring(5).toLowerCase(java.util.Locale.ROOT));
    }
    claims.put(Roles.REALM_ACCESS_CLAIM, Map.of(Roles.ROLES_KEY, roles));
    claims.put(TOKEN_CLAIM, token.id());
    Jwt jwt =
        Jwt.withTokenValue(PREFIX + token.id())
            .header("alg", "none")
            .claims(c -> c.putAll(claims))
            .issuedAt(token.createdAt())
            .expiresAt(token.expiresAt() != null ? token.expiresAt() : now.plus(Duration.ofDays(1)))
            .build();
    List<GrantedAuthority> authorities = new ArrayList<>();
    token.authorities().forEach(a -> authorities.add(new SimpleGrantedAuthority(a)));
    return new JwtAuthenticationToken(jwt, authorities, token.subject());
  }

  /** Writes last-use times collected since the previous flush. */
  @Scheduled(fixedDelayString = "${xyz.auth.apiTokens.lastUsedFlushSeconds:300}000")
  public void flushLastUsed() {
    if (pendingLastUsed.isEmpty()) return;
    Map<String, Instant> batch = new LinkedHashMap<>(pendingLastUsed);
    batch.forEach(pendingLastUsed::remove);
    try {
      store.recordLastUsed(batch);
    } catch (IOException e) {
      LOGGER.warn("Could not record API token use: {}", e.getMessage());
    }
  }

  private ApiToken withPendingUse(ApiToken t) {
    Instant pending = pendingLastUsed.get(t.id());
    return pending != null ? t.withLastUsedAt(pending) : t;
  }

  static String hash(String secret) {
    return HexFormat.of().formatHex(sha256(secret));
  }

  private static byte[] sha256(String value) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Who a signed-in caller is, in the terms a token records. */
  private record Identity(
      String subject, String username, List<String> groups, List<String> authorities) {
    static Identity of(Authentication auth) {
      String subject = auth.getName();
      String username = subject;
      List<String> groups = List.of();
      if (auth instanceof JwtAuthenticationToken jwtAuth) {
        Jwt jwt = jwtAuth.getToken();
        String preferred = jwt.getClaimAsString(Roles.USERNAME_CLAIM);
        if (preferred != null && !preferred.isBlank()) username = preferred;
        List<String> g = jwt.getClaimAsStringList(Roles.GROUPS_CLAIM);
        if (g != null) groups = g;
      }
      List<String> authorities =
          auth.getAuthorities().stream().map(GrantedAuthority::getAuthority).sorted().toList();
      return new Identity(subject, username, groups, authorities);
    }
  }
}
