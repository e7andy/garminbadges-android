package com.garminbadges.app;

import java.io.IOException;
import java.util.Map;

import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

public class GarminApiClient {

    private static final String BASE_URL = "https://connectapi.garmin.com";

    private final OkHttpClient httpClient;
    private final GarminTokenManager tokens;

    public GarminApiClient(OkHttpClient httpClient, GarminTokenManager tokens) {
        this.httpClient = httpClient;
        this.tokens = tokens;
    }

    public String get(String path, Map<String, String> params) throws IOException {
        HttpUrl.Builder urlBuilder = HttpUrl.parse(BASE_URL + path).newBuilder();
        if (params != null) {
            for (Map.Entry<String, String> entry : params.entrySet()) {
                urlBuilder.addQueryParameter(entry.getKey(), entry.getValue());
            }
        }

        HttpUrl url = urlBuilder.build();

        String token = tokens.getAccessToken();
        Response first = execute(url, token);
        if (isRejected(first)) {
            first.close();
            first = execute(url, tokens.refreshAfterRejection(token));
        }

        try (Response response = first) {
            if (isRejected(response)) throw new IOException(GarminTokenManager.AUTH_EXPIRED);
            if (!response.isSuccessful()) {
                throw new IOException("Garmin API error: " + response.code() + " on " + path);
            }
            return response.body().string();
        }
    }

    private Response execute(HttpUrl url, String accessToken) throws IOException {
        return httpClient.newCall(new Request.Builder()
            .url(url)
            .header("Authorization", "Bearer " + accessToken)
            .header("Accept", "application/json")
            .build()).execute();
    }

    private static boolean isRejected(Response response) {
        return response.code() == 401 || response.code() == 403;
    }
}
