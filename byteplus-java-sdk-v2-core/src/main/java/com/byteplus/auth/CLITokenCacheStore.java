package com.byteplus.auth;

import com.byteplus.ApiException;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.IOException;
import java.io.StringReader;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Set;

/**
 * Shared token cache protocol used by the {@code bp} CLI and the SDKs for the
 * console-login ({@code bp login}) and SSO ({@code bp sso login}) caches.
 *
 * <ul>
 *   <li>OAuth refresh is not locked: signin / SSO refresh does not invalidate
 *       the previous refresh_token or STS credentials issued concurrently.</li>
 *   <li>Write-back holds {@code <cache>.lock}, created with create-new
 *       semantics and released only by its owner (matched by token). If the
 *       lock exists and is at most {@link #LOCK_STALE_AFTER_MILLIS} old (by
 *       mtime) write-back is skipped; older locks are treated as leftovers,
 *       removed, and creation is retried once. Two processes removing the same
 *       leftover lock may both write back; each write is a whole-file atomic
 *       replace of valid credentials, so this is harmless.</li>
 *   <li>After locking the cache is re-read: a missing file (logout) is never
 *       recreated, and if any baseline field changed (another process refreshed
 *       or the user logged in again) write-back is abandoned.</li>
 *   <li>Write-back patches the latest JSON object on disk, overwriting only the
 *       refreshed fields and preserving unknown fields verbatim, then replaces
 *       the file atomically via a temp file in the same directory. Right before
 *       the rename the cache must still be byte-identical to what was re-read
 *       under the lock and the lock must still be ours; otherwise (login /
 *       logout in between) write-back is skipped. Any failure only skips
 *       write-back.</li>
 *   <li>{@code bp login} / {@code bp logout} take precedence: they remove
 *       {@code <cache>.lock} first and then write or delete the cache without
 *       waiting ({@link #saveTokenCacheFile} / {@link #removeTokenCacheFile}).</li>
 * </ul>
 *
 * <p>The SDK never refreshes CLI login state by itself unless the caller opts
 * in through {@link CLIConfigCredentialProvider#refreshCliCredentials} or
 * {@link CLIConfigCredentialProvider#createPersistent}.
 */
public final class CLITokenCacheStore {

    static final String LOCK_SUFFIX = ".lock";
    /** Age after which a lock file is treated as a leftover (write-back itself takes milliseconds). */
    static final long LOCK_STALE_AFTER_MILLIS = 10_000L;
    /** Upper bound for retrying a rename on Windows when the target is briefly in use. */
    private static final long RENAME_RETRY_WAIT_MILLIS = 1_000L;
    private static final long RETRY_PERIOD_MILLIS = 10L;

    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase().startsWith("windows");
    private static final boolean IS_POSIX =
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    private static final SecureRandom RANDOM = new SecureRandom();
    // serializeNulls keeps explicit JSON nulls (top-level and nested) on write-back;
    // JsonElement#toString used for baseline comparison also keeps nulls.
    private static final Gson GSON = new GsonBuilder()
            .setPrettyPrinting()
            .disableHtmlEscaping()
            .serializeNulls()
            .create();

    /** Result of {@link #commitRefresh}. */
    enum CommitResult {
        WRITTEN,
        /** Another process holds a fresh lock. */
        LOCK_BUSY,
        /** The cache file no longer exists (logged out). */
        GONE,
        /** A baseline field changed on disk (refreshed by another process or re-login). */
        CHANGED
    }

    /** Outcome of the latest token refresh of a console-login / SSO provider. */
    static final class RefreshOutcome {
        boolean refreshed;
        boolean persisted;
        Exception persistError;
    }

    private CLITokenCacheStore() {
    }

    /**
     * Returns the console-login cache path for {@code loginSession}, using the
     * {@code bp login} naming rule {@code <cacheDir>/sha1(loginSession).json}.
     */
    public static Path loginTokenCachePath(Path cacheDir, String loginSession) {
        return cacheDir.resolve(sha1Hex(loginSession) + ".json");
    }

    /**
     * Returns the SSO cache path for ({@code startUrl}, {@code sessionName}),
     * using the {@code bp sso login} naming rule
     * {@code <cacheDir>/sha1({"start_url":...,"session_name":...}).json}.
     */
    public static Path ssoTokenCachePath(Path cacheDir, String startUrl, String sessionName) {
        // Match the Go implementation: JSON {"start_url":"...","session_name":"..."}
        String json = "{\"start_url\":\"" + escapeJsonString(startUrl)
                + "\",\"session_name\":\"" + escapeJsonString(sessionName) + "\"}";
        return cacheDir.resolve(sha1Hex(json) + ".json");
    }

