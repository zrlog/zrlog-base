package com.zrlog.admin.web.token;

import static org.junit.Assert.*;

import com.hibegin.http.server.api.HttpRequest;
import com.hibegin.http.server.api.HttpResponse;
import com.hibegin.http.server.web.cookie.Cookie;
import com.zrlog.common.TokenService;
import com.zrlog.common.vo.AdminFullTokenVO;
import com.zrlog.data.exception.DAOException;
import com.zrlog.data.repository.UserRepository;
import com.zrlog.data.service.UserPreferenceStore;
import com.zrlog.model.User;
import com.zrlog.test.support.ZrLogTestDatabase;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.After;
import org.junit.Test;

public class AdminTokenServiceTest {

    private final Map<Integer, Long> personalTimeouts = new HashMap<>();
    private boolean installed = true;
    private boolean staticHtml;
    private SQLException accountReadFailure;

    private long now = 1_700_000_000_000L;

    private static Cookie createAdminCookie(AdminTokenService service, String secretKey)
            throws Exception {
        return createAdminCookie(service, 7, secretKey);
    }

    private static Cookie createAdminCookie(AdminTokenService service, int userId, String secretKey)
            throws Exception {
        CapturedResponse capturedResponse = new CapturedResponse();
        service.setAdminToken(
                userId,
                secretKey,
                "session-id",
                "http",
                request("/admin", new HashMap<>(), null, new HashMap<>()),
                capturedResponse.response());
        AdminTokenThreadLocal.remove();
        return capturedResponse.cookies.get(0);
    }

    private static Map<String, String> header(String token) {
        Map<String, String> headers = new HashMap<>();
        headers.put(AdminTokenService.ADMIN_TOKEN_KEY_IN_REQUEST_HEADER, token);
        return headers;
    }

    private static void cacheSecretKey(AdminTokenService service, int userId, String secretKey)
            throws Exception {
        secretCache(service).put(userId, secretKey);
    }

    private static Map<Integer, String> secretCache(AdminTokenService service) throws Exception {
        Field field = AdminTokenService.class.getDeclaredField("userSecretKeyCacheMap");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<Integer, String> cache = (Map<Integer, String>) field.get(service);
        return cache;
    }

    private static HttpRequest request(
            String contextPath,
            Map<String, String> headers,
            Cookie[] cookies,
            Map<String, String[]> params) {
        return (HttpRequest)
                Proxy.newProxyInstance(
                        AdminTokenServiceTest.class.getClassLoader(),
                        new Class[] {HttpRequest.class},
                        (proxy, method, args) -> {
                            String name = method.getName();
                            if ("getContextPath".equals(name)) {
                                return contextPath;
                            }
                            if ("getHeader".equals(name)) {
                                return headers.get((String) args[0]);
                            }
                            if ("getHeaderMap".equals(name)) {
                                return headers;
                            }
                            if ("getCookies".equals(name)) {
                                return cookies;
                            }
                            if ("getParaToStr".equals(name)) {
                                String[] values = params.get((String) args[0]);
                                return values == null || values.length == 0 ? null : values[0];
                            }
                            if ("getParamMap".equals(name)) {
                                return params;
                            }
                            if ("getScheme".equals(name)) {
                                return "http";
                            }
                            if ("toString".equals(name)) {
                                return "HttpRequestProxy";
                            }
                            return null;
                        });
    }

    private AdminTokenService testService(long timeout) {
        return new AdminTokenService(
                timeout,
                () -> installed,
                () -> staticHtml,
                () -> {
                    throw new IllegalStateException("No database in token unit tests");
                },
                () -> {
                    throw new IllegalStateException("Preferences are overridden by this test");
                }) {
            @Override
            protected long sessionTimeoutMinutes(int userId) {
                return personalTimeouts.getOrDefault(userId, timeout);
            }

            @Override
            protected long currentTimeMillis() {
                return now;
            }

            @Override
            protected com.zrlog.data.security.AccountAccess loadAccount(int userId)
                    throws SQLException {
                if (accountReadFailure != null) throw accountReadFailure;
                return com.zrlog.data.security.AccountAccess.fromRow(
                        Map.of(
                                "userId",
                                userId,
                                "role",
                                "owner",
                                "enabled",
                                true,
                                "authVersion",
                                0));
            }
        };
    }

    @After
    public void tearDown() {
        AdminTokenThreadLocal.remove();
    }

