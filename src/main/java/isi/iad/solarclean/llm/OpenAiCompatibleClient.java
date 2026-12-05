package isi.iad.solarclean.llm;

import isi.iad.solarclean.util.Json;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Client HTTP pour toute API compatible "OpenAI Chat Completions" avec appels d'outils :
 * OpenAI, Groq, Mistral, OpenRouter, Together, ou un modèle local via Ollama
 * ({@code http://localhost:11434/v1}) ou LM Studio ({@code http://localhost:1234/v1}).
 * <p>
 * Utilise uniquement {@code java.net.http} (aucune dépendance externe).
 */
public class OpenAiCompatibleClient implements LlmClient {

    private final String baseUrl;
    private final String model;
    private final String apiKey;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

    private final int timeoutSec;

    public OpenAiCompatibleClient(String baseUrl, String model, String apiKey) {
        this(baseUrl, model, apiKey, 90);
    }

    public OpenAiCompatibleClient(String baseUrl, String model, String apiKey, int timeoutSec) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.model = model;
        this.apiKey = apiKey;
        this.timeoutSec = timeoutSec;
    }

    /** Fabrique le client adapté à la configuration (délai plus long pour un modèle local sur CPU). */
    public static OpenAiCompatibleClient fromConfig(isi.iad.solarclean.SimConfig cfg) {
        return new OpenAiCompatibleClient(cfg.llmBaseUrl, cfg.llmModel, cfg.llmApiKey, cfg.llmTimeoutSec());
    }

    @Override
    public String name() {
        return model + " @ " + baseUrl;
    }

    /** Délai d'attente : celui suggéré par le fournisseur (« try again in 420ms / 1.5s »), sinon exponentiel. */
    static long retryDelayMs(String body, int attempt) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("try again in ([0-9.]+)(ms|s)").matcher(body == null ? "" : body);
        long hint = 0;
        if (m.find()) {
            double v = Double.parseDouble(m.group(1));
            hint = Math.round("ms".equals(m.group(2)) ? v : v * 1000);
        }
        long backoff = 1500L << attempt;
        return Math.min(4000, Math.max(hint + 300, backoff));
    }

    @Override
    public ChatResult chat(List<Map<String, Object>> messages, List<Map<String, Object>> tools) throws Exception {
        Map<String, Object> body = Json.obj("model", model, "messages", messages, "temperature", 0.2);
        if (tools != null && !tools.isEmpty()) {
            body.put("tools", tools);
            body.put("tool_choice", "auto");
        }
        HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(baseUrl + "/chat/completions"))
                .timeout(Duration.ofSeconds(timeoutSec))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(body)));
        if (apiKey != null && !apiKey.isEmpty()) rb.header("Authorization", "Bearer " + apiKey);
        HttpRequest request = rb.build();
        HttpResponse<String> resp = null;
        // limites de débit (HTTP 429) et pannes passagères (5xx) : on attend puis on réessaie
        for (int attempt = 0; attempt < 3; attempt++) {
            resp = http.send(request, HttpResponse.BodyHandlers.ofString());
            int code = resp.statusCode();
            if (code != 429 && code / 100 != 5) break;
            long wait = retryDelayMs(resp.body(), attempt);
            System.err.println("LLM HTTP " + code + " : nouvel essai dans " + wait + " ms");
            Thread.sleep(wait);
        }
        if (resp.statusCode() / 100 != 2) {
            throw new IllegalStateException("LLM HTTP " + resp.statusCode() + " : " + resp.body());
        }
        Map<String, Object> json = Json.parseObject(resp.body());
        List<Object> choices = Json.getList(json, "choices");
        if (choices.isEmpty()) throw new IllegalStateException("Réponse LLM vide");
        @SuppressWarnings("unchecked")
        Map<String, Object> msg = Json.getObj((Map<String, Object>) choices.get(0), "message");
        List<ToolCall> calls = new ArrayList<>();
        for (Object o : Json.getList(msg, "tool_calls")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> tc = (Map<String, Object>) o;
            Map<String, Object> fn = Json.getObj(tc, "function");
            calls.add(new ToolCall(Json.getString(tc, "id", "call"), Json.getString(fn, "name", ""),
                    Json.getString(fn, "arguments", "{}")));
        }
        return new ChatResult(Json.getString(msg, "content", ""), calls);
    }
}
