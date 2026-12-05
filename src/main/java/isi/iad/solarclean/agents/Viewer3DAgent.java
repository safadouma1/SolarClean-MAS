package isi.iad.solarclean.agents;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import isi.iad.solarclean.SimConfig;
import isi.iad.solarclean.model.FarmMap;
import isi.iad.solarclean.model.Position;
import isi.iad.solarclean.util.EventLog;
import isi.iad.solarclean.util.Json;
import isi.iad.solarclean.util.Msg;
import jade.core.AID;
import jade.core.Agent;
import jade.core.behaviours.CyclicBehaviour;
import jade.core.behaviours.TickerBehaviour;
import jade.lang.acl.ACLMessage;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * <b>Agent Visualiseur 3D</b> (agent d'interface, passerelle web).
 * <p>
 * Il observe le monde comme le moniteur Swing (instantanés, prévisions, tâches, décisions du
 * superviseur) et expose ces données à une interface <b>3D animée</b> (Three.js) dans le navigateur
 * grâce à un petit serveur HTTP intégré au JDK :
 * <ul>
 *   <li>{@code GET /} : l'application web (fichiers de {@code resources/web})</li>
 *   <li>{@code GET /api/state} : état courant en JSON (carte, drones, salissure, météo, journal…)</li>
 *   <li>{@code GET /api/control?cmd=pause|resume|speed&value=..} : commandes opérateur</li>
 *   <li>{@code GET /api/ask?q=..} : question en langage naturel au superviseur</li>
 * </ul>
 * Les requêtes HTTP arrivent sur des threads du serveur : elles sont déposées dans une file
 * et transformées en messages ACL par un comportement de l'agent (le thread HTTP n'envoie
 * jamais de message lui-même). Avec {@code --record}, l'agent enregistre aussi un fichier de
 * <b>replay</b> rejouable sans Java.
 */
public class Viewer3DAgent extends Agent {

    private SimConfig cfg;
    private HttpServer server;
    private Map<String, Object> mapJson;
    private volatile Map<String, Object> snapshot = Json.obj();
    private volatile Map<String, Object> forecast = Json.obj();
    private volatile Map<String, Object> tasks = Json.obj();
    private volatile boolean ended = false;
    private final LinkedList<Object> logs = new LinkedList<>();
    private final LinkedList<Object> supervisorLog = new LinkedList<>();
    private final LinkedList<Object> chat = new LinkedList<>();
    private final ConcurrentLinkedQueue<Map<String, Object>> commands = new ConcurrentLinkedQueue<>();

    // enregistrement du replay
    private final List<Object> frames = new ArrayList<>();
    private final List<Object> replayEvents = new ArrayList<>();
    private final Map<Integer, Object> knownWeather = new java.util.TreeMap<>();

