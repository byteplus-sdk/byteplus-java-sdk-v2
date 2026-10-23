[← Overview](0-Overview.md) | Credentials[(中文)](1-Credentials-zh.md) | [Endpoint →](2-Endpoint.md)

---

## Credentials

To prevent credential leakage, do not hardcode credentials in plaintext in your code. BytePlus provides multiple secure ways to load credentials, such as environment variables.

### Environment Variable Setup

#### Linux

> ⚠️ **Note**
>
> Environment variables configured with `export` are only effective for the current session. They will be lost when the session ends. To persist them, add the exports to your shell startup scripts.

| Key | Command |
|---|---|
| `BYTEPLUS_ACCESS_KEY` | `export BYTEPLUS_ACCESS_KEY=yourAccessKeyID` |
| `BYTEPLUS_SECRET_KEY` | `export BYTEPLUS_SECRET_KEY=yourSecretAccessKey` |
| `BYTEPLUS_SESSION_TOKEN` | `export BYTEPLUS_SESSION_TOKEN=yourSessionToken` |

**Verify**: run `echo $BYTEPLUS_ACCESS_KEY`. If it returns the correct value, the configuration is effective.

#### Windows

Two options are provided: **GUI setup** and **command line setup**.

**Verify**: open Command Prompt and run `echo %BYTEPLUS_ACCESS_KEY%`, `echo %BYTEPLUS_SECRET_KEY%`, `echo %BYTEPLUS_SESSION_TOKEN%`. If the returned values are correct, the configuration is effective.

##### GUI Setup

On Windows 10, right-click **This PC** → **Properties** → **Advanced system settings** → **Environment Variables** → **System variables / User variables** → **New**, then set:

| Variable | Example |
|---|---|
| AccessKey Id | Name: `BYTEPLUS_ACCESS_KEY` <br/> Value: `*****` |
| AccessKey Secret | Name: `BYTEPLUS_SECRET_KEY` <br/> Value: `*****` |
| Session Token | Name: `BYTEPLUS_SESSION_TOKEN` <br/> Value: `*****` |

##### Command Line Setup

Run Command Prompt as Administrator, and add environment variables:

```
setx BYTEPLUS_ACCESS_KEY yourAccessKeyID /M
setx BYTEPLUS_SECRET_KEY yourAccessKeySecret /M
setx BYTEPLUS_SESSION_TOKEN yourSessionToken /M
```

> ⚠️ **Note**
>
> `/M` means system-level variables. You may omit it for user-level variables.

# Credentials

BytePlus Java SDK supports explicit credentials and `CredentialProvider`-based automatic resolution.

