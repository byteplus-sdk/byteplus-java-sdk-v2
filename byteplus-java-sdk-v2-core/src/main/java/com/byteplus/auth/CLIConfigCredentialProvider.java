package com.byteplus.auth;

import com.byteplus.ApiException;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.function.Function;

/**
 * Provider that resolves credentials from the Byteplus CLI {@code config.json}.
 *
 * <p>Follows the {@link Provider} CQS contract:
 * <ul>
 *   <li>{@link #isExpired()} / {@link #retrieve()} are pure reads.</li>
 *   <li>{@link #refresh()} is the only method that mutates state. It re-reads
 *       the CLI config, resolves the profile's mode to a {@link Provider}
 *       instance, and publishes it.</li>
 * </ul>
 *
 * <p>Intended to be wrapped in a {@link CredentialProvider}, which serializes
 * refresh through a {@link java.util.concurrent.locks.ReadWriteLock} and
 * guarantees the {@code isExpired → refresh → retrieve} sequence. Direct use
 * (without wrapping) is not a supported mode.
 */
public class CLIConfigCredentialProvider implements Provider {

    private static final String PROVIDER_NAME = "CLIConfigCredentialProvider";
    private static final long EXPIRE_BUFFER_SECONDS = 60;
    private static final String LOGIN_CACHE_DIRECTORY_ENV = "BYTEPLUS_LOGIN_CACHE_DIRECTORY";

    private final String profileName;
    private final String configPath;
    /**
     * When true, console-login / SSO delegates write refreshed tokens back to
     * the shared token cache. Only set by {@link #createPersistent} and
     * {@link #refreshCliCredentials}.
     */
    private final boolean persist;
    private Provider delegate;
    private volatile Exception lastPersistError;
    private boolean simpleError;
    private boolean simpleErrorConfigured;

    void setSimpleError(boolean enabled) {
        this.simpleError = enabled;
        this.simpleErrorConfigured = true;
        applySimpleError(delegate);
    }

    private void applySimpleError(Provider provider) {
        if (!simpleErrorConfigured || provider == null) {
            return;
        }
        if (provider.getClass() == StsAssumeRoleProvider.class) {
            ((StsAssumeRoleProvider) provider).setSimpleError(simpleError);
        } else if (provider.getClass() == OidcCredentialProvider.class) {
            ((OidcCredentialProvider) provider).setSimpleError(simpleError);
        } else if (provider.getClass() == SamlCredentialProvider.class) {
            ((SamlCredentialProvider) provider).setSimpleError(simpleError);
        }
    }

    boolean usesStsCredentials() {
        return delegate != null && (delegate.getClass() == StsAssumeRoleProvider.class
                || delegate.getClass() == OidcCredentialProvider.class
                || delegate.getClass() == SamlCredentialProvider.class);
    }

    public CLIConfigCredentialProvider() {
        this(null, null);
    }

    public CLIConfigCredentialProvider(String profileName) {
        this(profileName, null);
    }

    public CLIConfigCredentialProvider(String profileName, String configPath) {
        this(profileName, configPath, false);
    }

    private CLIConfigCredentialProvider(String profileName, String configPath, boolean persist) {
        this.profileName = profileName;
        this.configPath = configPath;
        this.persist = persist;
    }

    /**
     * Returns a provider that behaves like
     * {@link #CLIConfigCredentialProvider(String, String)} but writes refreshed
     * console-login / SSO tokens back to the token cache following the shared
     * cache protocol ({@link CLITokenCacheStore}). Suited for callers that
     * reuse one credential object for a long time: the first resolution and
     * every later renewal are written back, so the {@code bp} CLI and other
     * processes reuse the token. Write-back failures are reported by
     * {@link #getLastPersistError()}.
     *
     * <p>The default constructors only refresh in memory and never write files.
     *
     * @param profileName profile name, same resolution as the constructor
     * @param configPath  config file path, same resolution as the constructor
     */
    public static CLIConfigCredentialProvider createPersistent(String profileName, String configPath) {
        return new CLIConfigCredentialProvider(profileName, configPath, true);
    }

