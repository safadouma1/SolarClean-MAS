package isi.iad.solarclean.agents;

import isi.iad.solarclean.SimConfig;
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
import jade.lang.acl.ACLMessage;
import jade.lang.acl.MessageTemplate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;

/**
 * <b>Agent Environnement</b> — agent "monde" (situé, non cognitif).
 * <ol>
 *   <li><b>Horloge</b> : diffuse un INFORM "tick" à chaque pas de temps (simulation
 *       synchrone à pas discrets, donc reproductible). 1 tick = 1 minute simulée.</li>
 *   <li><b>Physique de la ferme</b> : accumulation de salissure (selon le profil
 *       d'environnement et la météo), production électrique, effet du nettoyage.</li>
 *   <li><b>Contrôle du trafic aérien</b> : reçoit les REQUEST d'action des drones et
 *       accorde/refuse chaque déplacement (exclusion mutuelle sur les cases) :
 *       aucune collision n'est possible par construction.</li>
 *   <li><b>Observateur</b> : construit le graphe d'attente (A bloqué par B) et détecte
 *       les cycles = interblocages. Il ne les résout PAS : la résolution est
 *       décentralisée (négociation drone-drone).</li>
 *   <li>Diffuse un instantané du monde aux observateurs (capteurs, coordinateur,
 *       superviseur, météo, moniteur).</li>
 * </ol>
 */
public class EnvironmentAgent extends Agent {

    private SimConfig cfg;
    private FarmMap map;
    private Random rnd;

    /** Vue que l'environnement a de chaque drone (état physique déclaré). */
    static final class DroneView {
        AID aid;
        Position pos;
        double battery;
        double water;
        String state = "IDLE";
        String task = "";
        int priority;
        boolean airborne = true;
        String blockedBy = "";
        List<Object> path = new ArrayList<>();
        Position requested;
    }

    /** Événement météo connu de l'environnement (transmis par l'agent Météo). */
    static final class WeatherEvent {
        String type;
        int start;
        int duration;
        double intensity;
        List<Object> targets = new ArrayList<>();
        boolean applied;

        boolean activeAt(int t) { return t >= start && t < start + duration; }
    }

    private final Map<String, DroneView> drones = new LinkedHashMap<>();
    private final Map<String, Double> dirt = new LinkedHashMap<>();
    private final List<WeatherEvent> events = new ArrayList<>();
    private List<AID> observers = new ArrayList<>();
    private List<AID> syncParticipants = new ArrayList<>();
    private Set<String> activeCycles = new HashSet<>();
    private int tick = 0;
    private volatile boolean paused = false;
    private volatile int tickMs;
    private boolean finished = false;
    private double currentPowerKw = 0;

    // ---- centrale CSP : stockage thermique (sels fondus) et turbine ----
    private static final double CSP_THERMAL_EFF = 0.92;
    private double turbineKw;
    private double storageMax;
    private double storage;
    private double storageClean; // stockage d'une centrale aux miroirs toujours propres (référence du potentiel)

    @Override
    protected void setup() {
        cfg = (SimConfig) getArguments()[0];
        map = new FarmMap(cfg.env);
        rnd = new Random(cfg.seed * 31 + 7);
        tickMs = cfg.tickMs;
        // état initial : panneaux déjà un peu sales (aléatoire reproductible)
        for (FarmMap.PanelString s : map.getStrings()) dirt.put(s.id, 0.05 + 0.25 * rnd.nextDouble());
        double totalCap = map.getStrings().stream().mapToDouble(s -> s.capacityKw).sum();
        turbineKw = 0.5 * totalCap;          // turbine dimensionnée pour la moitié de la puissance crête
        storageMax = turbineKw * 150;        // 2,5 h de stockage
        storage = turbineKw * 40;
        storageClean = storage;
        Msg.register(this, "solar-farm-world", Msg.SVC_ENV);
        EventLog.log(getLocalName(), "Ferme solaire prête — environnement " + cfg.env.label
                + " (" + cfg.env.description + ")\n" + map.toAscii());

        addBehaviour(new RegistrationServer());
        addBehaviour(new ForecastListener());
        addBehaviour(new ControlServer());
        addBehaviour(new SimulationLoop());
    }

