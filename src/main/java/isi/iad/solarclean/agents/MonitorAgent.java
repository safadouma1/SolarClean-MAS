package isi.iad.solarclean.agents;

import isi.iad.solarclean.SimConfig;
import isi.iad.solarclean.gui.MonitorFrame;
import isi.iad.solarclean.util.EventLog;
import isi.iad.solarclean.util.Json;
import isi.iad.solarclean.util.Msg;
import jade.core.AID;
import jade.core.behaviours.CyclicBehaviour;
import jade.gui.GuiAgent;
import jade.gui.GuiEvent;
import jade.lang.acl.ACLMessage;

import javax.swing.SwingUtilities;
import java.util.List;
import java.util.Map;

/**
 * <b>Agent Moniteur</b> (agent d'interface homme-machine), basé sur {@link GuiAgent} :
 * les actions de l'opérateur dans la fenêtre Swing sont transmises à l'agent par
 * {@code postGuiEvent} puis traitées dans le thread de l'agent ({@code onGuiEvent}),
 * qui les traduit en messages ACL (pause, vitesse, question au superviseur).
 */
public class MonitorAgent extends GuiAgent {

    public static final int EV_PAUSE = 1, EV_RESUME = 2, EV_SPEED = 3, EV_QUESTION = 4;

    private MonitorFrame frame;

    @Override
    protected void setup() {
        SimConfig cfg = (SimConfig) getArguments()[0];
        Msg.register(this, "operator-monitor", Msg.SVC_MONITOR, Msg.SVC_OBSERVER);
        SwingUtilities.invokeLater(() -> {
            frame = new MonitorFrame(this, cfg);
            frame.setVisible(true);
            EventLog.addListener(frame::appendLog);
        });

        addBehaviour(new CyclicBehaviour(this) {
            @Override
            public void action() {
                ACLMessage m = receive();
                if (m == null) { block(); return; }
                if (frame == null) return;
                String conv = m.getConversationId() == null ? "" : m.getConversationId();
                Map<String, Object> c = Msg.content(m);
                switch (conv) {
                    case Msg.CONV_SNAPSHOT:
                        SwingUtilities.invokeLater(() -> frame.updateSnapshot(c));
                        break;
                    case Msg.CONV_FORECAST:
                        SwingUtilities.invokeLater(() -> frame.updateForecast(c));
                        break;
                    case Msg.CONV_TASKS_STATUS:
                        SwingUtilities.invokeLater(() -> frame.updateTasks(c));
                        break;
                    case Msg.CONV_SUPERVISOR_LOG:
                        SwingUtilities.invokeLater(() -> frame.appendSupervisor("t=" + c.get("tick") + " : "
                                + Json.getString(c, "answer", ""), Json.getList(c, "trace")));
                        break;
                    case Msg.CONV_OPERATOR:
                        SwingUtilities.invokeLater(() -> frame.appendChat("Superviseur", Json.getString(c, "answer", ""),
                                Json.getList(c, "trace")));
                        break;
                    case Msg.CONV_END:
                        SwingUtilities.invokeLater(() -> frame.simulationEnded());
                        break;
                    default:
                        break;
                }
            }
        });
    }

    @Override
    protected void onGuiEvent(GuiEvent ev) {
        switch (ev.getType()) {
            case EV_PAUSE:
            case EV_RESUME:
                sendToEnv(Json.obj("cmd", ev.getType() == EV_PAUSE ? "pause" : "resume"));
                break;
            case EV_SPEED:
                sendToEnv(Json.obj("cmd", "speed", "value", (long) (Integer) ev.getParameter(0)));
                break;
            case EV_QUESTION:
                List<AID> sup = Msg.search(this, Msg.SVC_SUPERVISOR);
                if (sup.isEmpty()) {
                    SwingUtilities.invokeLater(() -> frame.appendChat("Système",
                            "Aucun superviseur actif (lancez avec --supervisor MOCK ou LLM).", null));
                    return;
                }
                Msg.send(this, Msg.create(ACLMessage.REQUEST, Msg.CONV_OPERATOR,
                        Json.obj("question", ev.getParameter(0)), sup.get(0)));
                break;
            default:
                break;
        }
    }

    private void sendToEnv(Map<String, Object> content) {
        List<AID> env = Msg.search(this, Msg.SVC_ENV);
        if (!env.isEmpty()) Msg.send(this, Msg.create(ACLMessage.REQUEST, Msg.CONV_CONTROL, content, env.get(0)));
    }

    @Override
    protected void takeDown() {
        Msg.deregister(this);
        if (frame != null) frame.dispose();
    }
}
