package isi.iad.solarclean.util;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/** Journal d'événements de la simulation (console + abonnés, ex. l'interface graphique). */
public final class EventLog {

    private EventLog() { }

    private static final List<Consumer<String>> LISTENERS = new CopyOnWriteArrayList<>();
    private static volatile boolean verbose = true;
    private static volatile int tick = 0;

    public static void setVerbose(boolean v) { verbose = v; }
    public static void setTick(int t) { tick = t; }
    public static int tick() { return tick; }

    public static void addListener(Consumer<String> l) { LISTENERS.add(l); }

    public static void log(String source, String text) {
        String line = String.format("[t=%4d] %-12s %s", tick, source, text);
        if (verbose) System.out.println(line);
        for (Consumer<String> l : LISTENERS) l.accept(line);
    }
}
