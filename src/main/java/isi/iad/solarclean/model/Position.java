package isi.iad.solarclean.model;

import java.util.Arrays;
import java.util.List;

/** Coordonnée immuable (x = colonne, y = ligne) sur la grille de l'entrepôt. */
public final class Position {

    public final int x;
    public final int y;

    public Position(int x, int y) {
        this.x = x;
        this.y = y;
    }

    public int manhattan(Position o) {
        return Math.abs(x - o.x) + Math.abs(y - o.y);
    }

    public boolean isAdjacent(Position o) {
        return manhattan(o) == 1;
    }

    /** Les 4 voisins (voisinage de von Neumann). */
    public List<Position> neighbours() {
        return Arrays.asList(new Position(x + 1, y), new Position(x - 1, y),
                new Position(x, y + 1), new Position(x, y - 1));
    }

    public List<Object> toJson() {
        return Arrays.asList((Object) (long) x, (long) y);
    }

    public static Position fromJson(Object o) {
        List<?> l = (List<?>) o;
        return new Position(((Number) l.get(0)).intValue(), ((Number) l.get(1)).intValue());
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof Position)) return false;
        Position p = (Position) o;
        return p.x == x && p.y == y;
    }

    @Override
    public int hashCode() {
        return x * 1000 + y;
    }

    @Override
    public String toString() {
        return "(" + x + "," + y + ")";
    }
}