    /**
     * Writes a token cache file (for {@code bp login} style writers). Login has
     * the highest priority: the cache lock is removed first, then the file is
     * replaced atomically without waiting for other processes. The parent
     * directory is created with mode 0700 when missing.
     *
     * @param path cache file path
     * @param json complete JSON object to write
     * @throws IllegalArgumentException if {@code json} is not a JSON object
     * @throws IOException if the file cannot be written
     */
    public static void saveTokenCacheFile(Path path, String json) throws IOException {
        if (parseStrictObject(json) == null) {
            throw new IllegalArgumentException("token cache data for " + path + " is not a valid JSON object");
        }
        Path dir = path.toAbsolutePath().getParent();
        if (dir != null && !Files.isDirectory(dir)) {
            if (IS_POSIX) {
                Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(
                        PosixFilePermissions.fromString("rwx------")));
            } else {
                Files.createDirectories(dir);
            }
        }
        removeLock(path);
        writeFileAtomic(path, json.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Deletes a token cache file (for logout). Logout has the highest priority:
     * the cache lock is removed first, then the cache file. A missing file is
     * treated as success.
     */
    public static void removeTokenCacheFile(Path path) throws IOException {
        removeLock(path);
        Files.deleteIfExists(path);
    }

    // ---- refresh write-back ------------------------------------------------

    /**
     * Writes {@code patch} back to the cache while holding its lock.
     *
     * @param baseline     cache object read before the OAuth refresh
     * @param baselineKeys fields that must still equal {@code baseline} on disk
     * @param patch        refreshed fields to overwrite
     * @throws IOException on real write failures (unwritable directory, disk full, ...)
     */
    static CommitResult commitRefresh(Path path, JsonObject baseline, String[] baselineKeys,
                                      JsonObject patch) throws IOException {
        Lock lock = acquireLock(path);
        if (lock == null) {
            return CommitResult.LOCK_BUSY;
        }
        try {
            byte[] currentBytes;
            try {
                currentBytes = Files.readAllBytes(path);
            } catch (NoSuchFileException e) {
                return CommitResult.GONE;
            }
            JsonObject current = parseObject(path, currentBytes);
            for (String key : baselineKeys) {
                if (!jsonValueEqual(baseline.get(key), current.get(key))) {
                    return CommitResult.CHANGED;
                }
            }
            for (java.util.Map.Entry<String, JsonElement> e : patch.entrySet()) {
                current.add(e.getKey(), e.getValue());
            }
            final byte[] expected = currentBytes;
            return replaceAtomic(path, GSON.toJson(current).getBytes(StandardCharsets.UTF_8),
                    () -> checkStillCurrent(path, lock, expected));
        } finally {
            lock.release();
        }
    }

    /**
     * Persists a refreshed token and records the result in {@code outcome}.
     * Lock busy, logged-out and concurrently updated caches are skipped
     * silently; other failures become {@link RefreshOutcome#persistError}
     * without affecting the credentials already obtained.
     */
    static void persistRefreshedToken(Path path, JsonObject baseline, String[] baselineKeys,
                                      JsonObject patch, String providerName, RefreshOutcome outcome) {
        try {
            outcome.persisted = commitRefresh(path, baseline, baselineKeys, patch) == CommitResult.WRITTEN;
        } catch (IOException | RuntimeException e) {
            outcome.persisted = false;
            outcome.persistError = new ApiException(providerName
                    + ": refreshed token could not be saved to " + path + " - " + e, e, 0, null);
        }
    }

    /**
     * Reads a cache file as a JSON object. Numbers are kept as their original
     * text (Gson {@code LazilyParsedNumber}) so large integers survive a rewrite.
     *
     * @throws NoSuchFileException if the file does not exist
     * @throws IOException         if the file cannot be read or is not a JSON object
     */
    static JsonObject readObject(Path path) throws IOException {
        return parseObject(path, Files.readAllBytes(path));
    }

    private static JsonObject parseObject(Path path, byte[] bytes) throws IOException {
        String content = new String(bytes, StandardCharsets.UTF_8);
        JsonElement parsed;
        try {
            parsed = new JsonParser().parse(content);
        } catch (RuntimeException e) {
            throw new IOException("failed to parse token cache " + path + ": " + e.getMessage(), e);
        }
        if (parsed == null || !parsed.isJsonObject()) {
            throw new IOException("token cache " + path + " is not a JSON object");
        }
        return parsed.getAsJsonObject();
    }

    /** Current UTC time in RFC 3339 with second precision, e.g. {@code 2026-01-02T03:04:05Z}. */
    static String nowRfc3339() {
        return Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
    }

    /** Parses {@code json} strictly; returns null when it is not exactly one JSON value. */
    static JsonElement parseStrict(String json) {
        if (json == null) {
            return null;
        }
        try {
            JsonReader reader = new JsonReader(new StringReader(json));
            reader.setLenient(false);
            JsonElement el = GSON.getAdapter(JsonElement.class).read(reader);
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                return null;
            }
            return el;
        } catch (IOException | JsonParseException | IllegalStateException e) {
            return null;
        }
    }

