package com.byteplus.auth;

import com.byteplus.ApiException;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.google.gson.annotations.SerializedName;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;

/**
 * console-login {@link Provider} that resolves STS credentials from the
 * {@code bp login} cache and refreshes them via the BytePlus signin OAuth
 * endpoint.
 *
 * <p>Contract:
 * <ul>
 *   <li>Every refresh re-reads the cache from disk; the refresh_token is never
 *       kept in memory. When the cache was deleted ({@code bp logout}) refresh
 *       fails instead of reusing an old refresh_token.</li>
 *   <li>A cached access_token outside the 60-second expiry buffer is used
 *       directly (it may have been written back by another process).</li>
 *   <li>Otherwise the cached refresh_token is exchanged at the signin OAuth
 *       endpoint. By default the result is kept in memory only; when
 *       {@code persist} is enabled
 *       ({@link CLIConfigCredentialProvider#refreshCliCredentials} /
 *       {@link CLIConfigCredentialProvider#createPersistent}) it is written
 *       back following the shared cache protocol ({@link CLITokenCacheStore}).</li>
 *   <li>A write-back failure never affects the returned credentials; it is
 *       recorded in {@link #lastOutcome()}.</li>
 * </ul>
 *
 * <p>{@code refresh()} is the only mutating method; {@code isExpired()} and
 * {@code retrieve()} are pure reads. Concurrency control lives in the outer
 * {@link CredentialProvider} via its read-write lock.
 */
class ConsoleLoginRefreshProvider implements Provider {

    private static final String PROVIDER_NAME = "ConsoleLoginCredentialProvider";
    private static final long EXPIRE_BUFFER_SECONDS = 60;
    /** Fields that must be unchanged on disk for a write-back to proceed. */
    private static final String[] BASELINE_KEYS = {
            "login_session", "client_id", "endpoint_url",
            "access_token", "refresh_token", "issued_at", "expires_in",
    };

    private final String loginSession;
    private final Path cacheDir;
    private final ConsoleOAuthClientFactory oauthFactory;
    private final boolean persist;

    private CredentialValue cachedValue;
    private long expirationSeconds;
    private CLITokenCacheStore.RefreshOutcome outcome = new CLITokenCacheStore.RefreshOutcome();

    ConsoleLoginRefreshProvider(String loginSession, Path cacheDir) {
        this(loginSession, cacheDir, DEFAULT_FACTORY, false);
    }

    ConsoleLoginRefreshProvider(String loginSession, Path cacheDir, boolean persist) {
        this(loginSession, cacheDir, DEFAULT_FACTORY, persist);
    }

    /** Test-only constructor accepting an OAuth factory for HTTP injection. */
    ConsoleLoginRefreshProvider(String loginSession, Path cacheDir,
                                ConsoleOAuthClientFactory oauthFactory) {
        this(loginSession, cacheDir, oauthFactory, false);
    }

    ConsoleLoginRefreshProvider(String loginSession, Path cacheDir,
                                ConsoleOAuthClientFactory oauthFactory, boolean persist) {
        this.loginSession = loginSession;
        this.cacheDir = cacheDir;
        this.oauthFactory = oauthFactory;
        this.persist = persist;
    }

    @Override
    public boolean isExpired() {
        if (cachedValue == null || expirationSeconds == 0) {
            return true;
        }
        return System.currentTimeMillis() / 1000 + EXPIRE_BUFFER_SECONDS >= expirationSeconds;
    }

