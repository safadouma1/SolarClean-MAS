package isi.iad.solarclean.agents;

import isi.iad.solarclean.SimConfig;
import isi.iad.solarclean.llm.AgenticLoop;
import isi.iad.solarclean.llm.KnowledgeBase;
import isi.iad.solarclean.llm.LlmClient;
import isi.iad.solarclean.llm.MockLlmClient;
import isi.iad.solarclean.llm.OpenAiCompatibleClient;
import isi.iad.solarclean.llm.Tool;
import isi.iad.solarclean.model.EnvironmentProfile;
import isi.iad.solarclean.model.FarmMap;
import isi.iad.solarclean.util.EventLog;
import isi.iad.solarclean.util.Json;
import isi.iad.solarclean.util.Metrics;
import isi.iad.solarclean.util.Msg;
import jade.core.AID;
import jade.core.Agent;
import jade.core.behaviours.CyclicBehaviour;
import jade.core.behaviours.OneShotBehaviour;
import jade.core.behaviours.ThreadedBehaviourFactory;
import jade.lang.acl.ACLMessage;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>Agent Superviseur agentique</b> (LLM + outils + RAG) intégré au SMA JADE :
 * architecture <b>hybride</b> où un agent "Agentic AI" cohabite avec des agents
 * classiques (réactifs / cognitifs) et n'agit sur le système QUE par des messages
 * FIPA-ACL, via des <b>outils</b>.
 * <ul>
 *   <li><b>Perception</b> : instantanés du monde, prévisions météo, état des tâches.</li>
 *   <li><b>Raisonnement</b> : boucle ReAct ({@link AgenticLoop}) avec un LLM réel
 *       (API compatible OpenAI / Ollama) ou simulé ({@link MockLlmClient}).</li>
 *   <li><b>Connaissances</b> : manuels d'exploitation interrogés par RAG ({@link KnowledgeBase}).</li>
 *   <li><b>Action</b> : outils -> REQUEST ACL vers drones, coordinateur et capteurs.</li>
 *   <li><b>Interaction humaine</b> : répond aux questions de l'opérateur (moniteur).</li>
 * </ul>
 * Le raisonnement (appels HTTP potentiellement lents) s'exécute dans un thread dédié
 * grâce au {@link ThreadedBehaviourFactory} de JADE : les autres comportements de
 * l'agent restent réactifs.
 */
public class SupervisorAgent extends Agent {

    private SimConfig cfg;
    private FarmMap map;
    private LlmClient llm;
    private final LlmClient fallbackLlm = new MockLlmClient();

    private static String shortError(String e) {
        return isi.iad.solarclean.llm.LlmErrors.explain(e);
    }
    private KnowledgeBase kb;
    private final ThreadedBehaviourFactory tbf = new ThreadedBehaviourFactory();

    // croyances (mises à jour par le thread de l'agent, lues par le thread de raisonnement)
    private volatile Map<String, Object> snapshot = new LinkedHashMap<>();
    private volatile Map<String, Object> forecast = new LinkedHashMap<>();
    private volatile Map<String, Object> tasksStatus = new LinkedHashMap<>();
    private volatile int groundedUntil = -1;
    private volatile double threshold;
    private volatile String boostedZone = "";   // mémoire de la dernière priorité de zone décidée
    private volatile int boostedUntil = -1;
    private volatile boolean busy = false;
    private int tick = 0;
    private boolean syncMode;
    private int period;
    private String lastWeather = "CLEAR";
    private final Map<Integer, Map<String, Object>> knownEvents = new java.util.TreeMap<>();
    private volatile AID envAid;
    /** annuaire mis en cache (rafraîchi dans le thread de l'agent : le thread de raisonnement n'interroge jamais le DF) */
    private volatile Map<String, List<AID>> directory = new LinkedHashMap<>();