    private static JsonObject parseStrictObject(String json) {
        JsonElement el = parseStrict(json);
        return el != null && el.isJsonObject() ? el.getAsJsonObject() : null;
    }

    /** Compares two JSON values ignoring formatting (compact serialization). */
    static boolean jsonValueEqual(JsonElement a, JsonElement b) {
        if (a == null || b == null) {
            return a == b;
        }
        return a.toString().equals(b.toString());
    }

    // ---- lock ----------------------------------------------------------------

    static Path lockPath(Path cachePath) {
        return cachePath.resolveSibling(cachePath.getFileName().toString() + LOCK_SUFFIX);
    }

    private static void removeLock(Path cachePath) {
        try {
            Files.deleteIfExists(lockPath(cachePath));
        } catch (IOException ignored) {
            // login / logout never wait for or fail on the lock
        }
    }

    /**
     * Creates the lock without waiting. Returns null when another process holds
     * a lock no older than {@link #LOCK_STALE_AFTER_MILLIS}; an older lock is
     * removed and creation is retried once.
     */
    static Lock acquireLock(Path cachePath) throws IOException {
        Path lockPath = lockPath(cachePath);
        Lock lock = createLock(lockPath);
        if (lock != null) {
            return lock;
        }
        try {
            long mtime = Files.getLastModifiedTime(lockPath).toMillis();
            if (System.currentTimeMillis() - mtime <= LOCK_STALE_AFTER_MILLIS) {
                return null;
            }
        } catch (NoSuchFileException ignored) {
            // released meanwhile: fall through and retry once
        }
        // Leftover (or just released) lock: remove and retry once; concurrent removal is harmless.
        try {
            Files.deleteIfExists(lockPath);
        } catch (IOException ignored) {
            // retry below decides
        }
        return createLock(lockPath);
    }