    @Override
    public void refresh() throws ApiException {
        outcome = new CLITokenCacheStore.RefreshOutcome();
        if (isNullOrEmpty(loginSession)) {
            throw new ApiException(PROVIDER_NAME + ": login_session is required");
        }
        Path cachePath = resolveCachePath();
        JsonObject raw = loadCacheFromDisk(cachePath);
        ConsoleLoginTokenCache cache;
        try {
            cache = new Gson().fromJson(raw, ConsoleLoginTokenCache.class);
        } catch (Exception e) {
            throw new ApiException(PROVIDER_NAME + ": failed to parse console-login token cache: "
                    + e.getMessage());
        }
        if (tryApplyFromCache(cache)) {
            return;
        }

        String issuedAt = CLITokenCacheStore.nowRfc3339();
        ConsoleOAuthClient.ConsoleTokenResponse resp;
        try {
            resp = requestRefresh(cache);
        } catch (ConsoleOAuthClient.InvalidGrantException invalidGrant) {
            throw new ApiException(PROVIDER_NAME
                    + ": console-login refresh token rejected by signin service;"
                    + " please run 'bp login' to re-authenticate."
                    + " underlying error: " + invalidGrant.getMessage());
        } catch (ApiException e) {
            throw new ApiException(PROVIDER_NAME
                    + ": console-login refresh failed; please run 'bp login'. underlying error: "
                    + e.getMessage());
        } catch (RuntimeException e) {
            throw new ApiException(PROVIDER_NAME
                    + ": console-login refresh failed; please run 'bp login'. underlying error: "
                    + e.getMessage());
        }

        // Stored like bp login: JSON content as-is, anything else as a JSON string.
        JsonElement accessToken = CLITokenCacheStore.parseStrict(resp.accessToken);
        if (accessToken == null) {
            accessToken = new JsonPrimitive(resp.accessToken);
        }
        cache.setAccessToken(accessToken);
        cache.setIssuedAt(issuedAt);
        cache.setExpiresIn(resp.expiresIn);
        if (!tryApplyFromCache(cache)) {
            throw new ApiException(PROVIDER_NAME
                    + ": console-login refresh succeeded but the new access_token could not be"
                    + " parsed into STS credentials; please run 'bp login' to re-authenticate.");
        }
        outcome.refreshed = true;
        if (!persist) {
            return;
        }

        JsonObject patch = new JsonObject();
        patch.add("access_token", accessToken);
        patch.addProperty("issued_at", issuedAt);
        patch.addProperty("expires_in", resp.expiresIn);
        // refresh_token etc. are only updated when the server returns a new value (matches bp).
        addIfNotEmpty(patch, "refresh_token", resp.refreshToken);
        addIfNotEmpty(patch, "token_type", resp.tokenType);
        addIfNotEmpty(patch, "id_token", resp.idToken);
        addIfNotEmpty(patch, "scope", resp.scope);
        CLITokenCacheStore.persistRefreshedToken(cachePath, raw, BASELINE_KEYS, patch, PROVIDER_NAME, outcome);
    }

    @Override
    public CredentialValue retrieve() throws ApiException {
        CredentialValue v = cachedValue;
        if (v == null) {
            throw new ApiException(PROVIDER_NAME
                    + ": not refreshed; call refresh() first or use CredentialProvider");
        }
        return v;
    }

    /** Refresh / write-back result of the latest {@link #refresh()}. */
    CLITokenCacheStore.RefreshOutcome lastOutcome() {
        return outcome;
    }

    private boolean tryApplyFromCache(ConsoleLoginTokenCache c) throws ApiException {
        long expSeconds = computeExpirationSeconds(c.getIssuedAt(), c.getExpiresIn());
        if (expSeconds == 0
                || System.currentTimeMillis() / 1000 + EXPIRE_BUFFER_SECONDS >= expSeconds) {
            return false;
        }

        STSCredentials sts;
        try {
            sts = extractStsCredentials(c.getAccessToken());
        } catch (ApiException e) {
            return false;
        }
        cachedValue = new CredentialValue(
                sts.accessKeyId, sts.secretAccessKey, sts.sessionToken, PROVIDER_NAME);
        expirationSeconds = expSeconds;
        return true;
    }

    private ConsoleOAuthClient.ConsoleTokenResponse requestRefresh(ConsoleLoginTokenCache c)
            throws ApiException, ConsoleOAuthClient.InvalidGrantException {
        if (isNullOrEmpty(c.getRefreshToken())) {
            throw new ApiException(PROVIDER_NAME
                    + ": console-login cache has expired and lacks refresh_token; please run 'bp login' first.");
        }
        if (isNullOrEmpty(c.getClientId())) {
            throw new ApiException(PROVIDER_NAME
                    + ": console-login cache lacks client_id; please run 'bp login' to regenerate.");
        }

        ConsoleOAuthClient client = oauthFactory.create(c.getEndpointUrl());
        return client.refreshToken(c.getClientId(), c.getScope(), c.getRefreshToken());
    }

