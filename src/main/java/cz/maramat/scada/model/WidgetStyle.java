package cz.maramat.scada.model;

import java.awt.Color;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Appearance and behaviour options of operator widgets. They are stored as plain symbol properties (so no
 * file-format change) and read both by the desktop renderer and by the Web HMI export.
 */
public final class WidgetStyle {

    public static final String TEXT_COLOR = "TextColor";
    public static final String BACK_COLOR = "BackColor";
    public static final String BORDER_COLOR = "BorderColor";
    public static final String ACCENT_COLOR = "AccentColor";
    public static final String FONT_SIZE = "FontSize";
    public static final String DECIMALS = "Decimals";
    public static final String ALIGN = "Align";
    public static final String BOLD = "Bold";
    public static final String ORIENTATION = "Orientation";
    public static final String SHOW_VALUE = "ShowValue";
    public static final String ON_TEXT = "OnText";
    public static final String OFF_TEXT = "OffText";
    public static final String TEMPLATE = "Template";
    public static final String STATES = "States";
    public static final String STEP = "Step";
    public static final String CLAMP = "Clamp";

    /** Keys that change how a widget looks or behaves; a widget with any of them set is drawn by the page itself. */
    private static final List<String> KEYS = List.of(TEXT_COLOR, BACK_COLOR, BORDER_COLOR, ACCENT_COLOR, FONT_SIZE,
            DECIMALS, ALIGN, BOLD, ORIENTATION, SHOW_VALUE, ON_TEXT, OFF_TEXT, TEMPLATE, STATES, STEP, CLAMP);

    /** Widget types added together with the style options; they have no library artwork. */
    public static final Set<String> NEW_TYPES = Set.of("TextLabel", "StateIndicator", "ToggleSwitch", "Gauge", "Slider");

    public static final String DEFAULT_TEMPLATE = "Value: %s";
    public static final String DEFAULT_STATES = "0=Stopped:#8F98A3;1=Running:#2ECC71;*=Unknown:#F29100";

    private WidgetStyle() {
    }

    public static boolean isNewType(String type) {
        return NEW_TYPES.contains(type);
    }

    /** True when the widget carries any option beyond the defaults. */
    public static boolean isCustomized(ScadaSymbolInstance sym) {
        for (String key : KEYS) {
            String v = sym.getProperties().get(key);
            if (v != null && !v.isBlank()) return true;
        }
        return false;
    }

    /** Stable text of every option, for cache keys. */
    public static String signature(ScadaSymbolInstance sym) {
        StringBuilder sb = new StringBuilder();
        for (String key : KEYS) {
            String v = sym.getProperties().get(key);
            sb.append(v == null ? "" : v).append('\u0001');
        }
        String color = sym.getProperties().get("Color");
        return sb.append(color == null ? "" : color).toString();
    }

    public static Color color(ScadaSymbolInstance sym, String key) {
        String raw = sym.getProperties().get(key);
        if (raw == null || raw.isBlank()) return null;
        return ScadaScreen.parseHexColor(raw.trim(), null);
    }

    public static Color color(ScadaSymbolInstance sym, String key, Color fallback) {
        Color c = color(sym, key);
        return c != null ? c : fallback;
    }

    /** Font size in design units (points at 100 % zoom); 0 = automatic. */
    public static int fontSize(ScadaSymbolInstance sym) {
        return Math.max(0, Math.min(200, integer(sym, FONT_SIZE, 0)));
    }

    /** Fixed number of decimals, or -1 for automatic. */
    public static int decimals(ScadaSymbolInstance sym) {
        return Math.max(-1, Math.min(6, integer(sym, DECIMALS, -1)));
    }