    /** Enregistrement des drones (position initiale). */
    private class RegistrationServer extends CyclicBehaviour {
        RegistrationServer() { super(EnvironmentAgent.this); }

        @Override
        public void action() {
            ACLMessage m = receive(Msg.conv(Msg.CONV_REGISTER));
            if (m == null) { block(); return; }
            Map<String, Object> c = Msg.content(m);
            DroneView v = new DroneView();
            v.aid = m.getSender();
            v.pos = Position.fromJson(c.get("pos"));
            v.battery = Json.getDouble(c, "battery", 0);
            v.water = Json.getDouble(c, "water", 0);
            drones.put(m.getSender().getLocalName(), v);
            Msg.send(myAgent, Msg.reply(m, ACLMessage.AGREE, Json.obj("tick", (long) tick)));
            EventLog.log(getLocalName(), "Drone enregistré : " + v.aid.getLocalName() + " en " + v.pos);
        }
    }

    /** Réception des prévisions météo : l'environnement appliquera les événements à leur date. */
    private class ForecastListener extends CyclicBehaviour {
        ForecastListener() { super(EnvironmentAgent.this); }

        @Override
        public void action() {
            ACLMessage m = receive(Msg.conv(Msg.CONV_FORECAST));
            if (m == null) { block(); return; }
            for (Object o : Json.getList(Msg.content(m), "events")) {
                @SuppressWarnings("unchecked")
                Map<String, Object> e = (Map<String, Object>) o;
                int start = Json.getInt(e, "start", -1);
                boolean known = false;
                for (WeatherEvent w : events) if (w.start == start) known = true;
                if (known) continue;
                WeatherEvent w = new WeatherEvent();
                w.type = Json.getString(e, "type", "?");
                w.start = start;
                w.duration = Json.getInt(e, "duration", 1);
                w.intensity = Json.getDouble(e, "intensity", 1);
                w.targets = Json.getList(e, "targets");
                events.add(w);
            }
        }
    }

    /** Commandes opérateur : pause / reprise / vitesse. */
    private class ControlServer extends CyclicBehaviour {
        ControlServer() { super(EnvironmentAgent.this); }

        @Override
        public void action() {
            ACLMessage m = receive(Msg.conv(Msg.CONV_CONTROL));
            if (m == null) { block(); return; }
            Map<String, Object> c = Msg.content(m);
            String cmd = Json.getString(c, "cmd", "");
            if ("pause".equals(cmd)) paused = true;
            if ("resume".equals(cmd)) paused = false;
            if ("speed".equals(cmd)) tickMs = Math.max(5, Json.getInt(c, "value", tickMs));
            EventLog.log(getLocalName(), "Contrôle opérateur : " + cmd);
        }
    }

    private WeatherEvent activeEvent() {
        for (WeatherEvent w : events) if (w.activeAt(tick)) return w;
        return null;
    }

    /* =================================================================== */
    /*  Boucle : TICK -> collecte des REQUEST -> arbitrage -> physique ->   */
    /*  réponses -> instantané -> attente du prochain pas                   */
    /* =================================================================== */
    private class SimulationLoop extends CyclicBehaviour {
        private static final int WAIT_START = 0, SEND_TICK = 1, COLLECT = 2, PAUSE_BETWEEN = 3;
        private int phase = WAIT_START;
        private long phaseStart = System.currentTimeMillis();
        private final Map<String, ACLMessage> requests = new HashMap<>();
        private final Set<String> acks = new HashSet<>();
        private final MessageTemplate actionTpl = MessageTemplate.and(Msg.conv(Msg.CONV_MOVE),
                MessageTemplate.MatchPerformative(ACLMessage.REQUEST));

        SimulationLoop() { super(EnvironmentAgent.this); }