    /**
     * Resolves the CLI profile once. For console-login and SSO profiles an
     * expired access token is refreshed with the cached refresh_token and
     * written back to the token cache following the shared cache protocol, so
     * {@code bp} and other processes reuse it. Other modes do not involve a
     * token cache and simply return credentials ({@code isRefreshed()} is false).
     *
     * @param profileName profile name, same resolution as the constructor
     * @param configPath  config file path, same resolution as the constructor
     * @throws ApiException if credentials cannot be resolved
     */
    public static CLIRefreshResult refreshCliCredentials(String profileName, String configPath)
            throws ApiException {
        CLIConfigCredentialProvider p = createPersistent(profileName, configPath);
        Provider d = p.loadFromConfig();
        CredentialValue value = d.retrieve();
        CLITokenCacheStore.RefreshOutcome o = outcomeOf(d);
        if (o == null) {
            return new CLIRefreshResult(value, false, false, null);
        }
        return new CLIRefreshResult(value, o.refreshed, o.persisted, o.persistError);
    }

    /**
     * Returns the reason the latest renewal could not write the refreshed token
     * back to the token cache; null when it succeeded, nothing was written
     * (another process was writing back, the cache was deleted or already
     * updated), the provider is not persistent, or the mode is not
     * console-login / SSO.
     */
    public Exception getLastPersistError() {
        return lastPersistError;
    }

    private static CLITokenCacheStore.RefreshOutcome outcomeOf(Provider d) {
        if (d instanceof ConsoleLoginRefreshProvider) {
            return ((ConsoleLoginRefreshProvider) d).lastOutcome();
        }
        if (d instanceof SsoRefreshProvider) {
            return ((SsoRefreshProvider) d).lastOutcome();
        }
        return null;
    }

    /**
     * A {@link Provider} that wraps an already-materialized credential value.
     * Used for static AK/SK modes (ak) and for SSO paths where the
     * CLI config or the SSO portal has already returned a full credential.
     *
     * <p>{@link #refresh()} is a no-op: the outer
     * {@link CLIConfigCredentialProvider#refresh()} is the thing that re-reads
     * the CLI config and publishes a new provider instance.
     */
    private static final class StaticCredentialProvider implements Provider {
        private final CredentialValue value;
        private final long expirationSeconds; // epoch seconds; 0 = never expires

        StaticCredentialProvider(CredentialValue value, long expirationSeconds) {
            this.value = value;
            this.expirationSeconds = expirationSeconds;
        }

        @Override
        public boolean isExpired() {
            if (expirationSeconds == 0) {
                return false;
            }
            return System.currentTimeMillis() / 1000 + EXPIRE_BUFFER_SECONDS >= expirationSeconds;
        }

        @Override
        public void refresh() {
            // No-op: the outer CLIConfigCredentialProvider.refresh() re-resolves
            // the profile and publishes a fresh provider instance when this one
            // is reported expired.
        }

        @Override
        public CredentialValue retrieve() {
            return value;
        }
    }

    @Override
    public boolean isExpired() {
        return delegate == null || delegate.isExpired();
    }

    @Override
    public void refresh() throws ApiException {
        Provider d = loadFromConfig();
        CLITokenCacheStore.RefreshOutcome o = outcomeOf(d);
        this.lastPersistError = o == null ? null : o.persistError;
        this.delegate = d;
    }

    @Override
    public CredentialValue retrieve() throws ApiException {
        Provider d = delegate;
        if (d == null) {
            throw new ApiException(PROVIDER_NAME + ": not refreshed; call refresh() first or use CredentialProvider");
        }
        return d.retrieve();
    }

