package isi.iad.solarclean.llm;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Abstraction d'un modèle de langage capable d'appeler des outils (function calling).
 * Les messages suivent le format "chat completions" d'OpenAI :
 * {@code {role: system|user|assistant|tool, content, tool_calls?, tool_call_id?}}.
 */
public interface LlmClient {

    /** Appel d'outil demandé par le modèle. */
    final class ToolCall {
        public final String id;
        public final String name;
        public final String arguments; // JSON

        public ToolCall(String id, String name, String arguments) {
            this.id = id;
            this.name = name;
            this.arguments = arguments == null || arguments.isEmpty() ? "{}" : arguments;
        }
    }

    /** Réponse du modèle : du texte et/ou des appels d'outils. */
    final class ChatResult {
        public final String content;
        public final List<ToolCall> toolCalls;

        public ChatResult(String content, List<ToolCall> toolCalls) {
            this.content = content == null ? "" : content;
            this.toolCalls = toolCalls == null ? new ArrayList<>() : toolCalls;
        }
    }

    ChatResult chat(List<Map<String, Object>> messages, List<Map<String, Object>> tools) throws Exception;

    String name();
}
