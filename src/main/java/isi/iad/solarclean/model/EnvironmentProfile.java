package isi.iad.solarclean.model;

/**
 * Les différents environnements dans lesquels la ferme solaire peut être installée.
 * Chaque profil modifie la dynamique d'encrassement, la consommation des drones,
 * les obstacles et le type d'événements météo.
 */
public enum EnvironmentProfile {

    DESERT("Désert", "Poussière et sable : encrassement rapide, tempêtes de sable.",
            0.0016, 1.0, 1.0, false, "SANDSTORM", 2, 45),

    COASTAL("Côtier", "Dépôts de sel et embruns, rafales de vent qui augmentent la consommation.",
            0.0009, 1.3, 1.0, false, "GUST", 3, 35),

    URBAN("Toit urbain", "Toiture encombrée (antennes, cheminées), salissures ponctuelles (oiseaux, feuilles).",
            0.0006, 1.0, 1.0, true, "BIRDS", 6, 1),

    SNOW("Montagne enneigée", "Chutes de neige qui couvrent les panneaux, froid qui réduit l'autonomie des batteries.",
            0.0004, 1.15, 0.75, false, "SNOWFALL", 2, 40),

    MOUNTAIN("Montagne solaire (Chine)", "Panneaux en terrasses sur les pentes, rochers, vol en altitude coûteux, brouillard de montagne.",
            0.0010, 1.4, 0.95, true, "FOG", 3, 35),

    CSP("Centrale solaire à tour (CSP)", "Champ d'héliostats (miroirs) concentrant la lumière sur une tour : "
            + "chaleur stockée dans des sels fondus puis turbine. Désert, tempêtes de sable ; un miroir sale réfléchit mal.",
            0.0013, 1.0, 1.0, false, "SANDSTORM", 2, 40);

    /** Vrai pour la centrale thermodynamique à concentration (miroirs + tour + stockage). */
    public boolean isCsp() {
        return this == CSP;
    }

    public final String label;
    public final String description;
    /** encrassement moyen ajouté à chaque tick (0..1) */
    public final double dustRate;
    /** multiplicateur de consommation d'énergie en vol (vent, froid) */
    public final double flightEnergyFactor;
    /** multiplicateur de capacité batterie (le froid réduit la capacité utile) */
    public final double batteryFactor;
    /** obstacles supplémentaires sur la carte */
    public final boolean extraObstacles;
    /** type d'événement météo propre à l'environnement */
    public final String eventType;
    public final int eventCount;
    public final int eventDuration;

    EnvironmentProfile(String label, String description, double dustRate, double flightEnergyFactor,
                       double batteryFactor, boolean extraObstacles, String eventType, int eventCount, int eventDuration) {
        this.label = label;
        this.description = description;
        this.dustRate = dustRate;
        this.flightEnergyFactor = flightEnergyFactor;
        this.batteryFactor = batteryFactor;
        this.extraObstacles = extraObstacles;
        this.eventType = eventType;
        this.eventCount = eventCount;
        this.eventDuration = eventDuration;
    }

    /** Événement "dangereux" pour le vol : il vaut mieux poser les drones. */
    public static boolean isFlightHazard(String type) {
        return "SANDSTORM".equals(type) || "GUST".equals(type) || "SNOWFALL".equals(type) || "FOG".equals(type);
    }
}
