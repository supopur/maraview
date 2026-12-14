package cz.maramat.scada.render.symbols;

import cz.maramat.scada.model.ScadaProject;
import cz.maramat.scada.model.ScadaSymbolInstance;
import cz.maramat.scada.model.TextTemplate;
import cz.maramat.scada.model.WidgetStyle;
import cz.maramat.scada.render.EquipmentState;
import cz.maramat.scada.render.ScadaPalette;
import cz.maramat.scada.render.ScadaPalette.Material;
import cz.maramat.scada.render.ScadaShader;
import cz.maramat.scada.render.SymbolLayerCache;
import cz.maramat.scada.render.SymbolLayerCache.CacheKey;
import cz.maramat.scada.tags.RuntimeTagProvider;
import cz.maramat.scada.tags.ScadaTag;
import cz.maramat.scada.tags.TagQuality;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Arc2D;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Line2D;
import java.awt.geom.Path2D;
import java.awt.geom.Rectangle2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 3D procedural renderers for Epoch 5 Sensors, Instrumentation, Operator Controls, and Displays.
 */
public final class InstrumentationControlRenderer implements EquipmentSymbolRenderer.ExtensionRenderer {

    private static final int MAX_TREND_POINTS = 64;
    private static final long TREND_SAMPLE_INTERVAL_MS = 200L;
    private static final Color TREND_GRID_COLOR = new Color(0x2E, 0x35, 0x3E);
    private static final Color TREND_LINE_COLOR = new Color(0x2E, 0xCC, 0x71);
    private static final java.awt.Stroke TREND_STROKE = new BasicStroke(1.5f);
    private static final java.awt.Stroke NEEDLE_STROKE = new BasicStroke(1.6f);
    private static final java.awt.Stroke OUTLINE_STROKE = new BasicStroke(1.0f);
    private static final Color NUM_EDIT_BG = new Color(0x1B, 0x26, 0x31);
    private static final Color NUM_EDIT_BORDER = new Color(0x54, 0x99, 0xC7);
    private static final Color NUM_EDIT_TEXT = new Color(0xAE, 0xD6, 0xF1);
    private static final Color NUM_RO_TEXT = new Color(0x2E, 0xCC, 0x71);
    private static final Map<Integer, Font> MONO_BOLD_FONTS = new ConcurrentHashMap<>();
    private static final Map<String, Deque<Double>> trendBuffers = new ConcurrentHashMap<>();
    private static final Map<String, Long> lastTrendSampleMs = new ConcurrentHashMap<>();
    private static final Map<String, List<TextTemplate.Part>> TEMPLATES = new ConcurrentHashMap<>();
    private static final Color BAR_DEFAULT = new Color(0x1F, 0x61, 0x8D);
    private static final Color STATE_DEFAULT = new Color(0x8F, 0x98, 0xA3);
    private static final Color ON_DEFAULT = new Color(0x2E, 0xCC, 0x71);

    public static void clearTrendBuffers() {
        trendBuffers.clear();
        lastTrendSampleMs.clear();
    }

    @Override
    public boolean paint(Graphics2D g, ScadaSymbolInstance sym, int w, int h, int gPx,
                         ScadaProject project, RuntimeTagProvider tags, EquipmentState state, long timeMs) {
        return paint(g, sym, w, h, gPx, project, tags, state, timeMs, null);
    }

