package isi.iad.solarclean.gui;

import isi.iad.solarclean.SimConfig;
import isi.iad.solarclean.agents.MonitorAgent;
import isi.iad.solarclean.model.FarmMap;
import isi.iad.solarclean.util.Json;
import jade.gui.GuiEvent;

import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSlider;
import javax.swing.JSplitPane;
import javax.swing.JTabbedPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.table.DefaultTableModel;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridLayout;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Fenêtre de supervision : carte, indicateurs, drones, journal, superviseur et chat opérateur. */
public class MonitorFrame extends JFrame {

    private final MonitorAgent agent;
    private final FarmPanel farm;
    private final JLabel tickLbl = new JLabel(), powerLbl = new JLabel(), energyLbl = new JLabel(),
            effLbl = new JLabel(), cleanLbl = new JLabel(), deadLbl = new JLabel(), failLbl = new JLabel(),
            msgLbl = new JLabel(), weatherLbl = new JLabel(), forecastLbl = new JLabel(), tasksLbl = new JLabel();
    private final DefaultTableModel droneModel = new DefaultTableModel(
            new Object[]{"Drone", "État", "Batterie", "Eau", "Tâche", "Bloqué par"}, 0);
    private final JTextArea log = new JTextArea(), supervisor = new JTextArea(), chat = new JTextArea();
    private int logLines = 0;

    public MonitorFrame(MonitorAgent agent, SimConfig cfg) {
        super("SolarClean-MAS — " + cfg.env.label + " — stratégie " + cfg.strategy + " — superviseur " + cfg.supervisor);
        this.agent = agent;
        this.farm = new FarmPanel(new FarmMap(cfg.env));
        setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);

        // barre d'outils
        JPanel tools = new JPanel(new FlowLayout(FlowLayout.LEFT));
        JButton pause = new JButton("⏸ Pause"), resume = new JButton("▶ Reprendre");
        pause.addActionListener(e -> agent.postGuiEvent(new GuiEvent(this, MonitorAgent.EV_PAUSE)));
        resume.addActionListener(e -> agent.postGuiEvent(new GuiEvent(this, MonitorAgent.EV_RESUME)));
        JSlider speed = new JSlider(20, 600, cfg.tickMs);
        speed.setPreferredSize(new Dimension(180, 30));
        speed.addChangeListener(e -> {
            if (!speed.getValueIsAdjusting()) {
                GuiEvent ev = new GuiEvent(this, MonitorAgent.EV_SPEED);
                ev.addParameter(speed.getValue());
                agent.postGuiEvent(ev);
            }
        });
        tools.add(pause);
        tools.add(resume);
        tools.add(new JLabel("  Durée d'un tick (ms) :"));
        tools.add(speed);
        tools.add(new JLabel("   " + cfg.env.description));

        // indicateurs
        JPanel kpi = new JPanel(new GridLayout(0, 1, 2, 2));
        kpi.setBorder(BorderFactory.createTitledBorder("Indicateurs"));
        for (JLabel l : new JLabel[]{tickLbl, weatherLbl, forecastLbl, powerLbl, energyLbl, effLbl, cleanLbl,
                tasksLbl, deadLbl, failLbl, msgLbl}) {
            l.setFont(new Font("SansSerif", Font.PLAIN, 13));
            kpi.add(l);
        }
        JTable table = new JTable(droneModel);
        table.setEnabled(false);
        JScrollPane tableScroll = new JScrollPane(table);
        tableScroll.setPreferredSize(new Dimension(430, 220));
        tableScroll.setBorder(BorderFactory.createTitledBorder("Flotte de drones"));
        JPanel right = new JPanel();
        right.setLayout(new BoxLayout(right, BoxLayout.Y_AXIS));
        right.add(kpi);
        right.add(tableScroll);

        // onglets bas
        for (JTextArea a : new JTextArea[]{log, supervisor, chat}) {
            a.setEditable(false);
            a.setFont(new Font("Monospaced", Font.PLAIN, 12));
            a.setLineWrap(true);
        }
        JTabbedPane tabs = new JTabbedPane();
        tabs.add("Journal des agents", new JScrollPane(log));
        tabs.add("Décisions du superviseur IA", new JScrollPane(supervisor));
        JPanel chatPanel = new JPanel(new BorderLayout());
        chatPanel.add(new JScrollPane(chat), BorderLayout.CENTER);
        JTextField input = new JTextField();
        JButton ask = new JButton("Demander");
        Runnable send = () -> {
            String q = input.getText().trim();
            if (q.isEmpty()) return;
            appendChat("Opérateur", q, null);
            GuiEvent ev = new GuiEvent(this, MonitorAgent.EV_QUESTION);
            ev.addParameter(q);
            agent.postGuiEvent(ev);
            input.setText("");
        };
        ask.addActionListener(e -> send.run());
        input.addActionListener(e -> send.run());
        JPanel inputRow = new JPanel(new BorderLayout());
        inputRow.add(input, BorderLayout.CENTER);
        inputRow.add(ask, BorderLayout.EAST);
        chatPanel.add(inputRow, BorderLayout.SOUTH);
        tabs.add("Chat avec le superviseur", chatPanel);
        tabs.setPreferredSize(new Dimension(900, 210));

