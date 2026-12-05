package isi.iad.solarclean.llm;

import isi.iad.solarclean.SimConfig;
import isi.iad.solarclean.util.Json;

import java.util.ArrayList;
import java.util.List;

/**
 * Test de connexion à un VRAI LLM, sans lancer la simulation :
 * <pre>
 *   LLM_BASE_URL=... LLM_MODEL=... LLM_API_KEY=... ./test_llm.sh
 * </pre>
 * Le test fournit au modèle un état de ferme fictif, ses outils et une situation (tempête imminente),
 * puis affiche les appels d'outils choisis par le modèle et sa réponse finale. Il vérifie donc à la fois
 * la connexion, le « function calling » et la capacité de raisonnement du modèle choisi.
 */
public final class LlmSmokeTest {

    private LlmSmokeTest() { }

    public static void run(SimConfig cfg) {
        boolean local = cfg.llmBaseUrl.contains("localhost") || cfg.llmBaseUrl.contains("127.0.0.1");
        LlmClient llm;
        if (cfg.supervisor == SimConfig.SupervisorMode.MOCK) {
            llm = new MockLlmClient();
        } else if (!local && cfg.llmApiKey.isEmpty()) {
            System.out.println("Aucune clé : définissez LLM_API_KEY (ou utilisez Ollama en local). Voir README, section « Vrai LLM ».");
            return;
        } else {
            llm = OpenAiCompatibleClient.fromConfig(cfg);
            if (cfg.llmCompact()) System.out.println("(modèle local : mode compact, délai " + cfg.llmTimeoutSec() + " s — la 1re réponse peut être lente)");
        }
        System.out.println("=== Test du LLM : " + llm.name() + " ===");
        KnowledgeBase kb = new KnowledgeBase();
        List<Tool> tools = new ArrayList<>();
        tools.add(new Tool("get_farm_status", "État courant de la ferme solaire.", Tool.schema(), false, a -> Json.obj(
                "tick", 170L, "environment", cfg.env.name(), "weather_now", "CLEAR", "power_kw", 118.0,
                "zones", List.of(Json.obj("zone", "NO", "avg_dirt", 0.42), Json.obj("zone", "NE", "avg_dirt", 0.18),
                        Json.obj("zone", "SO", "avg_dirt", 0.25), Json.obj("zone", "SE", "avg_dirt", 0.31)),
                "drones", List.of(Json.obj("name", "drone1", "state", "TO_TASK", "battery_pct", 64L),
                        Json.obj("name", "drone2", "state", "IDLE", "battery_pct", 38L)),
                "fleet_grounded_until", -1L)));
        tools.add(new Tool("get_weather_forecast", "Prévisions météo.", Tool.schema(), false, a -> Json.obj(
                "tick", 170L, "events", List.of(Json.obj("type", cfg.env.eventType, "start", 176L, "end", 216L,
                        "in_ticks", 6L, "flight_hazard", true)))));
        tools.add(new Tool("search_maintenance_manual", "Recherche (RAG) dans les manuels.",
                Tool.schema("query", "string", "mots-clés"), false, a -> {
            List<Object> out = new ArrayList<>();
            for (KnowledgeBase.Passage p : kb.search(Json.getString(a, "query", ""), 2)) {
                out.add(Json.obj("title", p.title, "text", p.text));
            }
            return Json.obj("passages", out);
        }));
        tools.add(new Tool("get_real_weather", "Recherche Web : météo et poussière réelles d'un site comparable.",
                Tool.schema(), false, a -> WebWeather.current(cfg.env)));
        tools.add(new Tool("ground_fleet", "Mettre la flotte à l'abri jusqu'au tick indiqué.",
                Tool.schema("until_tick", "integer", "fin", "reason", "string", "raison"), true,
                a -> Json.obj("ok", true, "action", "(test) flotte à l'abri jusqu'à t=" + a.get("until_tick"))));
        tools.add(new Tool("send_drone_to_dock", "Envoyer un drone en recharge.",
                Tool.schema("drone", "string", "nom"), true, a -> Json.obj("ok", true, "action", "(test) " + a.get("drone") + " en station")));
        AgenticLoop loop = new AgenticLoop(llm, tools, cfg.llmCompact() ? 4 : 6, 6).compact(cfg.llmCompact());
        long t0 = System.currentTimeMillis();
        AgenticLoop.Result r = loop.run("Tu es le superviseur d'une flotte de drones nettoyeurs de panneaux solaires ("
                        + cfg.env.label + "). Tu agis uniquement via les outils. Réponds en français.",
                "[SUPERVISION] Tick 170. Analyse la situation et applique si besoin les procédures.");
        for (String s : r.trace) System.out.println("  outil -> " + s);
        System.out.println("\nRéponse du modèle : " + r.answer);
        System.out.println("(" + r.actions + " action(s), " + (System.currentTimeMillis() - t0) + " ms)"
                + (r.error != null ? "\nERREUR : " + r.error : "\nTest réussi."));
        System.exit(0);
    }
}