    @Override
    protected void setup() {
        cfg = (SimConfig) getArguments()[0];
        mapJson = buildMapJson(new FarmMap(cfg.env));
        Msg.register(this, "viewer-3d", Msg.SVC_OBSERVER, Msg.SVC_MONITOR);
        EventLog.addListener(this::onLog);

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
                        if (cfg.record != null) recordFrame(c);
                        break;
                    case Msg.CONV_FORECAST:
                        forecast = c;
                        for (Object o : Json.getList(c, "events")) {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> e = (Map<String, Object>) o;
                            knownWeather.put(Json.getInt(e, "start", -1), e);
                        }
                        break;
                    case Msg.CONV_TASKS_STATUS:
                        tasks = c;
                        break;
                    case Msg.CONV_SUPERVISOR_LOG:
                        synchronized (supervisorLog) {
                            supervisorLog.add(Json.obj("tick", c.get("tick"), "text", Json.getString(c, "answer", ""),
                                    "trace", c.get("trace")));
                            while (supervisorLog.size() > 30) supervisorLog.removeFirst();
                        }
                        break;
                    case Msg.CONV_OPERATOR:
                        addChat("Superviseur", Json.getString(c, "answer", ""));
                        break;
                    case Msg.CONV_END:
                        ended = true;
                        if (cfg.record != null) writeReplay();
                        break;
                    default:
                        break;
                }
            }
        });

        // file de commandes venant du navigateur -> messages ACL
        addBehaviour(new TickerBehaviour(this, 100) {
            @Override
            protected void onTick() {
                Map<String, Object> cmd;
                while ((cmd = commands.poll()) != null) {
                    if (cmd.containsKey("question")) {
                        List<AID> sup = Msg.search(myAgent, Msg.SVC_SUPERVISOR);
                        if (sup.isEmpty()) {
                            addChat("Système", "Aucun superviseur actif (lancez avec --supervisor MOCK ou LLM).");
                        } else {
                            Msg.send(myAgent, Msg.create(ACLMessage.REQUEST, Msg.CONV_OPERATOR, cmd, sup.get(0)));
                        }
                    } else {
                        List<AID> env = Msg.search(myAgent, Msg.SVC_ENV);
                        if (!env.isEmpty()) Msg.send(myAgent, Msg.create(ACLMessage.REQUEST, Msg.CONV_CONTROL, cmd, env.get(0)));
                    }
                }
            }
        });

        startHttp();
    }

    /* ============================== serveur HTTP ============================== */

    private void startHttp() {
        try {
            server = HttpServer.create(new InetSocketAddress(cfg.webPort), 0);
        } catch (IOException e) {
            EventLog.log(getLocalName(), "Impossible d'ouvrir le port " + cfg.webPort + " : " + e.getMessage());
            return;
        }
        server.createContext("/api/state", ex -> {
            Map<String, Object> st = Json.obj("map", mapJson, "snapshot", snapshot, "forecast", forecast,
                    "tasks", tasks, "ended", ended, "live", true);
            synchronized (logs) { st.put("logs", new ArrayList<>(logs)); }
            synchronized (supervisorLog) { st.put("supervisor", new ArrayList<>(supervisorLog)); }
            synchronized (chat) { st.put("chat", new ArrayList<>(chat)); }
            send(ex, 200, "application/json; charset=utf-8", Json.stringify(st).getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/api/control", ex -> {
            Map<String, String> q = query(ex);
            Map<String, Object> cmd = Json.obj("cmd", q.getOrDefault("cmd", ""));
            if (q.containsKey("value")) cmd.put("value", Long.parseLong(q.get("value")));
            commands.add(cmd);
            send(ex, 200, "application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/api/ask", ex -> {
            String question = query(ex).getOrDefault("q", "").trim();
            if (!question.isEmpty()) {
                addChat("Opérateur", question);
                commands.add(Json.obj("question", question));
            }
            send(ex, 200, "application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            if (path.equals("/") || path.isEmpty()) path = "/index.html";
            if (path.contains("..")) { send(ex, 403, "text/plain", new byte[0]); return; }
            try (InputStream in = Viewer3DAgent.class.getResourceAsStream("/web" + path)) {
                if (in == null) { send(ex, 404, "text/plain", "introuvable".getBytes(StandardCharsets.UTF_8)); return; }
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                in.transferTo(bo);
                String type = path.endsWith(".html") ? "text/html; charset=utf-8"
                        : path.endsWith(".js") ? "text/javascript; charset=utf-8"
                        : path.endsWith(".css") ? "text/css" : "application/octet-stream";
                send(ex, 200, type, bo.toByteArray());
            }
        });
        server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(4));
        server.start();
        String url = "http://localhost:" + cfg.webPort + "/";
        EventLog.log(getLocalName(), "Interface 3D disponible : " + url);
        System.out.println("\n>>> Ouvrez l'interface 3D dans votre navigateur : " + url + "\n");
        try {
            if (java.awt.Desktop.isDesktopSupported() && !java.awt.GraphicsEnvironment.isHeadless()) {
                java.awt.Desktop.getDesktop().browse(new java.net.URI(url));
            }
        } catch (Exception ignored) {
            // pas de navigateur disponible : l'URL est affichée dans la console
        }
    }

    private static Map<String, String> query(HttpExchange ex) {
        Map<String, String> m = new java.util.HashMap<>();
        String q = ex.getRequestURI().getRawQuery();
        if (q == null) return m;
        for (String kv : q.split("&")) {
            int i = kv.indexOf('=');
            if (i > 0) m.put(kv.substring(0, i), URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8));
        }
        return m;
    }

    private static void send(HttpExchange ex, int code, String type, byte[] body) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(code, body.length == 0 ? -1 : body.length);
        if (body.length > 0) try (OutputStream os = ex.getResponseBody()) { os.write(body); }
        ex.close();
    }

    /* ============================== données ============================== */

    private void onLog(String line) {
        synchronized (logs) {
            logs.add(line);
            while (logs.size() > 40) logs.removeFirst();
        }
        if (cfg.record != null && (line.contains("MÉTÉO") || line.contains("INTERBLOCAGE") || line.contains("PANNE")
                || line.contains("Décision") || line.contains("Négociation") || line.contains("attribuée")
                || line.contains("abri") || line.contains("Nettoyage terminé"))) {
            synchronized (replayEvents) {
                if (replayEvents.size() < 2500) replayEvents.add(Json.obj("t", (long) EventLog.tick(), "text", line));
            }
        }
    }

    private void addChat(String who, String text) {
        synchronized (chat) {
            chat.add(Json.obj("who", who, "text", text));
            while (chat.size() > 30) chat.removeFirst();
        }
    }

    static Map<String, Object> buildMapJson(FarmMap map) {
        List<Object> rows = new ArrayList<>();
        for (int y = 0; y < map.getHeight(); y++) {
            StringBuilder sb = new StringBuilder();
            for (int x = 0; x < map.getWidth(); x++) sb.append(map.cell(x, y));
            rows.add(sb.toString());
        }
        List<Object> strings = new ArrayList<>();
        for (FarmMap.PanelString s : map.getStrings()) {
            strings.add(Json.obj("id", s.id, "zone", s.zone, "service", s.service.toJson()));
        }
        List<Object> docks = new ArrayList<>();
        for (Position d : map.getDocks()) docks.add(d.toJson());
        Position tower = map.getTower();
        return Json.obj("width", (long) map.getWidth(), "height", (long) map.getHeight(), "rows", rows,
                "strings", strings, "docks", docks, "tower", tower == null ? null : tower.toJson(),
                "env", map.getProfile().name(), "envLabel", map.getProfile().label,
                "envDescription", map.getProfile().description, "eventType", map.getProfile().eventType);
    }

    /** Image compacte d'un instantané pour le replay. */
    @SuppressWarnings("unchecked")
    private void recordFrame(Map<String, Object> s) {
        List<Object> d = new ArrayList<>();
        for (Object o : Json.getList(s, "drones")) {
            Map<String, Object> m = (Map<String, Object>) o;
            List<Object> p = Json.getList(m, "pos");
            d.add(java.util.Arrays.asList(m.get("name"), p.get(0), p.get(1), m.get("state"), m.get("battery"), m.get("water"),
                    m.get("airborne"), Json.getString(m, "task", ""), Json.getString(m, "blockedBy", "")));
        }
        List<Object> dirt = new ArrayList<>();
        for (Object o : Json.getList(s, "strings")) dirt.add(((Map<String, Object>) o).get("dirt"));
        frames.add(Json.obj("t", s.get("tick"), "w", s.get("weather"), "p", s.get("powerKw"), "ir", s.get("irradiance"),
                "sp", s.get("storagePct"), "k", s.get("kpis"), "d", d, "s", dirt, "dl", s.get("deadlocks")));
    }

    private void writeReplay() {
        File f = new File(cfg.record);
        if (f.getAbsoluteFile().getParentFile() != null) f.getAbsoluteFile().getParentFile().mkdirs();
        Map<String, Object> rep = Json.obj("format", "solarclean-replay-1", "map", mapJson,
                "meta", Json.obj("env", cfg.env.name(), "strategy", cfg.strategy.name(), "supervisor", cfg.supervisor.name(),
                        "seed", cfg.seed, "drones", (long) cfg.drones, "ticks", (long) cfg.ticks),
                "weather", new ArrayList<>(knownWeather.values()), "frames", frames, "events", replayEvents);
        try (FileWriter w = new FileWriter(f, StandardCharsets.UTF_8)) {
            w.write(Json.stringify(rep));
            EventLog.log(getLocalName(), "Replay enregistré : " + f.getPath() + " (" + frames.size() + " images)");
        } catch (IOException e) {
            EventLog.log(getLocalName(), "Échec de l'écriture du replay : " + e.getMessage());
        }
    }

    @Override
    protected void takeDown() {
        if (server != null) server.stop(0);
        Msg.deregister(this);
    }
}
