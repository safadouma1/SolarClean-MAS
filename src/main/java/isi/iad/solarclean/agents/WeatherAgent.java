package isi.iad.solarclean.agents;

import isi.iad.solarclean.SimConfig;
import isi.iad.solarclean.model.FarmMap;
import isi.iad.solarclean.util.EventLog;
import isi.iad.solarclean.util.Json;
import isi.iad.solarclean.util.Msg;
import jade.core.AID;
import jade.core.Agent;
import jade.core.behaviours.CyclicBehaviour;
import jade.core.behaviours.WakerBehaviour;
import jade.lang.acl.ACLMessage;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * <b>Agent Météo</b> (agent informationnel / service).
 * <p>
 * Génère, à partir de la graine, les événements propres à l'environnement
 * (tempêtes de sable, rafales, chutes de neige, passages d'oiseaux).
 * <ul>
 *   <li>Il transmet le calendrier exact à l'Environnement (qui applique la physique).</li>
 *   <li>Il publie des <b>prévisions</b> aux abonnés du service météo (Superviseur,
 *       Moniteur) {@value #HORIZON} ticks avant chaque événement. Les drones et le
 *       coordinateur ne s'y abonnent pas : sans superviseur, la flotte subit la météo.</li>
 * </ul>
 */
public class WeatherAgent extends Agent {

    public static final int HORIZON = 40;

    private SimConfig cfg;
    private final List<Map<String, Object>> events = new ArrayList<>();
    private final List<Integer> announced = new ArrayList<>();
    private List<AID> subscribers = new ArrayList<>();

    @Override
    protected void setup() {
        cfg = (SimConfig) getArguments()[0];
        Random rnd = new Random(cfg.seed * 17 + 3);
        FarmMap map = new FarmMap(cfg.env);
        int n = cfg.env.eventCount;
        int span = Math.max(100, cfg.ticks - 220);
        for (int i = 0; i < n; i++) {
            int start = 110 + i * span / n + rnd.nextInt(Math.max(1, span / n / 3));
            List<Object> targets = new ArrayList<>();
            if ("BIRDS".equals(cfg.env.eventType)) {
                for (int k = 0; k < 2; k++) {
                    targets.add(map.getStrings().get(rnd.nextInt(map.getStrings().size())).id);
                }
            }
            double intensity = Math.round((0.8 + 0.4 * rnd.nextDouble()) * 100) / 100.0;
            events.add(Json.obj("type", cfg.env.eventType, "start", (long) start,
                    "duration", (long) cfg.env.eventDuration, "intensity", intensity, "targets", targets));
        }
        Msg.register(this, "weather-forecast", Msg.SVC_WEATHER, Msg.SVC_OBSERVER);

        // calendrier exact transmis à l'environnement avant le démarrage
        addBehaviour(new WakerBehaviour(this, 600) {
            @Override
            protected void onWake() {
                List<AID> env = Msg.search(myAgent, Msg.SVC_ENV);
                ACLMessage m = Msg.create(ACLMessage.INFORM, Msg.CONV_FORECAST,
                        Json.obj("events", new ArrayList<Object>(events), "exact", true));
                for (AID a : env) m.addReceiver(a);
                Msg.send(myAgent, m);
                EventLog.log(getLocalName(), events.size() + " événement(s) " + cfg.env.eventType
                        + " programmé(s) pour l'environnement " + cfg.env.label);
            }
        });

        // à chaque instantané du monde : publier les prévisions entrant dans l'horizon
        addBehaviour(new CyclicBehaviour(this) {
            @Override
            public void action() {
                ACLMessage m = receive(Msg.conv(Msg.CONV_SNAPSHOT));
                if (m == null) { block(); return; }
                int tick = Json.getInt(Msg.content(m), "tick", 0);
                List<Object> upcoming = new ArrayList<>();
                boolean news = false;
                for (Map<String, Object> e : events) {
                    int start = Json.getInt(e, "start", 0);
                    int end = start + Json.getInt(e, "duration", 1);
                    if (start - tick <= HORIZON && end >= tick) {
                        upcoming.add(e);
                        if (!announced.contains(start)) {
                            announced.add(start);
                            news = true;
                            EventLog.log(getLocalName(), "PRÉVISION : " + e.get("type") + " attendu à t=" + start
                                    + " pour " + e.get("duration") + " ticks");
                        }
                    }
                }
                if (news || tick % 10 == 0) {
                    if (subscribers.isEmpty() || tick % 100 == 0) {
                        subscribers = new ArrayList<>(Msg.search(myAgent, Msg.SVC_SUPERVISOR));
                        subscribers.addAll(Msg.search(myAgent, Msg.SVC_MONITOR));
                    }
                    List<AID> subs = subscribers;
                    if (subs.isEmpty()) return;
                    ACLMessage f = Msg.create(ACLMessage.INFORM, Msg.CONV_FORECAST,
                            Json.obj("tick", (long) tick, "events", upcoming, "exact", false));
                    for (AID a : subs) f.addReceiver(a);
                    Msg.send(myAgent, f);
                }
            }
        });
    }

    @Override
    protected void takeDown() {
        Msg.deregister(this);
    }
}
