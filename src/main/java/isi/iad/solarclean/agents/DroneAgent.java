package isi.iad.solarclean.agents;

import isi.iad.solarclean.SimConfig;
import isi.iad.solarclean.model.CleaningTask;
import isi.iad.solarclean.model.FarmMap;
import isi.iad.solarclean.model.PathFinder;
import isi.iad.solarclean.model.Position;
import isi.iad.solarclean.util.EventLog;
import isi.iad.solarclean.util.Json;
import isi.iad.solarclean.util.Metrics;
import isi.iad.solarclean.util.Msg;
import jade.core.AID;
import jade.core.Agent;
import jade.core.behaviours.CyclicBehaviour;
import jade.domain.FIPAAgentManagement.FailureException;
import jade.domain.FIPAAgentManagement.NotUnderstoodException;
import jade.domain.FIPAAgentManagement.RefuseException;
import jade.domain.FIPANames;
import jade.lang.acl.ACLMessage;
import jade.lang.acl.MessageTemplate;
import jade.proto.ContractNetResponder;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * <b>Agent Drone nettoyeur</b> — architecture <b>hybride à couches</b> :
 * <ul>
 *   <li><b>Couche réactive</b> (à chaque tick) : perception locale (rayon {@value #PERCEPTION}),
 *       évitement des autres drones (pénalités dans A*), atterrissage d'urgence,
 *       pas de côté anti-blocage.</li>
 *   <li><b>Couche délibérative</b> : planification de chemin A*, gestion d'une file de
 *       tâches, estimation de coûts pour les enchères, gestion des ressources
 *       (batterie, eau) et décision d'aller à une station.</li>
 *   <li><b>Couche sociale</b> : Contract Net (participant), négociation de priorité
 *       pour sortir des interblocages (PROPOSE / ACCEPT / REJECT), réservation d'un
 *       créneau de station (QUERY_REF / REQUEST / INFORM), obéissance au superviseur.</li>
 * </ul>
 */
public class DroneAgent extends Agent {

    public enum State { IDLE, TO_TASK, CLEANING, NEED_DOCK, TO_DOCK, DOCKED, HOLD, CRASHED }

    private static final int PERCEPTION = 4;
    private static final int MAX_QUEUE = 2;

    private SimConfig cfg;
    private FarmMap map;
    private Random rnd;

    // --- état interne (croyances) ---
    private Position pos;
    private Position home;
    private double battery;
    private double batteryCap;
    private double water;
    private State state = State.IDLE;
    private final LinkedList<CleaningTask> queue = new LinkedList<>();
    private CleaningTask current;
    private int cleaningTicks = 0;
    private boolean airborne = false;
    private int tick = 0;
    private String weather = "CLEAR";
    private double weatherIntensity = 1;
    private List<Position> plannedPath = new ArrayList<>();
    private String lastAction = "stay";
    private Position lastTarget;

    // perception des autres drones
    private final Map<String, Position> others = new HashMap<>();
    private final Map<String, String> othersState = new HashMap<>();
    private final Map<String, List<Position>> othersPath = new HashMap<>();

    // interblocage
    private String blockedBy = "";
    private int blockedCount = 0;
    private int yieldTicks = 0;
    private final Set<Position> yieldAvoid = new HashSet<>();
    private final Map<String, Integer> lastNegotiation = new HashMap<>();
    private final Set<Position> forbidden = new HashSet<>();

    // station
    private enum DockPhase { NONE, QUERYING, WAITING, GRANTED }
    private DockPhase dockPhase = DockPhase.NONE;
    private final Map<AID, Map<String, Object>> dockOffers = new HashMap<>();
    private int dockQueryTick = 0;
    private AID dockStation;
    private Position dockPos;
    private List<AID> docks = new ArrayList<>();

    // supervision
    private int holdUntil = -1;
    private boolean forcedDock = false;

    private AID env;
    private AID coordinator;

    @Override
    protected void setup() {
        cfg = (SimConfig) getArguments()[0];
        int index = (Integer) getArguments()[1];
        map = new FarmMap(cfg.env);
        rnd = new Random(cfg.seed * 101 + index);
        home = map.getParkings().get(index % map.getParkings().size());
        pos = home;
        batteryCap = cfg.effectiveBattery();
        battery = batteryCap * (0.65 + 0.35 * rnd.nextDouble());
        water = cfg.waterCapacity;
        Msg.register(this, getLocalName(), Msg.SVC_DRONE);

        addBehaviour(new jade.core.behaviours.WakerBehaviour(this, 300) {
            @Override
            protected void onWake() {
                env = Msg.search(myAgent, Msg.SVC_ENV).get(0);
                Msg.send(myAgent, Msg.create(ACLMessage.INFORM, Msg.CONV_REGISTER,
                        Json.obj("pos", pos.toJson(), "battery", battery, "water", water), env));
            }
        });
        // les comportements "sociaux" sont ajoutés avant la boucle de tick pour être servis en premier
        addBehaviour(new YieldNegotiation());
        addBehaviour(new DockDialogue());
        addBehaviour(new SupervisionServer());
        addBehaviour(new CleaningContractResponder());
        addBehaviour(new DirectAssignServer());
        addBehaviour(new ResultHandler());
        addBehaviour(new TickHandler());
        addBehaviour(new CyclicBehaviour(this) { // fin de simulation / AGREE d'enregistrement
            @Override
            public void action() {
                ACLMessage m = receive(MessageTemplate.or(Msg.conv(Msg.CONV_END), Msg.conv(Msg.CONV_REGISTER)));
                if (m == null) block();
            }
        });
    }

    /* ======================================================================= */
    /*                       Cycle perception -> décision -> action             */
    /* ======================================================================= */

    private class TickHandler extends CyclicBehaviour {
        TickHandler() { super(DroneAgent.this); }

        @Override
        public void action() {
            ACLMessage m = receive(Msg.conv(Msg.CONV_TICK));
            if (m == null) { block(); return; }
            Map<String, Object> c = Msg.content(m);
            tick = Json.getInt(c, "tick", tick);
            Map<String, Object> w = Json.getObj(c, "weather");
            weather = Json.getString(w, "type", "CLEAR");
            weatherIntensity = Json.getDouble(w, "intensity", 1);
            perceive(Json.getList(c, "drones"));
            Map<String, Object> act = decide();
            act.put("tick", (long) tick);
            act.put("battery", Math.round(battery * 10) / 10.0);
            act.put("water", water);
            act.put("state", state.name());
            act.put("task", current != null ? current.stringId : "");
            act.put("priority", (long) priority());
            act.put("airborne", airborne);
            List<Object> p = new ArrayList<>();
            for (int i = 1; i < Math.min(4, plannedPath.size()); i++) p.add(plannedPath.get(i).toJson());
            act.put("path", p);
            ACLMessage req = Msg.reply(m, ACLMessage.REQUEST, act);
            req.setConversationId(Msg.CONV_MOVE);
            req.clearAllReceiver();
            req.addReceiver(env);
            Msg.send(myAgent, req);
        }
    }

    /** Perception locale : seuls les drones à distance ≤ PERCEPTION sont pris en compte. */
    private void perceive(List<Object> drones) {
        others.clear();
        othersState.clear();
        othersPath.clear();
        for (Object o : drones) {
            @SuppressWarnings("unchecked")
            Map<String, Object> d = (Map<String, Object>) o;
            String n = Json.getString(d, "name", "");
            if (n.equals(getLocalName())) continue;
            Position p = Position.fromJson(d.get("pos"));
            if (p.manhattan(pos) > PERCEPTION) continue;
            others.put(n, p);
            othersState.put(n, Json.getString(d, "state", ""));
            List<Position> path = new ArrayList<>();
            for (Object q : Json.getList(d, "path")) path.add(Position.fromJson(q));
            othersPath.put(n, path);
        }
    }

    /** Priorité de passage (utilisée par l'environnement et lors des négociations). */
    private int priority() {
        int p;
        switch (state) {
            case CRASHED: return 0;
            case DOCKED: p = 100; break;
            case CLEANING: p = 80; break;
            case TO_DOCK: case NEED_DOCK:
                if (dockPhase == DockPhase.GRANTED) p = 95;                 // place obtenue : passe devant
                else if (!airborne) p = 30;                                 // posé en file d'attente
                else p = battery < 0.25 * batteryCap ? 85 : 55;
                break;
            case TO_TASK: p = current != null && current.urgent ? 60 : 40; break;
            case HOLD: p = 8; break;
            default: p = 10;
        }
        return p + Math.min(15, blockedCount * 3); // vieillissement : évite la famine
    }

    private double hazardFactor() {
        switch (weather) {
            case "SANDSTORM": return 3.0 * weatherIntensity;
            case "SNOWFALL": return 2.0 * weatherIntensity;
            case "GUST": return 2.5 * weatherIntensity;
            case "FOG": return 1.8 * weatherIntensity; // vol lent et prudent sans visibilité
            default: return 1.0;
        }
    }

    private double flightFactor() {
        return cfg.env.flightEnergyFactor * hazardFactor();
    }

    /** Énergie (approx.) nécessaire pour faire une tâche puis rejoindre une station. */
    private double energyFor(Position from, CleaningTask t) {
        int d1 = PathFinder.distance(map, from, t.service);
        int d2 = PathFinder.distance(map, t.service, map.nearestDock(t.service));
        int clean = CleaningTask.estimatedCleaningTicks(t.dirt);
        return (d1 + d2 + 0.8 * clean) * cfg.env.flightEnergyFactor * 1.25 + 8;
    }

    private double reserveToDock() {
        return PathFinder.distance(map, pos, map.nearestDock(pos)) * flightFactor() * 1.3 + 5;
    }

    /** Couche de décision : choisit l'action du tick (move / clean / stay). */
    private Map<String, Object> decide() {
        if (state == State.CRASHED) { airborne = false; return stay(); }

        // --- ordres du superviseur : maintien au sol jusqu'à la fin de l'alerte ---
        if (holdUntil >= tick && state != State.DOCKED && state != State.TO_DOCK) {
            if (state == State.CLEANING && current != null) { queue.addFirst(current); current = null; }
            if (state == State.TO_TASK && current != null) { queue.addFirst(current); current = null; }
            if (state != State.HOLD) {
                EventLog.log(getLocalName(), "Mise à l'abri (ordre du superviseur) jusqu'à t=" + holdUntil);
                state = State.HOLD;
            }
        }
        if (state == State.HOLD) {
            if (holdUntil < tick) {
                state = State.IDLE;
                EventLog.log(getLocalName(), "Fin de l'alerte : reprise des tâches");
            } else if (map.getDocks().contains(pos)) {
                airborne = true;            // libérer la station pour les autres drones
                return moveTowards(home);
            } else if (dockPhase == DockPhase.GRANTED && PathFinder.distance(map, pos, dockPos) <= 5) {
                state = State.NEED_DOCK;    // créneau obtenu et station toute proche : elle sert d'abri
                return goDock();
            } else {
                // sinon on se pose : voler vers une station lointaine pendant l'alerte coûte plus que d'attendre
                return land();
            }
        }

        // --- couche réactive : sécurité batterie ---
        boolean critical = battery < reserveToDock();
        if (critical && EnvLike.hazard(weather) && state != State.DOCKED) {
            // couche réactive : atterrissage d'urgence en pleine intempérie, on repartira au retour du calme
            if (airborne) EventLog.log(getLocalName(), "Atterrissage d'urgence (" + weather + ", batterie " + Math.round(battery) + ")");
            if (state == State.CLEANING && current != null) { queue.addFirst(current); current = null; state = State.IDLE; }
            return land();
        }
        if (critical && state != State.DOCKED && state != State.TO_DOCK && state != State.NEED_DOCK) {
            EventLog.log(getLocalName(), String.format("Batterie critique (%.0f) : direction station", battery));
            if (current != null && state == State.CLEANING) { queue.addFirst(current); current = null; }
            else if (current != null) { queue.addFirst(current); current = null; }
            state = State.NEED_DOCK;
        }

        // engagement pris lors d'une négociation : s'écarter passe avant tout le reste
        if (yieldTicks > 0 && state != State.CLEANING && state != State.DOCKED) {
            airborne = true;
            Map<String, Object> y = yieldStep();
            if (y != null) return y;
        }

        switch (state) {
            case DOCKED:
                return docked();
            case NEED_DOCK:
            case TO_DOCK:
                return goDock();
            case CLEANING:
                return cleanStep();
            case TO_TASK:
                if (pos.equals(current.service)) {
                    state = State.CLEANING;
                    cleaningTicks = 0;
                    return cleanStep();
                }
                return moveTowards(current.service);
            case IDLE:
            default:
                if (forcedDock) { state = State.NEED_DOCK; return goDock(); }
                if (!queue.isEmpty()) {
                    CleaningTask next = queue.peekFirst();
                    if (battery < energyFor(pos, next) || water < CleaningTask.estimatedCleaningTicks(next.dirt)) {
                        state = State.NEED_DOCK;
                        return goDock();
                    }
                    current = queue.pollFirst();
                    state = State.TO_TASK;
                    EventLog.log(getLocalName(), "Départ vers " + current + " en " + current.service);
                    return moveTowards(current.service);
                }
                // inactif : retour à l'aire de repos et atterrissage (économie d'énergie)
                if (battery < 0.45 * batteryCap || water < cfg.waterCapacity * 0.3) {
                    state = State.NEED_DOCK;
                    return goDock();
                }
                if (!pos.equals(home)) return moveTowards(home);
                return land();
        }
    }

    private Map<String, Object> stay() {
        lastAction = "stay";
        lastTarget = pos;
        plannedPath = new ArrayList<>();
        return Json.obj("action", "stay");
    }

    private Map<String, Object> land() {
        airborne = false;
        return stay();
    }

    private Map<String, Object> cleanStep() {
        airborne = true;
        if (water < 1) {
            EventLog.log(getLocalName(), "Réservoir vide pendant " + current + " : direction station");
            queue.addFirst(current);
            current = null;
            state = State.NEED_DOCK;
            return goDock();
        }
        lastAction = "clean";
        lastTarget = pos;
        plannedPath = new ArrayList<>();
        return Json.obj("action", "clean", "string", current.stringId);
    }

    private Map<String, Object> docked() {
        airborne = false;
        battery = Math.min(batteryCap, battery + 8);
        water = Math.min(cfg.waterCapacity, water + 6);
        if (battery >= 0.95 * batteryCap && water >= cfg.waterCapacity) {
            Msg.send(this, Msg.create(ACLMessage.INFORM, Msg.CONV_DOCK, Json.obj("cmd", "release"), dockStation));
            EventLog.log(getLocalName(), "Recharge terminée à " + dockStation.getLocalName());
            dockPhase = DockPhase.NONE;
            dockStation = null;
            forcedDock = false;
            state = State.IDLE;
            Metrics.inc("drone.charges");
        }
        return stay();
    }

    /** Négociation d'un créneau de station puis déplacement vers celle-ci. */
    private Map<String, Object> goDock() {
        switch (dockPhase) {
            case NONE:
                if (docks.isEmpty()) docks = Msg.search(this, Msg.SVC_DOCK);
                dockOffers.clear();
                ACLMessage q = Msg.create(ACLMessage.QUERY_REF, Msg.CONV_DOCK,
                        Json.obj("cmd", "queue-status", "pos", pos.toJson()));
                for (AID d : docks) q.addReceiver(d);
                Msg.send(this, q);
                dockPhase = DockPhase.QUERYING;
                dockQueryTick = tick;
                return hover();
            case QUERYING:
                if (dockOffers.size() >= docks.size() || tick - dockQueryTick > 3) chooseDock();
                return hover();
            case WAITING:
                // file d'attente : on s'approche puis on se pose près de la station
                int dd = PathFinder.distance(map, pos, dockPos);
                if (dd <= 4 && dd >= 2) return land(); // on ne se pose pas juste devant l'entrée de la station
                state = State.TO_DOCK;
                return moveTowards(dockPos);
            case GRANTED:
            default:
                state = State.TO_DOCK;
                if (pos.equals(dockPos)) {
                    state = State.DOCKED;
                    EventLog.log(getLocalName(), "Arrivé à la station " + dockStation.getLocalName());
                    return docked();
                }
                return moveTowards(dockPos);
        }
    }

    private void chooseDock() {
        AID best = null;
        double bestCost = Double.MAX_VALUE;
        for (Map.Entry<AID, Map<String, Object>> e : dockOffers.entrySet()) {
            Position p = Position.fromJson(e.getValue().get("pos"));
            int dist = PathFinder.distance(map, pos, p);
            // contrainte de faisabilité : la station doit être atteignable avec la batterie restante
            boolean reachable = dist * cfg.env.flightEnergyFactor * 1.3 + 3 < battery;
            double cost = dist + 14 * Json.getInt(e.getValue(), "queue", 0) + (reachable ? 0 : 1000 + dist);
            if (cost < bestCost) { bestCost = cost; best = e.getKey(); }
        }
        if (best == null) { dockPhase = DockPhase.NONE; return; }
        dockStation = best;
        dockPos = Position.fromJson(dockOffers.get(best).get("pos"));
        boolean urgent = battery < 0.25 * batteryCap;
        Msg.send(this, Msg.create(ACLMessage.REQUEST, Msg.CONV_DOCK, Json.obj("cmd", "reserve", "urgent", urgent), best));
        dockPhase = DockPhase.WAITING;
    }

    /** Attente sur place : en vol stationnaire, ou posé si la météo est dangereuse. */
    private Map<String, Object> hover() {
        if (EnvLike.hazard(weather)) airborne = false;
        return stay();
    }

    /** Déplacement d'une case vers la cible (A* + évitement réactif + gestion des blocages). */
    private Map<String, Object> moveTowards(Position goal) {
        airborne = true;
        if (yieldTicks > 0) {
            Map<String, Object> y = yieldStep();
            if (y != null) return y;
        }
        Map<Position, Integer> extra = new HashMap<>();
        for (Map.Entry<String, Position> e : others.entrySet()) {
            String st = othersState.getOrDefault(e.getKey(), "");
            boolean parked = "CLEANING".equals(st) || "DOCKED".equals(st) || "CRASHED".equals(st) || "HOLD".equals(st);
            extra.merge(e.getValue(), parked ? 25 : 6, Integer::sum);
            for (Position p : othersPath.getOrDefault(e.getKey(), new ArrayList<>())) extra.merge(p, 2, Integer::sum);
        }
        if (!blockedBy.isEmpty() && others.containsKey(blockedBy)) extra.merge(others.get(blockedBy), 10, Integer::sum);
        plannedPath = PathFinder.aStar(map, pos, goal, extra, forbidden);
        if (plannedPath.size() < 2) {
            forbidden.clear();
            return stay();
        }
        // pas de côté aléatoire si bloqué très longtemps (anti-livelock)
        if (blockedCount >= 10) {
            blockedCount = 0;
            Position side = freeNeighbour(new HashSet<>());
            if (side != null) return moveTo(side);
        }
        return moveTo(plannedPath.get(1));
    }

    private Map<String, Object> moveTo(Position next) {
        lastAction = "move";
        lastTarget = next;
        return Json.obj("action", "move", "to", next.toJson());
    }

    /** Cession de passage : s'écarter des cases que l'autre drone veut emprunter. */
    private Map<String, Object> yieldStep() {
        yieldTicks--;
        if (!yieldAvoid.contains(pos)) return hoverInPlace();
        // recherche en largeur de la case libre la plus proche hors des cases à éviter
        ArrayDeque<Position> q = new ArrayDeque<>();
        Map<Position, Position> parent = new HashMap<>();
        q.add(pos);
        parent.put(pos, pos);
        Position target = null;
        while (!q.isEmpty() && target == null) {
            Position c = q.poll();
            for (Position n : c.neighbours()) {
                if (!map.isWalkable(n) || parent.containsKey(n) || others.containsValue(n)) continue;
                if (n.manhattan(pos) > 6) continue;
                parent.put(n, c);
                if (!yieldAvoid.contains(n)) { target = n; break; }
                q.add(n);
            }
        }
        if (target == null) return null; // impossible de s'écarter : on reprend la planification normale
        Position step = target;
        while (!parent.get(step).equals(pos)) step = parent.get(step);
        plannedPath = new ArrayList<>(List.of(pos, step));
        return moveTo(step);
    }

    private Map<String, Object> hoverInPlace() {
        plannedPath = new ArrayList<>();
        return stay();
    }

    private Position freeNeighbour(Set<Position> avoid) {
        List<Position> cand = new ArrayList<>();
        for (Position n : pos.neighbours()) {
            if (map.isWalkable(n) && !others.containsValue(n) && !avoid.contains(n)) cand.add(n);
        }
        return cand.isEmpty() ? null : cand.get(rnd.nextInt(cand.size()));
    }

    /* ======================================================================= */
    /*                 Résultat de l'action (réponse de l'environnement)        */
    /* ======================================================================= */

    private class ResultHandler extends CyclicBehaviour {
        ResultHandler() { super(DroneAgent.this); }

        @Override
        public void action() {
            ACLMessage m = receive(MessageTemplate.and(Msg.conv(Msg.CONV_MOVE),
                    MessageTemplate.or(MessageTemplate.MatchPerformative(ACLMessage.INFORM),
                            MessageTemplate.MatchPerformative(ACLMessage.REFUSE))));
            if (m == null) { block(); return; }
            Map<String, Object> c = Msg.content(m);
            Position newPos = Position.fromJson(c.get("pos"));
            boolean moved = !newPos.equals(pos);
            pos = newPos;
            // consommation d'énergie
            double cost;
            if (!airborne) cost = 0;
            else if (moved) cost = 1.0 * flightFactor();
            else if ("clean".equals(lastAction)) cost = 0.8 * flightFactor();
            else cost = 0.4 * flightFactor();
            battery -= cost;
            Metrics.add("drone.energy_d", Math.round(cost * 10));
            if (moved) Metrics.inc("drone.moves");

            if (m.getPerformative() == ACLMessage.REFUSE) {
                String by = Json.getString(c, "blockedBy", "");
                if (by.equals(blockedBy)) blockedCount++;
                else { blockedBy = by; blockedCount = 1; }
                if ("CRASHED".equals(othersState.get(by)) && lastTarget != null) forbidden.add(lastTarget);
                maybeNegotiate();
            } else {
                if (moved) { blockedBy = ""; blockedCount = 0; }
                if ("clean".equals(lastAction) && current != null && Json.getBool(c, "ok", false)) {
                    water -= 1;
                    cleaningTicks++;
                    double d = Json.getDouble(c, "dirt", 0);
                    if (d <= 0.03 || cleaningTicks > 12) finishTask(d);
                } else if ("clean".equals(lastAction) && current != null) {
                    state = State.TO_TASK; // pas (encore) sur la case de service
                }
            }
            if (battery <= 0 && state != State.CRASHED) crash();
        }
    }

    private void finishTask(double dirtLeft) {
        EventLog.log(getLocalName(), "Nettoyage terminé : " + current + String.format(" (reste %.0f %%)", dirtLeft * 100));
        Msg.send(this, Msg.create(ACLMessage.INFORM, Msg.CONV_TASK_DONE,
                Json.obj("task", current.toJson(), "tick", (long) tick, "dirtLeft", dirtLeft), coordinator()));
        current = null;
        state = State.IDLE;
    }

    private void crash() {
        battery = 0;
        state = State.CRASHED;
        airborne = false;
        Metrics.inc("drone.failures");
        EventLog.log(getLocalName(), "PANNE DE BATTERIE : drone immobilisé !");
        List<Object> tasks = new ArrayList<>();
        if (current != null) tasks.add(current.toJson());
        for (CleaningTask t : queue) tasks.add(t.toJson());
        current = null;
        queue.clear();
        if (!tasks.isEmpty()) {
            Msg.send(this, Msg.create(ACLMessage.INFORM, Msg.CONV_RELEASE, Json.obj("tasks", tasks), coordinator()));
        }
    }

    private AID coordinator() {
        if (coordinator == null) {
            List<AID> l = Msg.search(this, Msg.SVC_COORDINATOR);
            if (!l.isEmpty()) coordinator = l.get(0);
        }
        return coordinator;
    }

    /* ======================================================================= */
    /*              Résolution décentralisée des interblocages                   */
    /* ======================================================================= */

    /** Après 2 refus consécutifs causés par le même drone : proposition de négociation. */
    private void maybeNegotiate() {
        if (blockedCount < 2 || !others.containsKey(blockedBy)) return;
        int last = lastNegotiation.getOrDefault(blockedBy, -100);
        if (tick - last < 6) return;
        lastNegotiation.put(blockedBy, tick);
        Metrics.inc("drone.negotiations");
        List<Object> myPath = new ArrayList<>();
        myPath.add(pos.toJson());
        for (int i = 1; i < Math.min(5, plannedPath.size()); i++) myPath.add(plannedPath.get(i).toJson());
        ACLMessage p = Msg.create(ACLMessage.PROPOSE, Msg.CONV_YIELD,
                Json.obj("priority", (long) priority(), "path", myPath, "tick", (long) tick),
                new AID(blockedBy, AID.ISLOCALNAME));
        Msg.send(this, p);
        EventLog.log(getLocalName(), "Bloqué par " + blockedBy + " -> PROPOSE négociation (priorité " + priority() + ")");
    }

    /** Vrai si "moi" (prio a, nom na) doit céder face à (prio b, nom nb). */
    private static boolean shouldYield(int a, String na, int b, String nb) {
        return a < b || (a == b && na.compareTo(nb) > 0);
    }

    private void startYield(List<Object> otherPath, Position otherPos) {
        yieldAvoid.clear();
        for (Object o : otherPath) yieldAvoid.add(Position.fromJson(o));
        if (otherPos != null) yieldAvoid.add(otherPos);
        yieldAvoid.add(pos);
        yieldTicks = 4;
        blockedCount = 0;
        Metrics.inc("drone.yields");
        if (state == State.HOLD || (state == State.IDLE && !airborne)) airborne = true; // décollage pour libérer le passage
    }

    private class YieldNegotiation extends CyclicBehaviour {
        YieldNegotiation() { super(DroneAgent.this); }

        @Override
        public void action() {
            ACLMessage m = receive(Msg.conv(Msg.CONV_YIELD));
            if (m == null) { block(); return; }
            Map<String, Object> c = Msg.content(m);
            String other = m.getSender().getLocalName();
            switch (m.getPerformative()) {
                case ACLMessage.PROPOSE: {
                    int theirs = Json.getInt(c, "priority", 0);
                    int mine = priority();
                    boolean iYield = state != State.CRASHED && state != State.CLEANING && state != State.DOCKED
                            && shouldYield(mine, getLocalName(), theirs, other);
                    if (iYield) {
                        startYield(Json.getList(c, "path"), others.get(other));
                        // on mémorise que l'autre a la priorité
                        Msg.send(myAgent, Msg.reply(m, ACLMessage.ACCEPT_PROPOSAL,
                                Json.obj("yielder", getLocalName(), "priority", (long) mine)));
                        EventLog.log(getLocalName(), "Négociation avec " + other + " : je cède le passage ("
                                + mine + " < " + theirs + ")");
                    } else {
                        List<Object> myPath = new ArrayList<>();
                        myPath.add(pos.toJson());
                        for (int i = 1; i < Math.min(5, plannedPath.size()); i++) myPath.add(plannedPath.get(i).toJson());
                        Msg.send(myAgent, Msg.reply(m, ACLMessage.REJECT_PROPOSAL,
                                Json.obj("priority", (long) mine, "path", myPath, "state", state.name())));
                    }
                    break;
                }
                case ACLMessage.REJECT_PROPOSAL: {
                    // l'autre est prioritaire (ou ne peut pas bouger) : c'est à moi de m'écarter
                    String st = Json.getString(c, "state", "");
                    if ("CLEANING".equals(st) || "DOCKED".equals(st) || "CRASHED".equals(st)) {
                        // obstacle durable : on le contourne (case interdite temporairement)
                        Position op = others.get(other);
                        if (op != null) forbidden.add(op);
                    }
                    startYield(Json.getList(c, "path"), others.get(other));
                    EventLog.log(getLocalName(), "Négociation avec " + other + " : refusée, je m'écarte");
                    break;
                }
                case ACLMessage.ACCEPT_PROPOSAL:
                    blockedCount = 0; // l'autre libère le passage
                    break;
                default:
                    break;
            }
        }
    }

    /* ======================================================================= */
    /*                 Contract Net : participant (soumissionnaire)              */
    /* ======================================================================= */

    private class CleaningContractResponder extends ContractNetResponder {
        CleaningContractResponder() {
            super(DroneAgent.this, ContractNetResponder.createMessageTemplate(FIPANames.InteractionProtocol.FIPA_CONTRACT_NET));
        }

        @Override
        protected ACLMessage handleCfp(ACLMessage cfp) throws RefuseException, FailureException, NotUnderstoodException {
            Map<String, Object> c = Msg.content(cfp);
            CleaningTask t = CleaningTask.fromJson(Json.getObj(c, "task"));
            int load = queue.size() + (current != null ? 1 : 0);
            if (state == State.CRASHED || load >= MAX_QUEUE) {
                Metrics.inc("acl.messages");
                throw new RefuseException(state == State.CRASHED ? "hors-service" : "file pleine");
            }
            // estimation du coût (en ticks) pour terminer la tâche
            Position from = pos;
            double eta = 0;
            if (current != null) {
                eta += PathFinder.distance(map, from, current.service) + CleaningTask.estimatedCleaningTicks(current.dirt);
                from = current.service;
            }
            for (CleaningTask q : queue) {
                eta += PathFinder.distance(map, from, q.service) + CleaningTask.estimatedCleaningTicks(q.dirt);
                from = q.service;
            }
            double needed = energyFor(from, t) + (current != null ? energyFor(pos, current) - 8 : 0);
            boolean dockFirst = battery < needed || water < CleaningTask.estimatedCleaningTicks(t.dirt) + 2;
            if (dockFirst) {
                Position d = map.nearestDock(from);
                eta += PathFinder.distance(map, from, d) + 12; // détour + temps de recharge
                from = d;
            }
            eta += PathFinder.distance(map, from, t.service) + CleaningTask.estimatedCleaningTicks(t.dirt);
            if (state == State.HOLD) eta += Math.max(0, holdUntil - tick);
            if (state == State.DOCKED || state == State.TO_DOCK || dockPhase != DockPhase.NONE) eta += 8;

            ACLMessage propose = cfp.createReply();
            propose.setPerformative(ACLMessage.PROPOSE);
            propose.setContent(Json.stringify(Json.obj("cost", Math.round(eta * 10) / 10.0,
                    "battery", Math.round(battery), "water", water, "load", (long) load, "dockFirst", dockFirst)));
            Metrics.inc("acl.messages");
            return propose;
        }

        @Override
        protected ACLMessage handleAcceptProposal(ACLMessage cfp, ACLMessage propose, ACLMessage accept) throws FailureException {
            CleaningTask t = CleaningTask.fromJson(Json.getObj(Msg.content(cfp), "task"));
            if (state == State.CRASHED) throw new FailureException("hors-service");
            queue.add(t);
            EventLog.log(getLocalName(), "Contrat remporté : " + t + " (file : " + queue.size() + ")");
            ACLMessage inform = accept.createReply();
            inform.setPerformative(ACLMessage.INFORM);
            inform.setContent(Json.stringify(Json.obj("accepted", t.id)));
            Metrics.inc("acl.messages");
            return inform;
        }

        @Override
        protected void handleRejectProposal(ACLMessage cfp, ACLMessage propose, ACLMessage reject) {
            // offre non retenue : rien à faire
        }
    }

    /** Stratégies naïves (RANDOM, NEAREST) : affectation imposée par REQUEST. */
    private class DirectAssignServer extends CyclicBehaviour {
        DirectAssignServer() { super(DroneAgent.this); }

        @Override
        public void action() {
            ACLMessage m = receive(Msg.conv(Msg.CONV_ASSIGN, ACLMessage.REQUEST));
            if (m == null) { block(); return; }
            CleaningTask t = CleaningTask.fromJson(Json.getObj(Msg.content(m), "task"));
            if (state == State.CRASHED) {
                Msg.send(myAgent, Msg.reply(m, ACLMessage.REFUSE, Json.obj("reason", "hors-service", "taskId", t.id)));
                return;
            }
            queue.add(t);
            Msg.send(myAgent, Msg.reply(m, ACLMessage.AGREE, Json.obj("task", t.id)));
        }
    }

    /* ======================================================================= */
    /*                         Dialogue avec les stations                        */
    /* ======================================================================= */

    private class DockDialogue extends CyclicBehaviour {
        DockDialogue() { super(DroneAgent.this); }

        @Override
        public void action() {
            ACLMessage m = receive(Msg.conv(Msg.CONV_DOCK));
            if (m == null) { block(); return; }
            Map<String, Object> c = Msg.content(m);
            String kind = Json.getString(c, "kind", "");
            if ("status".equals(kind)) {
                dockOffers.put(m.getSender(), c);
            } else if ("granted".equals(kind) && m.getSender().equals(dockStation)) {
                dockPhase = DockPhase.GRANTED;
            }
        }
    }

    /* ======================================================================= */
    /*                           Ordres du superviseur                           */
    /* ======================================================================= */

    private class SupervisionServer extends CyclicBehaviour {
        SupervisionServer() { super(DroneAgent.this); }

        @Override
        public void action() {
            ACLMessage m = receive(Msg.conv(Msg.CONV_SUPERVISION, ACLMessage.REQUEST));
            if (m == null) { block(); return; }
            Map<String, Object> c = Msg.content(m);
            String cmd = Json.getString(c, "cmd", "");
            switch (cmd) {
                case "hold":
                    holdUntil = Json.getInt(c, "until", tick + 20);
                    // si la batterie est entamée et que l'alerte est longue : profiter de l'arrêt pour recharger
                    if (battery < 0.5 * batteryCap && state != State.DOCKED) forcedDock = true; // rechargera dès la fin de l'alerte
                    break;
                case "resume":
                    holdUntil = -1;
                    break;
                case "go-dock":
                    forcedDock = true;
                    break;
                default:
                    Msg.send(myAgent, Msg.reply(m, ACLMessage.NOT_UNDERSTOOD, null));
                    return;
            }
            Msg.send(myAgent, Msg.reply(m, ACLMessage.AGREE, Json.obj("cmd", cmd, "state", state.name())));
        }
    }

    /** Petit utilitaire local : la météo est-elle dangereuse pour le vol ? */
    private static final class EnvLike {
        static boolean hazard(String w) {
            return isi.iad.solarclean.model.EnvironmentProfile.isFlightHazard(w);
        }
    }

    @Override
    protected void takeDown() {
        Msg.deregister(this);
    }
}