        @Override
        public void action() {
            if (finished) { block(); return; }
            long now = System.currentTimeMillis();
            switch (phase) {
                case WAIT_START:
                    if (drones.size() >= cfg.drones && now - phaseStart > (cfg.gui || cfg.web ? 3500 : 2000)) {
                        observers = Msg.search(myAgent, Msg.SVC_OBSERVER);
                        syncParticipants = Msg.search(myAgent, Msg.SVC_SYNC);
                        EventLog.log(getLocalName(), "Démarrage : " + drones.size() + " drones, "
                                + observers.size() + " observateurs, " + events.size() + " événement(s) météo prévus.");
                        phase = SEND_TICK;
                    } else {
                        block(200);
                    }
                    break;
                case SEND_TICK:
                    if (paused) { block(100); return; }
                    tick++;
                    EventLog.setTick(tick);
                    if (tick > cfg.ticks) { endSimulation(); return; }
                    broadcastTick();
                    requests.clear();
                    phase = COLLECT;
                    phaseStart = now;
                    break;
                case COLLECT:
                    ACLMessage m = receive(actionTpl);
                    while (m != null) {
                        // une demande en retard (tick précédent) est ignorée : le drone a déjà reçu sa réponse
                        if (Json.getInt(Msg.content(m), "tick", tick) == tick) requests.put(m.getSender().getLocalName(), m);
                        else Metrics.inc("env.stale_requests");
                        m = receive(actionTpl);
                    }
                    boolean collectTimeout = now - phaseStart > Math.max(2000, 6L * tickMs);
                    if (requests.size() >= drones.size() || collectTimeout) {
                        if (requests.size() < drones.size()) Metrics.inc("env.collect_timeouts");
                        resolveActions();
                        updateFarmPhysics();
                        sendSnapshot();
                        phase = PAUSE_BETWEEN;
                        phaseStart = now;
                    } else {
                        block(20);
                    }
                    break;
                case PAUSE_BETWEEN:
                    // barrière : on attend que le coordinateur et le superviseur aient fini de traiter ce tick
                    ACLMessage ack = receive(Msg.conv(Msg.CONV_ACK));
                    while (ack != null) {
                        if (Json.getInt(Msg.content(ack), "tick", -1) == tick) acks.add(ack.getSender().getLocalName());
                        ack = receive(Msg.conv(Msg.CONV_ACK));
                    }
                    boolean synced = acks.size() >= syncParticipants.size() || now - phaseStart > 3000;
                    if (acks.size() < syncParticipants.size() && now - phaseStart > 3000) Metrics.inc("env.sync_timeouts");
                    long remaining = tickMs - (now - phaseStart);
                    if (remaining > 0) block(remaining);
                    else if (!synced) block(10);
                    else { acks.clear(); phase = SEND_TICK; }
                    break;
                default:
                    break;
            }
        }

        private void broadcastTick() {
            List<Object> list = new ArrayList<>();
            for (Map.Entry<String, DroneView> e : drones.entrySet()) {
                DroneView v = e.getValue();
                list.add(Json.obj("name", e.getKey(), "pos", v.pos.toJson(), "state", v.state,
                        "priority", (long) v.priority, "path", v.path));
            }
            WeatherEvent w = activeEvent();
            Map<String, Object> weather = w == null ? Json.obj("type", "CLEAR")
                    : Json.obj("type", w.type, "intensity", w.intensity, "end", (long) (w.start + w.duration));
            ACLMessage t = Msg.create(ACLMessage.INFORM, Msg.CONV_TICK,
                    Json.obj("tick", (long) tick, "drones", list, "weather", weather));
            for (DroneView v : drones.values()) t.addReceiver(v.aid);
            Msg.send(myAgent, t);
        }

