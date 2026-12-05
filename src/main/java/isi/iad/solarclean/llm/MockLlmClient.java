package isi.iad.solarclean.llm;

import isi.iad.solarclean.util.Json;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * "LLM simulé" : un raisonneur déterministe qui respecte <b>exactement le même contrat</b>
 * que le vrai client (messages + outils -> texte ou appels d'outils).
 * <p>
 * Il permet de faire tourner et d'évaluer l'architecture agentique <b>hors-ligne, sans clé
 * API et de façon reproductible</b> (indispensable pour comparer les stratégies sur
 * plusieurs graines). Sa politique reprend les règles des manuels d'exploitation :
 * <ul>
 *   <li>tour 1 : observer (météo, état de la ferme, tâches) ;</li>
 *   <li>tour 2 : consulter le manuel (RAG) puis agir : mise à l'abri avant un aléa,
 *       pré-recharge, priorisation de la zone la plus sale après l'aléa, réglage du seuil ;</li>
 *   <li>tour 3 : rédiger la justification.</li>
 * </ul>
 * Avec un vrai LLM ({@link OpenAiCompatibleClient}), c'est le modèle qui choisit les outils.
 */
public class MockLlmClient implements LlmClient {

    private int callId = 0;

    @Override
    public String name() {
        return "mock-reasoner (déterministe, hors-ligne)";
    }

    @Override
    public ChatResult chat(List<Map<String, Object>> messages, List<Map<String, Object>> tools) {
        String user = "";
        for (Map<String, Object> m : messages) if ("user".equals(m.get("role"))) user = Json.getString(m, "content", "");
        Map<String, Map<String, Object>> results = new HashMap<>();
        List<Map<String, Object>> actionResults = new ArrayList<>();
        int assistantTurns = 0;
        for (Map<String, Object> m : messages) {
            if ("assistant".equals(m.get("role"))) assistantTurns++;
            if ("tool".equals(m.get("role"))) {
                try {
                    Map<String, Object> r = Json.parseObject(Json.getString(m, "content", "{}"));
                    results.put(Json.getString(r, "tool", "?"), r);
                    if (r.containsKey("action")) actionResults.add(r);
                } catch (RuntimeException ignored) {
                    // résultat illisible : ignoré
                }
            }
        }
        boolean question = user.startsWith("[QUESTION]");
        boolean zoneMode = user.startsWith("[ZONE");
        java.util.Set<String> available = new java.util.HashSet<>();
        if (tools != null) for (Map<String, Object> t : tools) available.add(Json.getString(Json.getObj(t, "function"), "name", ""));
        if (assistantTurns == 0) {
            List<ToolCall> calls = new ArrayList<>();
            for (String n : new String[]{"get_weather_forecast", "get_farm_status", "get_pending_tasks", "get_zone_status", "get_council_state"}) {
                if (available.contains(n)) calls.add(call(n, Json.obj()));
            }
            if (question) {
                calls.add(call("search_maintenance_manual", Json.obj("query", user.substring(10))));
                String ql = user.toLowerCase(java.util.Locale.ROOT);
                if (available.contains("get_real_weather") && (ql.contains("réel") || ql.contains("reel") || ql.contains("web")
                        || ql.contains("internet") || ql.contains("aujourd") || ql.contains("vrai") || ql.contains("poussi"))) {
                    calls.add(call("get_real_weather", Json.obj()));
                }
            }
            return new ChatResult("Je commence par observer la situation.", calls);
        }
        if (zoneMode && !question) {
            if (assistantTurns == 1) {
                List<ToolCall> calls = decideZone(results);
                if (!calls.isEmpty()) return new ChatResult("Analyse de ma zone faite, je coopère avec les autres chefs.", calls);
            }
            return new ChatResult(summary(results, actionResults), null);
        }
        if (question) return new ChatResult(answerQuestion(user.substring(10).trim(), results), null);
        if (assistantTurns == 1) {
            List<ToolCall> calls = decide(results);
            if (!calls.isEmpty()) return new ChatResult("Analyse faite, j'applique les procédures.", calls);
        }
        return new ChatResult(summary(results, actionResults), null);
    }

    private ToolCall call(String name, Map<String, Object> args) {
        return new ToolCall("mock-" + (++callId), name, Json.stringify(args));
    }

    /* ----------------------------- politique ----------------------------- */

    @SuppressWarnings("unchecked")
    private List<ToolCall> decide(Map<String, Map<String, Object>> r) {
        List<ToolCall> calls = new ArrayList<>();
        Map<String, Object> farm = r.getOrDefault("get_farm_status", Json.obj());
        Map<String, Object> fc = r.getOrDefault("get_weather_forecast", Json.obj());
        Map<String, Object> tasks = r.getOrDefault("get_pending_tasks", Json.obj());
        int tick = Json.getInt(farm, "tick", 0);
        int groundedUntil = Json.getInt(farm, "fleet_grounded_until", -1);
        double threshold = Json.getDouble(farm, "cleaning_threshold", 0.35);
        String boosted = Json.getString(tasks, "boosted_zone", "");
        String env = Json.getString(farm, "environment", "");

        Map<String, Object> imminent = null, soon = null, recentEnd = null, recentNonHazard = null;
        for (Object o : Json.getList(fc, "events")) {
            Map<String, Object> e = (Map<String, Object>) o;
            int start = Json.getInt(e, "start", 0), end = Json.getInt(e, "end", 0);
            boolean hazard = Json.getBool(e, "flight_hazard", false);
            if (hazard && start - tick <= 6 && end > tick) imminent = e;
            else if (hazard && start - tick > 6 && start - tick <= 45) soon = e;
            if (hazard && end <= tick && tick - end <= 25) recentEnd = e;
            if (!hazard && start <= tick && tick - start <= 25) recentNonHazard = e;
        }

        if (imminent != null || soon != null || recentEnd != null || recentNonHazard != null) {
            calls.add(call("search_maintenance_manual", Json.obj("query",
                    env + " " + (imminent != null ? imminent.get("type") : soon != null ? soon.get("type")
                            : recentEnd != null ? recentEnd.get("type") : recentNonHazard.get("type")) + " procédure drones")));
        }

        // 1) Aléa imminent : mise à l'abri de la flotte (et gel des attributions)
        if (imminent != null && groundedUntil < Json.getInt(imminent, "end", 0)) {
            calls.add(call("ground_fleet", Json.obj("until_tick", (long) Json.getInt(imminent, "end", tick + 30),
                    "reason", imminent.get("type") + " prévu à t=" + imminent.get("start"))));
        }
        // 2) Aléa dans moins de 45 ticks : pré-recharge des drones disponibles les plus faibles
        if (soon != null && imminent == null) {
            int n = 0;
            for (Object o : Json.getList(farm, "drones")) {
                Map<String, Object> d = (Map<String, Object>) o;
                String st = Json.getString(d, "state", "");
                if (Json.getDouble(d, "battery_pct", 100) < 70 && ("IDLE".equals(st) || "HOLD".equals(st)) && n < 2) {
                    calls.add(call("send_drone_to_dock", Json.obj("drone", d.get("name"))));
                    n++;
                }
            }
        }
        // 3) Après l'aléa : reprise, seuil bas, priorité à la zone la plus touchée
        if (imminent == null && soon == null && (recentEnd != null || recentNonHazard != null)) {
            String worst = worstZone(farm);
            if (!worst.isEmpty() && !worst.equals(boosted)) calls.add(call("prioritize_zone", Json.obj("zone", worst)));
            if (threshold > 0.3) calls.add(call("set_cleaning_threshold", Json.obj("value", 0.3)));
        }
        // 4) Régime normal : seuil standard, recharge préventive des drones inactifs faibles
        if (imminent == null && soon == null && recentEnd == null && recentNonHazard == null) {
            if (Math.abs(threshold - 0.35) > 0.01) calls.add(call("set_cleaning_threshold", Json.obj("value", 0.35)));
            int n = 0;
            for (Object o : Json.getList(farm, "drones")) {
                Map<String, Object> d = (Map<String, Object>) o;
                if ("IDLE".equals(Json.getString(d, "state", "")) && Json.getDouble(d, "battery_pct", 100) < 35 && n < 1) {
                    calls.add(call("send_drone_to_dock", Json.obj("drone", d.get("name"))));
                    n++;
                }
            }
        }
        // si seule la recherche documentaire a été prévue, inutile de l'exécuter
        if (calls.size() == 1 && "search_maintenance_manual".equals(calls.get(0).name)) calls.clear();
        return calls;
    }

    /** Politique d'un chef de zone (architecture décentralisée). */
    @SuppressWarnings("unchecked")
    private List<ToolCall> decideZone(Map<String, Map<String, Object>> r) {
        List<ToolCall> calls = new ArrayList<>();
        Map<String, Object> zs = r.getOrDefault("get_zone_status", Json.obj());
        Map<String, Object> fc = r.getOrDefault("get_weather_forecast", Json.obj());
        Map<String, Object> council = r.getOrDefault("get_council_state", Json.obj());
        int tick = Json.getInt(zs, "tick", 0);
        int groundedUntil = Json.getInt(council, "fleet_grounded_until", -1);
        String priority = Json.getString(council, "priority_zone", "");
        String myZone = Json.getString(council, "my_zone", "");
        double threshold = Json.getDouble(zs, "my_threshold", 0.35);
        double avgDirt = Json.getDouble(zs, "avg_dirt", 0);
        Map<String, Object> imminent = null, soon = null, recent = null;
        for (Object o : Json.getList(fc, "events")) {
            Map<String, Object> e = (Map<String, Object>) o;
            int start = Json.getInt(e, "start", 0), end = Json.getInt(e, "end", 0);
            boolean hazard = Json.getBool(e, "flight_hazard", false);
            if (hazard && start - tick <= 6 && end > tick) imminent = e;
            else if (hazard && start - tick > 6 && start - tick <= 45) soon = e;
            if ((hazard ? end : start) <= tick && tick - (hazard ? end : start) <= 25) recent = e;
        }
        // vote déjà émis par moi pour cet aléa ?
        boolean voted = false;
        if (imminent != null) {
            Object v = Json.getObj(council, "votes").get(String.valueOf(Json.getInt(imminent, "end", -1)));
            if (v instanceof List) for (Object x : (List<Object>) v) if (x.toString().endsWith(myZone)) voted = true;
        }
        if (imminent != null && groundedUntil < Json.getInt(imminent, "end", 0) && !voted) {
            calls.add(call("search_maintenance_manual", Json.obj("query", imminent.get("type") + " procédure mise à l'abri")));
            calls.add(call("vote_ground_fleet", Json.obj("until_tick", (long) Json.getInt(imminent, "end", tick + 30),
                    "reason", imminent.get("type") + " prévu à t=" + imminent.get("start"))));
        } else if (soon != null && imminent == null) {
            for (Object o : Json.getList(zs, "drones_in_zone")) {
                Map<String, Object> d = (Map<String, Object>) o;
                String st = Json.getString(d, "state", "");
                if (Json.getDouble(d, "battery_pct", 100) < 70 && ("IDLE".equals(st) || "HOLD".equals(st))) {
                    calls.add(call("send_drone_to_dock", Json.obj("drone", d.get("name"))));
                    break;
                }
            }
        } else if (imminent == null && recent != null) {
            if (avgDirt >= 0.3 && priority.isEmpty()) {
                calls.add(call("propose_zone_priority", Json.obj("argument", String.format(java.util.Locale.FRANCE,
                        "Après l'aléa, la zone %s est encrassée à %.0f %% en moyenne et perd %.1f kW.", myZone, 100 * avgDirt,
                        Json.getDouble(zs, "need_kw", 0)))));
            }
            if (threshold > 0.3) calls.add(call("set_zone_threshold", Json.obj("value", 0.3)));
        } else if (imminent == null && Math.abs(threshold - 0.35) > 0.01) {
            calls.add(call("set_zone_threshold", Json.obj("value", 0.35)));
        }
        return calls;
    }

    @SuppressWarnings("unchecked")
    private String worstZone(Map<String, Object> farm) {
        String best = "";
        double bd = -1;
        for (Object o : Json.getList(farm, "zones")) {
            Map<String, Object> z = (Map<String, Object>) o;
            double d = Json.getDouble(z, "avg_dirt", 0);
            if (d > bd) { bd = d; best = Json.getString(z, "zone", ""); }
        }
        return best;
    }

    private String summary(Map<String, Map<String, Object>> r, List<Map<String, Object>> actions) {
        Map<String, Object> farm = r.getOrDefault("get_farm_status", Json.obj());
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.FRANCE, "Production actuelle %.1f kW, météo : %s. ",
                Json.getDouble(farm, "power_kw", 0), Json.getString(farm, "weather_now", "?")));
        if (actions.isEmpty()) {
            sb.append("Aucune intervention nécessaire : la flotte suit le fonctionnement nominal.");
        } else {
            sb.append("Décisions : ");
            for (Map<String, Object> a : actions) sb.append(Json.getString(a, "action", "")).append("; ");
            Map<String, Object> man = r.get("search_maintenance_manual");
            if (man != null && !Json.getList(man, "passages").isEmpty()) {
                @SuppressWarnings("unchecked")
                Map<String, Object> p = (Map<String, Object>) Json.getList(man, "passages").get(0);
                sb.append("(conformément au manuel : « ").append(Json.getString(p, "title", "")).append(" »)");
            }
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private String answerQuestion(String q, Map<String, Map<String, Object>> r) {
        Map<String, Object> farm = r.getOrDefault("get_farm_status", Json.obj());
        Map<String, Object> fc = r.getOrDefault("get_weather_forecast", Json.obj());
        Map<String, Object> tasks = r.getOrDefault("get_pending_tasks", Json.obj());
        String ql = q.toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder("[Réponse du superviseur — mode simulé] ");
        if (ql.contains("météo") || ql.contains("meteo") || ql.contains("tempête") || ql.contains("tempete")
                || ql.contains("neige") || ql.contains("brouillard")) {
            List<Object> ev = Json.getList(fc, "events");
            if (ev.isEmpty()) sb.append("Aucun événement météo annoncé dans l'horizon de prévision. ");
            for (Object o : ev) {
                Map<String, Object> e = (Map<String, Object>) o;
                sb.append(String.format("%s prévu de t=%s à t=%s (dans %s ticks). ", e.get("type"), e.get("start"),
                        e.get("end"), e.get("in_ticks")));
            }
        } else if (droneNum(ql) != null) {
            String want = "drone" + droneNum(ql);
            Map<String, Object> d = null;
            for (Object o : Json.getList(farm, "drones")) {
                if (want.equals(((Map<String, Object>) o).get("name"))) d = (Map<String, Object>) o;
            }
            if (d == null) return sb.append(want).append(" n'existe pas dans cette simulation.").toString();
            return sb.append(explainDrone(d)).toString();
        } else if (ql.contains("drone") || ql.contains("batterie") || ql.contains("flotte")) {
            for (Object o : Json.getList(farm, "drones")) {
                Map<String, Object> d = (Map<String, Object>) o;
                sb.append(String.format("%s : %s, batterie %s %%, eau %s, tâche %s. ", d.get("name"), d.get("state"),
                        d.get("battery_pct"), d.get("water"), d.get("task")));
            }
        } else {
            sb.append(String.format(Locale.FRANCE, "Production %.1f kW, rendement moyen %.0f %%, %d tâche(s) en attente, %d en cours. ",
                    Json.getDouble(farm, "power_kw", 0), 100 * Json.getDouble(farm, "avg_efficiency", 0),
                    Json.getInt(tasks, "pending", 0), Json.getInt(tasks, "assigned", 0)));
            sb.append("Zone la plus sale : ").append(worstZone(farm)).append(". ");
        }
        boolean aboutDrones = ql.contains("drone") || ql.contains("batterie") || ql.contains("flotte");
        Map<String, Object> zs = r.get("get_zone_status");
        if (zs != null) {
            sb.append(String.format(Locale.FRANCE, "Ma zone %s : salissure moyenne %.0f %%, besoin %.1f kW, %s tâche(s). ",
                    zs.get("zone"), 100 * Json.getDouble(zs, "avg_dirt", 0), Json.getDouble(zs, "need_kw", 0), zs.get("tasks_in_zone")));
        }
        Map<String, Object> web = r.get("get_real_weather");
        if (web != null) {
            if (web.containsKey("error")) {
                sb.append("Données réelles (Web) indisponibles : ").append(web.get("error")).append(". ");
            } else {
                Map<String, Object> w = Json.getObj(web, "weather"), air = Json.getObj(web, "air");
                sb.append(String.format(Locale.FRANCE, "Données réelles (Open-Meteo) à %s : %s °C, vent %s km/h, nuages %s %%, "
                                + "rayonnement %s W/m², poussière %s µg/m³ (%s). ", web.get("site"), w.get("temperature_2m"),
                        w.get("wind_speed_10m"), w.get("cloud_cover"), w.get("shortwave_radiation"), air.get("dust"),
                        Json.getString(web, "dust_level", "?")));
            }
        }
        Map<String, Object> man = r.get("search_maintenance_manual");
        if (man != null && !aboutDrones && !Json.getList(man, "passages").isEmpty()) {
            Map<String, Object> p = (Map<String, Object>) Json.getList(man, "passages").get(0);
            String txt = Json.getString(p, "text", "");
            sb.append("Selon le manuel (").append(Json.getString(p, "title", "")).append(") : ")
                    .append(txt.length() > 220 ? txt.substring(0, 220) + "…" : txt);
        }
        return sb.toString();
    }

    private static String droneNum(String ql) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("drone\\s*(\\d+)").matcher(ql);
        return m.find() ? m.group(1) : null;
    }

    private static String explainDrone(Map<String, Object> d) {
        String st = String.valueOf(d.get("state"));
        String task = d.get("task") == null ? "" : String.valueOf(d.get("task"));
        String what;
        switch (st) {
            case "IDLE": what = "est libre : il attend qu'on lui attribue une tâche (appel d'offres Contract Net)"; break;
            case "TO_TASK": what = "vole vers la rangée " + task + " qu'il a gagnée au Contract Net"; break;
            case "CLEANING": what = "nettoie actuellement la rangée " + task; break;
            case "NEED_DOCK": what = "a besoin de recharger et négocie une place à une station"; break;
            case "TO_DOCK": what = "rentre à la station pour recharger sa batterie et son eau"; break;
            case "DOCKED": what = "est posé à la station et se recharge"; break;
            case "HOLD": what = "est immobilisé sur ordre du superviseur (aléa météo)"; break;
            case "CRASHED": what = "est en panne (batterie épuisée)"; break;
            default: what = "est dans l'état " + st;
        }
        return String.format("%s %s. Batterie %s %%, eau %s.", d.get("name"), what, d.get("battery_pct"), d.get("water"));
    }
}