    @Override
    protected void setup() {
        cfg = (SimConfig) getArguments()[0];
        map = new FarmMap(cfg.env);
        threshold = cfg.cleanThreshold;
        kb = new KnowledgeBase();
        boolean local = cfg.llmBaseUrl.contains("localhost") || cfg.llmBaseUrl.contains("127.0.0.1");
        if (cfg.supervisor == SimConfig.SupervisorMode.LLM && (local || !cfg.llmApiKey.isEmpty())) {
            if (local) EventLog.log("supervisor", "Modèle local (" + cfg.llmModel + ") : mode compact, délai " + cfg.llmTimeoutSec() + " s");
            llm = OpenAiCompatibleClient.fromConfig(cfg);
        } else {
            if (cfg.supervisor == SimConfig.SupervisorMode.LLM) {
                EventLog.log(getLocalName(), "Aucune clé LLM_API_KEY : bascule sur le raisonneur simulé.");
            }
            llm = new MockLlmClient();
        }
        // avec le raisonneur simulé, l'horloge attend le superviseur (reproductibilité) ;
        // avec un vrai LLM (latence de plusieurs secondes), le superviseur raisonne en parallèle de la simulation
        syncMode = llm instanceof MockLlmClient;
        // un vrai LLM est plus lent et plus coûteux : on l'appelle moins souvent
        period = syncMode ? cfg.supervisorPeriod : Math.max(30, cfg.supervisorPeriod);
        if (syncMode) Msg.register(this, "agentic-supervisor", Msg.SVC_SUPERVISOR, Msg.SVC_OBSERVER, Msg.SVC_SYNC);
        else Msg.register(this, "agentic-supervisor", Msg.SVC_SUPERVISOR, Msg.SVC_OBSERVER);
        EventLog.log(getLocalName(), "Superviseur agentique prêt — modèle : " + llm.name()
                + " — base de connaissances : " + kb.size() + " passages indexés");

        addBehaviour(new CyclicBehaviour(this) {
            @Override
            public void action() {
                ACLMessage m = receive();
                if (m == null) { block(); return; }
                String conv = m.getConversationId() == null ? "" : m.getConversationId();
                switch (conv) {
                    case Msg.CONV_SNAPSHOT:
                        snapshot = Msg.content(m);
                        tick = Json.getInt(snapshot, "tick", tick);
                        if (directory.isEmpty() || tick % 50 == 0) refreshDirectory();
                        envAid = m.getSender();
                        // déclenchement périodique ET événementiel (changement de météo observé)
                        String w = Json.getString(snapshot, "weather", "CLEAR");
                        boolean weatherChanged = !w.equals(lastWeather);
                        lastWeather = w;
                        if ((tick % period == 0 || weatherChanged) && !busy) startReasoning(null, null);
                        else ack(tick);
                        break;
                    case Msg.CONV_FORECAST:
                        // mémoire des événements : on garde aussi les aléas passés (utile pour l'après-tempête)
                        for (Object o : Json.getList(Msg.content(m), "events")) {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> e = (Map<String, Object>) o;
                            knownEvents.put(Json.getInt(e, "start", -1), e);
                        }
                        forecast = Json.obj("events", new ArrayList<Object>(knownEvents.values()));
                        break;
                    case Msg.CONV_TASKS_STATUS:
                        tasksStatus = Msg.content(m);
                        break;
                    case Msg.CONV_OPERATOR:
                        if (m.getPerformative() == ACLMessage.REQUEST) {
                            startReasoning(Json.getString(Msg.content(m), "question", ""), m);
                        }
                        break;
                    default:
                        break; // accusés de réception (AGREE / INFORM) des ordres envoyés
                }
            }
        });
    }

    /** Lance un cycle de raisonnement dans un thread dédié (périodique ou question opérateur). */
    private void startReasoning(String question, ACLMessage request) {
        if (question == null) busy = true;
        final int t = tick;
        addBehaviour(tbf.wrap(new OneShotBehaviour(this) {
            @Override
            public void action() {
                try {
                    AgenticLoop loop = new AgenticLoop(llm, buildTools(), cfg.llmCompact() ? 4 : 6, 6).compact(cfg.llmCompact() && !(llm instanceof MockLlmClient));
                    String user = question == null
                            ? "[SUPERVISION] Tick " + t + ". Analyse la situation de la ferme et applique si besoin les procédures."
                            : "[QUESTION] " + question;
                    AgenticLoop.Result r = loop.run(systemPrompt(question), user);
                    if (r.error != null && !(llm instanceof MockLlmClient)) {
                        // dégradation gracieuse : le LLM est indisponible (quota, réseau) -> raisonneur à règles
                        Metrics.inc("llm.fallbacks");
                        EventLog.log(getLocalName(), "LLM indisponible (" + shortError(r.error) + ") : repli sur le raisonneur à règles");
                        AgenticLoop.Result fb = new AgenticLoop(fallbackLlm, buildTools(), 6, 6).run(systemPrompt(question), user);
                        fb.answer = "[LLM indisponible : " + shortError(r.error) + " → réponse par règles] " + fb.answer;
                        r = fb;
                    }
                    if (question == null) {
                        if (r.actions > 0 || r.error != null) {
                            EventLog.log(getLocalName(), "Décision : " + r.answer);
                            for (String s : r.trace) EventLog.log(getLocalName(), "  ↳ " + s);
                        }
                        publishLog(t, r);
                    } else if (request != null) {
                        Msg.send(myAgent, Msg.reply(request, ACLMessage.INFORM,
                                Json.obj("answer", r.answer, "trace", new ArrayList<Object>(r.trace))));
                    }
                } finally {
                    if (question == null) {
                        busy = false;
                        ack(t);
                    }
                }
            }
        }));
    }

