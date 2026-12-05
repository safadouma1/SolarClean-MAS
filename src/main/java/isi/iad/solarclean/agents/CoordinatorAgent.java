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
import jade.domain.FIPANames;
import jade.lang.acl.ACLMessage;
import jade.proto.ContractNetInitiator;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Vector;

/**
 * <b>Agent Coordinateur</b> (agent cognitif "manager").
 * <p>
 * Reçoit les demandes de nettoyage des capteurs (FIPA-Request) et les attribue aux
 * drones selon une stratégie :
 * <ul>
 *   <li><b>CNP</b> : <i>Contract Net Protocol</i> — CFP à tous les drones trouvés dans le DF,
 *       chacun répond PROPOSE (coût estimé en ticks, tenant compte de sa file, de sa
 *       batterie et de son eau) ou REFUSE ; le coordinateur accepte la meilleure offre.</li>
 *   <li><b>NEAREST</b> : glouton, au drone le plus proche (sans tenir compte de sa charge).</li>
 *   <li><b>RANDOM</b> : au hasard (référence basse).</li>
 *   <li><b>NONE</b> : aucun nettoyage (référence : production sans maintenance).</li>
 * </ul>
 * Les enchères sont <b>séquentielles</b> (une à la fois) pour éviter qu'un drone
 * s'engage sur deux tâches avec une estimation devenue fausse.
 */
public class CoordinatorAgent extends Agent {

    private SimConfig cfg;
    private FarmMap map;
    private Random rnd;
    private final Map<String, CleaningTask> tasks = new LinkedHashMap<>(); // par chaîne (au plus 1 active)
    private final Map<String, Integer> retryAt = new HashMap<>();
    private final Map<String, Double> zoneBoost = new HashMap<>();
    private final Map<String, Position> dronePos = new HashMap<>();
    private final Map<String, String> droneState = new HashMap<>();
    private List<AID> drones = new ArrayList<>();
    private List<AID> statusSubscribers = new ArrayList<>();
    private boolean auctionRunning = false;
    private int pausedUntil = -1;
    private int boostUntil = -1;     // la priorité de zone est temporaire
    private int tick = 0;
    private int lastAllocTick = -1;
    private AID envAid;
    private int pendingAck = -1;

    @Override
    protected void setup() {
        cfg = (SimConfig) getArguments()[0];
        map = new FarmMap(cfg.env);
        rnd = new Random(cfg.seed * 13 + 5);
        Msg.register(this, "cleaning-coordinator", Msg.SVC_COORDINATOR, Msg.SVC_OBSERVER, Msg.SVC_SYNC);
        EventLog.log(getLocalName(), "Coordinateur prêt, stratégie d'allocation : " + cfg.strategy);

        addBehaviour(new RequestServer());
        addBehaviour(new SnapshotListener());
        addBehaviour(new DroneReports());
        addBehaviour(new SupervisionServer());
    }

    /** FIPA-Request : demandes de nettoyage des capteurs. */
    private class RequestServer extends CyclicBehaviour {
        RequestServer() { super(CoordinatorAgent.this); }

        @Override
        public void action() {
            ACLMessage m = receive(Msg.conv(Msg.CONV_CLEAN_REQUEST, ACLMessage.REQUEST));
            if (m == null) { block(); return; }
            CleaningTask t = CleaningTask.fromJson(Msg.content(m));
            if (cfg.strategy == SimConfig.Strategy.NONE) {
                Msg.send(myAgent, Msg.reply(m, ACLMessage.REFUSE, Json.obj("string", t.stringId,
                        "reason", "aucun service de nettoyage (scénario de référence)")));
                return;
            }
            CleaningTask existing = tasks.get(t.stringId);
            if (existing != null && existing.status != CleaningTask.Status.DONE) {
                if (t.urgent && !existing.urgent) {
                    existing.urgent = true;
                    existing.dirt = t.dirt;
                    EventLog.log(getLocalName(), "Escalade : " + existing + " devient urgente");
                }
                Msg.send(myAgent, Msg.reply(m, ACLMessage.AGREE, Json.obj("string", t.stringId, "status", "update")));
                return;
            }
            t.request = m;
            tasks.put(t.stringId, t);
            Msg.send(myAgent, Msg.reply(m, ACLMessage.AGREE, Json.obj("string", t.stringId, "status", "queued")));
        }
    }

