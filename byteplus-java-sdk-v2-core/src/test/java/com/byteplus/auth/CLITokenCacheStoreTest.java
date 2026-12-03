package com.byteplus.auth;

import com.byteplus.ApiException;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

/**
 * Tests for the shared CLI token cache protocol ({@link CLITokenCacheStore})
 * as used by the console-login and SSO providers.
 */
public class CLITokenCacheStoreTest {

    private Path dir;

    @Before
    public void setUp() throws IOException {
        dir = Files.createTempDirectory("byteplus-cli-token-cache-test");
    }

    @After
    public void tearDown() throws IOException {
        if (dir == null) {
            return;
        }
        dir.toFile().setWritable(true);
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
    }

    // ---- console-login helpers ----------------------------------------------

    /** Fake signin OAuth client; {@code before} runs before the response is returned. */
    private static final class FakeConsoleOAuth extends ConsoleOAuthClient {
        final AtomicInteger calls = new AtomicInteger();
        Runnable before;

        FakeConsoleOAuth() {
            super(null);
        }

        @Override
        ConsoleTokenResponse refreshToken(String clientId, String scope, String refreshToken) {
            int n = calls.incrementAndGet();
            if (before != null) {
                before.run();
            }
            ConsoleTokenResponse r = new ConsoleTokenResponse();
            r.accessToken = "{\"access_key_id\":\"AK_NEW_" + n
                    + "\",\"secret_access_key\":\"SK_NEW\",\"session_token\":\"TOKEN_NEW\"}";
            r.expiresIn = 900;
            r.tokenType = "Bearer";
            return r;
        }
    }

    private static String expiredLoginCacheJson(String session, String endpoint) {
        return "{\n"
                + "  \"login_session\": \"" + session + "\",\n"
                + "  \"access_token\": {\"access_key_id\": \"AK_OLD\", \"secret_access_key\": \"SK_OLD\", \"session_token\": \"TOKEN_OLD\"},\n"
                + "  \"refresh_token\": \"RT0\",\n"
                + "  \"id_token\": \"IDT\",\n"
                + "  \"client_id\": \"client\",\n"
                + "  \"scope\": \"scope\",\n"
                + (endpoint == null ? "" : "  \"endpoint_url\": \"" + endpoint + "\",\n")
                + "  \"issued_at\": \"" + Instant.now().minusSeconds(3600).toString() + "\",\n"
                + "  \"expires_in\": 900,\n"
                + "  \"token_type\": \"Bearer\",\n"
                + "  \"x_unknown\": {\"n\": 12345678901234567890, \"f\": 1.10}\n"
                + "}";
    }

    private static Path writeExpiredLoginCache(Path cacheDir, String session, String endpoint)
            throws IOException {
        Files.createDirectories(cacheDir);
        Path path = CLITokenCacheStore.loginTokenCachePath(cacheDir, session);
        Files.write(path, expiredLoginCacheJson(session, endpoint).getBytes(StandardCharsets.UTF_8));
        return path;
    }

    private static ConsoleLoginRefreshProvider loginProvider(Path cacheDir, String session,
                                                             FakeConsoleOAuth oauth, boolean persist) {
        return new ConsoleLoginRefreshProvider(session, cacheDir, endpoint -> oauth, persist);
    }

    private static String read(Path p) throws IOException {
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }

    // ---- console-login -------------------------------------------------------

    @Test
    public void defaultProviderRefreshesInMemoryOnly() throws Exception {
        String session = "trn:iam::1:user/default";
        Path path = writeExpiredLoginCache(dir, session, null);
        String before = read(path);
        FakeConsoleOAuth oauth = new FakeConsoleOAuth();
        ConsoleLoginRefreshProvider p = loginProvider(dir, session, oauth, false);

        p.refresh();
        assertEquals("AK_NEW_1", p.retrieve().getAk());
        assertTrue(p.lastOutcome().refreshed);
        assertFalse(p.lastOutcome().persisted);
        assertEquals(before, read(path));
        assertFalse(Files.exists(CLITokenCacheStore.lockPath(path)));
        try (Stream<Path> files = Files.list(dir)) {
            assertEquals(1, files.count());
        }
    }

