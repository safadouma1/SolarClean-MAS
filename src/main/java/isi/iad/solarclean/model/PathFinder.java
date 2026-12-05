package isi.iad.solarclean.model;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.List;

/**
 * Planification de chemin.
 * <ul>
 *   <li>{@link #aStar} : A* avec coûts dynamiques (couche délibérative du robot).
 *       Les cases occupées par d'autres robots perçus reçoivent une pénalité :
 *       c'est l'évitement d'obstacles mobiles.</li>
 *   <li>{@link #distance} : distance exacte sur la carte statique (BFS mis en cache),
 *       utilisée pour estimer les coûts dans les offres du Contract Net.</li>
 * </ul>
 */
public final class PathFinder {

    private PathFinder() { }

    /** Cache : cible -> carte des distances BFS (la carte statique est la même pour tous). */
    private static final Map<String, int[][]> CACHE = new ConcurrentHashMap<>();

    public static int distance(FarmMap map, Position from, Position to) {
        int[][] d = CACHE.computeIfAbsent(map.getProfile() + "@" + to, k -> bfs(map, to));
        int v = d[from.y][from.x];
        return v < 0 ? 9999 : v;
    }

    private static int[][] bfs(FarmMap map, Position target) {
        int[][] d = new int[map.getHeight()][map.getWidth()];
        for (int[] row : d) java.util.Arrays.fill(row, -1);
        ArrayDeque<Position> q = new ArrayDeque<>();
        d[target.y][target.x] = 0;
        q.add(target);
        while (!q.isEmpty()) {
            Position p = q.poll();
            for (Position n : p.neighbours()) {
                if (!map.isWalkable(n) || d[n.y][n.x] >= 0) continue;
                d[n.y][n.x] = d[p.y][p.x] + 1;
                q.add(n);
            }
        }
        return d;
    }

    /**
     * A* de {@code start} vers {@code goal}.
     *
     * @param extraCost  pénalités additionnelles par case (robots perçus, cases à éviter)
     * @param forbidden  cases interdites (peut être vide)
     * @return chemin incluant start et goal, ou liste vide si inaccessible
     */
    public static List<Position> aStar(FarmMap map, Position start, Position goal,
                                       Map<Position, Integer> extraCost, java.util.Set<Position> forbidden) {
        if (start.equals(goal)) return new ArrayList<>(Collections.singletonList(start));
        Map<Position, Integer> g = new HashMap<>();
        Map<Position, Position> parent = new HashMap<>();
        PriorityQueue<long[]> open = new PriorityQueue<>((a, b) -> Long.compare(a[0], b[0]));
        Map<Long, Position> ids = new HashMap<>();
        long seq = 0;
        g.put(start, 0);
        ids.put(seq, start);
        open.add(new long[]{start.manhattan(goal), seq++});
        while (!open.isEmpty()) {
            long[] top = open.poll();
            Position cur = ids.get(top[1]);
            if (cur.equals(goal)) break;
            int gc = g.get(cur);
            if (top[0] - cur.manhattan(goal) > gc) continue; // entrée obsolète
            for (Position n : cur.neighbours()) {
                if (!map.isWalkable(n)) continue;
                if (forbidden != null && forbidden.contains(n) && !n.equals(goal)) continue;
                int step = 1 + (extraCost == null ? 0 : extraCost.getOrDefault(n, 0));
                int ng = gc + step;
                Integer old = g.get(n);
                if (old == null || ng < old) {
                    g.put(n, ng);
                    parent.put(n, cur);
                    ids.put(seq, n);
                    open.add(new long[]{ng + n.manhattan(goal), seq++});
                }
            }
        }
        if (!g.containsKey(goal)) return new ArrayList<>();
        List<Position> path = new ArrayList<>();
        Position p = goal;
        while (p != null) {
            path.add(p);
            p = parent.get(p);
        }
        Collections.reverse(path);
        return path;
    }
}
