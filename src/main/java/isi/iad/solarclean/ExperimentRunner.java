package isi.iad.solarclean;

import isi.iad.solarclean.model.EnvironmentProfile;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Campagne d'expériences : chaque simulation tourne dans sa propre JVM (plateforme JADE
 * indépendante, port distinct) ; les résultats sont fusionnés dans {@code results/results.csv}.
 *
 * <pre>
 * java -cp ... isi.iad.solarclean.ExperimentRunner [--seeds 3] [--ticks 900] [--parallel 3] [--envs DESERT,SNOW]
 * </pre>
 */
public final class ExperimentRunner {

    private ExperimentRunner() { }

    /** Configurations comparées : {stratégie, superviseur, libellé}. */
    static final String[][] CONFIGS = {
            {"NONE", "NONE", "Sans nettoyage", "CENTRAL"},
            {"RANDOM", "NONE", "Aleatoire", "CENTRAL"},
            {"NEAREST", "NONE", "Plus proche", "CENTRAL"},
            {"CNP", "NONE", "Contract Net", "CENTRAL"},
            {"CNP", "MOCK", "Contract Net + IA", "CENTRAL"},
            {"CNP", "MOCK", "Contract Net + IA decentralisee", "DECENTRAL"},
    };

    public static void main(String[] args) throws Exception {
        int seeds = 3, ticks = 900, parallel = 3, drones = 5;
        List<EnvironmentProfile> envs = new ArrayList<>(List.of(EnvironmentProfile.values()));
        for (int i = 0; i < args.length - 1; i++) {
            switch (args[i]) {
                case "--seeds": seeds = Integer.parseInt(args[++i]); break;
                case "--ticks": ticks = Integer.parseInt(args[++i]); break;
                case "--parallel": parallel = Integer.parseInt(args[++i]); break;
                case "--drones": drones = Integer.parseInt(args[++i]); break;
                case "--envs":
                    envs.clear();
                    for (String e : args[++i].split(",")) envs.add(EnvironmentProfile.valueOf(e.trim().toUpperCase()));
                    break;
                default: break;
            }
        }
        File runsDir = new File("results/runs");
        runsDir.mkdirs();
        for (File f : runsDir.listFiles()) f.delete();
        String cp = System.getProperty("java.class.path");
        String java = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";

        List<List<String>> jobs = new ArrayList<>();
        int id = 0;
        for (EnvironmentProfile env : envs) {
            for (String[] c : CONFIGS) {
                for (int s = 1; s <= seeds; s++) {
                    id++;
                    List<String> cmd = new ArrayList<>(List.of(java, "-cp", cp, "isi.iad.solarclean.Main",
                            "--env", env.name(), "--strategy", c[0], "--supervisor", c[1], "--seed", String.valueOf(s),
                            "--ticks", String.valueOf(ticks), "--drones", String.valueOf(drones),
                            "--label", c[2], "--architecture", c[3], "--quiet", "--port", String.valueOf(21000 + id),
                            "--csv", new File(runsDir, String.format("run_%03d.csv", id)).getPath()));
                    jobs.add(cmd);
                }
            }
        }
        System.out.println(jobs.size() + " simulations à exécuter (" + parallel + " en parallèle)...");
        ExecutorService pool = Executors.newFixedThreadPool(parallel);
        AtomicInteger done = new AtomicInteger();
        final int total = jobs.size();
        for (List<String> cmd : jobs) {
            pool.submit(() -> {
                try {
                    Process p = new ProcessBuilder(cmd).redirectErrorStream(true)
                            .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
                    if (!p.waitFor(10, TimeUnit.MINUTES)) p.destroyForcibly();
                } catch (IOException | InterruptedException e) {
                    System.err.println("Échec : " + e.getMessage());
                }
                System.out.printf("  [%d/%d] %s %s %s seed=%s%n", done.incrementAndGet(), total,
                        cmd.get(cmd.indexOf("--env") + 1), cmd.get(cmd.indexOf("--strategy") + 1),
                        cmd.get(cmd.indexOf("--supervisor") + 1), cmd.get(cmd.indexOf("--seed") + 1));
            });
        }
        pool.shutdown();
        pool.awaitTermination(1, TimeUnit.DAYS);

        // fusion
        List<String> out = new ArrayList<>();
        File[] files = runsDir.listFiles((d, n) -> n.endsWith(".csv"));
        Arrays.sort(files);
        for (File f : files) {
            List<String> lines = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8);
            if (out.isEmpty() && !lines.isEmpty()) out.add(lines.get(0));
            if (lines.size() > 1) out.add(lines.get(1));
        }
        Files.write(new File("results/results.csv").toPath(), out, StandardCharsets.UTF_8);
        System.out.println("Résultats : results/results.csv (" + (out.size() - 1) + " lignes)");
    }
}