    private static Lock createLock(Path lockPath) throws IOException {
        String token = newLockToken();
        JsonObject content = new JsonObject();
        content.addProperty("token", token);
        String[] pidHost = pidAndHost();
        try {
            content.addProperty("pid", Long.parseLong(pidHost[0]));
        } catch (NumberFormatException e) {
            content.addProperty("pid", pidHost[0]);
        }
        content.addProperty("host", pidHost[1]);
        content.addProperty("created_at", nowRfc3339());
        try {
            if (IS_POSIX) {
                Files.createFile(lockPath, ownerOnlyFile());
            } else {
                Files.createFile(lockPath);
            }
        } catch (FileAlreadyExistsException e) {
            return null;
        } catch (AccessDeniedException e) {
            // On Windows a lock being deleted may briefly report access denied.
            if (IS_WINDOWS) {
                return null;
            }
            throw e;
        }
        byte[] data = content.toString().getBytes(StandardCharsets.UTF_8);
        try {
            Files.write(lockPath, data, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException e) {
            try {
                Files.deleteIfExists(lockPath);
            } catch (IOException ignored) {
                // best effort
            }
            throw e;
        }
        return new Lock(lockPath, data);
    }

    static final class Lock {
        private final Path path;
        /** Exact lock file content we wrote; it carries a unique random token. */
        private final byte[] content;

        Lock(Path path, byte[] content) {
            this.path = path;
            this.content = content;
        }

        /** Whether the lock file still exists with exactly the content (unique token) we wrote. */
        boolean isOwned() {
            try {
                return Arrays.equals(Files.readAllBytes(path), content);
            } catch (IOException | RuntimeException e) {
                // removed (e.g. by login / logout) or unreadable
                return false;
            }
        }

        /** Removes the lock file only if it is still owned by this lock. */
        void release() {
            if (isOwned()) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // already removed
                }
            }
        }
    }

    private static String newLockToken() {
        byte[] b = new byte[16];
        RANDOM.nextBytes(b);
        return toHex(b);
    }

    private static String[] pidAndHost() {
        // RuntimeMXBean name is "<pid>@<hostname>" on mainstream JVMs (Java 8 compatible).
        String name = ManagementFactory.getRuntimeMXBean().getName();
        int at = name.indexOf('@');
        if (at > 0) {
            return new String[]{name.substring(0, at), name.substring(at + 1)};
        }
        return new String[]{name, ""};
    }

    // ---- atomic write ----------------------------------------------------------

    /**
     * Replaces {@code path} via a temp file in the same directory and an atomic
     * rename, with mode 0600. The target is never deleted first, so readers
     * never observe a missing cache.
     */
    static void writeFileAtomic(Path path, byte[] data) throws IOException {
        replaceAtomic(path, data, null);
    }

    /** Checked right before the final rename; a non-null result skips the replacement. */
    interface ReplaceCheck {
        CommitResult check() throws IOException;
    }

    /**
     * Last check before a write-back rename. login / logout remove the lock
     * without waiting and then write or delete the cache, so the write-back is
     * skipped unless the cache is byte-identical to what was re-read under the
     * lock and the lock is still ours.
     */
    static CommitResult checkStillCurrent(Path path, Lock lock, byte[] expected) throws IOException {
        byte[] now;
        try {
            now = Files.readAllBytes(path);
        } catch (NoSuchFileException e) {
            return CommitResult.GONE;
        }
        if (!Arrays.equals(now, expected)) {
            return CommitResult.CHANGED;
        }
        // Checked last, closest to the rename: login / logout remove the lock
        // before they touch the cache.
        return lock.isOwned() ? null : CommitResult.LOCK_BUSY;
    }

    /**
     * Writes {@code data} to a temp file and renames it over {@code path};
     * when {@code check} returns a result the temp file is removed, the target
     * is left untouched and that result is returned.
     */
    static CommitResult replaceAtomic(Path path, byte[] data, ReplaceCheck check) throws IOException {
        Path dir = path.toAbsolutePath().getParent();
        String prefix = "." + path.getFileName().toString() + ".tmp-";
        Path tmp = IS_POSIX
                ? Files.createTempFile(dir, prefix, "", ownerOnlyFile())
                : Files.createTempFile(dir, prefix, "");
        boolean done = false;
        try {
            if (IS_POSIX) {
                Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
            }
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buf = ByteBuffer.wrap(data);
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
                ch.force(true);
            }
            if (check != null) {
                CommitResult skipped = check.check();
                if (skipped != null) {
                    return skipped;
                }
            }
            renameReplace(tmp, path);
            done = true;
        } finally {
            if (!done) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // best effort cleanup of our own temp file
                }
            }
        }
        // The rename already took effect; a failed directory sync only affects durability.
        syncDir(dir);
        return CommitResult.WRITTEN;
    }

    private static void renameReplace(Path from, Path to) throws IOException {
        long deadline = System.currentTimeMillis() + RENAME_RETRY_WAIT_MILLIS;
        while (true) {
            try {
                Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (FileSystemException e) {
                if (!IS_WINDOWS || System.currentTimeMillis() >= deadline) {
                    throw e;
                }
            }
            try {
                Thread.sleep(RETRY_PERIOD_MILLIS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while replacing " + to, ie);
            }
        }
    }

    private static void syncDir(Path dir) {
        if (IS_WINDOWS || dir == null) {
            return;
        }
        try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
            ch.force(true);
        } catch (IOException | RuntimeException ignored) {
            // not supported on every platform / file system
        }
    }

    private static FileAttribute<Set<PosixFilePermission>> ownerOnlyFile() {
        return PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
    }

    // ---- naming helpers --------------------------------------------------------

    static String sha1Hex(String input) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            return toHex(sha1.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 algorithm not available", e);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder hex = new StringBuilder();
        for (byte b : bytes) {
            hex.append(String.format("%02x", b));
        }
        return hex.toString();
    }

    // Escape a string to match Go encoding/json.Marshal default output
    private static String escapeJsonString(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':  sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n");  break;
                case '\r': sb.append("\\r");  break;
                case '\t': sb.append("\\t");  break;
                case '<':  sb.append("\\u003c"); break;
                case '>':  sb.append("\\u003e"); break;
                case '&':  sb.append("\\u0026"); break;
                case '\u2028': sb.append("\\u2028"); break;
                case '\u2029': sb.append("\\u2029"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }
}