    /** Perception : instantané du monde (position et état des drones). Déclenche l'allocation. */
    private class SnapshotListener extends CyclicBehaviour {
        SnapshotListener() { super(CoordinatorAgent.this); }

        @Override
        public void action() {
            ACLMessage m = receive(Msg.conv(Msg.CONV_SNAPSHOT));
            if (m == null) { block(); return; }
            Map<String, Object> c = Msg.content(m);
            tick = Json.getInt(c, "tick", tick);
            for (Object o : Json.getList(c, "drones")) {
                @SuppressWarnings("unchecked")
                Map<String, Object> d = (Map<String, Object>) o;
                String n = Json.getString(d, "name", "");
                dronePos.put(n, Position.fromJson(d.get("pos")));
                droneState.put(n, Json.getString(d, "state", ""));
            }
            envAid = m.getSender();
            if (tick % 10 == 0) publishStatus();
            if (tick != lastAllocTick) {
                lastAllocTick = tick;
                pendingAck = tick;
                allocate();
            }
            if (!auctionRunning) sendAck();
        }
    }

    private CleaningTask nextPending() {
        CleaningTask best = null;
        double bestScore = -1e9;
        for (CleaningTask t : tasks.values()) {
            if (t.status != CleaningTask.Status.PENDING) continue;
            if (retryAt.getOrDefault(t.id, 0) > tick) continue;
            double boost = tick <= boostUntil ? zoneBoost.getOrDefault(t.zone, 0.0) : 0.0;
            double score = (t.urgent ? 1000 : 0) + 400 * boost
                    + 100 * t.dirt + 0.5 * (tick - t.createdTick);
            if (score > bestScore) { bestScore = score; best = t; }
        }
        return best;
    }

    /** Une allocation par tick au plus pour CNP (enchères séquentielles), jusqu'à 3 pour les stratégies directes. */
    private void allocate() {
        if (pausedUntil >= tick || auctionRunning) return;
        if (drones.isEmpty() || tick % 50 == 0) drones = Msg.search(this, Msg.SVC_DRONE);
        if (drones.isEmpty()) return;
        int budget = cfg.strategy == SimConfig.Strategy.CNP ? 1 : 3;
        for (int i = 0; i < budget; i++) {
            CleaningTask t = nextPending();
            if (t == null) return;
            switch (cfg.strategy) {
                case CNP:
                    startAuction(t);
                    return;
                case NEAREST:
                case RANDOM:
                    directAssign(t);
                    break;
                default:
                    return;
            }
        }
    }

    /* ----------------------------- Contract Net ----------------------------- */

    private void startAuction(CleaningTask t) {
        auctionRunning = true;
        t.attempts++;
        Metrics.inc("coord.auctions");
        ACLMessage cfp = new ACLMessage(ACLMessage.CFP);
        for (AID d : drones) cfp.addReceiver(d);
        cfp.setProtocol(FIPANames.InteractionProtocol.FIPA_CONTRACT_NET);
        cfp.setOntology(Msg.ONTOLOGY);
        cfp.setLanguage(Msg.LANGUAGE);
        cfp.setConversationId("cnp-" + t.id + "-" + t.attempts);
        cfp.setReplyByDate(new Date(System.currentTimeMillis() + 1500));
        cfp.setContent(Json.stringify(Json.obj("task", t.toJson())));
        Metrics.add("acl.messages", drones.size());
        addBehaviour(new CleaningAuction(t, cfp));
    }

    private class CleaningAuction extends ContractNetInitiator {
        private final CleaningTask task;

        CleaningAuction(CleaningTask task, ACLMessage cfp) {
            super(CoordinatorAgent.this, cfp);
            this.task = task;
        }

