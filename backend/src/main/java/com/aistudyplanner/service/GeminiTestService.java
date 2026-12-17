package com.aistudyplanner.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

@Service
public class GeminiTestService {

    private static final Logger log = LoggerFactory.getLogger(GeminiTestService.class);

    private static final long BASE_DELAY_MS = 1000L;

    private final RestClient restClient;
    private final String apiKey;
    private final List<String> configuredModels;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Autowired
    public GeminiTestService(
            @Value("${gemini.api.key:}") String apiKey,
            @Value("${gemini.api.models:gemini-3.1-flash-lite,gemini-flash-lite-latest,gemini-3.5-flash-lite,gemini-3-flash-preview}") String modelsConfig) {
        this(
            apiKey,
            modelsConfig,
            RestClient.builder()
                .requestFactory(createDefaultRequestFactory())
                .build()
        );
    }

    public GeminiTestService(String apiKey, String modelsConfig, RestClient restClient) {
        this.apiKey = apiKey;
        this.restClient = restClient;
        this.configuredModels = Arrays.stream(modelsConfig.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    private static SimpleClientHttpRequestFactory createDefaultRequestFactory() {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(8));
        requestFactory.setReadTimeout(Duration.ofSeconds(25));
        return requestFactory;
    }

    public List<String> getConfiguredModels() {
        return Collections.unmodifiableList(configuredModels);
    }

    public String askGemini(String prompt) {
        return executeGeminiCall(null, prompt, false);
    }

    public String askGemini(String systemInstruction, String prompt) {
        return executeGeminiCall(systemInstruction, prompt, false);
    }

    public String askGeminiJson(String prompt) {
        return executeGeminiCall(null, prompt, true);
    }

    public String askGeminiJson(String systemInstruction, String prompt) {
        return executeGeminiCall(systemInstruction, prompt, true);
    }

    private String executeGeminiCall(String systemInstruction, String prompt, boolean jsonMode) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("Gemini API key is not configured.");
        }

        Map<String, Object> requestBody = new java.util.HashMap<>();
        requestBody.put("contents", List.of(
            Map.of("parts", List.of(Map.of("text", prompt)))
        ));

        if (systemInstruction != null && !systemInstruction.isBlank()) {
            requestBody.put("system_instruction", Map.of(
                "parts", List.of(Map.of("text", systemInstruction.trim()))
            ));
        }

        if (jsonMode) {
            requestBody.put("generationConfig", Map.of(
                "responseMimeType", "application/json",
                "temperature", 0.3
            ));
        }

        // Build model queue: at most 5 unique models from configured models list
        List<String> queue = new ArrayList<>();
        for (String m : configuredModels) {
            if (queue.size() >= 5) break;
            if (!queue.contains(m)) queue.add(m);
        }

        Exception lastException = null;

        for (int modelIdx = 0; modelIdx < queue.size(); modelIdx++) {
            String currentModel = queue.get(modelIdx);
            boolean hasNextModel = modelIdx < queue.size() - 1;
            log.info("Attempting Gemini request with model: {} (jsonMode: {})", currentModel, jsonMode);

            for (int attempt = 1; attempt <= 2; attempt++) {
                try {
                    String rawBody = restClient.post()
                        .uri("https://generativelanguage.googleapis.com/v1beta/models/"
                                + currentModel + ":generateContent")
                        .header("x-goog-api-key", apiKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .body(requestBody)
                        .retrieve()
                        .body(String.class);

                    if (rawBody == null || rawBody.isBlank()) {
                        throw new IllegalStateException("Gemini returned an empty response body.");
                    }

                    JsonNode response = objectMapper.readTree(rawBody);
                    JsonNode parts = response.at("/candidates/0/content/parts");
                    StringBuilder sb = new StringBuilder();
                    if (parts.isArray()) {
                        for (JsonNode part : parts) {
                            if (part.has("text") && !part.get("text").isNull()) {
                                sb.append(part.get("text").asText());
                            }
                        }
                    }

                    String text = sb.toString().trim();
                    if (text.isEmpty()) {
                        throw new IllegalStateException("Gemini returned response without text parts.");
                    }

                    log.info("Gemini generation completed successfully with model: {}", currentModel);
                    return text;

                } catch (HttpClientErrorException.TooManyRequests e) {
                    lastException = e;
                    log.warn("Gemini model {} rate-limited (HTTP 429, attempt {}/2).", currentModel, attempt);
                    if (hasNextModel) {
                        break;
                    }
                    if (attempt < 2) {
                        applyBackoff(attempt);
                    }
                } catch (HttpClientErrorException e) {
                    lastException = e;
                    log.warn("Gemini model {} returned client status {} — switching to next model.", currentModel, e.getStatusCode());
                    break;
                } catch (HttpServerErrorException e) {
                    lastException = e;
                    log.warn("Gemini model {} returned server error {} (attempt {}/2).", currentModel, e.getStatusCode(), attempt);
                    if (e.getStatusCode().value() == 503 && hasNextModel) {
                        log.info("Model {} unavailable (503); failing over immediately to next fallback model.", currentModel);
                        break;
                    }
                    if (attempt < 2) {
                        applyBackoff(attempt);
                    }
                } catch (ResourceAccessException e) {
                    lastException = e;
                    log.warn("Gemini network timeout / access error with model {} (attempt {}/2).", currentModel, attempt);
                    if (hasNextModel) {
                        log.info("Model {} timed out; failing over immediately to next fallback model.", currentModel);
                        break;
                    }
                    if (attempt < 2) {
                        applyBackoff(attempt);
                    }
                } catch (RestClientException | com.fasterxml.jackson.core.JsonProcessingException | IllegalStateException e) {
                    lastException = e;
                    log.warn("Gemini response extraction/parsing issue with model {} (attempt {}/2): {}", currentModel, attempt, e.getMessage());
                    if (hasNextModel) {
                        break;
                    }
                    if (attempt < 2) {
                        applyBackoff(attempt);
                    }
                }
            }
        }

        String errorSummary = (lastException != null) ? lastException.getClass().getSimpleName() + ": " + lastException.getMessage() : "Unknown";
        log.error("All Gemini model attempts exhausted without success. Last error: {}", errorSummary);
        throw new IllegalStateException("All Gemini models failed. Last error: " + errorSummary);
    }

    private void applyBackoff(int attempt) {
        try {
            long delay = BASE_DELAY_MS * (long) Math.pow(2, attempt - 1);
            Thread.sleep(delay);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted during retry backoff.", ie);
        }
    }
}