        /** Arbitrage : exclusion mutuelle sur les cases, drones servis par ordre de priorité. */
        private void resolveActions() {
            List<DroneView> movers = new ArrayList<>();
            Map<Position, String> occupied = new HashMap<>();
            Map<String, Map<String, Object>> contents = new HashMap<>();
            for (Map.Entry<String, DroneView> e : drones.entrySet()) occupied.put(e.getValue().pos, e.getKey());

            for (Map.Entry<String, DroneView> e : drones.entrySet()) {
                DroneView v = e.getValue();
                v.requested = v.pos;
                v.blockedBy = "";
                ACLMessage req = requests.get(e.getKey());
                if (req == null) continue;
                Map<String, Object> c = Msg.content(req);
                contents.put(e.getKey(), c);
                v.battery = Json.getDouble(c, "battery", v.battery);
                v.water = Json.getDouble(c, "water", v.water);
                v.state = Json.getString(c, "state", v.state);
                v.task = Json.getString(c, "task", "");
                v.priority = Json.getInt(c, "priority", 0);
                v.airborne = Json.getBool(c, "airborne", true);
                v.path = Json.getList(c, "path");
                if ("move".equals(Json.getString(c, "action", "stay")) && c.get("to") != null) {
                    v.requested = Position.fromJson(c.get("to"));
                }
                if (!v.requested.equals(v.pos)) movers.add(v);
            }
            movers.sort((a, b) -> a.priority != b.priority ? Integer.compare(b.priority, a.priority)
                    : a.aid.getLocalName().compareTo(b.aid.getLocalName()));

            Set<Position> reserved = new HashSet<>();
            Set<DroneView> granted = new HashSet<>();
            boolean changed = true;
            while (changed) { // plusieurs passes : un drone peut suivre un drone qui libère sa case
                changed = false;
                for (DroneView v : movers) {
                    if (granted.contains(v)) continue;
                    Position to = v.requested;
                    if (!map.isWalkable(to) || !to.isAdjacent(v.pos)) continue;
                    if (occupied.containsKey(to) || reserved.contains(to)) continue;
                    occupied.remove(v.pos);
                    occupied.put(to, v.aid.getLocalName());
                    reserved.add(to);
                    v.pos = to;
                    granted.add(v);
                    changed = true;
                }
            }

            WeatherEvent w = activeEvent();
            boolean hazard = w != null && EnvironmentProfile.isFlightHazard(w.type);
            for (Map.Entry<String, DroneView> e : drones.entrySet()) {
                DroneView v = e.getValue();
                ACLMessage req = requests.get(e.getKey());
                if (req == null) continue;
                Map<String, Object> c = contents.get(e.getKey());
                String action = Json.getString(c, "action", "stay");
                if (hazard && v.airborne) Metrics.inc("drone.storm_exposure");

                if ("move".equals(action) && !granted.contains(v)) {
                    String by = occupied.getOrDefault(v.requested, "");
                    if (by.isEmpty() && reserved.contains(v.requested)) by = "reserved";
                    if (!map.isWalkable(v.requested)) by = "obstacle";
                    v.blockedBy = by;
                    Metrics.inc("env.refused");
                    Msg.send(myAgent, Msg.reply(req, ACLMessage.REFUSE,
                            Json.obj("ok", false, "pos", v.pos.toJson(), "blockedBy", by, "tick", (long) tick)));
                    continue;
                }
                Map<String, Object> res = Json.obj("ok", true, "pos", v.pos.toJson(), "tick", (long) tick);
                if ("clean".equals(action)) {
                    String sid = Json.getString(c, "string", "");
                    FarmMap.PanelString ps = map.string(sid);
                    if (ps != null && ps.service.equals(v.pos) && dirt.containsKey(sid)) {
                        // sous une tempête de sable ou une chute de neige, le dépôt se reforme aussitôt :
                        // le nettoyage est presque inefficace (eau et énergie gaspillées)
                        boolean futile = w != null && ("SANDSTORM".equals(w.type) || "SNOWFALL".equals(w.type));
                        double d = Math.max(0, dirt.get(sid) - (futile ? 0.04 : 0.15));
                        dirt.put(sid, d);
                        Metrics.inc("water.used");
                        if (w != null && ("SANDSTORM".equals(w.type) || "SNOWFALL".equals(w.type))) {
                            Metrics.inc("water.wasted");
                        }
                        res.put("dirt", Math.round(d * 1000) / 1000.0);
                    } else {
                        res.put("ok", false);
                        res.put("error", "pas sur la case de service de " + sid);
                    }
                }
                Msg.send(myAgent, Msg.reply(req, ACLMessage.INFORM, res));
            }
            Set<Position> seen = new HashSet<>();
            for (DroneView v : drones.values()) if (!seen.add(v.pos)) Metrics.inc("env.collisions");
            detectDeadlocks();
        }

