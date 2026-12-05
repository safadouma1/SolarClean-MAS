package isi.iad.solarclean.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Carte statique de la ferme solaire (connaissance partagée par tous les agents).
 *
 * <pre>
 *  Légende : # limite / mur    S panneau solaire    . couloir de vol
 *            O obstacle (antenne, cheminée...)       D station (recharge + eau)
 *            P aire de repos des drones                T tour solaire (environnement CSP)
 * </pre>
 *
 * Les panneaux sont regroupés en <b>chaînes</b> (strings) de 3x2 panneaux. Une chaîne
 * se nettoie depuis sa <i>case de service</i> située dans le couloir au-dessus.
 * Les couloirs horizontaux entre deux rangées ne font qu'une case de large :
 * deux drones qui s'y croisent se bloquent mutuellement (interblocage).
 */
public class FarmMap {

    public static final char WALL = '#', PANEL = 'S', FLOOR = '.', DOCK = 'D', PARK = 'P', OBSTACLE = 'O', TOWER = 'T';
    public static final String[] ZONES = {"NO", "NE", "SO", "SE"}; // Nord-Ouest, Nord-Est, Sud-Ouest, Sud-Est

    /** Une chaîne de panneaux à nettoyer. */
    public static final class PanelString {
        public final String id;
        public final String zone;
        public final Position service;      // case depuis laquelle le drone nettoie
        public final double capacityKw;     // puissance crête de la chaîne
        public final double exposure;       // facteur d'exposition à la salissure (bord de ferme = plus exposé)

        PanelString(String id, String zone, Position service, double capacityKw, double exposure) {
            this.id = id;
            this.zone = zone;
            this.service = service;
            this.capacityKw = capacityKw;
            this.exposure = exposure;
        }
    }

    private final int width = 25;
    private final int height = 16;
    private final char[][] cells = new char[height][width];
    private final EnvironmentProfile profile;
    private final List<PanelString> strings = new ArrayList<>();
    private final List<Position> docks = new ArrayList<>();
    private final List<Position> parkings = new ArrayList<>();

    public FarmMap(EnvironmentProfile profile) {
        this.profile = profile;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                boolean border = x == 0 || y == 0 || x == width - 1 || y == height - 1;
                cells[y][x] = border ? WALL : FLOOR;
            }
        }
        int[] rowTops = {2, 5, 8, 11};
        int[] sideStarts = {2, 14};
        for (int r = 0; r < rowTops.length; r++) {
            for (int s = 0; s < sideStarts.length; s++) {
                String zone = ZONES[(r < 2 ? 0 : 2) + s];
                // montagne : rangées en terrasses décalées (le couloir central se rétrécit à 1 case)
                int shift = profile == EnvironmentProfile.MOUNTAIN && r % 2 == 1 ? (s == 0 ? 1 : -1) : 0;
                for (int k = 0; k < 3; k++) {
                    int x0 = sideStarts[s] + 3 * k + shift;
                    for (int dx = 0; dx < 3; dx++) {
                        cells[rowTops[r]][x0 + dx] = PANEL;
                        cells[rowTops[r] + 1][x0 + dx] = PANEL;
                    }
                    int idx = (r % 2) * 3 + k + 1;
                    boolean edge = (s == 0 && k == 0) || (s == 1 && k == 2) || r == 0 || r == 3;
                    strings.add(new PanelString(zone + "-" + idx, zone,
                            new Position(x0 + 1, rowTops[r] - 1), 6.0, edge ? 1.25 : 0.9));
                }
            }
        }
        // 2 stations seulement (recharge batterie + remplissage d'eau) : ressource limitée
        docks.add(new Position(1, 14));
        docks.add(new Position(23, 14));
        for (Position d : docks) cells[d.y][d.x] = DOCK;
        for (int x = 4; x <= 20; x += 2) {
            parkings.add(new Position(x, 14));
            cells[14][x] = PARK;
        }
        if (profile.isCsp()) {
            // tour centrale (récepteur) : les héliostats concentrent la lumière vers son sommet
            for (int y = 6; y <= 8; y++) for (int x = 11; x <= 13; x++) cells[y][x] = TOWER;
        } else if (profile == EnvironmentProfile.MOUNTAIN) {
            int[][] rocks = {{1, 10}, {23, 4}, {7, 13}, {17, 13}, {1, 1}, {23, 1}};
            for (int[] o : rocks) cells[o[1]][o[0]] = OBSTACLE;
        } else if (profile.extraObstacles) {
            int[][] obs = {{12, 3}, {12, 9}, {5, 14}, {19, 14}, {1, 7}, {23, 4}, {11, 13}, {13, 6}};
            for (int[] o : obs) cells[o[1]][o[0]] = OBSTACLE;
        }
    }

    public EnvironmentProfile getProfile() { return profile; }
    public int getWidth() { return width; }
    public int getHeight() { return height; }

    public char cell(int x, int y) {
        if (x < 0 || y < 0 || x >= width || y >= height) return WALL;
        return cells[y][x];
    }

    public char cell(Position p) { return cell(p.x, p.y); }

    /** Les drones volent à altitude fixe : murs, panneaux et obstacles sont infranchissables. */
    public boolean isWalkable(Position p) {
        char c = cell(p);
        return c != WALL && c != PANEL && c != OBSTACLE && c != TOWER;
    }

    /** Centre de la tour (CSP) ; null pour une ferme photovoltaïque. */
    public Position getTower() {
        return profile.isCsp() ? new Position(12, 7) : null;
    }

    public List<PanelString> getStrings() { return Collections.unmodifiableList(strings); }
    public List<Position> getDocks() { return Collections.unmodifiableList(docks); }
    public List<Position> getParkings() { return Collections.unmodifiableList(parkings); }

    public PanelString string(String id) {
        for (PanelString s : strings) if (s.id.equals(id)) return s;
        return null;
    }

    public List<PanelString> stringsOfZone(String zone) {
        List<PanelString> l = new ArrayList<>();
        for (PanelString s : strings) if (s.zone.equals(zone)) l.add(s);
        return l;
    }

    public Position nearestDock(Position from) {
        Position best = null;
        int bd = Integer.MAX_VALUE;
        for (Position d : docks) {
            int dist = PathFinder.distance(this, from, d);
            if (dist < bd) { bd = dist; best = d; }
        }
        return best;
    }

    /** Ensoleillement relatif (cycle journalier simplifié), entre 0.1 et 1. */
    public static double irradiance(int tick) {
        return Math.max(0.1, 0.55 + 0.45 * Math.sin(2 * Math.PI * tick / 600.0));
    }

    public String toAscii() {
        StringBuilder sb = new StringBuilder();
        for (int y = 0; y < height; y++) sb.append(new String(cells[y])).append('\n');
        return sb.toString();
    }
}