    @Override
    public boolean paint(Graphics2D g, ScadaSymbolInstance sym, int w, int h, int gPx,
                         ScadaProject project, RuntimeTagProvider tags, EquipmentState state,
                         long timeMs, SymbolLayerCache layerCache) {
        String type = sym.getSymbolType();
        double val = resolvePrimaryValue(sym, project, tags);
        double min = parseDoubleSafe(sym.getProperties().getOrDefault("Min", sym.getProperties().get("rangeMin")), 0.0);
        double max = parseDoubleSafe(sym.getProperties().getOrDefault("Max", sym.getProperties().get("rangeMax")), 100.0);
        if (max <= min) max = min + 100.0;
        double norm = Math.max(0.0, Math.min(1.0, (val - min) / (max - min)));
        String units = sym.getProperties().getOrDefault("EngineeringUnits",
                sym.getProperties().getOrDefault("unit", ""));

        switch (type) {
            case "PressureSensor" -> {
                String txt = formatNumericText(val, units);
                paintCachedDiscrete(g, layerCache, type, w, h,
                        gPx + "|" + Math.round(norm * 270.0) + "|" + txt,
                        cg -> paintPressureSensor(cg, w, h, gPx, val, norm, units));
            }
            case "TempSensor" -> {
                String txt = String.format(Locale.US, "%.1f%s", val, units.isEmpty() ? "" : " " + units);
                paintCachedDiscrete(g, layerCache, type, w, h,
                        Math.round(norm * 100.0) + "|" + txt,
                        cg -> paintTempSensor(cg, w, h, val, norm, units));
            }
            case "FlowMeter" -> paintCachedDiscrete(g, layerCache, type, w, h,
                    gPx + "|" + formatNumericText(val, units),
                    cg -> paintFlowMeter(cg, w, h, gPx, val, units));
            case "LevelSwitch" -> paintCachedDiscrete(g, layerCache, type, w, h,
                    gPx + "|" + (val != 0.0), cg -> paintLevelSwitch(cg, w, h, gPx, val != 0.0));
            case "ProximitySensor" -> paintCachedDiscrete(g, layerCache, type, w, h,
                    gPx + "|" + (val != 0.0), cg -> paintProximitySensor(cg, w, h, gPx, val != 0.0));
            case "PushButton" -> {
                String colorHex = sym.getProperties().get("Color");
                Color customColor = parseOptionalHexColor(colorHex);
                paintCachedDiscrete(g, layerCache, type, w, h,
                        gPx + "|" + (val != 0.0) + "|" + (colorHex == null ? "" : colorHex),
                        cg -> paintPushButton(cg, w, h, gPx, val != 0.0, customColor));
            }
            case "SelectorSwitch" -> {
                int pos = (int) Math.round(val);
                paintCachedDiscrete(g, layerCache, type, w, h,
                        String.valueOf(pos), cg -> paintSelectorSwitch(cg, w, h, pos));
            }
            case "EStopMushroom" -> paintCachedDiscrete(g, layerCache, type, w, h,
                    String.valueOf(val != 0.0), cg -> paintEStopMushroom(cg, w, h, val != 0.0));
            case "PilotLamp" -> {
                String colorHex = sym.getProperties().get("Color");
                Color customColor = parseOptionalHexColor(colorHex);
                paintCachedDiscrete(g, layerCache, type, w, h,
                        (val != 0.0) + "|" + state.name() + "|" + (colorHex == null ? "" : colorHex),
                        cg -> paintPilotLamp(cg, w, h, val != 0.0, state, customColor));
            }
            case "NumericReadout", "NumericSetpoint" -> {
                boolean editable = type.equals("NumericSetpoint");
                String txt = formatNumericText(val, units, WidgetStyle.decimals(sym));
                paintCachedDiscrete(g, layerCache, type, w, h, gPx + "|" + txt + "|" + WidgetStyle.signature(sym),
                        cg -> paintNumericBox(cg, 2, 2, w - 4, h - 4, gPx, txt, editable, sym));
            }
            case "BarGraph" -> {
                String shown = WidgetStyle.flag(sym, WidgetStyle.SHOW_VALUE, false)
                        ? formatNumericText(val, units, WidgetStyle.decimals(sym)) : null;
                int span = WidgetStyle.horizontal(sym) ? w - 8 : h - 8;
                paintCachedDiscrete(g, layerCache, type, w, h,
                        Math.round(span * norm) + "|" + shown + "|" + WidgetStyle.signature(sym),
                        cg -> paintBarGraph(cg, w, h, gPx, norm, shown, sym));
            }
            case "TrendChart" -> paintTrendChart(g, sym, w, h, val, min, max, timeMs);
            case "TextLabel" -> paintTextLabel(g, w, h, gPx, templateText(sym, project, tags), sym);
            case "StateIndicator" -> {
                String tag = sym.getTagBindings().get("ValueTag");
                boolean bound = tag != null && !tag.isBlank() && project != null && project.getTag(tag) != null && tags != null;
                paintStateIndicator(g, w, h, gPx, bound ? val : null, sym);
            }
            case "ToggleSwitch" -> paintCachedDiscrete(g, layerCache, type, w, h,
                    (val != 0.0) + "|" + gPx + "|" + WidgetStyle.signature(sym),
                    cg -> paintToggleSwitch(cg, w, h, gPx, val != 0.0, sym));
            case "Gauge" -> {
                String txt = formatNumericText(val, units, WidgetStyle.decimals(sym));
                paintCachedDiscrete(g, layerCache, type, w, h,
                        Math.round(norm * 270.0) + "|" + txt + "|" + gPx + "|" + WidgetStyle.signature(sym),
                        cg -> paintGauge(cg, w, h, gPx, norm, txt, sym));
            }
            case "Slider" -> {
                String txt = formatNumericText(val, units, WidgetStyle.decimals(sym));
                paintCachedDiscrete(g, layerCache, type, w, h,
                        Math.round(norm * 1000.0) + "|" + txt + "|" + gPx + "|" + WidgetStyle.signature(sym),
                        cg -> paintSlider(cg, w, h, gPx, norm, txt, sym));
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    private static void paintCachedDiscrete(Graphics2D g, SymbolLayerCache cache, String type,
                                            int w, int h, String variant,
                                            java.util.function.Consumer<Graphics2D> painter) {
        if (cache != null) {
            CacheKey key = new CacheKey("IC:" + type, w, h, 0, false, false, variant);
            BufferedImage img = cache.getOrCreateBackground(key, (cg, cw, ch) -> painter.accept(cg));
            g.drawImage(img, 0, 0, null);
        } else {
            painter.accept(g);
        }
    }

    private static double resolvePrimaryValue(ScadaSymbolInstance sym, ScadaProject project, RuntimeTagProvider tags) {
        for (String role : new String[]{"ValueTag", "SetpointTag", "RunTag", "LevelTag", "OpenTag"}) {
            String tagName = sym.getTagBindings().get(role);
            if (tagName != null && !tagName.isBlank()) {
                if (project == null || project.getTag(tagName) == null || tags == null) {
                    return Double.NaN;
                }
                return tags.readTag(project, tagName);
            }
        }
        return parseDoubleSafe(sym.getProperties().get("DefaultValue"), 0.0);
    }

    private static void paintPressureSensor(Graphics2D g, int w, int h, int gPx, double val, double norm, String units) {
        double r = Math.min(w, h * 0.78) * 0.46;
        double cx = w / 2.0;
        double cy = r + 2.0;
        ScadaShader.paintVoluteCasing(g, cx, cy, r, r * 0.80, Material.STAINLESS_STEEL);
        // Dial face
        g.setColor(Color.WHITE);
        double dialR = r * 0.76;
        g.fill(new Ellipse2D.Double(cx - dialR, cy - dialR, dialR * 2, dialR * 2));
        // Rotating needle (-135 deg to +135 deg)
        double angle = Math.toRadians(-225.0 + norm * 270.0);
        g.setColor(ScadaPalette.STATE_FAULT);
        g.setStroke(NEEDLE_STROKE);
        g.draw(new Line2D.Double(cx, cy, cx + Math.cos(angle) * dialR * 0.8, cy + Math.sin(angle) * dialR * 0.8));
        g.setColor(ScadaPalette.OUTLINE_DARK);
        g.fill(new Ellipse2D.Double(cx - 2, cy - 2, 4, 4));
        // Digital box below
        paintNumericBox(g, 2, (int) (h * 0.70), w - 4, (int) (h * 0.28), gPx, val, units, false);
    }

    private static void paintTempSensor(Graphics2D g, int w, int h, double val, double norm, String units) {
        ScadaShader.paintBeveledHousing(g, 2, 2, w - 4, h - 4, 3.0, Material.CAST_IRON);
        double tubeX = w * 0.22;
        double tubeW = Math.max(6.0, w * 0.18);
        double tubeH = h * 0.72;
        g.setColor(ScadaPalette.CUTOUT_DARK);
        g.fill(new Rectangle2D.Double(tubeX, h * 0.14, tubeW, tubeH));
        double fillH = tubeH * norm;
        g.setColor(new Color(0xC0, 0x39, 0x2B));
        g.fill(new Rectangle2D.Double(tubeX + 1, h * 0.14 + tubeH - fillH, tubeW - 2, fillH));
        g.setColor(Color.WHITE);
        int fontSize = Math.max(9, h / 5);
        g.setFont(MONO_BOLD_FONTS.computeIfAbsent(fontSize, s -> new Font(Font.MONOSPACED, Font.BOLD, s)));
        String txt = String.format(Locale.US, "%.1f%s", val, units.isEmpty() ? "" : " " + units);
        g.drawString(txt, (float) (w * 0.46), (float) (h * 0.56));
    }

    private static void paintFlowMeter(Graphics2D g, int w, int h, int gPx, double val, String units) {
        ScadaShader.paintCylinderH(g, 2, h * 0.35, w - 4, h * 0.30, Material.STAINLESS_STEEL);
        ScadaShader.paintBeveledHousing(g, w * 0.20, 2, w * 0.60, h * 0.50, 3.0, Material.CAST_IRON);
        paintNumericBox(g, (int) (w * 0.24), 5, (int) (w * 0.52), (int) (h * 0.40), gPx, val, units, false);
    }

    private static void paintLevelSwitch(Graphics2D g, int w, int h, int gPx, boolean active) {
        ScadaShader.paintBeveledHousing(g, 2, h * 0.22, w * 0.55, h * 0.56, 3.0, Material.CAST_IRON);
        ScadaShader.paintCylinderH(g, w * 0.57, h * 0.42, w * 0.38, h * 0.16, Material.STAINLESS_STEEL);
        ScadaShader.paintLedIndicator(g, w * 0.28, h * 0.50, Math.max(3.0, gPx * 0.35),
                active ? ScadaPalette.STATE_WARNING : ScadaPalette.STATE_STOPPED_LED, active);
    }

    private static void paintProximitySensor(Graphics2D g, int w, int h, int gPx, boolean active) {
        ScadaShader.paintCylinderH(g, 4, h * 0.30, w * 0.78, h * 0.40, Material.STAINLESS_STEEL);
        g.setColor(new Color(0x1F, 0x61, 0x8D));
        g.fill(new Rectangle2D.Double(w * 0.82, h * 0.32, w * 0.14, h * 0.36));
        ScadaShader.paintLedIndicator(g, w * 0.22, h * 0.50, Math.max(2.5, gPx * 0.30),
                active ? new Color(0xF1, 0xC4, 0x0F) : ScadaPalette.STATE_STOPPED_LED, active);
    }

    private static void paintPushButton(Graphics2D g, int w, int h, int gPx, boolean pressed, Color customColor) {
        double r = Math.min(w, h) * 0.44;
        double cx = w / 2.0;
        double cy = h / 2.0;
        ScadaShader.paintVoluteCasing(g, cx, cy, r, 0.0, Material.FLANGE_STEEL);
        Color btnCol;
        if (customColor != null) {
            btnCol = pressed ? customColor : darkenColor(customColor, 0.65f);
        } else {
            btnCol = pressed ? new Color(0x2E, 0xCC, 0x71) : new Color(0x1E, 0x84, 0x49);
        }
        ScadaShader.paintLedIndicator(g, cx, cy, r * 0.68, btnCol, pressed);
    }

    private static void paintSelectorSwitch(Graphics2D g, int w, int h, int pos) {
        double r = Math.min(w, h) * 0.44;
        double cx = w / 2.0;
        double cy = h / 2.0;
        ScadaShader.paintVoluteCasing(g, cx, cy, r, r * 0.72, Material.FLANGE_STEEL);
        // 0 -> -45 deg (Left/Hand), 1 -> 0 deg (Off/Center), 2 -> +45 deg (Right/Auto)
        int clamped = Math.max(0, Math.min(2, pos));
        double angle = Math.toRadians(-90.0 + (clamped - 1) * 45.0);
        g.setColor(Color.WHITE);
        g.setStroke(new BasicStroke(Math.max(3.0f, (float) (r * 0.22)), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.draw(new Line2D.Double(cx - Math.cos(angle) * r * 0.45, cy - Math.sin(angle) * r * 0.45,
                cx + Math.cos(angle) * r * 0.55, cy + Math.sin(angle) * r * 0.55));
    }

    private static void paintEStopMushroom(Graphics2D g, int w, int h, boolean engaged) {
        double r = Math.min(w, h) * 0.46;
        double cx = w / 2.0;
        double cy = h / 2.0;
        // Yellow safety collar
        g.setColor(new Color(0xF1, 0xC4, 0x0F));
        g.fill(new Ellipse2D.Double(cx - r, cy - r, r * 2, r * 2));
        g.setColor(ScadaPalette.OUTLINE_DARK);
        g.draw(new Ellipse2D.Double(cx - r, cy - r, r * 2, r * 2));
        // Red mushroom cap
        ScadaShader.paintLedIndicator(g, cx, cy, r * (engaged ? 0.62 : 0.72), ScadaPalette.STATE_FAULT, engaged);
    }

    private static void paintPilotLamp(Graphics2D g, int w, int h, boolean lit, EquipmentState state, Color customColor) {
        double r = Math.min(w, h) * 0.42;
        double cx = w / 2.0;
        double cy = h / 2.0;
        ScadaShader.paintVoluteCasing(g, cx, cy, r, 0.0, Material.FLANGE_STEEL);
        Color col = (customColor != null)
                ? customColor
                : ((state == EquipmentState.FAULT) ? ScadaPalette.STATE_FAULT : ScadaPalette.STATE_RUNNING_LED);
        ScadaShader.paintLedIndicator(g, cx, cy, r * 0.70, col, lit);
    }

    private static Color parseOptionalHexColor(String hex) {
        if (hex == null || hex.isBlank()) return null;
        return cz.maramat.scada.model.ScadaScreen.parseHexColor(hex, null);
    }

    private static Color darkenColor(Color c, float factor) {
        return new Color(
                Math.max(0, Math.min(255, Math.round(c.getRed() * factor))),
                Math.max(0, Math.min(255, Math.round(c.getGreen() * factor))),
                Math.max(0, Math.min(255, Math.round(c.getBlue() * factor)))
        );
    }

    private static String formatNumericText(double val, String units) {
        return formatNumericText(val, units, -1);
    }

    /** {@code decimals < 0}: whole numbers without decimals, others with two. */
    private static String formatNumericText(double val, String units, int decimals) {
        String u = (units == null || units.isEmpty()) ? "" : " " + units;
        if (decimals >= 0) return String.format(Locale.US, "%." + decimals + "f%s", val, u);
        return (Math.abs(val - Math.rint(val)) < 1e-4)
                ? String.format(Locale.US, "%.0f%s", val, u)
                : String.format(Locale.US, "%.2f%s", val, u);
    }

    private static void paintNumericBox(Graphics2D g, int w, int h, int gPx, double val, String units, boolean editable) {
        paintNumericBox(g, 2, 2, w - 4, h - 4, gPx, val, units, editable);
    }

    private static void paintNumericBox(Graphics2D g, int x, int y, int w, int h, int gPx,
                                        double val, String units, boolean editable) {
        paintNumericBox(g, x, y, w, h, gPx, formatNumericText(val, units), editable, null);
    }

    /** {@code sym} supplies the optional colours, font and alignment; null keeps the classic look. */
    private static void paintNumericBox(Graphics2D g, int x, int y, int w, int h, int gPx,
                                        String txt, boolean editable, ScadaSymbolInstance sym) {
        Color back = sym == null ? null : WidgetStyle.color(sym, WidgetStyle.BACK_COLOR);
        Color border = sym == null ? null : WidgetStyle.color(sym, WidgetStyle.BORDER_COLOR);
        Color ink = sym == null ? null : WidgetStyle.color(sym, WidgetStyle.TEXT_COLOR);
        g.setColor(back != null ? back : editable ? NUM_EDIT_BG : ScadaPalette.CUTOUT_DARK);
        g.fillRect(x, y, w, h);
        g.setColor(border != null ? border : editable ? NUM_EDIT_BORDER : ScadaPalette.OUTLINE_DARK);
        g.drawRect(x, y, w, h);

        g.setColor(ink != null ? ink : editable ? NUM_EDIT_TEXT : NUM_RO_TEXT);
        int fontSize = Math.max(9, Math.min(h - 4, gPx + 2));
        if (sym == null) {
            g.setFont(MONO_BOLD_FONTS.computeIfAbsent(fontSize, s -> new Font(Font.MONOSPACED, Font.BOLD, s)));
            g.drawString(txt, x + 4, y + h / 2 + fontSize / 3);
            return;
        }
        antialias(g);
        g.setFont(font(sym, gPx, fontSize, true, true));
        drawAligned(g, txt, x, y, w, h, WidgetStyle.align(sym, "left"), 4);
    }

    private void paintTrendChart(Graphics2D g, ScadaSymbolInstance sym, int w, int h, double val, double min, double max, long timeMs) {
        String symId = sym.getId();
        Deque<Double> buf = trendBuffers.computeIfAbsent(symId, k -> new ArrayDeque<>(MAX_TREND_POINTS));
        Long prevMs = lastTrendSampleMs.get(symId);
        if (prevMs == null || (timeMs - prevMs) >= TREND_SAMPLE_INTERVAL_MS || timeMs < prevMs) {
            lastTrendSampleMs.put(symId, timeMs);
            synchronized (buf) {
                if (buf.size() >= MAX_TREND_POINTS) buf.removeFirst();
                buf.addLast(val);
            }
        }

        g.setColor(WidgetStyle.color(sym, WidgetStyle.BACK_COLOR, ScadaPalette.CUTOUT_DARK));
        g.fillRect(2, 2, w - 4, h - 4);
        g.setColor(TREND_GRID_COLOR);
        g.drawLine(2, h / 2, w - 2, h / 2);

        Double[] pts;
        synchronized (buf) {
            pts = buf.toArray(Double[]::new);
        }
        if (pts.length >= 2) {
            Path2D.Double path = new Path2D.Double();
            double stepX = (w - 8.0) / Math.max(1, MAX_TREND_POINTS - 1);
            for (int i = 0; i < pts.length; i++) {
                double n = Math.max(0.0, Math.min(1.0, (pts[i] - min) / (max - min)));
                double px = 4.0 + i * stepX;
                double py = (h - 4.0) - n * (h - 8.0);
                if (i == 0) path.moveTo(px, py);
                else path.lineTo(px, py);
            }
            g.setColor(WidgetStyle.color(sym, WidgetStyle.ACCENT_COLOR, TREND_LINE_COLOR));
            g.setStroke(TREND_STROKE);
            g.draw(path);
        }
        g.setColor(WidgetStyle.color(sym, WidgetStyle.BORDER_COLOR, ScadaPalette.OUTLINE_DARK));
        g.setStroke(OUTLINE_STROKE);
        g.drawRect(2, 2, w - 4, h - 4);
    }

    // ---- styled widgets ------------------------------------------------------------------------

    private static void antialias(Graphics2D g) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
    }

    /** FontSize is in design points at 100 % zoom (10 px grid), so text scales with the zoom like everything else. */
    private static Font font(ScadaSymbolInstance sym, int gPx, int autoPx, boolean mono, boolean boldDefault) {
        int fs = WidgetStyle.fontSize(sym);
        int px = fs > 0 ? Math.max(6, (int) Math.round(fs * gPx / 10.0)) : Math.max(6, autoPx);
        boolean bold = WidgetStyle.flag(sym, WidgetStyle.BOLD, boldDefault);
        return new Font(mono ? Font.MONOSPACED : Font.SANS_SERIF, bold ? Font.BOLD : Font.PLAIN, px);
    }

    private static void drawAligned(Graphics2D g, String txt, int x, int y, int w, int h, String align, int pad) {
        if (txt == null || txt.isEmpty()) return;
        FontMetrics fm = g.getFontMetrics();
        int tw = fm.stringWidth(txt);
        int tx = align.equals("left") ? x + pad : align.equals("right") ? x + w - pad - tw : x + (w - tw) / 2;
        int ty = y + (h - fm.getHeight()) / 2 + fm.getAscent();
        java.awt.Shape oldClip = g.getClip();
        g.clipRect(x, y, w, h);
        g.drawString(txt, tx, ty);
        g.setClip(oldClip);
    }

    private static Color contrast(Color background) {
        return WidgetStyle.isDark(background) ? Color.WHITE : ScadaPalette.TEXT_PRIMARY;
    }

    private static String templateText(ScadaSymbolInstance sym, ScadaProject project, RuntimeTagProvider tags) {
        String template = sym.getProperty(WidgetStyle.TEMPLATE, WidgetStyle.DEFAULT_TEMPLATE);
        List<String> bound = new java.util.ArrayList<>();
        for (String role : TextTemplate.ROLES) {
            String t = sym.getTagBindings().get(role);
            bound.add(t == null ? "" : t.trim());
        }
        String first = bound.get(0);
        String ownUnit = sym.getProperty("EngineeringUnits", sym.getProperty("unit", ""));
        List<TextTemplate.Part> parts = TEMPLATES.computeIfAbsent(template, TextTemplate::parse);
        return TextTemplate.render(parts, bound, WidgetStyle.decimals(sym), (name, decimals, unit) -> {
            if (project == null || tags == null) return null;
            ScadaTag tag = project.getTag(name);
            if (tag == null) return null;
            if (tag.getRuntimeQuality() == TagQuality.DISCONNECTED || tag.getRuntimeQuality() == TagQuality.BAD) {
                return null;
            }
            return TextTemplate.formatTag(tag, tags.readTag(project, name), decimals, unit,
                    name.equals(first) ? ownUnit : null);
        });
    }

    private static void paintTextLabel(Graphics2D g, int w, int h, int gPx, String txt, ScadaSymbolInstance sym) {
        antialias(g);
        Color back = WidgetStyle.color(sym, WidgetStyle.BACK_COLOR);
        Color border = WidgetStyle.color(sym, WidgetStyle.BORDER_COLOR);
        if (back != null) {
            g.setColor(back);
            g.fillRect(0, 0, w, h);
        }
        if (border != null) {
            g.setColor(border);
            g.drawRect(0, 0, w - 1, h - 1);
        }
        g.setColor(WidgetStyle.color(sym, WidgetStyle.TEXT_COLOR, ScadaPalette.TEXT_PRIMARY));
        g.setFont(font(sym, gPx, (int) Math.round(h * 0.55), false, false));
        drawAligned(g, txt, 0, 0, w, h, WidgetStyle.align(sym, "left"), 4);
    }

    private static void paintStateIndicator(Graphics2D g, int w, int h, int gPx, Double value, ScadaSymbolInstance sym) {
        antialias(g);
        List<WidgetStyle.State> states = WidgetStyle.parseStates(sym.getProperty(WidgetStyle.STATES, WidgetStyle.DEFAULT_STATES));
        WidgetStyle.State state = value == null ? null : WidgetStyle.pickState(states, value);
        Color fill = state != null && state.color() != null ? state.color()
                : WidgetStyle.color(sym, WidgetStyle.BACK_COLOR, STATE_DEFAULT);
        String txt = state != null ? state.text() : "---";
        double arc = Math.min(w, h) * 0.25;
        g.setColor(fill);
        g.fill(new RoundRectangle2D.Double(1, 1, w - 2, h - 2, arc, arc));
        g.setColor(WidgetStyle.color(sym, WidgetStyle.BORDER_COLOR, ScadaPalette.OUTLINE_DARK));
        g.draw(new RoundRectangle2D.Double(1, 1, w - 2, h - 2, arc, arc));
        g.setColor(WidgetStyle.color(sym, WidgetStyle.TEXT_COLOR, contrast(fill)));
        g.setFont(font(sym, gPx, (int) Math.round(h * 0.45), false, true));
        drawAligned(g, txt, 0, 0, w, h, WidgetStyle.align(sym, "center"), 6);
    }

    private static void paintToggleSwitch(Graphics2D g, int w, int h, int gPx, boolean on, ScadaSymbolInstance sym) {
        antialias(g);
        double th = Math.min(h - 4.0, (w - 4.0) * 0.55);
        double tw = Math.min(w - 4.0, th * 2.0);
        double x0 = (w - tw) / 2.0;
        double y0 = (h - th) / 2.0;
        Color track = on ? WidgetStyle.color(sym, WidgetStyle.ACCENT_COLOR, ON_DEFAULT)
                : WidgetStyle.color(sym, WidgetStyle.BACK_COLOR, STATE_DEFAULT);
        g.setColor(track);
        g.fill(new RoundRectangle2D.Double(x0, y0, tw, th, th, th));
        g.setColor(WidgetStyle.color(sym, WidgetStyle.BORDER_COLOR, ScadaPalette.OUTLINE_DARK));
        g.draw(new RoundRectangle2D.Double(x0, y0, tw, th, th, th));
        double d = th - 4.0;
        g.setColor(Color.WHITE);
        g.fill(new Ellipse2D.Double(on ? x0 + tw - d - 2 : x0 + 2, y0 + 2, d, d));
        String caption = on ? sym.getProperty(WidgetStyle.ON_TEXT, "ON") : sym.getProperty(WidgetStyle.OFF_TEXT, "OFF");
        g.setColor(WidgetStyle.color(sym, WidgetStyle.TEXT_COLOR, contrast(track)));
        g.setFont(font(sym, gPx, (int) Math.round(th * 0.38), false, true));
        if (on) {
            drawAligned(g, caption, (int) x0, (int) y0, (int) (tw - d - 4), (int) th, "center", 2);
        } else {
            drawAligned(g, caption, (int) (x0 + d + 4), (int) y0, (int) (tw - d - 4), (int) th, "center", 2);
        }
    }

    private static void paintGauge(Graphics2D g, int w, int h, int gPx, double norm, String txt, ScadaSymbolInstance sym) {
        antialias(g);
        double stroke = Math.max(3.0, Math.min(w, h) * 0.12);
        double r = Math.min(w, h) / 2.0 - stroke / 2.0 - 1;
        double cx = w / 2.0;
        double cy = h / 2.0;
        Color back = WidgetStyle.color(sym, WidgetStyle.BACK_COLOR);
        if (back != null) {
            g.setColor(back);
            g.fill(new Ellipse2D.Double(cx - r - stroke / 2, cy - r - stroke / 2, 2 * r + stroke, 2 * r + stroke));
        }
        g.setStroke(new BasicStroke((float) stroke, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.setColor(WidgetStyle.color(sym, WidgetStyle.BORDER_COLOR, new Color(0xB7, 0xBC, 0xC2)));
        g.draw(new Arc2D.Double(cx - r, cy - r, 2 * r, 2 * r, 225, -270, Arc2D.OPEN));
        if (norm > 0.001) {
            g.setColor(WidgetStyle.color(sym, WidgetStyle.ACCENT_COLOR, BAR_DEFAULT));
            g.draw(new Arc2D.Double(cx - r, cy - r, 2 * r, 2 * r, 225, -270.0 * norm, Arc2D.OPEN));
        }
        g.setStroke(OUTLINE_STROKE);
        if (WidgetStyle.flag(sym, WidgetStyle.SHOW_VALUE, true)) {
            g.setColor(WidgetStyle.color(sym, WidgetStyle.TEXT_COLOR, ScadaPalette.TEXT_PRIMARY));
            g.setFont(font(sym, gPx, (int) Math.round(r * 0.5), false, true));
            drawAligned(g, txt, 0, 0, w, h, "center", 0);
        }
    }

    private static void paintSlider(Graphics2D g, int w, int h, int gPx, double norm, String txt, ScadaSymbolInstance sym) {
        antialias(g);
        boolean horiz = !WidgetStyle.vertical(sym);
        double[] geo = WidgetStyle.sliderGeometry(w, h, horiz, gPx / 10.0);
        double r = geo[4];
        double tx = geo[0] + (geo[2] - geo[0]) * norm;
        double ty = geo[1] + (geo[3] - geo[1]) * norm;
        g.setStroke(new BasicStroke((float) Math.max(3, r * 0.6), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.setColor(WidgetStyle.color(sym, WidgetStyle.BACK_COLOR, new Color(0xB7, 0xBC, 0xC2)));
        g.draw(new Line2D.Double(geo[0], geo[1], geo[2], geo[3]));
        g.setColor(WidgetStyle.color(sym, WidgetStyle.ACCENT_COLOR, BAR_DEFAULT));
        g.draw(new Line2D.Double(geo[0], geo[1], tx, ty));
        g.setStroke(OUTLINE_STROKE);
        g.setColor(Color.WHITE);
        g.fill(new Ellipse2D.Double(tx - r, ty - r, 2 * r, 2 * r));
        g.setColor(WidgetStyle.color(sym, WidgetStyle.BORDER_COLOR, ScadaPalette.OUTLINE_DARK));
        g.draw(new Ellipse2D.Double(tx - r, ty - r, 2 * r, 2 * r));
        if (WidgetStyle.flag(sym, WidgetStyle.SHOW_VALUE, true)) {
            g.setColor(WidgetStyle.color(sym, WidgetStyle.TEXT_COLOR, ScadaPalette.TEXT_PRIMARY));
            g.setFont(font(sym, gPx, (int) Math.round(Math.min(w, h) * (horiz ? 0.28 : 0.3)), false, true));
            FontMetrics fm = g.getFontMetrics();
            drawAligned(g, txt, (int) (geo[5] - w / 2.0), (int) (geo[6] - fm.getHeight() / 2.0), w, fm.getHeight(), "center", 0);
        }
    }

    private static void paintBarGraph(Graphics2D g, int w, int h, int gPx, double norm, String valueText,
                                      ScadaSymbolInstance sym) {
        antialias(g);
        Color back = WidgetStyle.color(sym, WidgetStyle.BACK_COLOR, ScadaPalette.CUTOUT_DARK);
        g.setColor(back);
        g.fillRect(2, 2, w - 4, h - 4);
        g.setColor(WidgetStyle.color(sym, WidgetStyle.ACCENT_COLOR, BAR_DEFAULT));
        if (WidgetStyle.horizontal(sym)) {
            g.fillRect(4, 4, (int) Math.round((w - 8) * norm), h - 8);
        } else {
            int fillH = (int) Math.round((h - 8) * norm);
            g.fillRect(4, h - 4 - fillH, w - 8, fillH);
        }
        g.setColor(WidgetStyle.color(sym, WidgetStyle.BORDER_COLOR, ScadaPalette.OUTLINE_DARK));
        g.drawRect(2, 2, w - 4, h - 4);
        if (valueText != null) {
            g.setColor(WidgetStyle.color(sym, WidgetStyle.TEXT_COLOR, contrast(back)));
            g.setFont(font(sym, gPx, Math.max(8, Math.min(h / 2, gPx + 2)), false, true));
            drawAligned(g, valueText, 2, 2, w - 4, h - 4, WidgetStyle.align(sym, "center"), 4);
        }
    }

    private static double parseDoubleSafe(String raw, double fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