You can refer to: [Environment Variable Setup](#environment-variable-setup)

### Credential Providers Overview

| Provider | Purpose | Auto Refresh | Typical Scenario |
|---|---|---|---|
| `StaticCredentialProvider` | Static AK/SK(/Token) | No | Long-lived server credentials |
| `StsAssumeRoleProvider` | STS AssumeRole | Yes | IAM role-based temporary credentials |
| `OidcCredentialProvider` | STS AssumeRoleWithOIDC | Yes | OIDC federation |
| `SamlCredentialProvider` | STS AssumeRoleWithSAML | Yes | SAML federation |
| `EnvironmentVariableCredentialProvider` | Read AK/SK(/Token) from env | No | CI/CD and container env injection |
| `CLIConfigCredentialProvider` | Read from `$HOME/.byteplus/config.json` | Depends on mode | Reuse CLI profile and login state |
| `CLIOrDefaultCredentialProvider` | CLI profile selected like the `bp` CLI, else the default chain | Depends on selection | Tools that pick credentials like `bp` |
| `EcsRoleCredentialProvider` | Read from ECS IMDS | Yes | ECS instance role credentials |
| `DefaultCredentialProvider` | Default chain wrapper | Depends on delegated provider | No AK/SK in application code |

### Supported BYTEPLUS Environment Variables

- Basic credentials:
  - `BYTEPLUS_ACCESS_KEY`
  - `BYTEPLUS_SECRET_KEY`
  - `BYTEPLUS_SESSION_TOKEN`
- OIDC:
  - `BYTEPLUS_OIDC_ROLE_TRN`
  - `BYTEPLUS_OIDC_TOKEN_FILE`
  - `BYTEPLUS_OIDC_ROLE_SESSION_NAME`
  - `BYTEPLUS_OIDC_ROLE_POLICY`
  - `BYTEPLUS_OIDC_STS_ENDPOINT`
- CLI config:
  - `BYTEPLUS_CLI_CONFIG_FILE`
  - `BYTEPLUS_PROFILE`
  - `BYTEPLUS_CLI_PROFILE` (fallback of `BYTEPLUS_PROFILE`, used by `CLIOrDefaultCredentialProvider`)
  - `BYTEPLUS_DISABLE_DEFAULT_CREDENTIALS` (`CLIOrDefaultCredentialProvider` only)
- ECS metadata:
  - `BYTEPLUS_ECS_METADATA`
  - `BYTEPLUS_ECS_METADATA_DISABLED`

### AK/SK

AK/SK is a pair of permanent access keys created in the BytePlus console. The SDK signs each request to authenticate.

> ⚠️ **Notes**
>
> 1. Do not embed or expose AK/SK in client-side applications.
> 2. Use a configuration center or environment variables.
> 3. Follow least privilege principles.

```java
import com.byteplus.ApiClient;
import com.byteplus.sign.Credentials;

public class SampleCode {
    public static void main(String[] args) {
        String ak = "Your AK";
        String sk = "Your SK";
        String region = "ap-singapore-1";

        // 1. Using static AK/SK may leak credentials; do not use in production.
        Credentials akSkCredential = Credentials.getCredentials(ak, sk);
        // 2. Recommended in production: read from env vars: BYTEPLUS_ACCESS_KEY / BYTEPLUS_SECRET_KEY
        // Credentials akSkCredential = Credentials.getEnvCredentials();

        ApiClient apiClient = new ApiClient()
            .setCredentials(akSkCredential)
            .setRegion(region);
    }
}
```

### STS Token

STS (Security Token Service) provides temporary credentials (temporary AK/SK and Token).

> ⚠️ **Notes**
>
> 1. Least privilege.
> 2. Use a reasonable TTL. Shorter is safer; avoid exceeding 1 hour.

```java
import com.byteplus.ApiClient;
import com.byteplus.sign.Credentials;

public class SampleCode {
    public static void main(String[] args) {
        String ak = "Your AK";
        String sk = "Your SK";
        String sessionToken = "Your Session Token";
        String region = "ap-singapore-1";

        Credentials sessionTokenCredential = Credentials.getCredentials(ak, sk, sessionToken);
        // Credentials sessionTokenCredential = Credentials.getEnvCredentials();

        ApiClient apiClient = new ApiClient()
            .setCredentials(sessionTokenCredential)
            .setRegion(region);
    }
}
```

### StaticCredentialProvider

To wrap static AK/SK(/Token) in the `Provider` form (so the API style matches the dynamic providers), use `StaticCredentialProvider`:

```java
import com.byteplus.ApiClient;
import com.byteplus.auth.CredentialProvider;
import com.byteplus.auth.StaticCredentialProvider;

public class SampleCode {
    public static void main(String[] args) {
        // sessionToken may be null (long-lived AK/SK scenario)
        StaticCredentialProvider staticProvider = new StaticCredentialProvider(
            "Your AK",
            "Your SK",
            "Your Session Token");

        CredentialProvider credentialProvider = new CredentialProvider(staticProvider);

        ApiClient apiClient = new ApiClient()
            .setCredentialProvider(credentialProvider)
            .setRegion("ap-singapore-1");
    }
}
```

### STS Provider Configuration and Migration

The following proxy/TLS rules apply to `StsAssumeRoleProvider`, `OidcCredentialProvider`, and `SamlCredentialProvider`:

- `proxyUrl` supports only HTTP forward proxies: `http://[user:password@]host:port`, with an explicit port in `1..65535`. HTTPS STS can use CONNECT through an HTTP proxy; TLS-to-proxy (`https://` proxy URLs) and SOCKS are unsupported.
- An explicit provider proxy takes precedence over the bound client's explicit `httpProxy` / `httpsProxy`, selected by the **STS URL** scheme, not the business API scheme. Without either, OIDC/SAML use the JVM default `ProxySelector`, including JVM `http.proxyHost` / `http.proxyPort` and `https.proxyHost` / `https.proxyPort` system properties. They do not parse `HTTP_PROXY` / `HTTPS_PROXY` or their lowercase variants. AssumeRole retains its original ApiClient proxy selection, including supported proxy environment variables.
- OIDC/SAML form POSTs use OkHttp with connection retries disabled. `maxRetries=0` sends one attempt if the server closes after receiving the form without responding; `n` permits at most `n+1` SDK attempts. Where JVM redirects are enabled, a same-scheme 307 preserves the POST and its form. Basic authentication challenges and redirects are bounded HTTP follow-ups within an attempt. Terminal 401/403/407 bodies remain readable. HTTPS without an explicit proxy uses the JVM-enabled TLS protocols and cipher suites, the default SSL socket factory unless the provider overrides it, and standard hostname matching before the caller verifier fallback.
- An empty `caFile` together with `insecureSkipVerify=false` removes the provider TLS override and uses the original transport TLS settings, which may include a custom factory. JVM default trust applies only when the original settings were not customized. `insecureSkipVerify=true` takes precedence over `caFile`; clearing the CA alone does not restore verification.

**Snapshot migration:** When supplied directly through `CredentialProvider`, these exact built-in classes are snapshotted on first credential access by each `ApiClient`, with separate caches and refresh locks. Changing the source object's role, source credentials, proxy, TLS, expiry, or retry settings no longer updates an existing binding. After changes, call `apiClient.setCredentialProvider(credentialProvider)` again on each affected client; use a new provider for constructor-only settings. Setting the source AssumeRole provider's expiration time to `0` does not force an existing binding to refresh. Separate client caches may increase STS calls. Custom providers, subclasses, and the default credential chain retain their existing behavior.

For AssumeRole's internal ApiClient, the snapshot isolates the SDK retry count, backoff delay bounds, and `retryErrorCodes` set while retaining custom strategies' runtime types. Strategies with additional mutable references must override `BackoffStrategy.copy()` / `RetryCondition.copy()`, call `super.copy()`, and copy those fields on the result. This is not a deep-copy guarantee for arbitrary objects such as JSON helpers, interceptors, or TLS factories. OIDC/SAML snapshot their retry count and interval; OIDC still reads the token file at refresh time. See [Proxy](4-Proxy.md) for binding and transport details.

### AssumeRole

AssumeRole supports dynamic credentials with auto refresh.

> ⚠️ **Notes**
>
> 1. Least privilege.
> 2. Choose a reasonable TTL; maximum is 12 hours.
> 3. Use fine-grained roles and policies.

```java
import com.byteplus.auth.CredentialProvider;
import com.byteplus.auth.StsAssumeRoleProvider;

public class SampleCode {
    public static void main(String[] args) {
        String region = "ap-singapore-1";
        StsAssumeRoleProvider stsAssumeRoleProvider = new StsAssumeRoleProvider(
            "YourAccessKey",
            "YourSecretKey",
            "YourRoleName",
            "YourAccountId");

        // Optional fields
        stsAssumeRoleProvider.setHost("sts.byteplusapi.com");
        stsAssumeRoleProvider.setRegion("ap-singapore-1");
        stsAssumeRoleProvider.setDurationSeconds(3600);
        stsAssumeRoleProvider.setExpireBufferSeconds(60);
        stsAssumeRoleProvider.setSchema("https");
        // Proxy / TLS for reaching STS (optional)
        // stsAssumeRoleProvider.setProxyUrl("http://user:pass@10.0.0.1:8080"); // HTTP forward proxy; explicit port 1..65535; fallback rules above
        // stsAssumeRoleProvider.setCaFile("/path/to/ca.pem");                  // PEM CA; empty + insecureSkipVerify=false restores original transport TLS, possibly custom
        // stsAssumeRoleProvider.setInsecureSkipVerify(false);                  // Pass true to skip STS TLS verification (self-signed / intercepting proxy); debugging only, default false, never in production
        CredentialProvider credentialProvider = new CredentialProvider(stsAssumeRoleProvider);

        ApiClient apiClient = new ApiClient()
            .setCredentialProvider(credentialProvider)
            .setRegion(region);
    }
}
```

### OIDC (AssumeRoleWithOIDC)

`OidcCredentialProvider` gets temporary credentials from STS via OIDC token.

Reference: https://www.byteplus.com/docs/6257/1494877

#### Explicit Parameter Example

```java
import com.byteplus.ApiClient;
import com.byteplus.auth.CredentialProvider;
import com.byteplus.auth.OidcCredentialProvider;

public class SampleCode {
    public static void main(String[] args) {
        String region = "ap-singapore-1";

        OidcCredentialProvider oidcProvider = new OidcCredentialProvider(
            "trn:iam::1234567890:role/oidc-role", // roleTrn
            null,                                 // roleSessionName (optional)
            "/var/run/secrets/oidc/token",        // oidcTokenFile
            null,                                 // rolePolicy (optional)
            "sts.byteplusapi.com"               // stsEndpoint (optional)
        );
        // Optional setters
        oidcProvider.setDurationSeconds(3600);          // Credential TTL in seconds, default: 3600
        oidcProvider.setExpireBufferSeconds(60);         // Expire buffer in seconds, default: 300
        oidcProvider.setSchema("https");                // STS scheme, default: https
        oidcProvider.setMaxRetries(3);                  // Retry attempts, default: 3, 0 disables retry
        oidcProvider.setRetryIntervalMs(1000);          // Retry interval in ms, default: 1000
        // Proxy / TLS for reaching STS (optional)
        // oidcProvider.setProxyUrl("http://user:pass@10.0.0.1:8080"); // HTTP forward proxy; empty uses client STS-scheme fallback, then JVM ProxySelector, not proxy env vars
        // oidcProvider.setCaFile("/path/to/ca.pem");                  // PEM CA; empty + insecureSkipVerify=false uses original transport TLS, possibly custom
        // oidcProvider.setInsecureSkipVerify(false);                  // Pass true to skip STS TLS verification; debugging only, default false, never in production

        CredentialProvider credentialProvider = new CredentialProvider(oidcProvider);
        ApiClient apiClient = new ApiClient()
            .setCredentialProvider(credentialProvider)
            .setRegion(region);
    }
}
```

#### Environment-variable Example

```java
import com.byteplus.ApiClient;
import com.byteplus.auth.CredentialProvider;
import com.byteplus.auth.OidcCredentialProvider;

public class SampleCode {
    public static void main(String[] args) throws Exception {
        // Required:
        // BYTEPLUS_OIDC_ROLE_TRN
        // BYTEPLUS_OIDC_TOKEN_FILE
        OidcCredentialProvider oidcProvider = OidcCredentialProvider.fromEnvironment();
        CredentialProvider credentialProvider = new CredentialProvider(oidcProvider);

        ApiClient apiClient = new ApiClient()
            .setCredentialProvider(credentialProvider)
            .setRegion("ap-singapore-1");
    }
}
```

### SAML (AssumeRoleWithSAML)

`SamlCredentialProvider` exchanges a SAML 2.0 assertion (returned by your IdP) for temporary STS credentials via `AssumeRoleWithSAML`. Credentials are auto-refreshed before expiration.

> ⚠️ **Notes**
>
> 1. Least privilege.
> 2. Reasonable TTL; recommended ≤ 1 hour.
> 3. `samlAssertion` is the base64-encoded SAML Response returned by your IdP.

```java
import com.byteplus.ApiClient;
import com.byteplus.auth.CredentialProvider;
import com.byteplus.auth.SamlCredentialProvider;

public class SampleCode {
    public static void main(String[] args) {
        SamlCredentialProvider samlProvider = new SamlCredentialProvider(
            "trn:iam::1234567890:role/YourRoleName",           // roleTrn
            "trn:iam::1234567890:saml-provider/MyIdp",         // samlProviderTrn
            "BASE64_ENCODED_SAML_RESPONSE_FROM_IDP",           // samlAssertion
            null,                                              // rolePolicy (optional)
            null                                               // stsEndpoint (optional, uses default)
        );
        // Optional setters
        samlProvider.setDurationSeconds(3600);          // Credential TTL in seconds, default: 3600
        samlProvider.setExpireBufferSeconds(300);        // Expire buffer in seconds, default: 300
        samlProvider.setSchema("https");                // STS scheme, default: https
        samlProvider.setMaxRetries(3);                  // Retry attempts, default: 3, 0 disables retry
        samlProvider.setRetryIntervalMs(1000);          // Retry interval in ms, default: 1000
        // Proxy / TLS for reaching STS (optional)
        // samlProvider.setProxyUrl("http://user:pass@10.0.0.1:8080"); // HTTP forward proxy; empty uses client STS-scheme fallback, then JVM ProxySelector, not proxy env vars
        // samlProvider.setCaFile("/path/to/ca.pem");                  // PEM CA; empty + insecureSkipVerify=false uses original transport TLS, possibly custom
        // samlProvider.setInsecureSkipVerify(false);                  // Pass true to skip STS TLS verification; debugging only, default false, never in production

        CredentialProvider credentialProvider = new CredentialProvider(samlProvider);
        ApiClient apiClient = new ApiClient()
            .setCredentialProvider(credentialProvider)
            .setRegion("ap-singapore-1");
    }
}
```

### Environment Variable Credential Provider

`EnvironmentVariableCredentialProvider` reads:

- `BYTEPLUS_ACCESS_KEY`
- `BYTEPLUS_SECRET_KEY`
- `BYTEPLUS_SESSION_TOKEN` (optional)

```java
import com.byteplus.ApiClient;
import com.byteplus.auth.CredentialProvider;
import com.byteplus.auth.EnvironmentVariableCredentialProvider;

public class SampleCode {
    public static void main(String[] args) {
        CredentialProvider credentialProvider =
            new CredentialProvider(new EnvironmentVariableCredentialProvider());

        ApiClient apiClient = new ApiClient()
            .setCredentialProvider(credentialProvider)
            .setRegion("ap-singapore-1");
    }
}
```

### CLI Config Credential Provider

`CLIConfigCredentialProvider` reads `$HOME/.byteplus/config.json` by default.

- Config path priority: constructor `configPath` > `BYTEPLUS_CLI_CONFIG_FILE` > `$HOME/.byteplus/config.json`
- Profile priority: constructor `profileName` > `BYTEPLUS_PROFILE` > `current` in config > `default`

Supported profile `mode`:

- `AK` / empty
- `StsToken`
- `RamRoleArn` (delegates to `StsAssumeRoleProvider`)
  - Required: `access-key`, `secret-key`, `role-name`, `account-id`
  - Optional: `session-token` — when the source `access-key` / `secret-key` are themselves STS temporaries (e.g. issued by SSO/OIDC), this token is forwarded to the chained AssumeRole call as `X-Security-Token`.
- `OIDC` (delegates to `OidcCredentialProvider`)
- `EcsRole` (delegates to `EcsRoleCredentialProvider`)
- `SSO` (reads STS credentials from the CLI sso cache; by default the SDK refreshes the access token in memory only and does not write the cache file; see below for explicit refresh)
- `console-login` (reads STS credentials from the CLI console-login cache; by default the SDK refreshes via OAuth `refresh_token` in memory only and does not write the cache file; see below for explicit refresh)
  - Required: `login-session`
  - Run `bp login` first so the CLI writes `mode: "console-login"` and `login-session` into the selected profile.
  - Reads the cache written by the `bp login` CLI command at `<cli-config-dir>/login/cache/<sha1(login_session)>.json` (directory overridable via `BYTEPLUS_LOGIN_CACHE_DIRECTORY`). Refresh is performed automatically via the OAuth `refresh_token` grant when the cached STS credentials are near expiry; by default the result is kept in memory only.

> Mode matching is case-insensitive.

```java
import com.byteplus.ApiClient;
import com.byteplus.auth.CLIConfigCredentialProvider;
import com.byteplus.auth.CredentialProvider;

import java.nio.file.Paths;

public class SampleCode {
    public static void main(String[] args) {
        CLIConfigCredentialProvider cliProvider =
            new CLIConfigCredentialProvider("prod", Paths.get(System.getProperty("user.home"), ".byteplus", "config.json").toString());
        CredentialProvider credentialProvider = new CredentialProvider(cliProvider);

        ApiClient apiClient = new ApiClient()
            .setCredentialProvider(credentialProvider)
            .setRegion("ap-singapore-1");
    }
}
```

#### Runtime Refresh Behavior (sso / console-login)

For `sso` and `console-login` modes the SDK offers two refresh styles:

- **Default (`new CLIConfigCredentialProvider(...)` / default credential chain):
  in-memory refresh only.** Every renewal re-reads `config.json` and rebuilds the
  credential delegate (profile, mode, or AK changes are picked up at the next
  refresh boundary), and re-reads `~/.byteplus/login/cache/*.json`
  (console-login) or `~/.byteplus/sso/cache/*.json` (SSO). A cached
  `access_token` outside its 60-second expiry buffer is used directly;
  otherwise the cached `refresh_token` is exchanged at the OAuth `/token`
  endpoint and the result is kept in memory only. No file is written and no
  lock file is created. SSO then calls CloudIdentity Portal
  `GetRoleCredentials`; console-login parses STS from the signin access token.
- **Explicit refresh (`CLIConfigCredentialProvider.refreshCliCredentials`):
  refresh and write back to the cache.** Intended for command-line tools that
  consume BytePlus CLI credentials: call it at the start of each command; when
  the `access_token` has expired it is renewed and written back, so later
  processes (including the default style) reuse it instead of refreshing every
  time. The returned `CLIRefreshResult` exposes the credentials
  (`getValue()`) plus `isRefreshed()`, `isPersisted()` and `getPersistError()`.
  Other modes do not involve a token cache and simply return credentials
  (`isRefreshed()` is `false`).

Explicit refresh follows the shared cache protocol used by `bp` and all
language SDKs (implementation:
[`CLITokenCacheStore.java`](https://github.com/byteplus-sdk/byteplus-java-sdk-v2/blob/main/byteplus-java-sdk-v2-core/src/main/java/com/byteplus/auth/CLITokenCacheStore.java)):

- The OAuth refresh itself is not locked; write-back holds `<cache file>.lock`
  (created atomically with create-new semantics). If the lock exists the
  write-back is skipped; a lock older than 10 seconds (by modification time) is
  treated as a leftover, removed, and retried once. The cache is re-read while
  holding the lock. Right before the final rename the SDK checks again that the
  lock is still its own and the cache is byte-identical to what it re-read; if
  `bp login` / `bp logout` ran in between, the write-back is skipped
  (credentials are still returned). This narrows, but cannot fully close, the
  window against a concurrent login / logout: in rare timing, a cache may
  reappear once after logout, or one new login may be overwritten; simply run
  `bp logout` / `bp login` again.
- A deleted cache (`bp logout` / `bp sso logout`) is never recreated, and a
  cache already updated by another process is not overwritten. In both cases
  `isPersisted()` is `false` and `getPersistError()` is `null`.
- Write-back patches the latest content on disk, overwriting only the refreshed
  fields (console-login: `access_token`, `issued_at`, `expires_in`, plus
  `refresh_token` / `token_type` / `id_token` / `scope` when returned non-empty;
  SSO: `access_token`, `expires_at`, plus `refresh_token` when non-empty) and
  preserving every other field (including unknown fields and large integers).
  The file is replaced through a temp file in the same directory and an atomic
  rename, with mode 0600.
- On real write failures (unwritable directory, disk full, ...) `getPersistError()`
  reports the reason; the returned credentials are still usable, the cache file
  is left untouched, and the next process refreshes again. When another process
  is writing back the write-back is skipped silently.
- Write-back is a whole-file atomic replace, so concurrent writers always leave a
  complete file; the last replace wins.
- `bp login` / `bp logout` take precedence: they remove the lock file first and
  then write or delete the cache. CLIs can use
  `CLITokenCacheStore.saveTokenCacheFile` / `removeTokenCacheFile` for this.
- Long-lived processes that reuse one credential object can use
  `CLIConfigCredentialProvider.createPersistent(profileName, configPath)`: the
  first resolution and every later renewal are written back; the reason of the
  latest failed write-back is available from `getLastPersistError()`.
- The SDK never writes `config.json`; SSO role STS credentials are kept in
  memory only.

Common to both styles:

- **Logout**: once the cache is deleted the SDK no longer renews with an
  in-memory `refresh_token` and reports an error asking to log in again; STS
  credentials already obtained remain usable until they expire.
- **Refresh-token rejection**: when the server rejects the `refresh_token`, the
  SDK raises an error asking to run `bp login` (console-login) or
  `bp sso login` (SSO). Because every renewal re-reads the cache from disk, the
  next renewal after a re-login uses the new token.
- **Concurrency**: in-process refresh is serialized by `CredentialProvider`, so
  concurrent callers share a single in-flight refresh.

```java
import com.byteplus.auth.CLIRefreshResult;
import com.byteplus.auth.CLIConfigCredentialProvider;

// null selects the default config file; profile: BYTEPLUS_PROFILE > current > "default"
CLIRefreshResult result = CLIConfigCredentialProvider.refreshCliCredentials(null, null);
if (result.getPersistError() != null) {
    // credentials are usable; they just could not be written back
}
System.out.println(result.getValue().getAk());
```

### CLI-or-Default Credential Provider

`CLIOrDefaultCredentialProvider` selects credentials the same way the `bp` CLI
does for an API call: a CLI profile when one is selected, otherwise the default
credential chain. Use it in tools that should pick credentials like `bp`.

The selection happens once, in the constructor:

1. Config file: constructor `configPath` > `BYTEPLUS_CLI_CONFIG_FILE` >
   `$HOME/.byteplus/config.json` (same as `CLIConfigCredentialProvider`). A missing
   file means there is no config. A file that cannot be read, is not valid JSON,
   or whose `current` / `profiles` have the wrong JSON type is also treated as no
   config, as the CLI ignores a config file it cannot decode.
2. Explicit `profileName` (trimmed, non-empty): the profile must exist in the
   config file, otherwise the constructor throws `ApiException` with the message
   `profile '<name>' not found in config file.` Source: `explicit`.
3. Otherwise the profile name is `current` in the config file, else
   `BYTEPLUS_PROFILE`, else `BYTEPLUS_CLI_PROFILE` (`current` takes precedence over the environment
   variables). If that profile exists it is used (source `current`,
   `env:BYTEPLUS_PROFILE` or `env:BYTEPLUS_CLI_PROFILE`); if it does not exist, the default chain is
   used. This is not an error.
4. A selected profile is resolved by `CLIConfigCredentialProvider` with the
   profile name passed explicitly, so environment credentials such as
   `BYTEPLUS_ACCESS_KEY` / `BYTEPLUS_SECRET_KEY` never override it.
5. Without a profile: if `BYTEPLUS_DISABLE_DEFAULT_CREDENTIALS` is exactly `true`
   the constructor throws `ApiException`; otherwise `DefaultCredentialProvider`
   is used (source `default-chain`). Its `CLIConfigCredentialProvider` step keeps
   its own profile order described above.

`getProfileName()` (`null` for the default chain), `getSource()` and
`usesDefaultChain()` report the selection. Refreshes stay in memory and no file
is written; to write refreshed sso / console-login tokens back to the token
cache, use `CLIConfigCredentialProvider.refreshCliCredentials`.

```java
import com.byteplus.ApiClient;
import com.byteplus.auth.CLIOrDefaultCredentialProvider;
import com.byteplus.auth.CredentialProvider;

public class SampleCode {
    public static void main(String[] args) throws Exception {
        // null: no explicit profile; null: default config file
        CLIOrDefaultCredentialProvider provider = new CLIOrDefaultCredentialProvider(null, null);
        System.out.println(provider.getSource() + " " + provider.getProfileName());

        ApiClient apiClient = new ApiClient()
            .setCredentialProvider(new CredentialProvider(provider))
            .setRegion("ap-singapore-1");
    }
}
```

### ECS Role Credential Provider

`EcsRoleCredentialProvider` reads temporary credentials from ECS IMDS.

- Role name priority: constructor arg > `BYTEPLUS_ECS_METADATA` > auto-detect from IMDS
- Disable switch: `BYTEPLUS_ECS_METADATA_DISABLED=true`

```java
import com.byteplus.ApiClient;
import com.byteplus.auth.CredentialProvider;
import com.byteplus.auth.EcsRoleCredentialProvider;

public class SampleCode {
    public static void main(String[] args) throws Exception {
        // Pass null or empty string to read BYTEPLUS_ECS_METADATA or auto-detect the role name from IMDS.
        EcsRoleCredentialProvider ecsProvider = EcsRoleCredentialProvider.create("your-ecs-role-name");
        // Optional setters
        ecsProvider.setMaxRetries(3);                   // Retry attempts, default: 3, 0 disables retry
        ecsProvider.setRetryIntervalMs(1000);           // Retry interval in ms, default: 1000
        ecsProvider.setConnectTimeoutMs(1000);           // Connect timeout in ms, default: 1000
        ecsProvider.setReadTimeoutMs(1000);              // Read timeout in ms, default: 1000
        ecsProvider.setExpireBufferSeconds(300);          // Expire buffer in seconds, default: 300

        CredentialProvider credentialProvider = new CredentialProvider(ecsProvider);
        ApiClient apiClient = new ApiClient()
            .setCredentialProvider(credentialProvider)
            .setRegion("ap-singapore-1");
    }
}
```

### STS validation and diagnostics

AssumeRole, OIDC, and SAML accept only nonempty string `AccessKeyId`, `SecretAccessKey`, and `SessionToken` values inside `Result.Credentials`. OIDC/SAML also require a nonempty string `Expiration` that parses as an instant or offset date-time. Validation completes before updating credentials and expiration; failure leaves any previous cache intact. AssumeRole retains its existing duration-based cache expiration.

STS business errors (including HTTP 200), empty/null/nonstandard responses, JSON failures, and invalid credentials expose actual HTTP status, service code or an explicit classification, RequestId, headers, original bytes, and any underlying cause through `ApiException` and `ErrorUtils.PrintError`. OIDC token-file failures retain the file-read cause and have no STS response. The default credential chain retains each failed provider as a suppressed exception so diagnostics can expand all attempts.

`ApiClient.setSimpleError(true)` applies `code: message` display to SDK response errors and its bound built-in STS providers, including default-chain OIDC and CLI `ramrolearn` / `oidc` modes used directly or through the default chain. CLI applies explicitly configured values before the delegate's first STS request, updates its current built-in STS delegate when the setting changes, and retains the value when rebuilding delegates on refresh; setting `false` restores the existing display. Each built-in STS provider also supports `setSimpleError(boolean)` for direct configuration; explicitly configured client values override it. This setting does not change transport/proxy selection or cache identity. An allowed retry for a service expiry error forces the SDK-owned STS cache to refresh before signing again. Custom `Provider` implementations require no new methods and are not forcibly invalidated. See [Retry](6-Retry.md) and [Error Handling](7-ErrorHandling.md).

STS reads compare received bytes with a known, untransformed body length. An incomplete read raises `ReadError`, preserves delivered bytes with `body_complete=false`, and prevents publishing credentials. A silent early EOF produces an `EOFException`; transport read failures retain their original cause. This applies to direct and proxied form requests; unknown-length or chunked responses retain stream completion semantics.

The four expiry codes trigger a default business-call retry only for the refreshable built-in STS cache used in that signing attempt. Static/environment/CLI AK credentials and STS exchanges do not retry solely for an expired source credential; independent transient failures remain retryable. OIDC/SAML form requests use buffered request output so complete 401/403/407 error bodies can be read, while response-length validation still detects real truncation.

### Default Credential Provider

When `credentials` and `credentialProvider` are both unset, the SDK automatically uses `DefaultCredentialProvider` — no manual configuration is needed.

You can also explicitly set it if you need to customize options (e.g., `roleName`).

Default chain order:

1. `EnvironmentVariableCredentialProvider`
2. `OidcCredentialProvider` (from OIDC env vars)
3. `CLIConfigCredentialProvider`
4. `EcsRoleCredentialProvider`

`reuseLastProviderEnabled` is `true` by default.

```java
import com.byteplus.ApiClient;
import com.byteplus.auth.CredentialProvider;
import com.byteplus.auth.DefaultCredentialProvider;

public class SampleCode {
    public static void main(String[] args) {
        DefaultCredentialProvider defaultProvider = DefaultCredentialProvider.builder()
            .reuseLastProviderEnabled(true)
            .roleName(null) // optional: used by ECS provider
            .build();
        // Or: DefaultCredentialProvider defaultProvider = DefaultCredentialProvider.create();

        CredentialProvider credentialProvider = new CredentialProvider(defaultProvider);
        ApiClient apiClient = new ApiClient()
            .setCredentialProvider(credentialProvider)
            .setRegion("ap-singapore-1");
    }
}
```

---

[← Overview](0-Overview.md) | Credentials[(中文)](1-Credentials-zh.md) | [Endpoint →](2-Endpoint.md)