        @Override
        @SuppressWarnings({"rawtypes", "unchecked"})
        protected void handleAllResponses(Vector responses, Vector acceptances) {
            ACLMessage best = null;
            double bestCost = Double.MAX_VALUE;
            for (Object o : responses) {
                ACLMessage r = (ACLMessage) o;
                if (r.getPerformative() != ACLMessage.PROPOSE) continue;
                Map<String, Object> c = Msg.content(r);
                double cost = Json.getDouble(c, "cost", 1e9);
                if (Json.getBool(c, "dockFirst", false)) cost += 4; // légère préférence aux drones autonomes
                if (cost < bestCost) { bestCost = cost; best = r; }
            }
            for (Object o : responses) {
                ACLMessage r = (ACLMessage) o;
                if (r.getPerformative() != ACLMessage.PROPOSE) continue;
                ACLMessage reply = r.createReply();
                reply.setPerformative(r == best ? ACLMessage.ACCEPT_PROPOSAL : ACLMessage.REJECT_PROPOSAL);
                reply.setContent(Json.stringify(Json.obj("task", task.id)));
                acceptances.add(reply);
                Metrics.inc("acl.messages");
            }
            if (best == null) {
                retryAt.put(task.id, tick + 4);
                EventLog.log(getLocalName(), "Enchère " + task + " : aucune offre (" + responses.size() + " réponses), nouvel essai plus tard");
            } else {
                task.status = CleaningTask.Status.ASSIGNED;
                task.drone = best.getSender().getLocalName();
                task.assignedTick = tick;
                EventLog.log(getLocalName(), String.format("Enchère %s attribuée à %s (coût %.1f ticks, %d offres)",
                        task, task.drone, bestCost, countProposals(responses)));
            }
        }

        @SuppressWarnings("rawtypes")
        private int countProposals(Vector responses) {
            int n = 0;
            for (Object o : responses) if (((ACLMessage) o).getPerformative() == ACLMessage.PROPOSE) n++;
            return n;
        }

        @Override
        protected void handleFailure(ACLMessage failure) {
            task.status = CleaningTask.Status.PENDING;
            task.drone = null;
        }

        @Override
        public int onEnd() {
            auctionRunning = false;
            sendAck();
            return super.onEnd();
        }
    }

    /* ------------------------- Stratégies directes ------------------------- */

    private void directAssign(CleaningTask t) {
        List<String> alive = new ArrayList<>();
        for (AID d : drones) {
            if (!"CRASHED".equals(droneState.get(d.getLocalName()))) alive.add(d.getLocalName());
        }
        if (alive.isEmpty()) return;
        String chosen;
        if (cfg.strategy == SimConfig.Strategy.RANDOM) {
            chosen = alive.get(rnd.nextInt(alive.size()));
        } else {
            chosen = alive.get(0);
            int bd = Integer.MAX_VALUE;
            for (String n : alive) {
                Position p = dronePos.get(n);
                int d = p == null ? 999 : PathFinder.distance(map, p, t.service);
                if (d < bd) { bd = d; chosen = n; }
            }
        }
        t.status = CleaningTask.Status.ASSIGNED;
        t.drone = chosen;
        t.assignedTick = tick;
        Msg.send(this, Msg.create(ACLMessage.REQUEST, Msg.CONV_ASSIGN, Json.obj("task", t.toJson()),
                new AID(chosen, AID.ISLOCALNAME)));
        EventLog.log(getLocalName(), "Affectation directe (" + cfg.strategy + ") : " + t + " -> " + chosen);
    }

    /* ------------------------- Comptes rendus des drones ------------------------- */

    private class DroneReports extends CyclicBehaviour {
        DroneReports() { super(CoordinatorAgent.this); }

        @Override
        public void action() {
            ACLMessage m = receive(jade.lang.acl.MessageTemplate.or(
                    jade.lang.acl.MessageTemplate.or(Msg.conv(Msg.CONV_TASK_DONE), Msg.conv(Msg.CONV_RELEASE)),
                    Msg.conv(Msg.CONV_ASSIGN)));
            if (m == null) { block(); return; }
            Map<String, Object> c = Msg.content(m);
            String conv = m.getConversationId();
            if (Msg.CONV_TASK_DONE.equals(conv)) {
                CleaningTask info = CleaningTask.fromJson(Json.getObj(c, "task"));
                CleaningTask t = tasks.get(info.stringId);
                if (t == null || !t.id.equals(info.id)) return;
                t.status = CleaningTask.Status.DONE;
                t.doneTick = Json.getInt(c, "tick", tick);
                Metrics.inc("tasks.done");
                Metrics.response(t.doneTick - t.createdTick, t.urgent);
                tasks.remove(t.stringId);
                if (t.request != null) {
                    Msg.send(myAgent, Msg.reply(t.request, ACLMessage.INFORM, Json.obj("string", t.stringId,
                            "drone", m.getSender().getLocalName(), "tick", (long) t.doneTick)));
                }
            } else if (Msg.CONV_RELEASE.equals(conv)) {
                for (Object o : Json.getList(c, "tasks")) {
                    @SuppressWarnings("unchecked")
                    CleaningTask info = CleaningTask.fromJson((Map<String, Object>) o);
                    CleaningTask t = tasks.get(info.stringId);
                    if (t != null) {
                        t.status = CleaningTask.Status.PENDING;
                        t.drone = null;
                        EventLog.log(getLocalName(), "Tâche " + t + " libérée par " + m.getSender().getLocalName() + " : ré-allocation");
                    }
                }
            } else if (m.getPerformative() == ACLMessage.REFUSE) { // affectation directe refusée
                String refusedId = Json.getString(c, "taskId", "?");
                for (CleaningTask t : tasks.values()) {
                    if (t.drone != null && t.drone.equals(m.getSender().getLocalName()) && t.status == CleaningTask.Status.ASSIGNED
                            && ("?".equals(refusedId) || t.id.equals(refusedId))) {
                        t.status = CleaningTask.Status.PENDING;
                        t.drone = null;
                    }
                }
            }
        }
    }