    private void ack(int t) {
        if (syncMode && envAid != null) {
            Msg.send(this, Msg.create(ACLMessage.INFORM, Msg.CONV_ACK, Json.obj("tick", (long) t), envAid));
        }
    }

    private void publishLog(int t, AgenticLoop.Result r) {
        if (r.actions == 0 && t % (cfg.supervisorPeriod * 5) != 0) return;
        List<AID> mon = directory.getOrDefault(Msg.SVC_MONITOR, new ArrayList<>());
        if (mon.isEmpty()) return;
        ACLMessage m = Msg.create(ACLMessage.INFORM, Msg.CONV_SUPERVISOR_LOG,
                Json.obj("tick", (long) t, "answer", r.answer, "trace", new ArrayList<Object>(r.trace)));
        for (AID a : mon) m.addReceiver(a);
        Msg.send(this, m);
    }

    private String systemPrompt(String question) {
        StringBuilder rag = new StringBuilder();
        String q = cfg.env.label + " " + cfg.env.eventType + " " + Json.getString(snapshot, "weather", "")
                + (question == null ? " procédure supervision" : " " + question);
        boolean compact = cfg.llmCompact() && !(llm instanceof MockLlmClient);
        for (KnowledgeBase.Passage p : kb.search(q, compact ? 1 : 2)) {
            int max = compact ? 220 : 350;
            String txt = p.text.length() > max ? p.text.substring(0, max) + "…" : p.text;
            rag.append("- [").append(p.source).append(" / ").append(p.title).append("] ").append(txt).append("\n");
        }
        return "Tu es le superviseur d'une flotte de drones nettoyeurs de panneaux solaires, intégré à un système "
                + "multi-agent JADE. Environnement : " + cfg.env.label + " (" + cfg.env.description + "). "
                + "Objectif : maximiser l'énergie produite par la ferme en minimisant pannes, exposition des drones "
                + "aux intempéries et gaspillage d'eau. Tu ne commandes le système QUE via les outils fournis. "
                + "Observe d'abord (météo, état de la ferme, tâches), consulte le manuel si nécessaire, puis agis "
                + "avec parcimonie. N'invente aucune donnée. Pour comparer avec le terrain, tu peux consulter la météo et la "
                + "poussière réelles d'un site comparable sur le Web (get_real_weather). Termine par une justification courte en français.\n"
                + (question == null ? "" : QUESTION_RULES)
                + "Extraits pertinents du manuel (RAG) :\n" + rag;
    }

    /** Consignes pour les questions de l'opérateur : réponses fidèles au modèle simulé, courtes, sans tableau. */
    private static final String QUESTION_RULES =
            "MODE QUESTION : réponds en français, en 4 à 8 phrases courtes ou une petite liste à puces, SANS tableau. "
            + "Décris le fonctionnement RÉEL de cette simulation, pas un drone industriel imaginaire : n'invente ni GPS, ni lidar, "
            + "ni chiffres absents des outils. Si une donnée manque, appelle un outil ou dis que tu ne sais pas. "
            + "Faits du modèle : chaque drone est un agent JADE autonome sur une grille 25x16 (1 tick = 1 min) ; "
            + "un capteur de zone détecte les rangées sales et le coordinateur lance un appel d'offres Contract Net (CFP) ; "
            + "chaque drone libre propose un coût (distance, batterie, eau) et le moins cher gagne (ACCEPT_PROPOSAL) ; "
            + "il planifie son chemin par A*, évite obstacles et autres drones, et en cas d'interblocage le drone de plus faible "
            + "priorité s'écarte ; nettoyer consomme batterie et eau ; sous le seuil il réserve une place à une station (QUERY_REF) "
            + "puis s'y recharge ; le superviseur peut le clouer au sol (ground_fleet) avant une tempête ou l'envoyer au dock. "
            + "Pour une question sur un drone précis, appelle get_farm_status et cite son état, sa batterie, son eau et sa tâche.\n";

    /* ============================== Outils ============================== */

