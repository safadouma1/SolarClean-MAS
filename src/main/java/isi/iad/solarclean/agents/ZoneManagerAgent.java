package isi.iad.solarclean.agents;

import isi.iad.solarclean.SimConfig;
import isi.iad.solarclean.llm.AgenticLoop;
import isi.iad.solarclean.llm.KnowledgeBase;
import isi.iad.solarclean.llm.LlmClient;
import isi.iad.solarclean.llm.MockLlmClient;
import isi.iad.solarclean.llm.OpenAiCompatibleClient;
import isi.iad.solarclean.llm.Tool;
import isi.iad.solarclean.llm.WebWeather;
import isi.iad.solarclean.model.EnvironmentProfile;
import isi.iad.solarclean.model.FarmMap;
import isi.iad.solarclean.model.Position;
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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * <b>Agent Chef de zone</b> — architecture agentique <b>DÉCENTRALISÉE</b> (alternative au superviseur unique).
 * <p>
 * Quatre agents LLM, un par zone de la ferme (NO, NE, SO, SE), remplacent le superviseur central.
 * Chacun ne voit en détail que <b>sa</b> zone et ne commande directement que <b>son</b> capteur et les drones
 * présents dans sa zone. Les décisions qui engagent toute la flotte doivent être obtenues collectivement,
 * par deux protocoles FIPA-ACL :
 * <ol>
 *   <li><b>Vote à la majorité (consensus)</b> pour mettre la flotte à l'abri : chaque chef émet un INFORM
 *       « vote » à ses pairs ; dès que 3 votes sur 4 portent sur le même aléa, le votant de plus petit nom
 *       (meneur désigné de façon déterministe) exécute la décision et l'annonce (INFORM « décision »).</li>
 *   <li><b>Négociation de priorité</b> : un chef qui veut que sa zone soit nettoyée en priorité envoie un
 *       PROPOSE (besoin chiffré + argument rédigé par son LLM). Chaque pair répond ACCEPT-PROPOSAL si son
 *       propre besoin est plus faible, REJECT-PROPOSAL sinon. Avec l'accord des 3 pairs, le demandeur obtient
 *       la priorité auprès du coordinateur pendant 40 ticks.</li>
 * </ol>
 * Le raisonnement de chaque chef (quand voter, quand revendiquer la priorité, quel seuil fixer pour sa zone)
 * est produit par un LLM via une boucle ReAct et des outils, comme pour le superviseur central.
 */
public class ZoneManagerAgent extends Agent {

    private static final int MAJORITY = 3;

    private SimConfig cfg;
    private String zone;
    private FarmMap map;
    private LlmClient llm;
    private final LlmClient fallbackLlm = new MockLlmClient();

    private static String shortError(String e) {
        return isi.iad.solarclean.llm.LlmErrors.explain(e);
    }
    private KnowledgeBase kb;
    private final ThreadedBehaviourFactory tbf = new ThreadedBehaviourFactory();
    private boolean syncMode;
    private int period;

    private volatile Map<String, Object> snapshot = new LinkedHashMap<>();
    private volatile Map<String, Object> tasksStatus = new LinkedHashMap<>();
    private final Map<Integer, Map<String, Object>> knownEvents = new TreeMap<>();
    private volatile AID envAid;
    private volatile boolean busy = false;
    private volatile double threshold;
    private String lastWeather = "CLEAR";
    private int tick = 0;

    // état du conseil des chefs de zone (protégé par synchronized(this))
    private final Map<Integer, Set<String>> votes = new HashMap<>();       // aléa (tick de fin) -> votants
    private final Set<Integer> executedBallots = new TreeSet<>();
    private volatile int groundedUntil = -1;
    private volatile String priorityHolder = "";
    private volatile int priorityUntil = -1;
    private volatile int claimAccepts = 0, claimRejects = 0;
    private volatile String claimId = "";
    private volatile Map<String, List<AID>> directory = new LinkedHashMap<>();

