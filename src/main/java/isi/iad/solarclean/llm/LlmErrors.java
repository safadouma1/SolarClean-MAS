package isi.iad.solarclean.llm;

/** Traduit une erreur d'appel LLM en cause lisible (affichée dans le chat et le journal). */
public final class LlmErrors {
    private LlmErrors() {}

    public static String explain(String e) {
        if (e == null) return "erreur inconnue";
        String l = e.toLowerCase(java.util.Locale.ROOT);
        if (l.contains("401") || l.contains("invalid api key") || l.contains("invalid_api_key"))
            return "clé API refusée (401) : vérifiez $env:LLM_API_KEY ou créez une nouvelle clé";
        if (l.contains("429") || l.contains("rate limit")) return "quota dépassé (429) : attendez une minute ou prenez openai/gpt-oss-20b";
        if (l.contains("404") || l.contains("model_not_found") || l.contains("does not exist"))
            return "modèle introuvable (404) : vérifiez $env:LLM_MODEL";
        if (l.contains("timed out") || l.contains("timeout")) return "délai dépassé : modèle trop lent ou réseau coupé";
        if (l.contains("connect") || l.contains("refused") || l.contains("unknownhost") || l.contains("unresolved"))
            return "serveur injoignable : vérifiez Internet, ou qu'Ollama est lancé";
        return e.length() > 80 ? e.substring(0, 80) + "…" : e;
    }
}
