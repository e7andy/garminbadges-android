package com.garminbadges.app;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import okhttp3.Credentials;
import okhttp3.FormBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Supplies the Garmin access token for one sync and renews it with the saved refresh token,
 * so the user only has to sign in again once Garmin rejects the refresh token itself.
 * Mirrors the refresh done by the garminconnect Python library.
 */
public class GarminTokenManager {

    /** Where the tokens live between syncs. */
    public interface Store {
        String getAccessToken();
        String getRefreshToken();
        /** Must be durable on return: Garmin may invalidate the old refresh token. */
        void save(String accessToken, String refreshToken);
    }

    static final String AUTH_EXPIRED = "GARMIN_AUTH_EXPIRED";
    private static final long EXPIRY_MARGIN_SECONDS = 15 * 60;

    // Static: an activity recreated mid-sync can start a second sync on the same stored tokens.
    private static final Object REFRESH_LOCK = new Object();

    private final OkHttpClient httpClient;
    private final Store store;

    private volatile String accessToken;
    private boolean earlyRefreshTried;
    private boolean refreshedAfterRejection;

    public GarminTokenManager(OkHttpClient httpClient, Store store) {
        this.httpClient = httpClient;
        this.store = store;
        this.accessToken = store.getAccessToken();
    }

    /** Returns the access token, first renewing it if it has expired or is about to. */
    public String getAccessToken() {
        if (!expiresSoon(accessToken)) return accessToken;
        synchronized (REFRESH_LOCK) {
            if (expiresSoon(accessToken) && !earlyRefreshTried) {
                earlyRefreshTried = true;
                try {
                    refresh(accessToken);
                } catch (IOException ignored) {
                    // The current token may still work; if not, the API's 401 triggers another try.
                }
            }
            return accessToken;
        }
    }

    /**
     * Returns a new token to retry with after Garmin refused {@code rejectedToken}.
     * Throws GARMIN_AUTH_EXPIRED if a new sign-in is needed, or another IOException if the
     * refresh failed for a temporary reason and the saved tokens should be kept.
     */
    public String refreshAfterRejection(String rejectedToken) throws IOException {
        synchronized (REFRESH_LOCK) {
            // Another request already renewed the token while this one was in flight.
            if (!accessToken.equals(rejectedToken)) return accessToken;
            // A freshly renewed token was refused as well, so renewing again won't help.
            if (refreshedAfterRejection) throw new IOException(AUTH_EXPIRED);
            refresh(rejectedToken);
            refreshedAfterRejection = true;
            return accessToken;
        }
    }

    private void refresh(String oldToken) throws IOException {
        String storedToken = store.getAccessToken();
        if (!storedToken.isEmpty() && !storedToken.equals(oldToken)) {
            accessToken = storedToken; // renewed by another sync
            return;
        }

        String refreshToken = store.getRefreshToken();
        if (refreshToken.isEmpty()) throw new IOException(AUTH_EXPIRED);

        // The refresh token is bound to the client ID it was issued to.
        String issuedTo = jwtPayload(oldToken).optString("client_id", "");
        String[] clientIds = issuedTo.isEmpty()
            ? GarminAuthClient.CLIENT_IDS : new String[] { issuedTo };

        for (String clientId : clientIds) {
            Request request = new Request.Builder()
                .url(GarminAuthClient.DI_TOKEN_URL)
                .header("Authorization", Credentials.basic(clientId, ""))
                .header("Accept", "application/json")
                .header("Cache-Control", "no-cache")
                .post(new FormBody.Builder()
                    .add("grant_type", "refresh_token")
                    .add("client_id", clientId)
                    .add("refresh_token", refreshToken)
                    .build())
                .build();

            try (Response response = httpClient.newCall(request).execute()) {
                int code = response.code();
                if (code == 400 || code == 401 || code == 403) continue;
                if (!response.isSuccessful()) {
                    throw new IOException("Garmin token refresh failed: " + code);
                }

                String newAccess;
                String newRefresh;
                try {
                    JSONObject json = new JSONObject(response.body().string());
                    newAccess = json.getString("access_token");
                    newRefresh = json.optString("refresh_token", "");
                } catch (JSONException e) {
                    throw new IOException("Garmin token refresh returned an invalid response");
                }
                if (newRefresh.isEmpty()) newRefresh = refreshToken;

                // Don't bring the session back if the user signed out in the meantime.
                if (refreshToken.equals(store.getRefreshToken())) {
                    store.save(newAccess, newRefresh);
                }
                accessToken = newAccess;
                return;
            }
        }
        throw new IOException(AUTH_EXPIRED);
    }

    private static boolean expiresSoon(String token) {
        long exp = jwtPayload(token).optLong("exp", 0);
        return exp > 0 && System.currentTimeMillis() / 1000 > exp - EXPIRY_MARGIN_SECONDS;
    }

    /** Decodes a JWT's claims without verifying it; empty if the token isn't a readable JWT. */
    private static JSONObject jwtPayload(String token) {
        try {
            String payload = token.split("\\.")[1];
            return new JSONObject(
                new String(Base64.getUrlDecoder().decode(payload), StandardCharsets.UTF_8));
        } catch (Exception e) {
            return new JSONObject();
        }
    }
}