    @Override
    protected void setup() {
        cfg = (SimConfig) getArguments()[0];
        zone = (String) getArguments()[1];
        map = new FarmMap(cfg.env);
        threshold = cfg.cleanThreshold;
        kb = new KnowledgeBase();
        boolean local = cfg.llmBaseUrl.contains("localhost") || cfg.llmBaseUrl.contains("127.0.0.1");
        llm = cfg.supervisor == SimConfig.SupervisorMode.LLM && (local || !cfg.llmApiKey.isEmpty())
                ? OpenAiCompatibleClient.fromConfig(cfg) : new MockLlmClient();
        syncMode = llm instanceof MockLlmClient;
        period = syncMode ? cfg.supervisorPeriod : Math.max(30, cfg.supervisorPeriod);
        if (syncMode) Msg.register(this, "zone-manager-" + zone, Msg.SVC_ZONE_MANAGER, Msg.SVC_SUPERVISOR, Msg.SVC_OBSERVER, Msg.SVC_SYNC);
        else Msg.register(this, "zone-manager-" + zone, Msg.SVC_ZONE_MANAGER, Msg.SVC_SUPERVISOR, Msg.SVC_OBSERVER);
        EventLog.log(getLocalName(), "Chef de zone " + zone + " prêt (architecture décentralisée) — modèle : " + llm.name());

        addBehaviour(new CyclicBehaviour(this) {
            @Override
            public void action() {
                ACLMessage m = receive();
                if (m == null) { block(); return; }
                String conv = m.getConversationId() == null ? "" : m.getConversationId();
                Map<String, Object> c = Msg.content(m);
                switch (conv) {
                    case Msg.CONV_SNAPSHOT:
                        snapshot = c;
                        envAid = m.getSender();
                        tick = Json.getInt(c, "tick", tick);
                        if (directory.isEmpty() || tick % 50 == 0) refreshDirectory();
                        String w = Json.getString(c, "weather", "CLEAR");
                        boolean changed = !w.equals(lastWeather);
                        lastWeather = w;
                        if ((tick % period == 0 || changed) && !busy) startReasoning(null, null);
                        else ack(tick);
                        break;
                    case Msg.CONV_FORECAST:
                        for (Object o : Json.getList(c, "events")) {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> e = (Map<String, Object>) o;
                            synchronized (knownEvents) { knownEvents.put(Json.getInt(e, "start", -1), e); }
                        }
                        break;
                    case Msg.CONV_TASKS_STATUS:
                        tasksStatus = c;
                        break;
                    case Msg.CONV_COUNCIL_VOTE:
                        onVote(m.getSender().getLocalName(), c);
                        break;
                    case Msg.CONV_COUNCIL_DECISION:
                        onDecision(c);
                        break;
                    case Msg.CONV_COUNCIL_PRIORITY:
                        onPriorityMessage(m, c);
                        break;
                    case Msg.CONV_OPERATOR:
                        if (m.getPerformative() == ACLMessage.REQUEST) startReasoning(Json.getString(c, "question", ""), m);
                        break;
                    default:
                        break;
                }
            }
        });
    }

    /* =========================== protocole de vote =========================== */

    private synchronized void onVote(String voter, Map<String, Object> c) {
        int ballot = Json.getInt(c, "until", -1);
        votes.computeIfAbsent(ballot, k -> new TreeSet<>()).add(voter);
        checkConsensus(ballot, Json.getString(c, "reason", ""));
    }

    private synchronized void checkConsensus(int ballot, String reason) {
        Set<String> v = votes.getOrDefault(ballot, new TreeSet<>());
        if (v.size() < MAJORITY || executedBallots.contains(ballot)) return;
        String leader = ((TreeSet<String>) v).first();
        if (!leader.equals(getLocalName())) return; // seul le meneur désigné exécute
        executedBallots.add(ballot);
        groundedUntil = Math.max(groundedUntil, ballot);
        Metrics.inc("council.ground_decisions");
        Metrics.inc("supervisor.actions");
        sendTo(Msg.SVC_DRONE, ACLMessage.REQUEST, Msg.CONV_SUPERVISION, Json.obj("cmd", "hold", "until", (long) ballot));
        sendTo(Msg.SVC_COORDINATOR, ACLMessage.REQUEST, Msg.CONV_SUPERVISION, Json.obj("cmd", "pause-allocation", "until", (long) ballot));
        sendToPeers(ACLMessage.INFORM, Msg.CONV_COUNCIL_DECISION, Json.obj("type", "ground", "until", (long) ballot,
                "voters", new ArrayList<Object>(v)));
        EventLog.log(getLocalName(), "CONSENSUS " + v.size() + "/4 (" + String.join(", ", v) + ") : flotte à l'abri jusqu'à t="
                + ballot + " — " + reason);
    }