    @SuppressWarnings("unchecked")
    private List<Tool> buildTools() {
        List<Tool> tools = new ArrayList<>();

        tools.add(new Tool("get_farm_status",
                "État courant : météo, production, salissure par zone, état des drones (batterie, eau, tâche).",
                Tool.schema(), false, a -> {
            Map<String, Object> s = snapshot;
            List<Object> zones = new ArrayList<>();
            double sumAll = 0;
            int nAll = 0;
            for (String z : FarmMap.ZONES) {
                double sum = 0, max = 0;
                int n = 0;
                for (Object o : Json.getList(s, "strings")) {
                    Map<String, Object> st = (Map<String, Object>) o;
                    if (!z.equals(Json.getString(st, "zone", ""))) continue;
                    double d = Json.getDouble(st, "dirt", 0);
                    sum += d; max = Math.max(max, d); n++;
                }
                sumAll += sum; nAll += n;
                zones.add(Json.obj("zone", z, "avg_dirt", n == 0 ? 0 : Math.round(sum / n * 100) / 100.0,
                        "max_dirt", Math.round(max * 100) / 100.0));
            }
            List<Object> drones = new ArrayList<>();
            for (Object o : Json.getList(s, "drones")) {
                Map<String, Object> d = (Map<String, Object>) o;
                drones.add(Json.obj("name", d.get("name"), "state", d.get("state"),
                        "battery_pct", Math.round(100 * Json.getDouble(d, "battery", 0) / cfg.effectiveBattery()),
                        "water", d.get("water"), "task", d.get("task")));
            }
            return Json.obj("tick", s.get("tick"), "environment", cfg.env.name(), "weather_now", s.get("weather"),
                    "power_kw", s.get("powerKw"), "avg_efficiency", nAll == 0 ? 0 : Math.round((1 - 0.9 * sumAll / nAll) * 100) / 100.0,
                    "zones", zones, "drones", drones, "fleet_grounded_until", (long) groundedUntil,
                    "cleaning_threshold", threshold, "kpis", s.get("kpis"));
        }));

        tools.add(new Tool("get_weather_forecast",
                "Prévisions météo publiées par l'agent Météo (événements à venir ou en cours).",
                Tool.schema(), false, a -> {
            int now = Json.getInt(snapshot, "tick", 0);
            List<Object> ev = new ArrayList<>();
            for (Object o : Json.getList(forecast, "events")) {
                Map<String, Object> e = (Map<String, Object>) o;
                int start = Json.getInt(e, "start", 0);
                int end = start + Json.getInt(e, "duration", 1);
                String type = Json.getString(e, "type", "");
                ev.add(Json.obj("type", type, "start", (long) start, "end", (long) end,
                        "in_ticks", (long) (start - now), "intensity", e.get("intensity"),
                        "flight_hazard", EnvironmentProfile.isFlightHazard(type), "targets", e.get("targets")));
            }
            return Json.obj("tick", (long) now, "events", ev);
        }));

        tools.add(new Tool("get_pending_tasks",
                "Tâches de nettoyage connues du coordinateur (en attente / attribuées), zone prioritaire.",
                Tool.schema(), false, a -> {
            Map<String, Object> ts = tasksStatus;
            int pending = 0, assigned = 0, urgent = 0;
            List<Object> list = new ArrayList<>();
            for (Object o : Json.getList(ts, "tasks")) {
                Map<String, Object> t = (Map<String, Object>) o;
                if ("PENDING".equals(t.get("status"))) pending++; else assigned++;
                if (Json.getBool(t, "urgent", false)) urgent++;
                if (list.size() < (llm instanceof MockLlmClient ? 12 : 5)) list.add(t);
            }
            return Json.obj("pending", (long) pending, "assigned", (long) assigned, "urgent", (long) urgent,
                    "boosted_zone", Json.getInt(snapshot, "tick", 0) <= boostedUntil ? boostedZone : "", "tasks", list);
        }));

        tools.add(new Tool("search_maintenance_manual",
                "Recherche (RAG) dans les manuels d'exploitation de la ferme et de la flotte.",
                Tool.schema("query", "string", "question ou mots-clés"), false, a -> {
            List<Object> out = new ArrayList<>();
            for (KnowledgeBase.Passage p : kb.search(Json.getString(a, "query", ""), 3)) {
                out.add(Json.obj("source", p.source, "title", p.title,
                        "text", p.text.length() > 500 ? p.text.substring(0, 500) : p.text));
            }
            return Json.obj("passages", out);
        }));

        tools.add(new Tool("get_real_weather",
                "Recherche Web : météo et poussière RÉELLES actuelles sur un site réel comparable (Open-Meteo, CAMS).",
                Tool.schema(), false, a -> isi.iad.solarclean.llm.WebWeather.current(cfg.env)));

        tools.add(new Tool("ground_fleet",
                "Met toute la flotte à l'abri (atterrissage ou station) et gèle les attributions jusqu'au tick indiqué.",
                Tool.schema("until_tick", "integer", "tick de fin de mise à l'abri", "reason", "string", "raison"),
                true, a -> {
            int now = Json.getInt(snapshot, "tick", 0);
            int until = Json.getInt(a, "until_tick", now + 20);
            if (until < now || until > now + 90) return Json.obj("error", "until_tick doit être dans [" + now + ", " + (now + 90) + "]");
            groundedUntil = until;
            sendToAll(Msg.SVC_DRONE, Json.obj("cmd", "hold", "until", (long) until));
            sendToAll(Msg.SVC_COORDINATOR, Json.obj("cmd", "pause-allocation", "until", (long) until));
            return actionDone("mise à l'abri de la flotte jusqu'à t=" + until + " (" + Json.getString(a, "reason", "") + ")");
        }));

        tools.add(new Tool("resume_fleet", "Lève la mise à l'abri : les drones reprennent leurs tâches.",
                Tool.schema(), true, a -> {
            groundedUntil = -1;
            sendToAll(Msg.SVC_DRONE, Json.obj("cmd", "resume"));
            sendToAll(Msg.SVC_COORDINATOR, Json.obj("cmd", "resume-allocation"));
            return actionDone("reprise des opérations");
        }));

        tools.add(new Tool("prioritize_zone", "Donne la priorité aux tâches d'une zone (NO, NE, SO, SE) pendant 40 ticks.",
                Tool.schema("zone", "string", "NO | NE | SO | SE"), true, a -> {
            String z = Json.getString(a, "zone", "").toUpperCase();
            if (!Arrays.asList(FarmMap.ZONES).contains(z)) return Json.obj("error", "zone inconnue : " + z);
            boostedZone = z;
            boostedUntil = Json.getInt(snapshot, "tick", 0) + 40;
            sendToAll(Msg.SVC_COORDINATOR, Json.obj("cmd", "prioritize-zone", "zone", z, "boost", 1.0));
            return actionDone("priorité donnée à la zone " + z);
        }));

        tools.add(new Tool("send_drone_to_dock", "Envoie un drone se recharger / remplir son réservoir.",
                Tool.schema("drone", "string", "nom du drone, ex. drone2"), true, a -> {
            String d = Json.getString(a, "drone", "");
            boolean exists = false;
            for (Object o : Json.getList(snapshot, "drones")) {
                if (d.equals(Json.getString((Map<String, Object>) o, "name", ""))) exists = true;
            }
            if (!exists) return Json.obj("error", "drone inconnu : " + d);
            Msg.send(this, Msg.create(ACLMessage.REQUEST, Msg.CONV_SUPERVISION, Json.obj("cmd", "go-dock"),
                    new AID(d, AID.ISLOCALNAME)));
            return actionDone(d + " envoyé en station");
        }));

        tools.add(new Tool("set_cleaning_threshold",
                "Règle le seuil de salissure (0.15 à 0.8) à partir duquel les capteurs demandent un nettoyage.",
                Tool.schema("value", "number", "nouveau seuil"), true, a -> {
            double v = Json.getDouble(a, "value", threshold);
            if (v < 0.15 || v > 0.8) return Json.obj("error", "seuil hors limites [0.15, 0.8]");
            threshold = v;
            sendToAll(Msg.SVC_SENSOR, Json.obj("cmd", "set-threshold", "value", v));
            return actionDone("seuil de nettoyage = " + v);
        }));
        return tools;
    }

    private Map<String, Object> actionDone(String what) {
        Metrics.inc("supervisor.actions");
        return Json.obj("ok", true, "action", what);
    }

    private void sendToAll(String service, Map<String, Object> content) {
        List<AID> targets = directory.getOrDefault(service, new ArrayList<>());
        if (targets.isEmpty()) return;
        ACLMessage m = Msg.create(ACLMessage.REQUEST, Msg.CONV_SUPERVISION, content);
        for (AID a : targets) m.addReceiver(a);
        Msg.send(this, m);
    }

    private void refreshDirectory() {
        Map<String, List<AID>> d = new LinkedHashMap<>();
        for (String svc : new String[]{Msg.SVC_DRONE, Msg.SVC_COORDINATOR, Msg.SVC_SENSOR, Msg.SVC_MONITOR}) {
            d.put(svc, Msg.search(this, svc));
        }
        directory = d;
    }

    @Override
    protected void takeDown() {
        tbf.interrupt();
        Msg.deregister(this);
    }
}
