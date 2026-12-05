package isi.iad.solarclean.model;

import isi.iad.solarclean.util.Json;

import java.util.Map;

/** Tâche de nettoyage d'une chaîne de panneaux, émise par un capteur de zone. */
public class CleaningTask {

    public enum Status { PENDING, ASSIGNED, DONE }

    public final String id;
    public final String stringId;
    public final String zone;
    public final Position service;
    public double dirt;           // niveau de salissure mesuré lors de la demande
    public boolean urgent;
    public final int createdTick;

    // suivi côté Coordinateur
    public Status status = Status.PENDING;
    public String drone;
    public int assignedTick = -1;
    public int doneTick = -1;
    public int attempts = 0;
    public jade.lang.acl.ACLMessage request; // REQUEST d'origine (pour répondre au capteur)

    public CleaningTask(String id, String stringId, String zone, Position service, double dirt, boolean urgent, int createdTick) {
        this.id = id;
        this.stringId = stringId;
        this.zone = zone;
        this.service = service;
        this.dirt = dirt;
        this.urgent = urgent;
        this.createdTick = createdTick;
    }

    /** Durée de nettoyage estimée (ticks) : plus c'est sale, plus c'est long. */
    public static int estimatedCleaningTicks(double dirt) {
        return 2 + (int) Math.ceil(dirt / 0.15);
    }

    public Map<String, Object> toJson() {
        return Json.obj("id", id, "string", stringId, "zone", zone, "service", service.toJson(),
                "dirt", Math.round(dirt * 100) / 100.0, "urgent", urgent, "created", (long) createdTick);
    }

    public static CleaningTask fromJson(Map<String, Object> m) {
        return new CleaningTask(Json.getString(m, "id", "?"), Json.getString(m, "string", "?"),
                Json.getString(m, "zone", "?"), Position.fromJson(m.get("service")),
                Json.getDouble(m, "dirt", 0.5), Json.getBool(m, "urgent", false), Json.getInt(m, "created", 0));
    }

    @Override
    public String toString() {
        return id + "(" + stringId + (urgent ? ", URGENT" : "") + ")";
    }
}