    private synchronized void onDecision(Map<String, Object> c) {
        if ("ground".equals(Json.getString(c, "type", ""))) {
            int until = Json.getInt(c, "until", -1);
            executedBallots.add(until);
            groundedUntil = Math.max(groundedUntil, until);
        } else if ("priority".equals(Json.getString(c, "type", ""))) {
            priorityHolder = Json.getString(c, "zone", "");
            priorityUntil = Json.getInt(c, "until", -1);
        }
    }

    /* ======================= négociation de la priorité ======================= */

    /** Besoin d'une zone = puissance perdue à cause de la salissure (kW), selon l'instantané courant. */
    @SuppressWarnings("unchecked")
    private double zoneNeed(String z) {
        double irr = Json.getDouble(snapshot, "irradiance", 0.8), need = 0;
        for (Object o : Json.getList(snapshot, "strings")) {
            Map<String, Object> s = (Map<String, Object>) o;
            if (z.equals(Json.getString(s, "zone", ""))) need += 6.0 * irr * 0.9 * Json.getDouble(s, "dirt", 0);
        }
        return Math.round(need * 10) / 10.0;
    }

    private void onPriorityMessage(ACLMessage m, Map<String, Object> c) {
        switch (m.getPerformative()) {
            case ACLMessage.PROPOSE: {
                // un pair revendique la priorité : j'accepte si mon besoin est inférieur au sien
                double theirs = Json.getDouble(c, "need", 0), mine = zoneNeed(zone);
                boolean accept = mine < theirs || (mine == theirs && zone.compareTo(Json.getString(c, "zone", "")) > 0);
                ACLMessage r = Msg.reply(m, accept ? ACLMessage.ACCEPT_PROPOSAL : ACLMessage.REJECT_PROPOSAL,
                        Json.obj("zone", zone, "need", mine, "claim", Json.getString(c, "claim", "")));
                Msg.send(this, r);
                if (!accept) Metrics.inc("council.rejections");
                break;
            }
            case ACLMessage.ACCEPT_PROPOSAL:
            case ACLMessage.REJECT_PROPOSAL: {
                synchronized (this) {
                    if (!claimId.equals(Json.getString(c, "claim", ""))) return;
                    if (m.getPerformative() == ACLMessage.ACCEPT_PROPOSAL) claimAccepts++; else claimRejects++;
                    if (claimAccepts + claimRejects < directoryPeers().size()) return;
                    if (claimRejects == 0) {
                        priorityHolder = zone;
                        priorityUntil = tick + 40;
                        Metrics.inc("council.agreements");
                        Metrics.inc("supervisor.actions");
                        sendTo(Msg.SVC_COORDINATOR, ACLMessage.REQUEST, Msg.CONV_SUPERVISION,
                                Json.obj("cmd", "prioritize-zone", "zone", zone, "boost", 1.0, "duration", 40L));
                        sendToPeers(ACLMessage.INFORM, Msg.CONV_COUNCIL_DECISION,
                                Json.obj("type", "priority", "zone", zone, "until", (long) priorityUntil));
                        EventLog.log(getLocalName(), "Négociation gagnée : priorité à la zone " + zone + " (accord des "
                                + claimAccepts + " pairs)");
                    } else {
                        EventLog.log(getLocalName(), "Revendication refusée par " + claimRejects + " pair(s) : priorité non obtenue");
                    }
                    claimId = "";
                }
                break;
            }
            default:
                break;
        }
    }

    /* =============================== raisonnement =============================== */