    @Test
    public void shouldLoadUncachedTokenSecretsAndRejectRevokedOrDisabledAccounts()
            throws Exception {
        for (String backend : List.of("H2", "SQLITE", "WEB_API")) {
            try (ZrLogTestDatabase db =
                    backend.equals("WEB_API")
                            ? ZrLogTestDatabase.openWebApi()
                            : ZrLogTestDatabase.open(
                                    ZrLogTestDatabase.DatabaseType.valueOf(backend))) {
                User owner = new User();
                owner.setUserName("owner");
                owner.setRole("owner");
                owner.setEnabled(true);
                owner.setAuthVersion(0);
                owner.setSecretKey("secret-key");
                new UserRepository(db.dataSource()).insert(owner);
                int userId = Math.toIntExact(owner.getId());
                AdminTokenService service =
                        new AdminTokenService(
                                30,
                                () -> true,
                                () -> false,
                                () -> new UserRepository(db.dataSource()),
                                () ->
                                        new UserPreferenceStore(
                                                () -> new UserRepository(db.dataSource()))) {
                            @Override
                            protected long currentTimeMillis() {
                                return now;
                            }
                        };
                Cookie cookie = createAdminCookie(service, userId, "secret-key");
                HttpRequest request =
                        request("/admin", header(cookie.getValue()), null, new HashMap<>());

                AdminFullTokenVO parsed = service.getAdminTokenVO(request);
                assertNotNull(parsed);
                assertEquals(userId, parsed.getUserId());
                assertEquals("secret-key", parsed.getSecretKey());
                assertEquals("session-id", parsed.getSessionId());

                // External writes must invalidate authentication even while the secret is cached.
                db.update("UPDATE user SET enabled=? WHERE userId=?", false, userId);
                assertNull(service.getAdminTokenVO(request));
                db.update(
                        "UPDATE user SET enabled=?,authVersion=? WHERE userId=?", true, 1, userId);
                assertNull(service.getAdminTokenVO(request));
                db.update("DELETE FROM user WHERE userId=?", userId);
                assertNull(service.getAdminTokenVO(request));
            }
        }
    }

    @Test
    public void shouldSetCookieAndParseTokenFromHeader() throws Exception {
        installed = true;
        AdminTokenService service = testService(30);
        CapturedResponse capturedResponse = new CapturedResponse();
        HttpRequest request = request("/admin", new HashMap<>(), null, new HashMap<>());

        service.setAdminToken(
                7, "secret-key", "session-id", "http", request, capturedResponse.response());
        Cookie cookie = capturedResponse.cookies.get(0);
        cacheSecretKey(service, 7, "secret-key");

        Map<String, String> headers = new HashMap<>();
        headers.put(AdminTokenService.ADMIN_TOKEN_KEY_IN_REQUEST_HEADER, cookie.getValue());
        AdminFullTokenVO token =
                service.getAdminTokenVO(request("/admin", headers, null, new HashMap<>()));

        assertNotNull(token);
        assertEquals(7, token.getUserId());
        assertEquals("session-id", token.getSessionId());
        assertEquals("http", token.getProtocol());
        assertEquals("secret-key", token.getSecretKey());
        assertEquals("admin-token", cookie.getName());
        assertEquals("/admin/", cookie.getPath());
        assertTrue(cookie.isHttpOnly());
        assertFalse(cookie.isSecure());
        assertEquals(7, AdminTokenThreadLocal.getUserId());
    }

    @Test
    public void shouldParseTokenFromCookieWhenHeaderIsMissing() throws Exception {
        installed = true;
        AdminTokenService service = testService(30);
        Cookie cookie = createAdminCookie(service, "secret-key");
        cacheSecretKey(service, 7, "secret-key");

        AdminFullTokenVO token =
                service.getAdminTokenVO(
                        request("/admin", new HashMap<>(), new Cookie[] {cookie}, new HashMap<>()));

        assertNotNull(token);
        assertEquals(7, token.getUserId());
        assertEquals("session-id", token.getSessionId());
    }

