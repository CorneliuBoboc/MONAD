package com.monad.morphix;

import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

final class AiProviderClient {
    private static final String DEFAULT_CLAUDE_MODEL = "claude-sonnet-5";
    private static final String DEFAULT_GEMINI_MODEL = "gemini-3.5-flash-lite";
    private static final String GEMINI_FALLBACK_MODEL = "gemini-2.5-flash";
    private static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 20_000;
    private static final int READ_TIMEOUT_MS = 120_000;

    private AiProviderClient() {}

    static String complete(
            String provider, String model, String apiKey, String system, String prompt,
            int maxTokens, float temperature, boolean jsonResponse) throws IOException {
        if (apiKey == null || apiKey.trim().isEmpty()) {
            throw new IOException("Enter an API key to use AI features.");
        }
        String selectedModel = model == null || model.trim().isEmpty()
                ? (provider.equals("claude") ? DEFAULT_CLAUDE_MODEL : DEFAULT_GEMINI_MODEL)
                : model.trim();
        if (!selectedModel.matches("[A-Za-z0-9._-]{1,128}")) {
            throw new IOException("The model name contains unsupported characters.");
        }
        try {
            if (provider.equals("claude")) {
                return callClaude(apiKey.trim(), selectedModel, system, prompt, maxTokens, temperature);
            }
            if (provider.equals("gemini")) {
                try {
                    return callGemini(apiKey.trim(), selectedModel, system, prompt, maxTokens,
                            temperature, jsonResponse);
                } catch (ProviderHttpException error) {
                    if (error.statusCode != 503 || !selectedModel.equals(DEFAULT_GEMINI_MODEL)) {
                        throw error;
                    }
                    return callGemini(apiKey.trim(), GEMINI_FALLBACK_MODEL, system, prompt,
                            maxTokens, temperature, jsonResponse);
                }
            }
            throw new IOException("Choose Claude or Gemini as the AI provider.");
        } catch (JSONException error) {
            throw new IOException("Could not prepare the AI request.", error);
        }
    }

    private static String callClaude(
            String apiKey, String model, String system, String prompt, int maxTokens,
            float temperature) throws IOException, JSONException {
        JSONObject message = new JSONObject().put("role", "user").put("content", prompt);
        JSONObject request = new JSONObject()
                .put("model", model)
                .put("max_tokens", maxTokens)
                .put("temperature", temperature)
                .put("system", system)
                .put("messages", new JSONArray().put(message));
        JSONObject response = post(
                new URL("https://api.anthropic.com/v1/messages"),
                request.toString(),
                new String[][]{
                        {"x-api-key", apiKey},
                        {"anthropic-version", "2023-06-01"}
                });
        JSONArray content = response.optJSONArray("content");
        if (content == null) throw new IOException("Claude returned no response content.");
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < content.length(); i++) {
            JSONObject item = content.optJSONObject(i);
            if (item != null && item.optString("type").equals("text")) {
                text.append(item.optString("text"));
            }
        }
        if (text.length() == 0) throw new IOException("Claude returned an empty response.");
        return text.toString();
    }

    private static String callGemini(
            String apiKey, String model, String system, String prompt, int maxTokens,
            float temperature, boolean jsonResponse) throws IOException, JSONException {
        JSONArray userParts = new JSONArray().put(new JSONObject().put("text", prompt));
        JSONObject userContent = new JSONObject().put("role", "user").put("parts", userParts);
        JSONObject systemInstruction = new JSONObject()
                .put("parts", new JSONArray().put(new JSONObject().put("text", system)));
        JSONObject generationConfig = new JSONObject()
                .put("maxOutputTokens", maxTokens)
                .put("temperature", temperature);
        if (jsonResponse) generationConfig.put("responseMimeType", "application/json");
        JSONObject request = new JSONObject()
                .put("contents", new JSONArray().put(userContent))
                .put("systemInstruction", systemInstruction)
                .put("generationConfig", generationConfig);

        URL url = new URL("https://generativelanguage.googleapis.com/v1beta/models/"
                + model + ":generateContent?key=" + Uri.encode(apiKey));
        JSONObject response = post(url, request.toString(), new String[0][0]);
        JSONArray candidates = response.optJSONArray("candidates");
        if (candidates == null || candidates.length() == 0) {
            throw new IOException("Gemini returned no candidates; the request may have been blocked.");
        }
        JSONObject candidate = candidates.optJSONObject(0);
        JSONObject content = candidate == null ? null : candidate.optJSONObject("content");
        JSONArray parts = content == null ? null : content.optJSONArray("parts");
        if (parts == null) throw new IOException("Gemini returned no response content.");
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < parts.length(); i++) {
            JSONObject item = parts.optJSONObject(i);
            if (item != null) text.append(item.optString("text"));
        }
        if (text.length() == 0) throw new IOException("Gemini returned an empty response.");
        return text.toString();
    }

    private static JSONObject post(URL url, String requestBody, String[][] headers)
            throws IOException, JSONException {
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(READ_TIMEOUT_MS);
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        connection.setRequestProperty("Accept", "application/json");
        for (String[] header : headers) connection.setRequestProperty(header[0], header[1]);
        try {
            byte[] body = requestBody.getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(body.length);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(body);
            }
            int status = connection.getResponseCode();
            InputStream responseStream = status >= 200 && status < 300
                    ? connection.getInputStream() : connection.getErrorStream();
            String responseText = responseStream == null ? "" : readResponse(responseStream);
            if (status < 200 || status >= 300) {
                String detail = responseText.length() > 400
                        ? responseText.substring(0, 400) : responseText;
                throw new ProviderHttpException(status, "AI provider returned HTTP " + status
                        + (detail.isEmpty() ? "." : ": " + detail));
            }
            return new JSONObject(responseText);
        } finally {
            connection.disconnect();
        }
    }

    private static String readResponse(InputStream input) throws IOException {
        try (InputStream response = input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = response.read(buffer)) != -1) {
                if (output.size() + count > MAX_RESPONSE_BYTES) {
                    throw new IOException("AI response exceeded the 4 MB limit.");
                }
                output.write(buffer, 0, count);
            }
            return output.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static final class ProviderHttpException extends IOException {
        final int statusCode;

        ProviderHttpException(int statusCode, String message) {
            super(message);
            this.statusCode = statusCode;
        }
    }
}