        JPanel top = new JPanel(new BorderLayout());
        top.add(farm, BorderLayout.CENTER);
        top.add(right, BorderLayout.EAST);
        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, top, tabs);
        split.setResizeWeight(0.75);
        getContentPane().add(tools, BorderLayout.NORTH);
        getContentPane().add(split, BorderLayout.CENTER);
        pack();
        setLocationRelativeTo(null);
    }

    @SuppressWarnings("unchecked")
    public void updateSnapshot(Map<String, Object> s) {
        farm.update(s);
        Map<String, Object> k = Json.getObj(s, "kpis");
        tickLbl.setText("Tick : " + s.get("tick") + " / " + s.get("maxTicks"));
        weatherLbl.setText("Météo actuelle : " + s.get("weather"));
        powerLbl.setText(String.format(Locale.FRANCE, "Puissance : %.1f kW", Json.getDouble(s, "powerKw", 0)));
        energyLbl.setText(String.format(Locale.FRANCE, "Énergie produite : %.1f kWh (%.0f %% du potentiel)",
                Json.getDouble(k, "energy_kwh", 0), 100 * Json.getDouble(k, "energy_ratio", 0)));
        effLbl.setText(String.format(Locale.FRANCE, "Rendement moyen : %.1f %%", 100 * Json.getDouble(k, "avg_efficiency", 0)));
        cleanLbl.setText("Nettoyages : " + k.get("cleanings") + " / " + k.get("requests") + " demandes — réponse moy. "
                + k.get("avg_response") + " ticks");
        deadLbl.setText("Interblocages détectés : " + k.get("deadlocks"));
        failLbl.setText("Pannes : " + k.get("battery_failures") + " — exposition aux intempéries : " + k.get("storm_exposure"));
        msgLbl.setText("Messages ACL échangés : " + k.get("acl_messages"));
        droneModel.setRowCount(0);
        for (Object o : Json.getList(s, "drones")) {
            Map<String, Object> d = (Map<String, Object>) o;
            droneModel.addRow(new Object[]{d.get("name"), d.get("state"), d.get("battery"), d.get("water"),
                    d.get("task"), d.get("blockedBy")});
        }
    }

    @SuppressWarnings("unchecked")
    public void updateForecast(Map<String, Object> f) {
        StringBuilder sb = new StringBuilder("Prévisions : ");
        List<Object> ev = Json.getList(f, "events");
        if (ev.isEmpty()) sb.append("rien d'annoncé");
        for (Object o : ev) {
            Map<String, Object> e = (Map<String, Object>) o;
            sb.append(e.get("type")).append(" à t=").append(e.get("start")).append("  ");
        }
        forecastLbl.setText(sb.toString());
    }

    @SuppressWarnings("unchecked")
    public void updateTasks(Map<String, Object> t) {
        int pending = 0, assigned = 0;
        for (Object o : Json.getList(t, "tasks")) {
            if ("PENDING".equals(((Map<String, Object>) o).get("status"))) pending++; else assigned++;
        }
        tasksLbl.setText("Tâches : " + pending + " en attente, " + assigned + " attribuées (stratégie " + t.get("strategy") + ")");
    }

    public void appendLog(String line) {
        javax.swing.SwingUtilities.invokeLater(() -> {
            log.append(line + "\n");
            if (++logLines > 600) {
                log.setText("");
                logLines = 0;
            }
            log.setCaretPosition(log.getDocument().getLength());
        });
    }

    public void appendSupervisor(String text, List<Object> trace) {
        supervisor.append(text + "\n");
        if (trace != null) for (Object o : trace) supervisor.append("    ↳ " + o + "\n");
        supervisor.setCaretPosition(supervisor.getDocument().getLength());
    }

    public void appendChat(String who, String text, List<Object> trace) {
        chat.append(who + " : " + text + "\n");
        if (trace != null) for (Object o : trace) chat.append("    (outil) " + o + "\n");
        chat.append("\n");
        chat.setCaretPosition(chat.getDocument().getLength());
    }

    public void simulationEnded() {
        tickLbl.setText(tickLbl.getText() + "  — TERMINÉ");
    }
}