        /** Graphe d'attente : un cycle A->B->...->A est un interblocage. */
        private void detectDeadlocks() {
            Set<String> cyclesNow = new HashSet<>();
            for (String start : drones.keySet()) {
                List<String> chain = new ArrayList<>();
                String cur = start;
                while (cur != null && drones.containsKey(cur) && !chain.contains(cur)) {
                    chain.add(cur);
                    String nxt = drones.get(cur).blockedBy;
                    cur = nxt == null || nxt.isEmpty() ? null : nxt;
                }
                if (cur != null && chain.contains(cur)) {
                    TreeSet<String> cyc = new TreeSet<>(chain.subList(chain.indexOf(cur), chain.size()));
                    cyclesNow.add(String.join("+", cyc));
                }
            }
            for (String c : cyclesNow) {
                if (!activeCycles.contains(c)) {
                    Metrics.inc("env.deadlocks");
                    EventLog.log(getLocalName(), "INTERBLOCAGE détecté entre " + c.replace("+", ", ")
                            + " (résolution laissée aux drones)");
                }
            }
            activeCycles = cyclesNow;
        }

        /** Salissure, météo et production électrique pour ce pas de temps. */
        private void updateFarmPhysics() {
            WeatherEvent w = activeEvent();
            double irrFactor = 1.0;
            if (w != null) {
                if (!w.applied) {
                    w.applied = true;
                    EventLog.log(getLocalName(), "MÉTÉO : début de l'événement " + w.type
                            + " (durée " + w.duration + " ticks, intensité " + w.intensity + ")");
                    if ("BIRDS".equals(w.type)) {
                        for (Object t : w.targets) {
                            String sid = t.toString();
                            if (dirt.containsKey(sid)) dirt.put(sid, Math.min(1, dirt.get(sid) + 0.55 * w.intensity));
                        }
                    }
                }
                switch (w.type) {
                    case "SANDSTORM": irrFactor = 0.35; break;
                    case "SNOWFALL": irrFactor = 0.3; break;
                    case "FOG": irrFactor = 0.45; break;
                    default: break;
                }
            }
            double irr = FarmMap.irradiance(tick) * irrFactor;
            double produced = 0, potential = 0, effSum = 0;
            boolean csp = cfg.env.isCsp();
            for (FarmMap.PanelString s : map.getStrings()) {
                double add = cfg.env.dustRate * s.exposure * (0.5 + rnd.nextDouble());
                if (w != null) {
                    if ("SANDSTORM".equals(w.type)) add += 0.012 * w.intensity * s.exposure;
                    if ("SNOWFALL".equals(w.type)) add += 0.014 * w.intensity;
                    if ("GUST".equals(w.type)) add += 0.003 * w.intensity * s.exposure; // embruns salés
                    if ("FOG".equals(w.type)) add += 0.004 * w.intensity; // l'humidité colle la poussière
                }
                double d = Math.min(1.0, dirt.get(s.id) + add);
                dirt.put(s.id, d);
                // un miroir sale réfléchit encore moins bien qu'un panneau sale ne convertit
                double eff = 1.0 - (csp ? 0.95 : 0.9) * d;
                effSum += eff;
                produced += s.capacityKw * irr * eff;
                potential += s.capacityKw * irr;
            }
            if (csp) {
                // CSP : chaleur collectée -> cuve de sels fondus -> turbine (puissance lissée, production après le pic)
                storage = Math.min(storageMax, storage + produced * CSP_THERMAL_EFF);
                storageClean = Math.min(storageMax, storageClean + potential * CSP_THERMAL_EFF);
                double out = Math.min(storage, turbineKw);
                double outClean = Math.min(storageClean, turbineKw);
                storage -= out;
                storageClean -= outClean;
                produced = out;
                potential = outClean;
            }
            currentPowerKw = produced;
            // 1 tick = 1 minute : énergie (Wh) = puissance (kW) * 1000 / 60
            Metrics.add("farm.produced_wh", Math.round(produced * 1000 / 60.0));
            Metrics.add("farm.potential_wh", Math.round(potential * 1000 / 60.0));
            Metrics.add("farm.eff_milli", Math.round(1000 * effSum / map.getStrings().size()));
            Metrics.inc("farm.ticks");
        }

