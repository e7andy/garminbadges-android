package com.garminbadges.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import okhttp3.FormBody;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

public class GarminTokenManagerTest {

    private static final long NOW = System.currentTimeMillis() / 1000;
    private static final String VALID = jwt("old", NOW + 86400);
    private static final String EXPIRED = jwt("old", NOW - 60);
    private static final String RENEWED = jwt("new", NOW + 86400);

    private final FakeStore store = new FakeStore();
    private final List<FormBody> refreshes = new ArrayList<>();
    private int refreshStatus = 200;
    private String refreshBody =
        "{\"access_token\":\"" + RENEWED + "\",\"refresh_token\":\"refresh-2\"}";
    private Runnable duringRefresh = () -> {};
    /** The only access token the fake API accepts. */
    private String accepted = RENEWED;

    @Test
    public void validTokenIsUsedWithoutRefreshing() throws Exception {
        store.access = accepted = VALID;
        assertEquals("ok", api().get("/x", null));
        assertEquals(0, refreshes.size());
    }

    @Test
    public void expiredTokenIsRefreshedAndBothNewTokensSaved() throws Exception {
        store.access = EXPIRED;
        assertEquals("ok", api().get("/x", null));
        assertEquals(1, refreshes.size());
        FormBody form = refreshes.get(0);
        assertEquals("refresh_token", form.value(0));
        assertEquals("CLIENT_old", form.value(1));
        assertEquals("refresh-1", form.value(2));
        assertEquals(RENEWED, store.access);
        assertEquals("refresh-2", store.refresh);
    }

    @Test
    public void rejectedTokenIsRefreshedAndRequestRetried() throws Exception {
        store.access = VALID;
        assertEquals("ok", api().get("/x", null));
        assertEquals(1, refreshes.size());
    }

    @Test
    public void refreshTokenIsKeptWhenNotRotated() throws Exception {
        store.access = EXPIRED;
        refreshBody = "{\"access_token\":\"" + RENEWED + "\"}";
        api().get("/x", null);
        assertEquals("refresh-1", store.refresh);
    }

    @Test
    public void parallelRejectionsRefreshOnce() throws Exception {
        store.access = VALID;
        GarminApiClient api = api();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<String>> results = new ArrayList<>();
        for (int i = 0; i < 40; i++) results.add(pool.submit(() -> api.get("/x", null)));
        for (Future<String> f : results) assertEquals("ok", f.get());
        pool.shutdown();
        assertEquals(1, refreshes.size());
    }

    @Test
    public void rejectedRefreshTokenRequiresSignIn() {
        store.access = EXPIRED;
        refreshStatus = 400;
        assertFailsWith(GarminTokenManager.AUTH_EXPIRED);
    }

    @Test
    public void missingRefreshTokenRequiresSignIn() {
        store.access = EXPIRED;
        store.refresh = "";
        assertFailsWith(GarminTokenManager.AUTH_EXPIRED);
        assertEquals(0, refreshes.size());
    }

    @Test
    public void outageDoesNotRequireSignIn() {
        store.access = EXPIRED;
        refreshStatus = 503;
        assertFailsWith("Garmin token refresh failed: 503");
        assertEquals("refresh-1", store.refresh);
    }

    @Test
    public void renewedTokenRefusedTooRequiresSignInWithoutLooping() {
        store.access = VALID;
        accepted = "none";
        assertFailsWith(GarminTokenManager.AUTH_EXPIRED);
        assertEquals(1, refreshes.size());
    }

    @Test
    public void signOutDuringRefreshIsNotUndone() throws Exception {
        store.access = EXPIRED;
        duringRefresh = () -> store.access = store.refresh = "";
        api().get("/x", null);
        assertEquals("", store.access);
        assertEquals("", store.refresh);
    }

    @Test
    public void tokensRenewedByAnotherSyncAreReused() throws Exception {
        store.access = VALID;
        GarminApiClient api = api();
        store.save(RENEWED, "refresh-2");
        assertEquals("ok", api.get("/x", null));
        assertEquals(0, refreshes.size());
    }

    private void assertFailsWith(String message) {
        IOException e = assertThrows(IOException.class, () -> api().get("/x", null));
        assertEquals(message, e.getMessage());
    }

    private GarminApiClient api() {
        OkHttpClient http = new OkHttpClient.Builder().addInterceptor(chain -> {
            Request request = chain.request();
            if (request.url().host().equals("diauth.garmin.com")) {
                refreshes.add((FormBody) request.body());
                duringRefresh.run();
                return respond(request, refreshStatus, refreshBody);
            }
            boolean ok = ("Bearer " + accepted).equals(request.header("Authorization"));
            return respond(request, ok ? 200 : 401, ok ? "ok" : "");
        }).build();
        return new GarminApiClient(http, new GarminTokenManager(http, store));
    }

    private static Response respond(Request request, int code, String body) {
        return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(code).message("").body(ResponseBody.create(body, MediaType.get("text/plain")))
            .build();
    }

    private static String jwt(String id, long exp) {
        String payload = "{\"client_id\":\"CLIENT_" + id + "\",\"exp\":" + exp + "}";
        return "e30." + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + ".sig";
    }

    private static class FakeStore implements GarminTokenManager.Store {
        volatile String access = "";
        volatile String refresh = "refresh-1";
        @Override public String getAccessToken() { return access; }
        @Override public String getRefreshToken() { return refresh; }
        @Override public void save(String a, String r) { access = a; refresh = r; }
    }
}