    private JsonObject loadCacheFromDisk(Path cachePath) throws ApiException {
        try {
            return CLITokenCacheStore.readObject(cachePath);
        } catch (NoSuchFileException e) {
            throw new ApiException(PROVIDER_NAME + ": console-login token cache not found: " + cachePath
                    + "; please run `bp login` first");
        } catch (IOException e) {
            throw new ApiException(PROVIDER_NAME + ": failed to read console-login token cache: "
                    + cachePath + " - " + e.getMessage());
        }
    }

    private Path resolveCachePath() throws ApiException {
        if (cacheDir == null) {
            throw new ApiException(PROVIDER_NAME + ": console-login cache directory is not resolved");
        }
        return CLITokenCacheStore.loginTokenCachePath(cacheDir, loginSession);
    }

    private static void addIfNotEmpty(JsonObject patch, String key, String value) {
        if (value != null && !value.trim().isEmpty()) {
            patch.addProperty(key, value);
        }
    }

    private static long computeExpirationSeconds(String issuedAt, long expiresIn) {
        if (isNullOrEmpty(issuedAt) || expiresIn <= 0) {
            return 0;
        }
        try {
            Instant issued = Instant.parse(issuedAt.trim());
            return issued.getEpochSecond() + expiresIn;
        } catch (DateTimeParseException e) {
            return 0;
        }
    }

    private static STSCredentials extractStsCredentials(JsonElement accessToken) throws ApiException {
        if (accessToken == null || accessToken.isJsonNull()) {
            throw new ApiException(PROVIDER_NAME + ": access_token is missing in token cache");
        }
        JsonObject obj;
        if (accessToken.isJsonObject()) {
            obj = accessToken.getAsJsonObject();
        } else if (accessToken.isJsonPrimitive() && accessToken.getAsJsonPrimitive().isString()) {
            String raw = accessToken.getAsString();
            try {
                JsonElement parsed = new JsonParser().parse(raw);
                if (!parsed.isJsonObject()) {
                    throw new ApiException(PROVIDER_NAME
                            + ": access_token string is not a JSON object");
                }
                obj = parsed.getAsJsonObject();
            } catch (Exception e) {
                throw new ApiException(PROVIDER_NAME
                        + ": failed to parse access_token JSON string - " + e.getMessage());
            }
        } else {
            throw new ApiException(PROVIDER_NAME
                    + ": access_token has unexpected JSON type");
        }

        STSCredentials sts = new STSCredentials();
        sts.accessKeyId = optString(obj, "access_key_id");
        sts.secretAccessKey = optString(obj, "secret_access_key");
        sts.sessionToken = optString(obj, "session_token");
        if (isNullOrEmpty(sts.accessKeyId)
                || isNullOrEmpty(sts.secretAccessKey)
                || isNullOrEmpty(sts.sessionToken)) {
            throw new ApiException(PROVIDER_NAME
                    + ": console-login access_token did not contain valid STS credentials");
        }
        return sts;
    }

    private static String optString(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull()) {
            return null;
        }
        if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()) {
            String s = el.getAsString();
            return s.isEmpty() ? null : s;
        }
        return null;
    }

    private static boolean isNullOrEmpty(String s) {
        return s == null || s.isEmpty();
    }

    private static final class STSCredentials {
        @SerializedName("access_key_id")
        String accessKeyId;
        @SerializedName("secret_access_key")
        String secretAccessKey;
        @SerializedName("session_token")
        String sessionToken;
    }

    /** Pluggable OAuth client factory; production uses DEFAULT_FACTORY. */
    interface ConsoleOAuthClientFactory {
        ConsoleOAuthClient create(String endpointUrl);
    }

    private static final ConsoleOAuthClientFactory DEFAULT_FACTORY =
            new ConsoleOAuthClientFactory() {
                @Override
                public ConsoleOAuthClient create(String endpointUrl) {
                    return new ConsoleOAuthClient(endpointUrl);
                }
            };
}