    @Test
    public void shouldReportTemporaryAccountReadFailureOnAdminRequests() throws Exception {
        AdminTokenService service = testService(30);
        Cookie cookie = createAdminCookie(service, "secret-key");
        cacheSecretKey(service, 7, "secret-key");
        HttpRequest request =
                request("/admin", new HashMap<>(), new Cookie[] {cookie}, new HashMap<>());
        AdminFullTokenVO token = service.getAdminTokenVOForAdmin(request);

        accountReadFailure = new SQLException("Account database unavailable");
        DAOException failure =
                assertThrows(DAOException.class, () -> service.getAdminTokenVOForAdmin(request));
        assertSame(accountReadFailure, failure.getCause());
        assertEquals(9101, failure.getError());
        assertNull(service.getAdminTokenVO(request));
        var refreshFailure =
                assertThrows(
                        DAOException.class,
                        () ->
                                service.refreshAdminToken(
                                        token, request, new CapturedResponse().response()));
        assertSame(accountReadFailure, refreshFailure.getCause());

        accountReadFailure = null;
        assertNotNull(service.getAdminTokenVOForAdmin(request));
        now += 31 * 60000;
        assertNull(service.getAdminTokenVOForAdmin(request));
    }

    @Test
    public void shouldFallbackToCookieWhenHeaderTokenIsInvalid() throws Exception {
        installed = true;
        AdminTokenService service = testService(30);
        Cookie cookie = createAdminCookie(service, "secret-key");
        cacheSecretKey(service, 7, "secret-key");
        Map<String, String> headers = new HashMap<>();
        headers.put(AdminTokenService.ADMIN_TOKEN_KEY_IN_REQUEST_HEADER, "bad-token");

        AdminFullTokenVO token =
                service.getAdminTokenVO(
                        request("/admin", headers, new Cookie[] {cookie}, new HashMap<>()));

        assertNotNull(token);
        assertEquals(7, token.getUserId());
    }

    @Test
    public void shouldRejectMalformedOrExpiredTokens() throws Exception {
        installed = true;
        AdminTokenService service = testService(30);
        Cookie cookie = createAdminCookie(service, "secret-key");
        cacheSecretKey(service, 7, "wrong-secret");

        assertNull(
                service.getAdminTokenVO(
                        request("/admin", header("bad-token"), null, new HashMap<>())));
        assertNull(
                service.getAdminTokenVO(
                        request("/admin", header("abc#1234"), null, new HashMap<>())));
        assertNull(
                service.getAdminTokenVO(
                        request("/admin", header(cookie.getValue()), null, new HashMap<>())));
        assertFalse(secretCache(service).containsKey(7));

        cacheSecretKey(service, 7, "secret-key");
        now += 31 * 60000;
        assertNull(
                service.getAdminTokenVO(
                        request("/admin", header(cookie.getValue()), null, new HashMap<>())));
    }

    @Test
    public void accountLifetimeIsPinnedAcrossPreferenceChangesAndRenewals() throws Exception {
        installed = true;
        personalTimeouts.put(7, 10L);
        AdminTokenService service = testService(30);
        Cookie first = createAdminCookie(service, "secret-key");
        cacheSecretKey(service, 7, "secret-key");
        AdminFullTokenVO original =
                service.getAdminTokenVO(
                        request("/admin", header(first.getValue()), null, new HashMap<>()));
        assertEquals(Long.valueOf(now + 10 * 60000), original.getExpiresAt());
        personalTimeouts.put(7, 60L);
        service.updateSessionTimeout(120);
        now += 2 * 60000;
        CapturedResponse renewed = new CapturedResponse();
        service.refreshAdminToken(
                original,
                request("/admin", new HashMap<>(), null, new HashMap<>()),
                renewed.response());
        AdminFullTokenVO refreshed =
                service.getAdminTokenVO(
                        request(
                                "/admin",
                                header(renewed.cookies.get(0).getValue()),
                                null,
                                new HashMap<>()));
        assertEquals(Long.valueOf(now + 10 * 60000), refreshed.getExpiresAt());
        Cookie signedInAgain = createAdminCookie(service, "secret-key");
        AdminFullTokenVO next =
                service.getAdminTokenVO(
                        request("/admin", header(signedInAgain.getValue()), null, new HashMap<>()));
        assertEquals(Long.valueOf(now + 60 * 60000), next.getExpiresAt());
        now += 10 * 60000;
        assertNull(
                service.getAdminTokenVO(
                        request(
                                "/admin",
                                header(renewed.cookies.get(0).getValue()),
                                null,
                                new HashMap<>())));
        assertNotNull(
                service.getAdminTokenVO(
                        request(
                                "/admin",
                                header(signedInAgain.getValue()),
                                null,
                                new HashMap<>())));
    }