    public static int integer(ScadaSymbolInstance sym, String key, int fallback) {
        String raw = sym.getProperties().get(key);
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return (int) Math.round(Double.parseDouble(raw.trim()));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    public static double number(ScadaSymbolInstance sym, String key, double fallback) {
        String raw = sym.getProperties().get(key);
        if (raw == null || raw.isBlank()) return fallback;
        try {
            double v = Double.parseDouble(raw.trim().replace(',', '.'));
            return Double.isFinite(v) ? v : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    public static boolean flag(ScadaSymbolInstance sym, String key, boolean fallback) {
        String raw = sym.getProperties().get(key);
        if (raw == null || raw.isBlank()) return fallback;
        return Boolean.parseBoolean(raw.trim());
    }

    /** "left", "center" or "right". */
    public static String align(ScadaSymbolInstance sym, String fallback) {
        String raw = sym.getProperties().getOrDefault(ALIGN, "").trim().toLowerCase(Locale.ROOT);
        return raw.equals("left") || raw.equals("center") || raw.equals("right") ? raw : fallback;
    }

    public static boolean horizontal(ScadaSymbolInstance sym) {
        return sym.getProperties().getOrDefault(ORIENTATION, "").trim().equalsIgnoreCase("horizontal");
    }

    public static boolean vertical(ScadaSymbolInstance sym) {
        return sym.getProperties().getOrDefault(ORIENTATION, "").trim().equalsIgnoreCase("vertical");
    }

    /**
     * Where a slider's track and thumb sit in a {@code w x h} box: {x0, y0, x1, y1, thumbRadius, textX, textY}.
     * The track runs from the minimum (x0,y0) to the maximum (x1,y1). The desktop and the web page both use
     * it, so a slider looks and is clickable the same in both. {@code scale} is 1 at a 10 px grid.
     */
    public static double[] sliderGeometry(double w, double h, boolean horizontal, double scale) {
        double r = Math.max(4 * scale, Math.min(12 * scale, Math.min(w, h) * 0.18));
        if (horizontal) {
            double y = h * 0.68;
            return new double[]{r + 1, y, w - r - 1, y, r, w / 2, h * 0.28};
        }
        double band = Math.min(h * 0.2, 16 * scale);
        return new double[]{w / 2, h - r - 1, w / 2, band + r + 1, r, w / 2, band / 2};
    }

    public static String hex(Color c) {
        return String.format(Locale.ROOT, "#%02x%02x%02x", c.getRed(), c.getGreen(), c.getBlue());
    }

    public static boolean isDark(Color c) {
        return 0.299 * c.getRed() + 0.587 * c.getGreen() + 0.114 * c.getBlue() < 140;
    }

    // ---- multi-state text ---------------------------------------------------------------------

    /** One line of a StateIndicator: value, or {@code any} for the fallback, shown as text on a colour. */
    public record State(double value, boolean any, String text, Color color) {
    }

    /**
     * Parses {@code 0=Stopped:#8F98A3;1=Running:#2ECC71;*=Unknown}. Lines or semicolons separate entries; the
     * key is a number, on/off/true/false, or {@code *} for every other value; the colour is optional.
     */
    public static List<State> parseStates(String raw) {
        List<State> states = new ArrayList<>();
        if (raw == null) return states;
        for (String entry : raw.split("[;\\n]")) {
            int eq = entry.indexOf('=');
            if (eq <= 0) continue;
            String key = entry.substring(0, eq).trim().toLowerCase(Locale.ROOT);
            String rest = entry.substring(eq + 1).trim();
            Color color = null;
            int hash = rest.lastIndexOf(':');
            if (hash >= 0) {
                Color parsed = ScadaScreen.parseHexColor(rest.substring(hash + 1).trim(), null);
                if (parsed != null) {
                    color = parsed;
                    rest = rest.substring(0, hash).trim();
                }
            }
            if (key.equals("*")) {
                states.add(new State(0, true, rest, color));
                continue;
            }
            Double value = switch (key) {
                case "on", "true" -> 1.0;
                case "off", "false" -> 0.0;
                default -> {
                    try {
                        yield Double.parseDouble(key.replace(',', '.'));
                    } catch (NumberFormatException e) {
                        yield null;
                    }
                }
            };
            if (value != null) states.add(new State(value, false, rest, color));
        }
        return states;
    }

    /** The entry that applies to {@code value}, or null. */
    public static State pickState(List<State> states, double value) {
        State fallback = null;
        for (State s : states) {
            if (s.any()) {
                fallback = s;
            } else if (Math.abs(s.value() - value) < 1e-6) {
                return s;
            }
        }
        return fallback;
    }
}
