package isi.iad.solarclean.util;

import jade.core.AID;
import jade.core.Agent;
import jade.domain.DFService;
import jade.domain.FIPAAgentManagement.DFAgentDescription;
import jade.domain.FIPAAgentManagement.ServiceDescription;
import jade.domain.FIPAException;
import jade.lang.acl.ACLMessage;
import jade.lang.acl.MessageTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Utilitaires FIPA-ACL : construction de messages, conventions de conversation,
 * enregistrement et recherche dans le Directory Facilitator (pages jaunes).
 */
public final class Msg {

    private Msg() { }

    public static final String ONTOLOGY = "solar-clean";
    public static final String LANGUAGE = "json";

    // ---- identifiants de conversation (un par schéma d'interaction) ----
    public static final String CONV_REGISTER = "env-register";         // drone -> env (INFORM) / env -> drone (AGREE)
    public static final String CONV_TICK = "sim-tick";                 // env -> drones (INFORM)
    public static final String CONV_MOVE = "action-request";           // drone -> env (REQUEST) / env -> drone (INFORM|REFUSE)
    public static final String CONV_SNAPSHOT = "world-snapshot";       // env -> observateurs (INFORM)
    public static final String CONV_CLEAN_REQUEST = "clean-request";   // capteur -> coordinateur (FIPA-REQUEST)
    public static final String CONV_ASSIGN = "direct-assign";          // coordinateur -> drone (REQUEST) [stratégies naïves]
    public static final String CONV_TASK_DONE = "task-done";           // drone -> coordinateur (INFORM)
    public static final String CONV_RELEASE = "task-release";          // drone -> coordinateur (INFORM)
    public static final String CONV_TASKS_STATUS = "tasks-status";     // coordinateur -> observateurs (INFORM)
    public static final String CONV_YIELD = "yield-negotiation";       // drone <-> drone (PROPOSE / ACCEPT / REJECT)
    public static final String CONV_DOCK = "dock-slot";                // drone <-> station (QUERY_REF / REQUEST / INFORM)
    public static final String CONV_FORECAST = "weather-forecast";     // météo -> abonnés (INFORM)
    public static final String CONV_SUPERVISION = "supervision";       // superviseur -> coordinateur/drones/capteurs (REQUEST)
    public static final String CONV_OPERATOR = "operator-question";    // moniteur -> superviseur (REQUEST / INFORM)
    public static final String CONV_CONTROL = "sim-control";           // moniteur -> env (REQUEST pause/vitesse)
    public static final String CONV_SUPERVISOR_LOG = "supervisor-log"; // superviseur -> moniteur (INFORM)
    public static final String CONV_END = "sim-end";                   // env -> tous (INFORM)
    public static final String CONV_COUNCIL_VOTE = "council-vote";         // chef de zone -> pairs (INFORM vote)
    public static final String CONV_COUNCIL_PRIORITY = "council-priority"; // chef de zone <-> pairs (PROPOSE / ACCEPT / REJECT)
    public static final String CONV_COUNCIL_DECISION = "council-decision"; // meneur -> pairs (INFORM décision collective)
    public static final String CONV_ACK = "tick-ack";                  // coordinateur/superviseur -> env (INFORM) : barrière de synchronisation

    // ---- types de services publiés dans le DF (pages jaunes) ----
    public static final String SVC_ENV = "farm-environment";
    public static final String SVC_DRONE = "cleaning-drone";
    public static final String SVC_COORDINATOR = "cleaning-coordination";
    public static final String SVC_DOCK = "dock-station";
    public static final String SVC_SENSOR = "zone-sensor";
    public static final String SVC_WEATHER = "weather-service";
    public static final String SVC_OBSERVER = "world-observer";
    public static final String SVC_SUPERVISOR = "agentic-supervisor";
    public static final String SVC_MONITOR = "operator-monitor";
    public static final String SVC_ZONE_MANAGER = "zone-manager";       // architecture agentique décentralisée
    public static final String SVC_SYNC = "sim-sync-participant";     // agents que l'horloge attend à chaque tick

    public static ACLMessage create(int performative, String conversation, Map<String, Object> content, AID... receivers) {
        ACLMessage m = new ACLMessage(performative);
        m.setOntology(ONTOLOGY);
        m.setLanguage(LANGUAGE);
        m.setConversationId(conversation);
        if (content != null) m.setContent(Json.stringify(content));
        for (AID r : receivers) m.addReceiver(r);
        return m;
    }

    /** Envoie un message et le comptabilise (instrumentation). */
    public static void send(Agent a, ACLMessage m) {
        int n = 0;
        java.util.Iterator<?> it = m.getAllReceiver();
        while (it.hasNext()) { it.next(); n++; }
        Metrics.add("acl.messages", Math.max(1, n));
        a.send(m);
    }

    public static ACLMessage reply(ACLMessage to, int performative, Map<String, Object> content) {
        ACLMessage r = to.createReply();
        r.setPerformative(performative);
        r.setOntology(ONTOLOGY);
        r.setLanguage(LANGUAGE);
        if (content != null) r.setContent(Json.stringify(content));
        return r;
    }

    public static Map<String, Object> content(ACLMessage m) {
        try {
            return Json.parseObject(m.getContent());
        } catch (RuntimeException e) {
            return new java.util.LinkedHashMap<>();
        }
    }

    public static MessageTemplate conv(String conversation) {
        return MessageTemplate.MatchConversationId(conversation);
    }

    public static MessageTemplate conv(String conversation, int performative) {
        return MessageTemplate.and(MessageTemplate.MatchConversationId(conversation),
                MessageTemplate.MatchPerformative(performative));
    }

    /* ============================== DF ============================== */

    /** Publie un ou plusieurs services de l'agent dans le DF (un seul enregistrement par agent). */
    public static void register(Agent a, String name, String... types) {
        DFAgentDescription dfd = new DFAgentDescription();
        dfd.setName(a.getAID());
        for (String type : types) {
            ServiceDescription sd = new ServiceDescription();
            sd.setType(type);
            sd.setName(name);
            sd.addOntologies(ONTOLOGY);
            sd.addLanguages(LANGUAGE);
            dfd.addServices(sd);
        }
        try {
            DFService.register(a, dfd);
        } catch (FIPAException e) {
            System.err.println(a.getLocalName() + " : échec d'enregistrement DF " + e.getMessage());
        }
    }

    public static void deregister(Agent a) {
        try {
            DFService.deregister(a);
        } catch (FIPAException ignored) {
            // l'agent n'était peut-être pas enregistré
        }
    }

    public static List<AID> search(Agent a, String type) {
        List<AID> res = new ArrayList<>();
        DFAgentDescription tpl = new DFAgentDescription();
        ServiceDescription sd = new ServiceDescription();
        sd.setType(type);
        tpl.addServices(sd);
        try {
            for (DFAgentDescription d : DFService.search(a, tpl)) res.add(d.getName());
        } catch (FIPAException e) {
            System.err.println(a.getLocalName() + " : échec recherche DF " + e.getMessage());
        }
        res.sort((x, y) -> x.getLocalName().compareTo(y.getLocalName()));
        return res;
    }
}
