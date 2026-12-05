package isi.iad.solarclean.agents;

import isi.iad.solarclean.SimConfig;
import isi.iad.solarclean.model.CleaningTask;
import isi.iad.solarclean.model.FarmMap;
import isi.iad.solarclean.util.EventLog;
import isi.iad.solarclean.util.Json;
import isi.iad.solarclean.util.Metrics;
import isi.iad.solarclean.util.Msg;
import jade.core.AID;
import jade.core.Agent;
import jade.core.behaviours.CyclicBehaviour;
import jade.domain.FIPANames;
import jade.lang.acl.ACLMessage;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>Agent Capteur de zone</b> (agent réactif simple : perception -> règle -> action).
 * <p>
 * Chaque capteur surveille les chaînes de panneaux d'une zone de la ferme (NO, NE, SO, SE).
 * Règle : si la salissure d'une chaîne dépasse le seuil, il émet une demande de
 * nettoyage au Coordinateur (protocole <b>FIPA-Request</b> : REQUEST -> AGREE/REFUSE ->
 * INFORM). Si une demande en cours devient critique (salissure ≥ 0.65), il la
 * re-émet comme <b>urgente</b>.
 * <p>
 * Le seuil peut être ajusté par le Superviseur (REQUEST "set-threshold").
 */
public class ZoneSensorAgent extends Agent {

    private static final double URGENT_LEVEL = 0.65;

    private SimConfig cfg;
    private String zone;
    private double threshold;
    private List<FarmMap.PanelString> myStrings;
    private AID coordinator;
    private int counter = 0;
    /** chaîne -> tâche en cours (demandée, pas encore terminée) */
    private final Map<String, CleaningTask> outstanding = new HashMap<>();

    @Override
    protected void setup() {
        cfg = (SimConfig) getArguments()[0];
        zone = (String) getArguments()[1];
        threshold = cfg.cleanThreshold;
        myStrings = new FarmMap(cfg.env).stringsOfZone(zone);
        Msg.register(this, "sensor-" + zone, Msg.SVC_SENSOR, Msg.SVC_OBSERVER);

        // Perception : instantané du monde envoyé par l'environnement
        addBehaviour(new CyclicBehaviour(this) {
            @Override
            public void action() {
                ACLMessage m = receive(Msg.conv(Msg.CONV_SNAPSHOT));
                if (m == null) { block(); return; }
                perceive(Msg.content(m));
            }
        });

        // Réponses du coordinateur (AGREE / REFUSE / INFORM de fin)
        addBehaviour(new CyclicBehaviour(this) {
            @Override
            public void action() {
                ACLMessage m = receive(Msg.conv(Msg.CONV_CLEAN_REQUEST));
                if (m == null) { block(); return; }
                Map<String, Object> c = Msg.content(m);
                String sid = Json.getString(c, "string", "");
                if (m.getPerformative() == ACLMessage.INFORM || m.getPerformative() == ACLMessage.FAILURE) {
                    outstanding.remove(sid);
                }
            }
        });

        // Ordres du superviseur
        addBehaviour(new CyclicBehaviour(this) {
            @Override
            public void action() {
                ACLMessage m = receive(Msg.conv(Msg.CONV_SUPERVISION));
                if (m == null) { block(); return; }
                Map<String, Object> c = Msg.content(m);
                if ("set-threshold".equals(Json.getString(c, "cmd", ""))) {
                    double v = Json.getDouble(c, "value", threshold);
                    threshold = Math.max(0.1, Math.min(0.9, v));
                    EventLog.log(getLocalName(), "Seuil de nettoyage ajusté à " + threshold + " (superviseur)");
                    Msg.send(myAgent, Msg.reply(m, ACLMessage.INFORM, Json.obj("threshold", threshold)));
                } else {
                    Msg.send(myAgent, Msg.reply(m, ACLMessage.NOT_UNDERSTOOD, null));
                }
            }
        });
    }

    private void perceive(Map<String, Object> snap) {
        int tick = Json.getInt(snap, "tick", 0);
        Map<String, Double> levels = new HashMap<>();
        for (Object o : Json.getList(snap, "strings")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> s = (Map<String, Object>) o;
            if (zone.equals(Json.getString(s, "zone", ""))) {
                levels.put(Json.getString(s, "id", ""), Json.getDouble(s, "dirt", 0));
            }
        }
        if (coordinator == null) {
            List<AID> l = Msg.search(this, Msg.SVC_COORDINATOR);
            if (l.isEmpty()) return;
            coordinator = l.get(0);
        }
        for (FarmMap.PanelString ps : myStrings) {
            double d = levels.getOrDefault(ps.id, 0.0);
            CleaningTask t = outstanding.get(ps.id);
            if (t == null && d >= threshold) {
                t = new CleaningTask(zone + "-T" + (++counter), ps.id, zone, ps.service, d, d >= URGENT_LEVEL, tick);
                outstanding.put(ps.id, t);
                Metrics.inc("tasks.requested");
                request(t);
            } else if (t != null && !t.urgent && d >= URGENT_LEVEL) {
                t.urgent = true; // escalade : la demande devient urgente
                t.dirt = d;
                request(t);
            }
        }
    }

    private void request(CleaningTask t) {
        ACLMessage req = Msg.create(ACLMessage.REQUEST, Msg.CONV_CLEAN_REQUEST, t.toJson(), coordinator);
        req.setProtocol(FIPANames.InteractionProtocol.FIPA_REQUEST);
        req.setReplyWith(t.id + (t.urgent ? "-U" : ""));
        Msg.send(this, req);
        EventLog.log(getLocalName(), "Demande de nettoyage " + t + " (salissure " + Math.round(t.dirt * 100) + " %)");
    }

    @Override
    protected void takeDown() {
        Msg.deregister(this);
    }
}
