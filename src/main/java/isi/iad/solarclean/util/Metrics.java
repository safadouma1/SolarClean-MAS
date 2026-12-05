package isi.iad.solarclean.util;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Indicateurs de performance (instrumentation uniquement : aucun agent ne lit
 * ces compteurs pour décider ; ils ne communiquent que par messages ACL).
 */
public final class Metrics {

    private static final Map<String, AtomicLong> COUNTERS = new ConcurrentHashMap<>();
    private static final List<Integer> RESPONSE_ALL = new ArrayList<>();
    private static final List<Integer> RESPONSE_URGENT = new ArrayList<>();

    private Metrics() { }

    public static void inc(String key) { add(key, 1); }

    public static void add(String key, long v) {
        COUNTERS.computeIfAbsent(key, k -> new AtomicLong()).addAndGet(v);
    }

    public static long get(String key) {
        AtomicLong a = COUNTERS.get(key);
        return a == null ? 0 : a.get();
    }

    /** Temps de réponse = de la demande du capteur jusqu'à la fin du nettoyage. */
    public static synchronized void response(int ticks, boolean urgent) {
        RESPONSE_ALL.add(ticks);
        if (urgent) RESPONSE_URGENT.add(ticks);
    }

    private static synchronized double mean(List<Integer> l) {
        if (l.isEmpty()) return 0;
        double s = 0;
        for (int v : l) s += v;
        return s / l.size();
    }

    // énergies stockées en Wh (entiers) pour rester thread-safe avec AtomicLong
    public static double producedKwh() { return get("farm.produced_wh") / 1000.0; }
    public static double potentialKwh() { return get("farm.potential_wh") / 1000.0; }

    public static double avgEfficiency() {
        long t = get("farm.ticks");
        return t == 0 ? 0 : get("farm.eff_milli") / 1000.0 / t;
    }

    public static final String HEADER = "label,env,strategy,supervisor,seed,drones,ticks,energy_kwh,potential_kwh,"
            + "energy_ratio,avg_efficiency,lost_kwh,requests,cleanings,avg_response,avg_response_urgent,water_used,"
            + "water_wasted,drone_energy,moves,refused_moves,collisions,deadlocks,negotiations,yields,"
            + "battery_failures,storm_exposure,charges,auctions,messages,supervisor_actions,architecture,council_votes,council_consensus,council_claims,"
            + "council_agreements,council_rejections";

    public static synchronized String csvRow(String label, String env, String strategy, String sup, long seed,
                                             int drones, int ticks, String architecture) {
        double prod = producedKwh(), pot = potentialKwh();
        return String.join(",", label, env, strategy, sup, String.valueOf(seed), String.valueOf(drones),
                String.valueOf(ticks), f(prod), f(pot), f(pot == 0 ? 0 : prod / pot), f(avgEfficiency()), f(pot - prod),
                l("tasks.requested"), l("tasks.done"), f(mean(RESPONSE_ALL)), f(mean(RESPONSE_URGENT)),
                l("water.used"), l("water.wasted"), f(get("drone.energy_d") / 10.0), l("drone.moves"),
                l("env.refused"), l("env.collisions"), l("env.deadlocks"), l("drone.negotiations"), l("drone.yields"),
                l("drone.failures"), l("drone.storm_exposure"), l("drone.charges"), l("coord.auctions"),
                l("acl.messages"), l("supervisor.actions"), architecture, l("council.votes"),
                l("council.ground_decisions"), l("council.claims"), l("council.agreements"), l("council.rejections"));
    }

    public static synchronized String summary() {
        double prod = producedKwh(), pot = potentialKwh();
        return String.format(Locale.FRANCE,
                "Énergie produite : %.1f kWh / %.1f kWh possibles (%.1f %%) | rendement moyen %.1f %%%n"
                        + "Nettoyages : %d / %d demandes | temps de réponse moy. %.1f ticks (urgent %.1f)%n"
                        + "Eau utilisée : %d (gaspillée en tempête : %d) | énergie drones : %.1f | déplacements : %d%n"
                        + "Mouvements refusés : %d | collisions : %d | interblocages : %d | négociations : %d | cessions : %d%n"
                        + "Pannes batterie : %d | exposition aux tempêtes : %d | recharges : %d | enchères : %d | messages ACL : %d | actions superviseur : %d",
                prod, pot, pot == 0 ? 0 : 100 * prod / pot, 100 * avgEfficiency(),
                get("tasks.done"), get("tasks.requested"), mean(RESPONSE_ALL), mean(RESPONSE_URGENT),
                get("water.used"), get("water.wasted"), get("drone.energy_d") / 10.0, get("drone.moves"),
                get("env.refused"), get("env.collisions"), get("env.deadlocks"), get("drone.negotiations"),
                get("drone.yields"), get("drone.failures"), get("drone.storm_exposure"), get("drone.charges"),
                get("coord.auctions"), get("acl.messages"), get("supervisor.actions"));
    }

    public static synchronized Map<String, Object> kpis() {
        double prod = producedKwh(), pot = potentialKwh();
        return Json.obj("energy_kwh", r(prod), "energy_ratio", r(pot == 0 ? 0 : prod / pot),
                "avg_efficiency", r(avgEfficiency()), "cleanings", get("tasks.done"),
                "requests", get("tasks.requested"), "avg_response", r(mean(RESPONSE_ALL)),
                "water_used", get("water.used"), "deadlocks", get("env.deadlocks"),
                "battery_failures", get("drone.failures"), "storm_exposure", get("drone.storm_exposure"),
                "acl_messages", get("acl.messages"));
    }

    public static void appendCsv(String path, String row) {
        try {
            File file = new File(path);
            boolean header = !file.exists() || file.length() == 0;
            if (file.getAbsoluteFile().getParentFile() != null) file.getAbsoluteFile().getParentFile().mkdirs();
            try (FileWriter w = new FileWriter(file, true)) {
                if (header) w.write(HEADER + "\n");
                w.write(row + "\n");
            }
        } catch (IOException e) {
            System.err.println("Impossible d'écrire le CSV : " + e.getMessage());
        }
    }

    private static double r(double d) { return Math.round(d * 100) / 100.0; }
    private static String f(double d) { return String.format(Locale.US, "%.2f", d); }
    private static String l(String k) { return String.valueOf(get(k)); }
}