    private void startReasoning(String question, ACLMessage request) {
        if (question == null) busy = true;
        final int t = tick;
        addBehaviour(tbf.wrap(new OneShotBehaviour(this) {
            @Override
            public void action() {
                try {
                    AgenticLoop loop = new AgenticLoop(llm, buildTools(), cfg.llmCompact() ? 4 : 6, 6).compact(cfg.llmCompact() && !(llm instanceof MockLlmClient));
                    String user = question == null
                            ? "[ZONE " + zone + "] Tick " + t + ". Analyse ta zone et coopère avec les autres chefs de zone."
                            : "[QUESTION] " + question;
                    AgenticLoop.Result r = loop.run(systemPrompt(), user);
                    if (r.error != null && !(llm instanceof MockLlmClient)) {
                        // dégradation gracieuse : le LLM est indisponible (quota, réseau) -> raisonneur à règles
                        Metrics.inc("llm.fallbacks");
                        EventLog.log(getLocalName(), "LLM indisponible (" + shortError(r.error) + ") : repli sur le raisonneur à règles");
                        AgenticLoop.Result fb = new AgenticLoop(fallbackLlm, buildTools(), 6, 6).run(systemPrompt(), user);
                        fb.answer = "[LLM indisponible : " + shortError(r.error) + " → réponse par règles] " + fb.answer;
                        r = fb;
                    }
                    if (question == null) {
                        if (r.actions > 0) {
                            EventLog.log(getLocalName(), "Décision : " + r.answer);
                            for (String s : r.trace) EventLog.log(getLocalName(), "  ↳ " + s);
                            publishLog(t, r);
                        }
                    } else if (request != null) {
                        Msg.send(myAgent, Msg.reply(request, ACLMessage.INFORM,
                                Json.obj("answer", "[Chef de zone " + zone + "] " + r.answer, "trace", new ArrayList<Object>(r.trace))));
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

    private String systemPrompt() {
        StringBuilder rag = new StringBuilder();
        for (KnowledgeBase.Passage p : kb.search(cfg.env.label + " " + cfg.env.eventType + " zone priorité consensus", 3)) {
            rag.append("- [").append(p.source).append(" / ").append(p.title).append("] ").append(p.text).append("\n");
        }
        return "Tu es le chef de la zone " + zone + " d'une ferme solaire (" + cfg.env.label + "), dans une architecture "
                + "multi-agent DÉCENTRALISÉE : il n'y a pas de superviseur central, mais 4 chefs de zone (NO, NE, SO, SE) "
                + "qui coopèrent. Tu ne vois en détail que ta zone. Les décisions qui engagent toute la flotte se prennent "
                + "à la majorité (3 votes sur 4) : utilise vote_ground_fleet si un aléa dangereux pour le vol est imminent. "
                + "Pour obtenir la priorité de nettoyage pour ta zone, négocie avec propose_zone_priority en donnant ton besoin "
                + "et un argument ; les autres chefs acceptent si leur besoin est plus faible. Sois coopératif : ne revendique "
                + "la priorité que si ta zone en a vraiment besoin. Tu peux consulter la météo réelle du site sur le Web "
                + "(get_real_weather). Termine par une justification courte en français.\nExtraits du manuel (RAG) :\n" + rag;
    }

    @SuppressWarnings("unchecked")
    private List<Tool> buildTools() {
        List<Tool> tools = new ArrayList<>();
        tools.add(new Tool("get_zone_status", "État de MA zone : salissure de chaque chaîne, besoin (kW perdus), drones présents, tâches.",
                Tool.schema(), false, a -> {
            Map<String, Object> s = snapshot;
            List<Object> strings = new ArrayList<>();
            double sum = 0;
            int n = 0;
            for (Object o : Json.getList(s, "strings")) {
                Map<String, Object> st = (Map<String, Object>) o;
                if (!zone.equals(Json.getString(st, "zone", ""))) continue;
                strings.add(Json.obj("id", st.get("id"), "dirt", st.get("dirt")));
                sum += Json.getDouble(st, "dirt", 0);
                n++;
            }
            List<Object> dronesHere = new ArrayList<>();
            for (Object o : Json.getList(s, "drones")) {
                Map<String, Object> d = (Map<String, Object>) o;
                if (inMyZone(Position.fromJson(d.get("pos")))) {
                    dronesHere.add(Json.obj("name", d.get("name"), "state", d.get("state"),
                            "battery_pct", Math.round(100 * Json.getDouble(d, "battery", 0) / cfg.effectiveBattery())));
                }
            }
            int pending = 0;
            for (Object o : Json.getList(tasksStatus, "tasks")) {
                if (zone.equals(Json.getString((Map<String, Object>) o, "zone", ""))) pending++;
            }
            return Json.obj("tick", s.get("tick"), "zone", zone, "weather_now", s.get("weather"),
                    "avg_dirt", n == 0 ? 0 : Math.round(sum / n * 100) / 100.0, "need_kw", zoneNeed(zone),
                    "strings", strings, "drones_in_zone", dronesHere, "tasks_in_zone", (long) pending,
                    "my_threshold", threshold);
        }));
        tools.add(new Tool("get_weather_forecast", "Prévisions météo (aléas à venir, en cours ou récents).",
                Tool.schema(), false, a -> {
            int now = Json.getInt(snapshot, "tick", 0);
            List<Object> ev = new ArrayList<>();
            synchronized (knownEvents) {
                for (Map<String, Object> e : knownEvents.values()) {
                    int start = Json.getInt(e, "start", 0), end = start + Json.getInt(e, "duration", 1);
                    String type = Json.getString(e, "type", "");
                    ev.add(Json.obj("type", type, "start", (long) start, "end", (long) end, "in_ticks", (long) (start - now),
                            "flight_hazard", EnvironmentProfile.isFlightHazard(type)));
                }
            }
            return Json.obj("tick", (long) now, "events", ev);
        }));
        tools.add(new Tool("get_council_state", "État du conseil des chefs de zone : votes en cours, mise à l'abri, priorité actuelle.",
                Tool.schema(), false, a -> {
            Map<String, Object> v = new LinkedHashMap<>();
            synchronized (this) { for (Map.Entry<Integer, Set<String>> e : votes.entrySet()) v.put(String.valueOf(e.getKey()), new ArrayList<Object>(e.getValue())); }
            int now = Json.getInt(snapshot, "tick", 0);
            return Json.obj("votes", v, "fleet_grounded_until", (long) groundedUntil,
                    "priority_zone", now <= priorityUntil ? priorityHolder : "", "my_zone", zone);
        }));
        tools.add(new Tool("search_maintenance_manual", "Recherche (RAG) dans les manuels d'exploitation.",
                Tool.schema("query", "string", "question ou mots-clés"), false, a -> {
            List<Object> out = new ArrayList<>();
            for (KnowledgeBase.Passage p : kb.search(Json.getString(a, "query", ""), 3)) {
                out.add(Json.obj("source", p.source, "title", p.title, "text", p.text.length() > 400 ? p.text.substring(0, 400) : p.text));
            }
            return Json.obj("passages", out);
        }));
        tools.add(new Tool("get_real_weather", "Recherche Web : météo et poussière RÉELLES actuelles sur un site réel comparable (Open-Meteo).",
                Tool.schema(), false, a -> WebWeather.current(cfg.env)));
        tools.add(new Tool("vote_ground_fleet", "Voter pour mettre TOUTE la flotte à l'abri jusqu'à un tick (décision à la majorité 3/4).",
                Tool.schema("until_tick", "integer", "fin de l'aléa", "reason", "string", "raison"), true, a -> {
            int now = Json.getInt(snapshot, "tick", 0);
            int until = Json.getInt(a, "until_tick", now + 20);
            if (until < now || until > now + 90) return Json.obj("error", "until_tick hors limites");
            Map<String, Object> vote = Json.obj("until", (long) until, "reason", Json.getString(a, "reason", ""));
            Metrics.inc("council.votes");
            sendToPeers(ACLMessage.INFORM, Msg.CONV_COUNCIL_VOTE, vote);
            onVote(getLocalName(), vote);
            return Json.obj("ok", true, "action", "vote de mise à l'abri envoyé aux 3 autres chefs (jusqu'à t=" + until + ")");
        }));
        tools.add(new Tool("propose_zone_priority", "Négocier la priorité de nettoyage pour MA zone auprès des autres chefs (PROPOSE).",
                Tool.schema("argument", "string", "argument à présenter aux autres chefs"), true, a -> {
            synchronized (this) {
                if (!claimId.isEmpty()) return Json.obj("error", "une négociation est déjà en cours");
                claimId = zone + "-" + Json.getInt(snapshot, "tick", 0);
                claimAccepts = 0;
                claimRejects = 0;
            }
            double need = zoneNeed(zone);
            Metrics.inc("council.claims");
            sendToPeers(ACLMessage.PROPOSE, Msg.CONV_COUNCIL_PRIORITY, Json.obj("zone", zone, "need", need,
                    "claim", claimId, "argument", Json.getString(a, "argument", "")));
            return Json.obj("ok", true, "action", "revendication de priorité envoyée (besoin " + need + " kW)");
        }));
        tools.add(new Tool("set_zone_threshold", "Régler le seuil de nettoyage du capteur de MA zone (0.15 à 0.8).",
                Tool.schema("value", "number", "nouveau seuil"), true, a -> {
            double v = Json.getDouble(a, "value", threshold);
            if (v < 0.15 || v > 0.8) return Json.obj("error", "seuil hors limites");
            threshold = v;
            for (AID s : directory.getOrDefault(Msg.SVC_SENSOR, new ArrayList<>())) {
                if (s.getLocalName().equals("sensor-" + zone)) {
                    Msg.send(this, Msg.create(ACLMessage.REQUEST, Msg.CONV_SUPERVISION, Json.obj("cmd", "set-threshold", "value", v), s));
                }
            }
            Metrics.inc("supervisor.actions");
            return Json.obj("ok", true, "action", "seuil de la zone " + zone + " = " + v);
        }));
        tools.add(new Tool("send_drone_to_dock", "Envoyer en recharge un drone présent dans MA zone.",
                Tool.schema("drone", "string", "nom du drone"), true, a -> {
            String d = Json.getString(a, "drone", "");
            for (Object o : Json.getList(snapshot, "drones")) {
                Map<String, Object> dr = (Map<String, Object>) o;
                if (d.equals(dr.get("name")) && inMyZone(Position.fromJson(dr.get("pos")))) {
                    Msg.send(this, Msg.create(ACLMessage.REQUEST, Msg.CONV_SUPERVISION, Json.obj("cmd", "go-dock"), new AID(d, AID.ISLOCALNAME)));
                    Metrics.inc("supervisor.actions");
                    return Json.obj("ok", true, "action", d + " envoyé en station");
                }
            }
            return Json.obj("error", "drone absent de la zone " + zone);
        }));
        return tools;
    }

    /** Une position appartient à la zone (moitié gauche/droite, haut/bas de la ferme). */
    private boolean inMyZone(Position p) {
        boolean west = p.x <= map.getWidth() / 2, north = p.y <= 7;
        String z = (north ? "N" : "S") + (west ? "O" : "E");
        return z.equals(zone);
    }

    /* =============================== utilitaires =============================== */

    private void ack(int t) {
        if (syncMode && envAid != null) Msg.send(this, Msg.create(ACLMessage.INFORM, Msg.CONV_ACK, Json.obj("tick", (long) t), envAid));
    }

    private void publishLog(int t, AgenticLoop.Result r) {
        List<AID> mon = directory.getOrDefault(Msg.SVC_MONITOR, new ArrayList<>());
        if (mon.isEmpty()) return;
        ACLMessage m = Msg.create(ACLMessage.INFORM, Msg.CONV_SUPERVISOR_LOG,
                Json.obj("tick", (long) t, "answer", "[Zone " + zone + "] " + r.answer, "trace", new ArrayList<Object>(r.trace)));
        for (AID a : mon) m.addReceiver(a);
        Msg.send(this, m);
    }

    private List<AID> directoryPeers() {
        List<AID> peers = new ArrayList<>();
        for (AID a : directory.getOrDefault(Msg.SVC_ZONE_MANAGER, new ArrayList<>())) if (!a.equals(getAID())) peers.add(a);
        return peers;
    }

    private void sendToPeers(int perf, String conv, Map<String, Object> content) {
        List<AID> peers = directoryPeers();
        if (peers.isEmpty()) return;
        ACLMessage m = Msg.create(perf, conv, content);
        for (AID a : peers) m.addReceiver(a);
        Msg.send(this, m);
    }

    private void sendTo(String svc, int perf, String conv, Map<String, Object> content) {
        List<AID> l = directory.getOrDefault(svc, new ArrayList<>());
        if (l.isEmpty()) return;
        ACLMessage m = Msg.create(perf, conv, content);
        for (AID a : l) m.addReceiver(a);
        Msg.send(this, m);
    }

    private void refreshDirectory() {
        Map<String, List<AID>> d = new LinkedHashMap<>();
        for (String svc : new String[]{Msg.SVC_DRONE, Msg.SVC_COORDINATOR, Msg.SVC_SENSOR, Msg.SVC_MONITOR, Msg.SVC_ZONE_MANAGER}) {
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