    @Test
    public void usesFreshNoncesAndRejectsAlteredSessions() throws Exception {
        AdminTokenService service = testService(30);
        String first = createAdminCookie(service, "secret-key").getValue();
        String second = createAdminCookie(service, "secret-key").getValue();
        cacheSecretKey(service, 7, "secret-key");

        String versionPrefix = "7#v2.";
        assertTrue(first.startsWith(versionPrefix));
        assertNotEquals(first, second);
        assertNotNull(
                service.getAdminTokenVO(request("/admin", header(first), null, new HashMap<>())));
        assertNotNull(
                service.getAdminTokenVO(request("/admin", header(second), null, new HashMap<>())));

        byte[] envelope = Base64.getUrlDecoder().decode(first.substring(versionPrefix.length()));
        envelope[envelope.length - 1] ^= 1;
        String altered =
                versionPrefix + Base64.getUrlEncoder().withoutPadding().encodeToString(envelope);
        assertNull(
                service.getAdminTokenVO(request("/admin", header(altered), null, new HashMap<>())));
    }

    @Test
    public void rejectsLegacySessionsWithoutLookingUpTheAccount() throws Exception {
        AdminTokenService service = testService(30);
        accountReadFailure =
                new SQLException("Legacy sessions must be declined before a storage read");
        assertNull(
                service.getAdminTokenVOForAdmin(
                        request("/admin", header("7#6c6567616379"), null, new HashMap<>())));
    }

    @Test
    public void shouldReturnNullWhenCachedTokenPayloadCannotBeDecoded() throws Exception {
        installed = true;
        AdminTokenService service = testService(30);
        cacheSecretKey(service, 7, "secret-key");

        assertNull(service.getAdminTokenVO(request("/admin", header("7#"), null, new HashMap<>())));
    }

    @Test
    public void shouldReturnNullWhenCookiesAreMissingOrNotAdminToken() throws Exception {
        installed = true;
        AdminTokenService service = testService(30);
        Cookie cookie = new Cookie();
        cookie.setName("other-token");
        cookie.setValue("token");

        assertNull(
                service.getAdminTokenVO(request("/admin", new HashMap<>(), null, new HashMap<>())));
        assertNull(
                service.getAdminTokenVO(
                        request(
                                "/admin",
                                new HashMap<>(),
                                new Cookie[] {cookie},
                                new HashMap<>())));
    }

    @Test
    public void shouldFollowStaticModeForCookieAndLogoutWithoutGlobalConfig() throws Exception {
        AdminTokenService service = testService(30);
        HttpRequest request =
                request(
                        "/admin",
                        Map.of("Referer", "https://site.example/admin/page"),
                        new Cookie[0],
                        Map.of("sp", new String[] {"true"}));
        CapturedResponse dynamic = new CapturedResponse();
        service.setAdminToken(7, "secret-key", "session-id", "https", request, dynamic.response());
        assertFalse("None".equals(dynamic.cookies.get(0).getSameSite()));
        service.removeAdminToken(request, dynamic.response());
        assertEquals(TokenService.ADMIN_LOGIN_URI_PATH, dynamic.redirects.get(0));
        staticHtml = true;
        CapturedResponse exported = new CapturedResponse();
        service.setAdminToken(7, "secret-key", "session-id", "https", request, exported.response());
        assertEquals("None", exported.cookies.get(0).getSameSite());
        assertTrue(exported.cookies.get(0).isSecure());
        service.removeAdminToken(request, exported.response());
        assertEquals("https://site.example/admin/admin/login.html", exported.redirects.get(0));
    }

    @Test
    public void shouldMarkHttpsCookieSecureAndSameSiteForCrossOriginRequest() throws Exception {
        installed = true;
        AdminTokenService service = testService(30);
        CapturedResponse capturedResponse = new CapturedResponse();
        Map<String, String> headers = new HashMap<>();
        headers.put("Origin", "https://admin.example.com");

        service.setAdminToken(
                7,
                "secret-key",
                "session-id",
                "https",
                request("/admin", headers, null, new HashMap<>()),
                capturedResponse.response());

        Cookie cookie = capturedResponse.cookies.get(0);
        assertTrue(cookie.isSecure());
        assertEquals("None", cookie.getSameSite());
    }

    @Test
    public void shouldObserveInstallationWithoutRecreatingSessionService() throws Exception {
        AdminTokenService service = testService(30);
        Cookie cookie = createAdminCookie(service, "secret-key");
        cacheSecretKey(service, 7, "secret-key");
        HttpRequest request = request("/admin", header(cookie.getValue()), null, new HashMap<>());
        installed = false;
        assertNull(service.getAdminTokenVO(request));
        installed = true;
        assertNotNull(service.getAdminTokenVO(request));
        installed = false;
        assertNull(service.getAdminTokenVO(request));
    }