    /** Accusé de fin de traitement du tick (barrière de synchronisation avec l'horloge). */
    private void sendAck() {
        if (pendingAck < 0 || envAid == null) return;
        Msg.send(this, Msg.create(ACLMessage.INFORM, Msg.CONV_ACK, Json.obj("tick", (long) pendingAck), envAid));
        pendingAck = -1;
    }

    /** Publication de l'état des tâches au superviseur et au moniteur. */
    private void publishStatus() {
        if (statusSubscribers.isEmpty() || tick % 100 == 0) {
            statusSubscribers = new ArrayList<>(Msg.search(this, Msg.SVC_SUPERVISOR));
            statusSubscribers.addAll(Msg.search(this, Msg.SVC_MONITOR));
        }
        if (statusSubscribers.isEmpty()) return;
        List<Object> list = new ArrayList<>();
        for (CleaningTask t : tasks.values()) {
            Map<String, Object> j = t.toJson();
            j.put("status", t.status.name());
            j.put("drone", t.drone == null ? "" : t.drone);
            j.put("age", (long) (tick - t.createdTick));
            list.add(j);
        }
        ACLMessage m = Msg.create(ACLMessage.INFORM, Msg.CONV_TASKS_STATUS, Json.obj("tick", (long) tick,
                "strategy", cfg.strategy.name(), "tasks", list, "pausedUntil", (long) pausedUntil, "zoneBoost", new HashMap<String, Object>(zoneBoost)));
        for (AID a : statusSubscribers) m.addReceiver(a);
        Msg.send(this, m);
    }

    /** Ordres du superviseur agentique. */
    private class SupervisionServer extends CyclicBehaviour {
        SupervisionServer() { super(CoordinatorAgent.this); }

        @Override
        public void action() {
            ACLMessage m = receive(Msg.conv(Msg.CONV_SUPERVISION, ACLMessage.REQUEST));
            if (m == null) { block(); return; }
            Map<String, Object> c = Msg.content(m);
            String cmd = Json.getString(c, "cmd", "");
            switch (cmd) {
                case "prioritize-zone":
                    String zone = Json.getString(c, "zone", "");
                    zoneBoost.clear();
                    zoneBoost.put(zone, Json.getDouble(c, "boost", 1.0));
                    boostUntil = tick + Json.getInt(c, "duration", 40);
                    for (CleaningTask t : tasks.values()) if (t.zone.equals(zone) && t.dirt > 0.5) t.urgent = true;
                    break;
                case "pause-allocation":
                    pausedUntil = Json.getInt(c, "until", tick + 20);
                    break;
                case "resume-allocation":
                    pausedUntil = -1;
                    break;
                default:
                    Msg.send(myAgent, Msg.reply(m, ACLMessage.NOT_UNDERSTOOD, null));
                    return;
            }
            EventLog.log(getLocalName(), "Ordre du superviseur appliqué : " + cmd + " " + Msg.content(m));
            Msg.send(myAgent, Msg.reply(m, ACLMessage.INFORM, Json.obj("cmd", cmd, "done", true)));
        }
    }

    @Override
    protected void takeDown() {
        Msg.deregister(this);
    }
}
