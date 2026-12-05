package isi.iad.solarclean.llm;

import isi.iad.solarclean.util.Json;

import java.util.Map;
import java.util.function.Function;

/**
 * Outil exposé au LLM : nom, description, schéma JSON des paramètres et
 * implémentation Java (qui, côté agent, se traduit souvent par des messages ACL).
 */
public class Tool {

    public final String name;
    public final String description;
    public final Map<String, Object> parameters;
    public final boolean action; // true = l'outil modifie le système (et non une simple lecture)
    private final Function<Map<String, Object>, Map<String, Object>> impl;

    public Tool(String name, String description, Map<String, Object> parameters, boolean action,
                Function<Map<String, Object>, Map<String, Object>> impl) {
        this.name = name;
        this.description = description;
        this.parameters = parameters;
        this.action = action;
        this.impl = impl;
    }

    public Map<String, Object> execute(Map<String, Object> args) {
        Map<String, Object> r = impl.apply(args);
        r.put("tool", name);
        return r;
    }

    /** Déclaration au format "tools" de l'API OpenAI. */
    public Map<String, Object> spec() {
        return Json.obj("type", "function", "function",
                Json.obj("name", name, "description", description, "parameters", parameters));
    }

    /** Raccourci pour écrire des schémas JSON. */
    public static Map<String, Object> schema(Object... props) {
        Map<String, Object> properties = Json.obj();
        java.util.List<Object> required = new java.util.ArrayList<>();
        for (int i = 0; i + 2 < props.length; i += 3) {
            String name = (String) props[i];
            String type = (String) props[i + 1];
            String desc = (String) props[i + 2];
            properties.put(name, Json.obj("type", type, "description", desc));
            required.add(name);
        }
        return Json.obj("type", "object", "properties", properties, "required", required);
    }
}
