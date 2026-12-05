package isi.iad.solarclean.llm;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Base de connaissances pour le <b>RAG</b> (Retrieval-Augmented Generation).
 * <p>
 * Les manuels d'exploitation (fichiers Markdown dans {@code resources/knowledge}) sont
 * découpés en passages (une section par titre), indexés par <b>TF-IDF</b>, puis
 * interrogés par similarité cosinus. Les passages retrouvés sont injectés dans le
 * contexte du LLM ou renvoyés par l'outil {@code search_maintenance_manual}.
 * <p>
 * Implémentation volontairement légère (sans base vectorielle externe) ; elle peut être
 * remplacée par des embeddings + une base vectorielle sans changer l'interface.
 */
public class KnowledgeBase {

    public static final String[] FILES = {
            "manuel_general.md", "desert.md", "cotier.md", "urbain.md", "neige.md", "montagne.md", "csp.md", "flotte_drones.md"
    };

    private static final Set<String> STOP = new HashSet<>(Arrays.asList(
            "le", "la", "les", "un", "une", "des", "de", "du", "et", "ou", "en", "au", "aux", "a", "est", "sont",
            "pour", "par", "sur", "dans", "avec", "que", "qui", "ne", "pas", "plus", "il", "elle", "on", "se",
            "ce", "cette", "ces", "son", "sa", "ses", "leur", "leurs", "d", "l", "s", "y", "si", "the", "of", "to"));

    public static final class Passage {
        public final String source;
        public final String title;
        public final String text;
        final Map<String, Double> vec = new HashMap<>();

        Passage(String source, String title, String text) {
            this.source = source;
            this.title = title;
            this.text = text;
        }
    }

    private final List<Passage> passages = new ArrayList<>();
    private final Map<String, Double> idf = new HashMap<>();

    public KnowledgeBase() {
        for (String f : FILES) load(f);
        buildIndex();
    }

    private void load(String file) {
        try (InputStream in = KnowledgeBase.class.getResourceAsStream("/knowledge/" + file)) {
            if (in == null) return;
            BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line, title = file;
            StringBuilder sb = new StringBuilder();
            while ((line = r.readLine()) != null) {
                if (line.startsWith("#")) {
                    if (sb.toString().trim().length() > 0) passages.add(new Passage(file, title, sb.toString().trim()));
                    sb.setLength(0);
                    title = line.replaceAll("^#+\\s*", "");
                } else {
                    sb.append(line).append('\n');
                }
            }
            if (sb.toString().trim().length() > 0) passages.add(new Passage(file, title, sb.toString().trim()));
        } catch (Exception e) {
            System.err.println("Base de connaissances : impossible de lire " + file + " : " + e.getMessage());
        }
    }

    static List<String> tokens(String s) {
        String n = Normalizer.normalize(s.toLowerCase(), Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        List<String> out = new ArrayList<>();
        for (String t : n.split("[^a-z0-9]+")) {
            if (t.length() < 2 || STOP.contains(t)) continue;
            // racinisation minimale : pluriels
            if (t.length() > 4 && t.endsWith("s")) t = t.substring(0, t.length() - 1);
            out.add(t);
        }
        return out;
    }

    private void buildIndex() {
        Map<String, Integer> df = new HashMap<>();
        List<Map<String, Integer>> tfs = new ArrayList<>();
        for (Passage p : passages) {
            Map<String, Integer> tf = new HashMap<>();
            for (String t : tokens(p.title + " " + p.text)) tf.merge(t, 1, Integer::sum);
            for (String t : tf.keySet()) df.merge(t, 1, Integer::sum);
            tfs.add(tf);
        }
        int n = passages.size();
        for (Map.Entry<String, Integer> e : df.entrySet()) idf.put(e.getKey(), Math.log((1.0 + n) / (1.0 + e.getValue())) + 1);
        for (int i = 0; i < n; i++) {
            Passage p = passages.get(i);
            double norm = 0;
            for (Map.Entry<String, Integer> e : tfs.get(i).entrySet()) {
                double w = (1 + Math.log(e.getValue())) * idf.get(e.getKey());
                p.vec.put(e.getKey(), w);
                norm += w * w;
            }
            norm = Math.sqrt(norm);
            for (Map.Entry<String, Double> e : p.vec.entrySet()) e.setValue(e.getValue() / norm);
        }
    }

    /** Recherche des k passages les plus pertinents pour la requête. */
    public List<Passage> search(String query, int k) {
        Map<String, Double> q = new HashMap<>();
        for (String t : tokens(query)) q.merge(t, idf.getOrDefault(t, 0.0), Double::sum);
        List<double[]> scored = new ArrayList<>();
        for (int i = 0; i < passages.size(); i++) {
            double s = 0;
            for (Map.Entry<String, Double> e : q.entrySet()) s += e.getValue() * passages.get(i).vec.getOrDefault(e.getKey(), 0.0);
            if (s > 0) scored.add(new double[]{s, i});
        }
        scored.sort((a, b) -> Double.compare(b[0], a[0]));
        List<Passage> res = new ArrayList<>();
        for (int i = 0; i < Math.min(k, scored.size()); i++) res.add(passages.get((int) scored.get(i)[1]));
        return res;
    }

    public int size() {
        return passages.size();
    }
}