    @Test
    public void shouldReturnNullWhenSiteIsNotInstalled() {
        installed = false;

        AdminFullTokenVO token =
                testService(30)
                        .getAdminTokenVO(request("/", new HashMap<>(), null, new HashMap<>()));

        assertNull(token);
    }

    @Test
    public void logoutExpiresTheCookieAtTheSameSitePathAsLogin() throws Exception {
        installed = true;
        var service = testService(30);
        for (String context : new String[] {"", "/sub", "/blogs/team"}) {
            CapturedResponse login = new CapturedResponse();
            service.setAdminToken(
                    7,
                    "secret-key",
                    "session-id",
                    "http",
                    request(context, new HashMap<>(), new Cookie[0], new HashMap<>()),
                    login.response());
            Cookie issued = login.cookies.get(0);
            Cookie sent = new Cookie();
            sent.setName(issued.getName());
            sent.setValue(issued.getValue());
            CapturedResponse logout = new CapturedResponse();
            service.removeAdminToken(
                    request(context, new HashMap<>(), new Cookie[] {sent}, new HashMap<>()),
                    logout.response());
            Cookie expired = logout.cookies.get(0);
            assertEquals(context + "/", issued.getPath());
            assertEquals(issued.getPath(), expired.getPath());
            assertEquals("", expired.getValue());
            assertEquals(0L, expired.getExpireDate().getTime());
            assertTrue(expired.isHttpOnly());
        }
    }

    @Test
    public void shouldRemoveAdminTokenCookieAndRedirectToLoginWhenRefererMissing() {
        CapturedResponse capturedResponse = new CapturedResponse();
        Cookie cookie = new Cookie();
        cookie.setName("admin-token");
        cookie.setValue("token");

        testService(30)
                .removeAdminToken(
                        request("/", new HashMap<>(), new Cookie[] {cookie}, new HashMap<>()),
                        capturedResponse.response());

        assertEquals("", capturedResponse.cookies.get(0).getValue());
        assertEquals("/", capturedResponse.cookies.get(0).getPath());
        assertTrue(capturedResponse.cookies.get(0).isHttpOnly());
        assertEquals(TokenService.ADMIN_LOGIN_URI_PATH, capturedResponse.redirects.get(0));
    }

    @Test
    public void shouldRedirectToLoginWhenRefererIsNotCrossOriginEnabled() {
        installed = true;
        CapturedResponse capturedResponse = new CapturedResponse();
        Map<String, String> headers = new HashMap<>();
        headers.put("Referer", "https://example.com/admin/page");

        testService(30)
                .removeAdminToken(
                        request("/admin", headers, new Cookie[0], new HashMap<>()),
                        capturedResponse.response());

        assertEquals(TokenService.ADMIN_LOGIN_URI_PATH, capturedResponse.redirects.get(0));
    }

    @Test
    public void shouldRedirectToEncodedLoginUrlForCrossOriginReferer() {
        installed = true;
        CapturedResponse capturedResponse = new CapturedResponse();
        Map<String, String> headers = new HashMap<>();
        headers.put("Referer", "https://example.com/admin/page");
        headers.put("Origin", "https://example.com");
        Map<String, String[]> params = new HashMap<>();
        params.put("sp", new String[] {"true"});

        testService(30)
                .removeAdminToken(
                        request("/admin", headers, new Cookie[0], params),
                        capturedResponse.response());

        assertEquals(
                "https://example.com/admin/admin/login.html", capturedResponse.redirects.get(0));
    }

    private static class CapturedResponse {
        private final List<Cookie> cookies = new ArrayList<>();
        private final List<String> redirects = new ArrayList<>();

        HttpResponse response() {
            return (HttpResponse)
                    Proxy.newProxyInstance(
                            getClass().getClassLoader(),
                            new Class[] {HttpResponse.class},
                            (proxy, method, args) -> {
                                if ("addCookie".equals(method.getName())) {
                                    cookies.add((Cookie) args[0]);
                                    return null;
                                }
                                if ("redirect".equals(method.getName())) {
                                    redirects.add((String) args[0]);
                                    return null;
                                }
                                if ("getHeader".equals(method.getName())) {
                                    return new HashMap<String, String>();
                                }
                                if ("toString".equals(method.getName())) {
                                    return "HttpResponseProxy";
                                }
                                return null;
                            });
        }
    }
}