    private Provider loadFromConfig() throws ApiException {
        Path configPath = resolveConfigPath();

        if (!Files.exists(configPath)) {
            throw new ApiException(PROVIDER_NAME + ": config file not found: " + configPath);
        }

        String content;
        try {
            content = new String(Files.readAllBytes(configPath), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ApiException(PROVIDER_NAME + ": failed to read config file: " + configPath + " - " + e.getMessage());
        }

        Gson gson = new Gson();
        Type mapType = new TypeToken<Map<String, Object>>() {}.getType();
        Map<String, Object> configMap;
        try {
            configMap = gson.fromJson(content, mapType);
        } catch (Exception e) {
            throw new ApiException(PROVIDER_NAME + ": failed to parse config JSON: " + e.getMessage());
        }

        if (configMap == null) {
            throw new ApiException(PROVIDER_NAME + ": config file is empty or invalid");
        }

        String profile = resolveProfile(configMap);

        @SuppressWarnings("unchecked")
        Map<String, Object> profiles = (Map<String, Object>) configMap.get("profiles");
        if (profiles == null) {
            throw new ApiException(PROVIDER_NAME + ": 'profiles' section not found in config");
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> profileData = (Map<String, Object>) profiles.get(profile);
        if (profileData == null) {
            throw new ApiException(PROVIDER_NAME + ": profile '" + profile + "' not found in config");
        }

        String rawMode = getStringValue(profileData, "mode");
        String mode = (rawMode == null) ? "" : rawMode.toLowerCase().trim();

        switch (mode) {
            case "":
            case "ak": {
                String ak = getStringValue(profileData, "access-key");
                String sk = getStringValue(profileData, "secret-key");
                String sessionToken = getStringValue(profileData, "session-token");

                if (isNullOrEmpty(ak) || isNullOrEmpty(sk)) {
                    throw new ApiException(PROVIDER_NAME + ": access-key and secret-key not found in profile '" + profile + "'");
                }

                return new StaticCredentialProvider(
                        new CredentialValue(ak, sk, sessionToken, PROVIDER_NAME), 0);
            }
            // "iamrole" is the canonical mode for STS AssumeRole profiles.
            // "ramrolearn" is the legacy name, still accepted as a
            // compatibility alias with identical behavior.
            case "ramrolearn":
            case "iamrole": {
                String ak = getStringValue(profileData, "access-key");
                String sk = getStringValue(profileData, "secret-key");
                String sourceSessionToken = getStringValue(profileData, "session-token");
                String roleName = getStringValue(profileData, "role-name");
                String accountId = getStringValue(profileData, "account-id");

                if (isNullOrEmpty(ak) || isNullOrEmpty(sk)) {
                    throw new ApiException(PROVIDER_NAME + ": access-key and secret-key are required for iamrole mode in profile '" + profile + "'");
                }
                if (isNullOrEmpty(roleName) || isNullOrEmpty(accountId)) {
                    throw new ApiException(PROVIDER_NAME + ": role-name and account-id are required for iamrole mode in profile '" + profile + "'");
                }

                Provider d = newStsAssumeRoleProvider(ak, sk,
                        sourceSessionToken == null ? "" : sourceSessionToken,
                        roleName, accountId);
                applySimpleError(d);
                d.refresh();
                return d;
            }
            case "oidc": {
                String oidcTokenFile = getStringValue(profileData, "oidc-token-file");
                String roleTrn = getStringValue(profileData, "role-trn");

                if (isNullOrEmpty(oidcTokenFile) || isNullOrEmpty(roleTrn)) {
                    throw new ApiException(PROVIDER_NAME + ": oidc-token-file and role-trn are required for OIDC mode in profile '" + profile + "'");
                }

                Provider d = new OidcCredentialProvider(roleTrn, null, oidcTokenFile, null, null);
                applySimpleError(d);
                d.refresh();
                return d;
            }
            case "ecsrole": {
                String roleName = getStringValue(profileData, "role-name");

                Provider d = EcsRoleCredentialProvider.create(roleName);
                d.refresh();
                return d;
            }
            case "sso": {
                return loadSsoProvider(profileData, profile, configMap);
            }
            case "console-login": {
                return loadConsoleLoginProvider(profileData, profile);
            }
            default:
                throw new ApiException(PROVIDER_NAME + ": unsupported mode: " + mode);
        }
    }

    /**
     * Creates the STS AssumeRole delegate for {@code iamrole} profiles.
     * Package-private so unit tests can substitute a provider that does not
     * call STS.
     */
    StsAssumeRoleProvider newStsAssumeRoleProvider(String accessKey, String secretKey, String sessionToken,
                                                   String roleName, String accountId) {
        return new StsAssumeRoleProvider(accessKey, secretKey, sessionToken, roleName, accountId);
    }

    /**
     * Load a console-login refresh provider from the given profile.
     *
     * <p>Reads the {@code login-session} field from the profile, then delegates
     * to {@link ConsoleLoginRefreshProvider} which consumes the token cache file
     * written by the {@code bp login} CLI command.
     */
    private Provider loadConsoleLoginProvider(Map<String, Object> profileData, String profile)
            throws ApiException {
        String loginSession = getStringValue(profileData, "login-session");
        if (isNullOrEmpty(loginSession)) {
            throw new ApiException(PROVIDER_NAME
                    + ": login-session not found in console-login profile '" + profile + "'");
        }
        Path configDir = resolveConfigPath().getParent();
        String envCacheDir = System.getenv(LOGIN_CACHE_DIRECTORY_ENV);
        Path cacheDir = !isNullOrEmpty(envCacheDir)
                ? Paths.get(envCacheDir).toAbsolutePath().normalize()
                : (configDir != null ? configDir.resolve("login").resolve("cache") : null);

        Provider d = new ConsoleLoginRefreshProvider(loginSession, cacheDir, persist);
        d.refresh();
        return d;
    }

    /**
     * Load an SSO refresh provider. {@link SsoRefreshProvider} reads the token
     * cache written by {@code bp sso login} on every refresh.
     */
    @SuppressWarnings("unchecked")
    private Provider loadSsoProvider(Map<String, Object> profileData, String profile,
                                     Map<String, Object> configMap) throws ApiException {
        String sessionName = getStringValue(profileData, "sso-session-name");
        if (isNullOrEmpty(sessionName)) {
            throw new ApiException(PROVIDER_NAME + ": sso-session-name not found in profile '" + profile
                    + "', please run 'bp sso login'");
        }

        Map<String, Object> ssoSessions = (Map<String, Object>) configMap.get("sso-session");
        if (ssoSessions == null) {
            throw new ApiException(PROVIDER_NAME + ": 'sso-session' section not found in config, please run 'bp sso login'");
        }
        Map<String, Object> sessionData = (Map<String, Object>) ssoSessions.get(sessionName);
        if (sessionData == null) {
            throw new ApiException(PROVIDER_NAME + ": sso-session '" + sessionName
                    + "' not found in config, please run 'bp sso login'");
        }

        String startUrl = getStringValue(sessionData, "start-url");
        if (isNullOrEmpty(startUrl)) {
            throw new ApiException(PROVIDER_NAME + ": start-url not found in sso-session '" + sessionName
                    + "', please run 'bp sso login'");
        }
        String region = getStringValue(sessionData, "region");
        if (isNullOrEmpty(region)) {
            region = "ap-southeast-1";
        }

        Path configDir = resolveConfigPath().getParent();
        Path tokenCachePath = CLITokenCacheStore.ssoTokenCachePath(
                configDir.resolve("sso").resolve("cache"), startUrl, sessionName);

        if (!Files.exists(tokenCachePath)) {
            throw new ApiException(PROVIDER_NAME + ": SSO token cache file not found: " + tokenCachePath
                    + ", please run 'bp sso login'");
        }

        String accountId = getStringValue(profileData, "account-id");
        String roleName = getStringValue(profileData, "role-name");
        if (isNullOrEmpty(accountId)) {
            throw new ApiException(PROVIDER_NAME + ": account-id not found in SSO profile '" + profile + "'");
        }
        if (isNullOrEmpty(roleName)) {
            throw new ApiException(PROVIDER_NAME + ": role-name not found in SSO profile '" + profile + "'");
        }

        Provider d = new SsoRefreshProvider(tokenCachePath, accountId, roleName, region, persist);
        d.refresh();
        return d;
    }

    private Path resolveConfigPath() {
        return resolveConfigPath(configPath, System::getenv);
    }

    /**
     * Resolves the CLI config file: explicit {@code configPath}, else
     * {@code BYTEPLUS_CLI_CONFIG_FILE}, else {@code ~/.byteplus/config.json}. Shared with
     * {@link CLIOrDefaultCredentialProvider} so both read the same file.
     */
    static Path resolveConfigPath(String configPath, Function<String, String> getenv) {
        if (!isNullOrEmpty(configPath)) {
            return Paths.get(configPath).toAbsolutePath().normalize();
        }
        String envPath = getenv.apply("BYTEPLUS_CLI_CONFIG_FILE");
        if (!isNullOrEmpty(envPath)) {
            return Paths.get(envPath).toAbsolutePath().normalize();
        }
        String home = System.getProperty("user.home");
        return Paths.get(home, ".byteplus", "config.json").toAbsolutePath().normalize();
    }

    private String resolveProfile(Map<String, Object> configMap) {
        // Priority: constructor param > env var > "current" field in config
        if (!isNullOrEmpty(profileName)) {
            return profileName;
        }
        String envProfile = System.getenv("BYTEPLUS_PROFILE");
        if (!isNullOrEmpty(envProfile)) {
            return envProfile;
        }
        Object current = configMap.get("current");
        if (current instanceof String && !((String) current).isEmpty()) {
            return (String) current;
        }
        return "default";
    }

    private static String getStringValue(Map<String, Object> map, String key) {
        Object value = map.get(key);
        if (value instanceof String) {
            String s = (String) value;
            return s.isEmpty() ? null : s;
        }
        return null;
    }

    private static boolean isNullOrEmpty(String s) {
        return s == null || s.isEmpty();
    }
}
