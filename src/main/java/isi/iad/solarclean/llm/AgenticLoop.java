package isi.iad.solarclean.llm;

import isi.iad.solarclean.util.Json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Boucle agentique de type <b>ReAct</b> (raisonner -> agir -> observer) :
 * <ol>
 *   <li>le LLM reçoit le rôle (prompt système), le contexte (RAG + observation) et la liste des outils ;</li>
 *   <li>il répond soit par du texte (décision finale), soit par des appels d'outils ;</li>
 *   <li>les outils sont exécutés par l'agent JADE, leurs résultats sont renvoyés au LLM ;</li>
 *   <li>on recommence jusqu'à la réponse finale ou la limite de pas.</li>
 * </ol>
 * <b>Garde-fous</b> : outils inconnus refusés, arguments invalides signalés au modèle,
 * nombre de pas et nombre d'actions par cycle limités, toute exception capturée.
 */
public class AgenticLoop {

    public static final class Result {
        public String answer = "";
        public final List<String> trace = new ArrayList<>();
        public int actions = 0;
        public String error;
    }

    private final LlmClient llm;
    private final Map<String, Tool> tools = new LinkedHashMap<>();
    private final int maxSteps;
    private final int maxActions;
    private int maxToolChars = 6000;

    public AgenticLoop(LlmClient llm, List<Tool> toolList, int maxSteps, int maxActions) {
        this.llm = llm;
        for (Tool t : toolList) tools.put(t.name, t);
        this.maxSteps = maxSteps;
        this.maxActions = maxActions;
    }

    /** Mode compact pour les petits modèles locaux : résultats d'outils tronqués, moins de pas. */
    public AgenticLoop compact(boolean on) {
        if (on) maxToolChars = 700;
        return this;
    }

    public Result run(String systemPrompt, String userPrompt) {
        Result res = new Result();
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Json.obj("role", "system", "content", systemPrompt));
        messages.add(Json.obj("role", "user", "content", userPrompt));
        List<Map<String, Object>> specs = new ArrayList<>();
        for (Tool t : tools.values()) specs.add(t.spec());
        try {
            for (int step = 0; step < maxSteps; step++) {
                LlmClient.ChatResult r = llm.chat(messages, specs);
                if (r.toolCalls.isEmpty()) {
                    res.answer = r.content;
                    return res;
                }
                List<Object> calls = new ArrayList<>();
                for (LlmClient.ToolCall c : r.toolCalls) {
                    calls.add(Json.obj("id", c.id, "type", "function",
                            "function", Json.obj("name", c.name, "arguments", c.arguments)));
                }
                messages.add(Json.obj("role", "assistant", "content", r.content, "tool_calls", calls));
                for (LlmClient.ToolCall c : r.toolCalls) {
                    Map<String, Object> out;
                    Tool t = tools.get(c.name);
                    if (t == null) {
                        out = Json.obj("tool", c.name, "error", "outil inconnu");
                    } else if (t.action && res.actions >= maxActions) {
                        out = Json.obj("tool", c.name, "error", "limite d'actions atteinte pour ce cycle (garde-fou)");
                    } else {
                        try {
                            Map<String, Object> args = Json.parseObject(c.arguments);
                            out = t.execute(args);
                            if (t.action && !out.containsKey("error")) res.actions++;
                        } catch (RuntimeException e) {
                            out = Json.obj("tool", c.name, "error", "arguments invalides : " + e.getMessage());
                        }
                    }
                    String outStr = Json.stringify(out);
                    res.trace.add(c.name + "(" + c.arguments + ") -> " + (outStr.length() > 160 ? outStr.substring(0, 160) + "…" : outStr));
                    String forModel = outStr.length() > maxToolChars ? outStr.substring(0, maxToolChars) + "…(tronqué)" : outStr;
                    messages.add(Json.obj("role", "tool", "tool_call_id", c.id, "content", forModel));
                }
            }
            res.answer = "(limite de raisonnement atteinte)";
        } catch (Exception e) {
            String m = e.getMessage();
            res.error = e.getClass().getSimpleName() + (m == null || m.isEmpty() ? "" : " : " + m);
            res.answer = "Erreur LLM : " + res.error;
        }
        return res;
    }
}