        private void sendSnapshot() {
            if (tick % 50 == 0) observers = Msg.search(myAgent, Msg.SVC_OBSERVER);
            if (observers.isEmpty()) return;
            List<Object> dl = new ArrayList<>();
            for (Map.Entry<String, DroneView> e : drones.entrySet()) {
                DroneView v = e.getValue();
                dl.add(Json.obj("name", e.getKey(), "pos", v.pos.toJson(),
                        "battery", Math.round(v.battery * 10) / 10.0, "water", Math.round(v.water * 10) / 10.0,
                        "state", v.state, "task", v.task, "blockedBy", v.blockedBy, "airborne", v.airborne));
            }
            List<Object> sl = new ArrayList<>();
            for (FarmMap.PanelString s : map.getStrings()) {
                sl.add(Json.obj("id", s.id, "zone", s.zone, "dirt", Math.round(dirt.get(s.id) * 1000) / 1000.0));
            }
            WeatherEvent w = activeEvent();
            ACLMessage snap = Msg.create(ACLMessage.INFORM, Msg.CONV_SNAPSHOT, Json.obj(
                    "tick", (long) tick, "maxTicks", (long) cfg.ticks, "env", cfg.env.name(),
                    "drones", dl, "strings", sl,
                    "weather", w == null ? "CLEAR" : w.type,
                    "powerKw", Math.round(currentPowerKw * 100) / 100.0,
                    "irradiance", Math.round(FarmMap.irradiance(tick) * 1000) / 1000.0,
                    "storagePct", cfg.env.isCsp() ? Math.round(1000 * storage / storageMax) / 10.0 : -1.0,
                    "deadlocks", new ArrayList<Object>(activeCycles), "kpis", Metrics.kpis()));
            for (AID o : observers) snap.addReceiver(o);
            Msg.send(myAgent, snap);
        }
    }

    private void endSimulation() {
        finished = true;
        EventLog.log(getLocalName(), "=== FIN DE LA SIMULATION (" + cfg.ticks + " ticks) ===");
        System.out.println("\n===== RÉSULTATS [" + cfg.label + "] " + cfg + " =====\n" + Metrics.summary() + "\n");
        ACLMessage end = Msg.create(ACLMessage.INFORM, Msg.CONV_END, Json.obj("tick", (long) tick));
        for (DroneView v : drones.values()) end.addReceiver(v.aid);
        for (AID o : observers) end.addReceiver(o);
        Msg.send(this, end);
        if (cfg.csv != null) {
            Metrics.appendCsv(cfg.csv, Metrics.csvRow(cfg.label, cfg.env.name(), cfg.strategy.name(),
                    cfg.supervisor.name(), cfg.seed, cfg.drones, cfg.ticks, cfg.architecture.name()));
        }
        if (!cfg.gui && !cfg.web) {
            new Thread(() -> {
                try { Thread.sleep(cfg.record != null ? 2500 : 400); } catch (InterruptedException ignored) { }
                System.exit(0);
            }).start();
        }
    }

    @Override
    protected void takeDown() {
        Msg.deregister(this);
    }
}
