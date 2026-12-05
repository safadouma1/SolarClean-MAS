package isi.iad.solarclean.gui;

import isi.iad.solarclean.model.FarmMap;
import isi.iad.solarclean.model.Position;
import isi.iad.solarclean.util.Json;

import javax.swing.JPanel;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Dessin de la ferme : panneaux colorés selon la salissure, drones, stations, météo. */
public class FarmPanel extends JPanel {

    private static final int CELL = 34;
    private final FarmMap map;
    private Map<String, Object> snapshot = new HashMap<>();
    private final Map<String, Double> dirt = new HashMap<>();
    private final Map<Position, String> stringAt = new HashMap<>();

    public FarmPanel(FarmMap map) {
        this.map = map;
        setPreferredSize(new Dimension(map.getWidth() * CELL, map.getHeight() * CELL));
        setBackground(new Color(0xF4F1E8));
        // association case de panneau -> chaîne (pour la couleur)
        for (FarmMap.PanelString s : map.getStrings()) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = 1; dy <= 2; dy++) {
                    stringAt.put(new Position(s.service.x + dx, s.service.y + dy), s.id);
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    public void update(Map<String, Object> snap) {
        snapshot = snap;
        for (Object o : Json.getList(snap, "strings")) {
            Map<String, Object> s = (Map<String, Object>) o;
            dirt.put(Json.getString(s, "id", ""), Json.getDouble(s, "dirt", 0));
        }
        repaint();
    }

    private static Color dirtColor(double d) {
        // bleu "propre" -> brun "sale"
        Color clean = new Color(0x2F6DB5), dirty = new Color(0x8A6A3B);
        double t = Math.max(0, Math.min(1, d));
        return new Color((int) (clean.getRed() + t * (dirty.getRed() - clean.getRed())),
                (int) (clean.getGreen() + t * (dirty.getGreen() - clean.getGreen())),
                (int) (clean.getBlue() + t * (dirty.getBlue() - clean.getBlue())));
    }

    @Override
    @SuppressWarnings("unchecked")
    protected void paintComponent(Graphics g0) {
        super.paintComponent(g0);
        Graphics2D g = (Graphics2D) g0;
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        for (int y = 0; y < map.getHeight(); y++) {
            for (int x = 0; x < map.getWidth(); x++) {
                char c = map.cell(x, y);
                int px = x * CELL, py = y * CELL;
                switch (c) {
                    case FarmMap.WALL: g.setColor(new Color(0x5B5B5B)); g.fillRect(px, py, CELL, CELL); break;
                    case FarmMap.OBSTACLE: g.setColor(new Color(0x8C8C8C)); g.fillOval(px + 4, py + 4, CELL - 8, CELL - 8); break;
                    case FarmMap.PANEL:
                        String sid = stringAt.get(new Position(x, y));
                        g.setColor(dirtColor(sid == null ? 0 : dirt.getOrDefault(sid, 0.0)));
                        g.fillRect(px + 1, py + 1, CELL - 2, CELL - 2);
                        g.setColor(new Color(255, 255, 255, 60));
                        g.drawLine(px + CELL / 2, py + 2, px + CELL / 2, py + CELL - 2);
                        break;
                    case FarmMap.DOCK:
                        g.setColor(new Color(0x2E8B57)); g.fillRect(px + 2, py + 2, CELL - 4, CELL - 4);
                        g.setColor(Color.WHITE); g.setFont(new Font("SansSerif", Font.BOLD, 13));
                        g.drawString("⚡", px + 10, py + 22);
                        break;
                    case FarmMap.TOWER:
                        g.setColor(new Color(0xB0A89A));
                        g.fillRect(px, py, CELL, CELL);
                        if (x == 12 && y == 7) {
                            g.setColor(new Color(0xFFB300));
                            g.fillOval(px + 4, py + 4, CELL - 8, CELL - 8);
                        }
                        break;
                    case FarmMap.PARK: g.setColor(new Color(0xE0DCCF)); g.fillRect(px + 3, py + 3, CELL - 6, CELL - 6); break;
                    default: break;
                }
            }
        }
        // étiquettes des chaînes (salissure en %)
        g.setFont(new Font("SansSerif", Font.PLAIN, 10));
        for (FarmMap.PanelString s : map.getStrings()) {
            g.setColor(Color.WHITE);
            g.drawString(s.id + " " + Math.round(100 * dirt.getOrDefault(s.id, 0.0)) + "%",
                    (s.service.x - 1) * CELL + 4, (s.service.y + 1) * CELL + 14);
        }
        // météo
        String weather = Json.getString(snapshot, "weather", "CLEAR");
        Color tint = null;
        switch (weather) {
            case "SANDSTORM": tint = new Color(210, 150, 60, 70); break;
            case "SNOWFALL": tint = new Color(255, 255, 255, 110); break;
            case "FOG": tint = new Color(190, 190, 190, 110); break;
            case "GUST": tint = new Color(120, 180, 220, 50); break;
            default: break;
        }
        if (tint != null) {
            g.setColor(tint);
            g.fillRect(0, 0, getWidth(), getHeight());
        }
        // drones
        for (Object o : Json.getList(snapshot, "drones")) {
            Map<String, Object> d = (Map<String, Object>) o;
            Position p = Position.fromJson(d.get("pos"));
            String st = Json.getString(d, "state", "");
            Color col;
            switch (st) {
                case "CLEANING": col = new Color(0x00A6A6); break;
                case "TO_TASK": col = new Color(0xE07A1F); break;
                case "NEED_DOCK": case "TO_DOCK": col = new Color(0xC0392B); break;
                case "DOCKED": col = new Color(0x27AE60); break;
                case "HOLD": col = new Color(0x7F8C8D); break;
                case "CRASHED": col = Color.BLACK; break;
                default: col = new Color(0x34495E);
            }
            int px = p.x * CELL, py = p.y * CELL;
            boolean airborne = Json.getBool(d, "airborne", true);
            if (airborne) { g.setColor(new Color(0, 0, 0, 40)); g.fillOval(px + 6, py + 9, CELL - 8, CELL - 8); }
            g.setColor(col);
            g.fillOval(px + 3, py + 3, CELL - 8, CELL - 8);
            if (!Json.getString(d, "blockedBy", "").isEmpty()) {
                g.setColor(Color.RED);
                g.setStroke(new BasicStroke(2.5f));
                g.drawOval(px + 2, py + 2, CELL - 6, CELL - 6);
                g.setStroke(new BasicStroke(1f));
            }
            g.setColor(Color.WHITE);
            g.setFont(new Font("SansSerif", Font.BOLD, 11));
            String name = Json.getString(d, "name", "?").replace("drone", "D");
            g.drawString(name, px + 8, py + 19);
            // jauges batterie / eau
            double bat = Math.min(1, Json.getDouble(d, "battery", 0) / 150.0);
            g.setColor(Color.DARK_GRAY); g.fillRect(px + 2, py + CELL - 5, CELL - 4, 3);
            g.setColor(bat < 0.25 ? Color.RED : new Color(0x2ECC71)); g.fillRect(px + 2, py + CELL - 5, (int) ((CELL - 4) * bat), 3);
        }
        List<Object> dl = Json.getList(snapshot, "deadlocks");
        if (!dl.isEmpty()) {
            g.setColor(Color.RED);
            g.setFont(new Font("SansSerif", Font.BOLD, 13));
            g.drawString("Interblocage : " + dl, 8, getHeight() - 8);
        }
    }
}