    @Test
    public void persistWritesBackAndIsReusedByNewProvider() throws Exception {
        String session = "trn:iam::1:user/persist";
        Path path = writeExpiredLoginCache(dir, session, null);
        FakeConsoleOAuth oauth = new FakeConsoleOAuth();

        ConsoleLoginRefreshProvider p = loginProvider(dir, session, oauth, true);
        p.refresh();
        assertEquals("AK_NEW_1", p.retrieve().getAk());
        assertTrue(p.lastOutcome().persisted);
        assertNull(p.lastOutcome().persistError);

        // A new provider is equivalent to a new process; even the default mode reuses the token.
        ConsoleLoginRefreshProvider p2 = loginProvider(dir, session, oauth, false);
        p2.refresh();
        assertEquals("AK_NEW_1", p2.retrieve().getAk());
        assertFalse(p2.lastOutcome().refreshed);
        assertEquals(1, oauth.calls.get());

        String disk = read(path);
        JsonObject obj = CLITokenCacheStore.readObject(path);
        assertEquals("IDT", obj.get("id_token").getAsString());
        // refresh_token was not returned by the server: the old value is kept.
        assertEquals("RT0", obj.get("refresh_token").getAsString());
        assertTrue(obj.get("access_token").isJsonObject());
        assertEquals("AK_NEW_1", obj.getAsJsonObject("access_token").get("access_key_id").getAsString());
        assertEquals(900, obj.get("expires_in").getAsLong());
        assertTrue(obj.get("issued_at").getAsString().matches("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\dZ"));
        // Unknown fields and large integers are kept verbatim.
        assertTrue(disk, disk.contains("12345678901234567890"));
        assertTrue(disk, disk.contains("1.10"));
        assertFalse(Files.exists(CLITokenCacheStore.lockPath(path)));
        if (isPosix()) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(path)));
        }
    }

    @Test
    public void logoutDuringRefreshDoesNotResurrectCache() throws Exception {
        String session = "trn:iam::1:user/logout";
        Path path = writeExpiredLoginCache(dir, session, null);
        FakeConsoleOAuth oauth = new FakeConsoleOAuth();
        oauth.before = () -> {
            try {
                CLITokenCacheStore.removeTokenCacheFile(path);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        };
        ConsoleLoginRefreshProvider p = loginProvider(dir, session, oauth, true);

        p.refresh(); // credentials obtained before logout are still returned
        assertEquals("AK_NEW_1", p.retrieve().getAk());
        assertFalse(p.lastOutcome().persisted);
        assertNull(p.lastOutcome().persistError);
        assertFalse("cache resurrected after logout", Files.exists(path));

        // Renewal must not bypass logout with an in-memory refresh_token.
        try {
            p.refresh();
            fail("expected cache missing error after logout");
        } catch (ApiException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("bp login"));
        }
        assertEquals(1, oauth.calls.get());
    }

    @Test
    public void concurrentUpdateIsNotOverwritten() throws Exception {
        String session = "trn:iam::1:user/changed";
        Path path = writeExpiredLoginCache(dir, session, null);
        String newer = "{\"login_session\": \"" + session + "\", \"access_token\": {\"access_key_id\": \"AK_OTHER\","
                + " \"secret_access_key\": \"S\", \"session_token\": \"T\"}, \"refresh_token\": \"RT_OTHER\","
                + " \"client_id\": \"client\", \"issued_at\": \"" + Instant.now().toString() + "\", \"expires_in\": 900}";
        FakeConsoleOAuth oauth = new FakeConsoleOAuth();
        oauth.before = () -> {
            try {
                CLITokenCacheStore.saveTokenCacheFile(path, newer);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        };
        ConsoleLoginRefreshProvider p = loginProvider(dir, session, oauth, true);

        p.refresh();
        assertFalse(p.lastOutcome().persisted);
        assertNull(p.lastOutcome().persistError);
        assertEquals(newer, read(path));
    }

    @Test
    public void baselineComparisonIgnoresFormatting() throws Exception {
        String session = "trn:iam::1:user/format";
        Path path = writeExpiredLoginCache(dir, session, null);
        // Same content, different whitespace: must not be treated as changed.
        String compact = CLITokenCacheStore.readObject(path).toString();
        FakeConsoleOAuth oauth = new FakeConsoleOAuth();
        oauth.before = () -> {
            try {
                Files.write(path, compact.getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        };
        ConsoleLoginRefreshProvider p = loginProvider(dir, session, oauth, true);
        p.refresh();
        assertTrue(p.lastOutcome().persisted);
    }

    @Test
    public void freshLockSkipsWriteBack() throws Exception {
        String session = "trn:iam::1:user/busy";
        Path path = writeExpiredLoginCache(dir, session, null);
        String before = read(path);
        Path lock = CLITokenCacheStore.lockPath(path);
        Files.write(lock, "{\"token\":\"someone-else\"}".getBytes(StandardCharsets.UTF_8));
        ConsoleLoginRefreshProvider p = loginProvider(dir, session, new FakeConsoleOAuth(), true);

        p.refresh();
        assertEquals("AK_NEW_1", p.retrieve().getAk());
        assertTrue(p.lastOutcome().refreshed);
        assertFalse(p.lastOutcome().persisted);
        assertNull(p.lastOutcome().persistError);
        assertEquals(before, read(path));
        assertEquals("{\"token\":\"someone-else\"}", read(lock));
    }

    @Test
    public void staleLockIsRemovedAndWrittenBack() throws Exception {
        String session = "trn:iam::1:user/stale";
        Path path = writeExpiredLoginCache(dir, session, null);
        Path lock = CLITokenCacheStore.lockPath(path);
        Files.write(lock, new byte[0]);
        Files.setLastModifiedTime(lock, FileTime.fromMillis(
                System.currentTimeMillis() - CLITokenCacheStore.LOCK_STALE_AFTER_MILLIS - 1000));
        ConsoleLoginRefreshProvider p = loginProvider(dir, session, new FakeConsoleOAuth(), true);

        p.refresh();
        assertTrue(p.lastOutcome().persisted);
        assertNull(p.lastOutcome().persistError);
        assertFalse(Files.exists(lock));
        assertTrue(read(path).contains("AK_NEW_1"));
    }

    @Test
    public void writeFailureOnlySkipsWriteBack() throws Exception {
        assumeTrue(isPosix() && !"root".equals(System.getProperty("user.name")));
        String session = "trn:iam::1:user/readonly";
        Path path = writeExpiredLoginCache(dir, session, null);
        String before = read(path);
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("r-x------"));
        try {
            ConsoleLoginRefreshProvider p = loginProvider(dir, session, new FakeConsoleOAuth(), true);
            p.refresh();
            assertEquals("AK_NEW_1", p.retrieve().getAk());
            assertFalse(p.lastOutcome().persisted);
            assertNotNull(p.lastOutcome().persistError);
            assertTrue(p.lastOutcome().persistError.getMessage().contains("could not be saved"));
        } finally {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        }
        assertEquals(before, read(path));
    }

    @Test
    public void invalidGrantReportsLoginHint() throws Exception {
        String session = "trn:iam::1:user/invalid";
        writeExpiredLoginCache(dir, session, null);
        ConsoleOAuthClient rejecting = new ConsoleOAuthClient(null) {
            @Override
            ConsoleTokenResponse refreshToken(String clientId, String scope, String refreshToken)
                    throws InvalidGrantException {
                throw new InvalidGrantException("invalid_grant");
            }
        };
        ConsoleLoginRefreshProvider p = new ConsoleLoginRefreshProvider(session, dir, e -> rejecting, true);
        try {
            p.refresh();
            fail("expected invalid_grant error");
        } catch (ApiException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("please run 'bp login'"));
        }
    }

    // ---- login / logout / lock -------------------------------------------------

    @Test
    public void saveAndRemoveTokenCacheFileRemoveLock() throws Exception {
        Path path = dir.resolve("sub").resolve("c.json");
        Path lock = CLITokenCacheStore.lockPath(path);
        Files.createDirectories(path.getParent());
        Files.write(lock, "{\"token\":\"other\"}".getBytes(StandardCharsets.UTF_8));

        CLITokenCacheStore.saveTokenCacheFile(path, "{\"a\":1}");
        assertFalse("login should remove the lock", Files.exists(lock));
        assertEquals("{\"a\":1}", read(path));

        Files.write(lock, "{\"token\":\"other\"}".getBytes(StandardCharsets.UTF_8));
        CLITokenCacheStore.removeTokenCacheFile(path);
        assertFalse(Files.exists(lock));
        assertFalse(Files.exists(path));
        CLITokenCacheStore.removeTokenCacheFile(path); // missing file is success

        try {
            CLITokenCacheStore.saveTokenCacheFile(path, "not json");
            fail("expected invalid JSON rejection");
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }

    @Test
    public void saveCreatesMissingDirectoryWithOwnerOnlyMode() throws Exception {
        Path path = dir.resolve("login").resolve("cache").resolve("x.json");
        CLITokenCacheStore.saveTokenCacheFile(path, "{\"a\":1}");
        assertEquals("{\"a\":1}", read(path));
        if (isPosix()) {
            assertEquals("rwx------", PosixFilePermissions.toString(
                    Files.getPosixFilePermissions(path.getParent())));
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(path)));
        }
    }

    @Test
    public void lockReleaseOnlyRemovesOwnLock() throws Exception {
        Path path = dir.resolve("c.json");
        CLITokenCacheStore.Lock lock = CLITokenCacheStore.acquireLock(path);
        assertNotNull(lock);
        String content = read(CLITokenCacheStore.lockPath(path));
        JsonObject obj = CLITokenCacheStore.parseStrict(content).getAsJsonObject();
        assertTrue(obj.has("token") && obj.has("pid") && obj.has("host") && obj.has("created_at"));
        assertNull("second acquire should report busy", CLITokenCacheStore.acquireLock(path));

        // Simulate login removing the lock and another process taking it.
        Files.delete(CLITokenCacheStore.lockPath(path));
        CLITokenCacheStore.Lock other = CLITokenCacheStore.acquireLock(path);
        assertNotNull(other);
        lock.release();
        assertTrue("release removed a lock it does not own", Files.exists(CLITokenCacheStore.lockPath(path)));
        other.release();
        assertFalse(Files.exists(CLITokenCacheStore.lockPath(path)));
    }

    @Test
    public void atomicWriteLeavesNoTempFiles() throws Exception {
        Path path = dir.resolve("c.json");
        Files.write(path, "{\"old\":true}".getBytes(StandardCharsets.UTF_8));
        CLITokenCacheStore.writeFileAtomic(path, "{\"new\":true}".getBytes(StandardCharsets.UTF_8));
        assertEquals("{\"new\":true}", read(path));
        try (Stream<Path> files = Files.list(dir)) {
            assertEquals(1, files.count());
        }
    }

    @Test
    public void failedAtomicWriteLeavesNoTempFiles() throws Exception {
        Path blocked = dir.resolve("blocked.json");
        Files.createDirectories(blocked.resolve("child"));
        try {
            // The rename fails when the target is a non-empty directory.
            CLITokenCacheStore.writeFileAtomic(blocked, "{}".getBytes(StandardCharsets.UTF_8));
            fail("expected rename failure");
        } catch (IOException expected) {
            // ok
        }
        try (Stream<Path> files = Files.list(dir)) {
            assertEquals(1, files.count());
        }
    }

    /** login / logout between the re-read under the lock and the rename skip the write-back. */
    @Test
    public void writeBackSkippedWhenLoginOrLogoutRacesBeforeRename() throws Exception {
        Path path = dir.resolve("c.json");
        byte[] data = "{\"refreshed\":true}".getBytes(StandardCharsets.UTF_8);

        // login: lock removed and the cache replaced
        Files.write(path, "{\"a\":1}".getBytes(StandardCharsets.UTF_8));
        CLITokenCacheStore.Lock lock = CLITokenCacheStore.acquireLock(path);
        byte[] reread = Files.readAllBytes(path);
        CLITokenCacheStore.saveTokenCacheFile(path, "{\"login\":true}");
        assertEquals(CLITokenCacheStore.CommitResult.CHANGED, replace(path, data, lock, reread));
        assertEquals("{\"login\":true}", read(path));
        assertEquals(1, countFiles());
        lock.release();

        // logout: lock removed and the cache deleted
        Files.write(path, "{\"a\":1}".getBytes(StandardCharsets.UTF_8));
        lock = CLITokenCacheStore.acquireLock(path);
        reread = Files.readAllBytes(path);
        CLITokenCacheStore.removeTokenCacheFile(path);
        assertEquals(CLITokenCacheStore.CommitResult.GONE, replace(path, data, lock, reread));
        assertFalse(Files.exists(path));
        assertEquals(0, countFiles());

        // lock removed by login / logout that has not touched the cache yet
        Files.write(path, "{\"a\":1}".getBytes(StandardCharsets.UTF_8));
        lock = CLITokenCacheStore.acquireLock(path);
        reread = Files.readAllBytes(path);
        Files.delete(CLITokenCacheStore.lockPath(path));
        assertEquals(CLITokenCacheStore.CommitResult.LOCK_BUSY, replace(path, data, lock, reread));
        assertEquals("{\"a\":1}", read(path));

        // lock taken over by another owner
        CLITokenCacheStore.Lock other = CLITokenCacheStore.acquireLock(path);
        assertEquals(CLITokenCacheStore.CommitResult.LOCK_BUSY, replace(path, data, lock, reread));
        other.release();
        assertEquals(1, countFiles());

        // unchanged: written
        lock = CLITokenCacheStore.acquireLock(path);
        assertEquals(CLITokenCacheStore.CommitResult.WRITTEN, replace(path, data, lock, reread));
        assertEquals("{\"refreshed\":true}", read(path));
        lock.release();
        assertEquals(1, countFiles());
    }

    private static CLITokenCacheStore.CommitResult replace(Path path, byte[] data, CLITokenCacheStore.Lock lock,
                                                           byte[] reread) throws IOException {
        return CLITokenCacheStore.replaceAtomic(path, data,
                () -> CLITokenCacheStore.checkStillCurrent(path, lock, reread));
    }

    private long countFiles() throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.count();
        }
    }

    // ---- CLIConfigCredentialProvider entry points ----------------------------

    private static final class OAuthServer implements AutoCloseable {
        final HttpServer server;
        final AtomicInteger calls = new AtomicInteger();

        OAuthServer() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(ConsoleOAuthClient.TOKEN_PATH, exchange -> {
                int n = calls.incrementAndGet();
                String at = "{\\\"access_key_id\\\":\\\"AK_SRV_" + n
                        + "\\\",\\\"secret_access_key\\\":\\\"S\\\",\\\"session_token\\\":\\\"T\\\"}";
                byte[] body = ("{\"access_token\":\"" + at + "\",\"expires_in\":900}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(body);
                }
            });
            server.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    private Path writeConsoleLoginConfig(String session) throws IOException {
        Path configPath = dir.resolve("config.json");
        Files.write(configPath, ("{\"current\":\"p\",\"profiles\":{\"p\":{\"mode\":\"console-login\","
                + "\"login-session\":\"" + session + "\"}}}").getBytes(StandardCharsets.UTF_8));
        return configPath;
    }

    @Test
    public void refreshCliCredentialsPersistsConsoleLoginCache() throws Exception {
        String session = "trn:iam::1:user/explicit";
        try (OAuthServer srv = new OAuthServer()) {
            Path configPath = writeConsoleLoginConfig(session);
            writeExpiredLoginCache(dir.resolve("login").resolve("cache"), session, srv.url());

            CLIRefreshResult r = CLIConfigCredentialProvider.refreshCliCredentials("p", configPath.toString());
            assertTrue(r.isRefreshed());
            assertTrue(r.isPersisted());
            assertNull(r.getPersistError());
            assertEquals("AK_SRV_1", r.getValue().getAk());

            // The default provider reuses the persisted token without refreshing.
            CredentialValue v = new CredentialProvider(
                    new CLIConfigCredentialProvider("p", configPath.toString())).get();
            assertEquals("AK_SRV_1", v.getAk());
            assertEquals(1, srv.calls.get());

            CLIRefreshResult r2 = CLIConfigCredentialProvider.refreshCliCredentials("p", configPath.toString());
            assertFalse("valid cache should not be refreshed again", r2.isRefreshed());
            assertEquals(1, srv.calls.get());
        }
    }

    @Test
    public void writeBackPreservesJsonNulls() throws Exception {
        String session = "trn:iam::1:user/nulls";
        try (OAuthServer srv = new OAuthServer()) {
            Path configPath = writeConsoleLoginConfig(session);
            Path cacheDir = dir.resolve("login").resolve("cache");
            Files.createDirectories(cacheDir);
            Path cache = CLITokenCacheStore.loginTokenCachePath(cacheDir, session);
            Files.write(cache, ("{\"login_session\":\"" + session + "\",\"access_token\":{\"access_key_id\":\"AK0\","
                    + "\"secret_access_key\":\"SK\",\"session_token\":\"ST\"},\"refresh_token\":\"RT0\",\"client_id\":\"c\","
                    + "\"endpoint_url\":\"" + srv.url() + "\",\"issued_at\":\"" + Instant.now().minusSeconds(3600)
                    + "\",\"expires_in\":900,\"scope\":null,"
                    + "\"x_top\":null,\"x_unknown\":{\"n\":null},\"x_arr\":[1,null,2]}").getBytes(StandardCharsets.UTF_8));

            CLIRefreshResult r = CLIConfigCredentialProvider.refreshCliCredentials("p", configPath.toString());
            assertTrue(r.isPersisted());
            String compact = CLITokenCacheStore.readObject(cache).toString();
            assertTrue(compact, compact.contains("\"x_top\":null"));
            assertTrue(compact, compact.contains("\"x_unknown\":{\"n\":null}"));
            assertTrue(compact, compact.contains("\"x_arr\":[1,null,2]"));
            assertTrue(compact, compact.contains("\"scope\":null"));
            assertTrue(compact, compact.contains("AK_SRV_1"));
        }
    }

    @Test
    public void baselineComparisonKeepsNulls() {
        assertTrue(CLITokenCacheStore.jsonValueEqual(
                CLITokenCacheStore.parseStrict("{\"n\":null, \"a\":[null]}"),
                CLITokenCacheStore.parseStrict("{\"n\":null,\"a\":[ null ]}")));
        assertFalse(CLITokenCacheStore.jsonValueEqual(
                CLITokenCacheStore.parseStrict("{\"n\":null}"),
                CLITokenCacheStore.parseStrict("{}")));
        assertFalse(CLITokenCacheStore.jsonValueEqual(
                CLITokenCacheStore.parseStrict("null"), null));
    }

    @Test
    public void refreshCliCredentialsForStaticModeDoesNotRefresh() throws Exception {
        Path configPath = dir.resolve("config.json");
        Files.write(configPath, "{\"current\":\"p\",\"profiles\":{\"p\":{\"mode\":\"ak\",\"access-key\":\"AK\",\"secret-key\":\"SK\"}}}"
                .getBytes(StandardCharsets.UTF_8));
        CLIRefreshResult r = CLIConfigCredentialProvider.refreshCliCredentials("p", configPath.toString());
        assertEquals("AK", r.getValue().getAk());
        assertFalse(r.isRefreshed());
        assertFalse(r.isPersisted());
        assertNull(r.getPersistError());
    }

    @Test
    public void persistentProviderRenewalWritesBack() throws Exception {
        String session = "trn:iam::1:user/persistent";
        try (OAuthServer srv = new OAuthServer()) {
            Path configPath = writeConsoleLoginConfig(session);
            Path cache = writeExpiredLoginCache(dir.resolve("login").resolve("cache"), session, srv.url());

            CLIConfigCredentialProvider p = CLIConfigCredentialProvider.createPersistent("p", configPath.toString());
            CredentialProvider creds = new CredentialProvider(p);
            for (int i = 0; i < 3; i++) {
                assertEquals("AK_SRV_1", creds.get().getAk());
            }
            assertEquals(1, srv.calls.get());
            assertNull(p.getLastPersistError());
            assertTrue(read(cache).contains("AK_SRV_1"));

            // Expire the cache again: a renewal on the same object refreshes and writes back.
            Files.write(cache, expiredLoginCacheJson(session, srv.url()).getBytes(StandardCharsets.UTF_8));
            p.refresh();
            assertEquals("AK_SRV_2", p.retrieve().getAk());
            assertTrue(read(cache).contains("AK_SRV_2"));

            // Default provider: refresh in memory only, cache untouched, no lock.
            Files.write(cache, expiredLoginCacheJson(session, srv.url()).getBytes(StandardCharsets.UTF_8));
            String before = read(cache);
            CLIConfigCredentialProvider d = new CLIConfigCredentialProvider("p", configPath.toString());
            d.refresh();
            assertEquals("AK_SRV_3", d.retrieve().getAk());
            assertEquals(before, read(cache));
            assertFalse(Files.exists(CLITokenCacheStore.lockPath(cache)));
        }
    }

    /** The token cache is parsed like the ve SDK: lenient JSON is accepted and rewritten as JSON. */
    @Test
    public void lenientCacheIsReadLikeVe() throws Exception {
        String session = "trn:iam::1:user/lenient";
        try (OAuthServer srv = new OAuthServer()) {
            Path configPath = writeConsoleLoginConfig(session);
            Path cache = writeExpiredLoginCache(dir.resolve("login").resolve("cache"), session, srv.url());
            Files.write(cache, read(cache).replace("\"token_type\": \"Bearer\",", "'x_lenient': 'v',")
                    .getBytes(StandardCharsets.UTF_8));
            CLIRefreshResult r = CLIConfigCredentialProvider.refreshCliCredentials("p", configPath.toString());
            assertEquals("AK_SRV_1", r.getValue().getAk());
            assertTrue(r.isPersisted());
            assertEquals("v", CLITokenCacheStore.parseStrict(read(cache)).getAsJsonObject().get("x_lenient").getAsString());
        }
    }

    @Test
    public void ssoProfileFromConfigReadsCacheUnderConfigDir() throws Exception {
        Path configPath = dir.resolve("config.json");
        Files.write(configPath, ("{\"current\":\"s\",\"profiles\":{\"s\":{\"mode\":\"sso\","
                + "\"sso-session-name\":\"sess\",\"account-id\":\"1\",\"role-name\":\"r\"}},"
                + "\"sso-session\":{\"sess\":{\"start-url\":\"https://start\",\"region\":\"ap-southeast-1\"}}}")
                .getBytes(StandardCharsets.UTF_8));
        Path expected = CLITokenCacheStore.ssoTokenCachePath(dir.resolve("sso").resolve("cache"), "https://start", "sess");
        try {
            CLIConfigCredentialProvider.refreshCliCredentials(null, configPath.toString());
            fail("expected missing SSO cache error");
        } catch (ApiException e) {
            assertTrue(e.getMessage(), e.getMessage().contains(expected.toString()));
            assertTrue(e.getMessage(), e.getMessage().contains("bp sso login"));
        }
        assertFalse(Files.exists(expected));
        assertFalse(Files.exists(CLITokenCacheStore.lockPath(expected)));
    }

    // ---- SSO -----------------------------------------------------------------

    private static class FakeSsoClient extends SsoPortalClient {
        final AtomicInteger oauthCalls;
        final List<String> portalTokens;
        final List<String> events;

        FakeSsoClient(AtomicInteger oauthCalls, List<String> portalTokens, List<String> events) {
            super("ap-southeast-1");
            this.oauthCalls = oauthCalls;
            this.portalTokens = portalTokens;
            this.events = events;
        }

        @Override
        OAuthTokenResponse refreshToken(String clientId, String clientSecret, String refreshToken) {
            int n = oauthCalls.incrementAndGet();
            events.add("oauth");
            OAuthTokenResponse r = new OAuthTokenResponse();
            r.accessToken = "SSO_AT_" + n;
            r.expiresIn = 3600;
            r.tokenType = "Bearer";
            return r;
        }

        @Override
        RoleCredentialsResult getRoleCredentials(String accessToken, String accountId, String roleName) {
            portalTokens.add(accessToken);
            events.add("portal");
            RoleCredentialsResult r = new RoleCredentialsResult();
            r.accessKeyId = "AK_ROLE";
            r.secretAccessKey = "SK_ROLE";
            r.sessionToken = "TOKEN_ROLE";
            r.expiration = Instant.now().plusSeconds(3600).getEpochSecond();
            return r;
        }
    }

    @Test
    public void ssoRefreshPersistsBeforePortalAndIsReusedByNewProvider() throws Exception {
        Path path = CLITokenCacheStore.ssoTokenCachePath(dir, "https://start", "s");
        String data = "{\"start_url\":\"https://start\",\"session_name\":\"s\",\"access_token\":\"SSO_AT_OLD\","
                + "\"expires_at\":\"" + Instant.now().minusSeconds(3600).toString() + "\","
                + "\"client_id\":\"cid\",\"client_secret\":\"csec\",\"client_secret_expires_at\":"
                + Instant.now().plusSeconds(86400).getEpochSecond() + ",\"refresh_token\":\"SSO_RT\","
                + "\"region\":\"ap-southeast-1\",\"x_unknown\":true,\"x_big\":98765432109876543210}";
        Files.write(path, data.getBytes(StandardCharsets.UTF_8));
        AtomicInteger oauthCalls = new AtomicInteger();
        List<String> portalTokens = new ArrayList<>();
        List<String> events = new ArrayList<>();
        final boolean[] persistedBeforePortal = {false};
        FakeSsoClient client = new FakeSsoClient(oauthCalls, portalTokens, events) {
            @Override
            RoleCredentialsResult getRoleCredentials(String accessToken, String accountId, String roleName) {
                try {
                    persistedBeforePortal[0] |= read(path).contains("SSO_AT_1");
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
                return super.getRoleCredentials(accessToken, accountId, roleName);
            }
        };

        for (int i = 0; i < 3; i++) {
            SsoRefreshProvider p = new SsoRefreshProvider(path, "1", "r", "ap-southeast-1", true, r -> client);
            p.refresh();
            assertEquals("AK_ROLE", p.retrieve().getAk());
            if (i == 0) {
                assertTrue(p.lastOutcome().refreshed);
                assertTrue(p.lastOutcome().persisted);
            } else {
                assertFalse(p.lastOutcome().refreshed);
            }
        }
        assertEquals(1, oauthCalls.get());
        assertTrue("token must be written back before calling Portal", persistedBeforePortal[0]);
        for (String tok : portalTokens) {
            assertEquals("SSO_AT_1", tok);
        }
        JsonObject obj = CLITokenCacheStore.readObject(path);
        assertEquals("SSO_RT", obj.get("refresh_token").getAsString());
        assertEquals("csec", obj.get("client_secret").getAsString());
        assertTrue(obj.get("x_unknown").getAsBoolean());
        assertTrue(read(path).contains("98765432109876543210"));
        assertFalse(read(path).contains("AK_ROLE"));
    }

    @Test
    public void ssoMissingAccessTokenIsRefreshed() throws Exception {
        Path path = CLITokenCacheStore.ssoTokenCachePath(dir, "https://start", "s");
        String data = "{\"start_url\":\"https://start\",\"session_name\":\"s\",\"access_token\":\"\","
                + "\"expires_at\":\"" + Instant.now().plusSeconds(3600).toString() + "\","
                + "\"client_id\":\"cid\",\"client_secret\":\"csec\",\"refresh_token\":\"SSO_RT\"}";
        Files.write(path, data.getBytes(StandardCharsets.UTF_8));
        AtomicInteger oauthCalls = new AtomicInteger();
        List<String> portalTokens = new ArrayList<>();
        FakeSsoClient client = new FakeSsoClient(oauthCalls, portalTokens, new ArrayList<>());
        SsoRefreshProvider p = new SsoRefreshProvider(path, "1", "r", "ap-southeast-1", true, r -> client);

        p.refresh();
        assertEquals("AK_ROLE", p.retrieve().getAk());
        assertEquals(1, oauthCalls.get());
        assertEquals("SSO_AT_1", portalTokens.get(0));
        assertTrue(p.lastOutcome().persisted);
        assertEquals("SSO_AT_1", CLITokenCacheStore.readObject(path).get("access_token").getAsString());
    }

    @Test
    public void ssoDefaultProviderDoesNotWriteAndLogoutStopsRenewal() throws Exception {
        Path path = CLITokenCacheStore.ssoTokenCachePath(dir, "https://start", "s");
        String data = "{\"start_url\":\"https://start\",\"session_name\":\"s\",\"access_token\":\"SSO_AT_OLD\","
                + "\"expires_at\":\"" + Instant.now().minusSeconds(3600).toString() + "\","
                + "\"client_id\":\"cid\",\"client_secret\":\"csec\",\"refresh_token\":\"SSO_RT\"}";
        Files.write(path, data.getBytes(StandardCharsets.UTF_8));
        AtomicInteger oauthCalls = new AtomicInteger();
        FakeSsoClient client = new FakeSsoClient(oauthCalls, new ArrayList<>(), new ArrayList<>());
        SsoRefreshProvider p = new SsoRefreshProvider(path, "1", "r", "ap-southeast-1", false, r -> client);

        p.refresh();
        assertEquals("AK_ROLE", p.retrieve().getAk());
        assertEquals(data, read(path));
        assertFalse(Files.exists(CLITokenCacheStore.lockPath(path)));

        CLITokenCacheStore.removeTokenCacheFile(path);
        try {
            p.refresh();
            fail("expected error after sso logout");
        } catch (ApiException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("bp sso login"));
        }
        assertEquals(1, oauthCalls.get());
    }

    private static boolean isPosix() {
        return FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    }
}
