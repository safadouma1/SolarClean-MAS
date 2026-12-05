package isi.iad.solarclean.agents;

import isi.iad.solarclean.SimConfig;
import isi.iad.solarclean.model.FarmMap;
import isi.iad.solarclean.model.Position;
import isi.iad.solarclean.util.EventLog;
import isi.iad.solarclean.util.Json;
import isi.iad.solarclean.util.Msg;
import jade.core.AID;
import jade.core.Agent;
import jade.core.behaviours.CyclicBehaviour;
import jade.lang.acl.ACLMessage;

import java.util.HashMap;
import java.util.LinkedList;
import java.util.Map;

/**
 * <b>Agent Station</b> (recharge batterie + remplissage d'eau) — gestionnaire d'une
 * <b>ressource partagée limitée</b> (1 place par station, 2 stations dans la ferme).
 * <p>
 * Protocole avec les drones :
 * <ol>
 *   <li>QUERY_REF "queue-status" -> INFORM {position, longueur de file} (le drone compare les stations)</li>
 *   <li>REQUEST "reserve" -> AGREE {rang} (file FIFO, les demandes urgentes passent devant)</li>
 *   <li>INFORM "granted" quand la place se libère (exclusion mutuelle)</li>
 *   <li>INFORM "release" envoyé par le drone quand il repart</li>
 * </ol>
 * La station surveille aussi l'instantané du monde pour libérer la place d'un drone
 * tombé en panne (tolérance aux fautes).
 */
public class DockStationAgent extends Agent {

    private Position pos;
    private AID occupant;
    private int grantedTick;
    private int tick;
    private final LinkedList<AID> waiting = new LinkedList<>();
    private final Map<String, String> droneStates = new HashMap<>();

    @Override
    protected void setup() {
        SimConfig cfg = (SimConfig) getArguments()[0];
        int index = (Integer) getArguments()[1];
        pos = new FarmMap(cfg.env).getDocks().get(index);
        Msg.register(this, "dock-" + index, Msg.SVC_DOCK, Msg.SVC_OBSERVER);

        addBehaviour(new CyclicBehaviour(this) {
            @Override
            public void action() {
                ACLMessage m = receive(Msg.conv(Msg.CONV_DOCK));
                if (m == null) { block(); return; }
                Map<String, Object> c = Msg.content(m);
                String cmd = Json.getString(c, "cmd", "");
                switch (cmd) {
                    case "queue-status":
                        Msg.send(myAgent, Msg.reply(m, ACLMessage.INFORM, Json.obj("kind", "status",
                                "pos", pos.toJson(), "queue", (long) (waiting.size() + (occupant != null ? 1 : 0)))));
                        break;
                    case "reserve":
                        if (!waiting.contains(m.getSender()) && !m.getSender().equals(occupant)) {
                            if (Json.getBool(c, "urgent", false)) waiting.addFirst(m.getSender());
                            else waiting.addLast(m.getSender());
                        }
                        Msg.send(myAgent, Msg.reply(m, ACLMessage.AGREE, Json.obj("kind", "queued",
                                "rank", (long) waiting.indexOf(m.getSender()))));
                        grantNext();
                        break;
                    case "release":
                        if (m.getSender().equals(occupant)) occupant = null;
                        waiting.remove(m.getSender());
                        grantNext();
                        break;
                    default:
                        Msg.send(myAgent, Msg.reply(m, ACLMessage.NOT_UNDERSTOOD, null));
                }
            }
        });

        // surveillance : libérer la place d'un drone en panne
        addBehaviour(new CyclicBehaviour(this) {
            @Override
            public void action() {
                ACLMessage m = receive(Msg.conv(Msg.CONV_SNAPSHOT));
                if (m == null) { block(); return; }
                Map<String, Object> c = Msg.content(m);
                tick = Json.getInt(c, "tick", tick);
                for (Object o : Json.getList(c, "drones")) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> d = (Map<String, Object>) o;
                    droneStates.put(Json.getString(d, "name", ""), Json.getString(d, "state", ""));
                }
                waiting.removeIf(a -> "CRASHED".equals(droneStates.get(a.getLocalName())));
                if (occupant != null) {
                    String st = droneStates.getOrDefault(occupant.getLocalName(), "");
                    boolean stale = "CRASHED".equals(st) || (tick - grantedTick > 60 && !"DOCKED".equals(st));
                    if (stale) {
                        EventLog.log(getLocalName(), "Libération forcée de la place (" + occupant.getLocalName() + " : " + st + ")");
                        occupant = null;
                        grantNext();
                    }
                }
            }
        });
    }

    private void grantNext() {
        if (occupant != null || waiting.isEmpty()) return;
        occupant = waiting.pollFirst();
        grantedTick = tick;
        Msg.send(this, Msg.create(ACLMessage.INFORM, Msg.CONV_DOCK, Json.obj("kind", "granted", "pos", pos.toJson()), occupant));
        EventLog.log(getLocalName(), "Place attribuée à " + occupant.getLocalName() + " (en attente : " + waiting.size() + ")");
    }

    @Override
    protected void takeDown() {
        Msg.deregister(this);
    }
}
