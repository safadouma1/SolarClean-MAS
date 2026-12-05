package isi.iad.solarclean;

import isi.iad.solarclean.model.EnvironmentProfile;

/**
 * Paramètres d'une simulation (transmis en argument à chaque agent JADE).
 * <pre>  --env DESERT --drones 5 --strategy CNP --supervisor MOCK --ticks 900 --seed 42 --gui</pre>
 */
public class SimConfig {

    /** Stratégie d'allocation des tâches de nettoyage par le Coordinateur. */
    public enum Strategy { NONE, RANDOM, NEAREST, CNP }

    /** Superviseur agentique : absent, LLM simulé (hors-ligne, déterministe) ou vrai LLM. */
    public enum SupervisorMode { NONE, MOCK, LLM }

    public EnvironmentProfile env = EnvironmentProfile.DESERT;
    public int drones = 5;
    public Strategy strategy = Strategy.CNP;
    public SupervisorMode supervisor = SupervisorMode.MOCK;

    /** Architecture agentique : un superviseur central, ou 4 chefs de zone LLM qui négocient (décentralisée). */
    public enum Architecture { CENTRAL, DECENTRAL }

    public Architecture architecture = Architecture.CENTRAL;
    public boolean testLlm = false;          // test de connexion au LLM (sans simulation)
    public int ticks = 900;
    public int tickMs = 120;
    public long seed = 42;
    public int batteryCapacity = 150;      // énergie max d'un drone (avant facteur climatique)
    public int waterCapacity = 24;         // réservoir d'eau de nettoyage (unités)
    public double cleanThreshold = 0.35;   // seuil de salissure déclenchant une demande de nettoyage
    public int supervisorPeriod = 5;       // le superviseur raisonne toutes les N ticks (et à chaque changement de météo)
    public boolean gui = false;
    public boolean rma = false;
    public boolean sniffer = false;
    public boolean verbose = true;
    public boolean web = false;            // interface 3D dans le navigateur (agent Viewer3DAgent)
    public int webPort = 8090;
    public String record = null;           // fichier de replay à enregistrer (JSON)
    public int port = 1099;
    public String csv = null;
    public String label = "run";

    // LLM (API compatible OpenAI : OpenAI, Groq, Mistral, OpenRouter, Ollama, LM Studio, ...)
    public String llmBaseUrl = envOr("LLM_BASE_URL", "https://api.openai.com/v1");
    public String llmModel = envOr("LLM_MODEL", "gpt-4o-mini");
    public String llmApiKey = envOr("LLM_API_KEY", envOr("OPENAI_API_KEY", ""));
    public int llmTimeout = Integer.parseInt(envOr("LLM_TIMEOUT", "0"));   // secondes (0 = automatique)

    /** Modèle local (Ollama, LM Studio) : souvent petit et lent sur CPU. */
    public boolean llmLocal() {
        return llmBaseUrl.contains("localhost") || llmBaseUrl.contains("127.0.0.1");
    }

    /** Mode compact (prompts et résultats d'outils raccourcis) : automatique pour un modèle local. */
    public boolean llmCompact() {
        return llmLocal() || "1".equals(System.getenv("LLM_COMPACT"));
    }

    public int llmTimeoutSec() {
        return llmTimeout > 0 ? llmTimeout : (llmLocal() ? 300 : 90);
    }

    private static String envOr(String k, String def) {
        String v = System.getenv(k);
        return v == null || v.isEmpty() ? def : v;
    }

    public int effectiveBattery() {
        return (int) Math.round(batteryCapacity * env.batteryFactor);
    }

    public static SimConfig parse(String[] args) {
        SimConfig c = new SimConfig();
        boolean tickSet = false;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            String v = i + 1 < args.length ? args[i + 1] : "";
            switch (a) {
                case "--env": c.env = EnvironmentProfile.valueOf(v.toUpperCase()); i++; break;
                case "--drones": c.drones = Integer.parseInt(v); i++; break;
                case "--strategy": c.strategy = Strategy.valueOf(v.toUpperCase()); i++; break;
                case "--supervisor": c.supervisor = SupervisorMode.valueOf(v.toUpperCase()); i++; break;
                case "--ticks": c.ticks = Integer.parseInt(v); i++; break;
                case "--tick-ms": c.tickMs = Integer.parseInt(v); tickSet = true; i++; break;
                case "--seed": c.seed = Long.parseLong(v); i++; break;
                case "--battery": c.batteryCapacity = Integer.parseInt(v); i++; break;
                case "--water": c.waterCapacity = Integer.parseInt(v); i++; break;
                case "--threshold": c.cleanThreshold = Double.parseDouble(v); i++; break;
                case "--supervisor-period": c.supervisorPeriod = Integer.parseInt(v); i++; break;
                case "--port": c.port = Integer.parseInt(v); i++; break;
                case "--csv": c.csv = v; i++; break;
                case "--label": c.label = v; i++; break;
                case "--llm-url": c.llmBaseUrl = v; i++; break;
                case "--llm-model": c.llmModel = v; i++; break;
                case "--llm-key": c.llmApiKey = v; i++; break;
                case "--llm-timeout": c.llmTimeout = Integer.parseInt(v); i++; break;
                case "--gui": c.gui = true; break;
                case "--rma": c.rma = true; break;
                case "--sniffer": c.sniffer = true; break;
                case "--quiet": c.verbose = false; break;
                case "--web": c.web = true; break;
                case "--architecture": c.architecture = Architecture.valueOf(v.toUpperCase()); i++; break;
                case "--test-llm": c.testLlm = true; break;
                case "--web-port": c.webPort = Integer.parseInt(v); i++; break;
                case "--record": c.record = v; i++; break;
                default: System.err.println("Option inconnue ignorée : " + a);
            }
        }
        if (!c.gui && !c.web && !tickSet) c.tickMs = 8; // sans interface : simulation accélérée
        if (c.web && !c.gui && !tickSet) c.tickMs = 150; // interface 3D : vitesse confortable à regarder
        // vrai LLM : simulation plus lente pour laisser au modèle le temps de répondre (et respecter les quotas gratuits)
        if (c.supervisor == SupervisorMode.LLM && !tickSet && (c.web || c.gui)) c.tickMs = 400;
        c.drones = Math.max(1, Math.min(c.drones, 9));
        return c;
    }

    @Override
    public String toString() {
        return String.format("env=%s drones=%d strategy=%s supervisor=%s architecture=%s ticks=%d seed=%d",
                env, drones, strategy, supervisor, architecture, ticks, seed);
    }
}
