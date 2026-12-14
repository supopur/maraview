package cz.maramat.scada.model;

import cz.maramat.scada.tags.ScadaTag;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Text with live tag values embedded in it, e.g. {@code The temperature is %s degrees} or
 * {@code {{ SHT40.Tmp | 1, unit }} / {{ SHT40.Hum }} %RH}.
 *
 * <ul>
 *   <li>{@code %s %d %f %f0 %f1 %.2f} - the widget's bound tags in order, the first placeholder reading
 *       ValueTag, the second Value2Tag, ... ({@code %d} and {@code %f0} = no decimals, {@code %f1} / {@code %.1f} =
 *       1 decimal)</li>
 *   <li>{@code {{ Tag.Name }}} - any tag; after a {@code |}: a number of decimals, {@code unit} to append the
 *       engineering unit, separated by commas ({@code {{ T | 1, unit }}})</li>
 *   <li>{@code %%} - a literal percent sign</li>
 * </ul>
 * The same parser compiles the web export, so the desktop and the PLC web page always agree.
 */
public final class TextTemplate {

    private TextTemplate() {
    }

    public sealed interface Part permits Lit, Ref {
    }

    public record Lit(String text) implements Part {
    }

    /**
     * {@code tag == null}: a positional value, the {@code index}-th tag bound to the widget (0 = ValueTag,
     * 1 = Value2Tag, ...). {@code decimals < 0} means automatic.
     */
    public record Ref(String tag, int decimals, boolean unit, int index) implements Part {
    }

    /** Roles of the tags a text label can bind, in placeholder order. */
    public static final List<String> ROLES = List.of("ValueTag", "Value2Tag", "Value3Tag", "Value4Tag", "Value5Tag", "Value6Tag");

    /** Supplies formatted values; {@code null} when the tag is unknown or has no data. */
    public interface Source {
        String format(String tag, int decimals, boolean unit);
    }

    public static List<Part> parse(String template) {
        List<Part> parts = new ArrayList<>();
        if (template == null) return parts;
        int positional = 0;
        StringBuilder lit = new StringBuilder();
        int n = template.length();
        for (int i = 0; i < n; ) {
            char c = template.charAt(i);
            if (c == '{' && i + 1 < n && template.charAt(i + 1) == '{') {
                int end = template.indexOf("}}", i + 2);
                if (end > 0) {
                    Ref ref = parseBraces(template.substring(i + 2, end));
                    if (ref != null) {
                        flush(parts, lit);
                        parts.add(ref);
                        i = end + 2;
                        continue;
                    }
                }
            } else if (c == '%' && i + 1 < n) {
                if (template.charAt(i + 1) == '%') {
                    lit.append('%');
                    i += 2;
                    continue;
                }
                int j = i + 1;
                int decimals = -1;
                if (template.charAt(j) == '.') {
                    int k = j + 1;
                    while (k < n && Character.isDigit(template.charAt(k))) k++;
                    if (k > j + 1 && k < n) {
                        decimals = Math.min(6, Integer.parseInt(template.substring(j + 1, k)));
                        j = k;
                    }
                }
                char conv = j < n ? template.charAt(j) : 0;
                if ((conv == 's' || conv == 'f' || conv == 'g') || ((conv == 'd' || conv == 'i') && decimals < 0)) {
                    int end = j + 1;
                    if (conv == 'f' && decimals < 0 && end < n && Character.isDigit(template.charAt(end))) {
                        decimals = template.charAt(end) - '0';   // %f0, %f1 ...
                        end++;
                    }
                    flush(parts, lit);
                    parts.add(new Ref(null, (conv == 'd' || conv == 'i') ? 0 : decimals, false, positional++));
                    i = end;
                    continue;
                }
            }
            lit.append(c);
            i++;
        }
        flush(parts, lit);
        return parts;
    }

    private static void flush(List<Part> parts, StringBuilder lit) {
        if (lit.length() > 0) {
            parts.add(new Lit(lit.toString()));
            lit.setLength(0);
        }
    }

    private static Ref parseBraces(String inner) {
        int bar = inner.indexOf('|');
        String name = (bar < 0 ? inner : inner.substring(0, bar)).trim();
        if (name.isEmpty()) return null;
        int decimals = -1;
        boolean unit = false;
        if (bar >= 0) {
            for (String token : inner.substring(bar + 1).split(",")) {
                String t = token.trim().toLowerCase(Locale.ROOT);
                if (t.equals("unit") || t.equals("u")) {
                    unit = true;
                } else if (t.matches("\\d{1,2}")) {
                    decimals = Math.min(6, Integer.parseInt(t));
                } else if (t.matches("%\\.\\d{1,2}f")) {
                    decimals = Math.min(6, Integer.parseInt(t.substring(2, t.length() - 1)));
                }
            }
        }
        return new Ref(name, decimals, unit, -1);
    }

    /** The tag a reference reads: its own name, or the widget's tag at its position (null if none is bound). */
    public static String resolve(Ref r, List<String> bound) {
        if (r.tag() != null) return r.tag();
        return r.index() >= 0 && r.index() < bound.size() ? bound.get(r.index()) : null;
    }

    /** Names of every tag the template reads. */
    public static List<String> tagNames(List<Part> parts, List<String> bound) {
        List<String> names = new ArrayList<>();
        for (Part p : parts) {
            if (p instanceof Ref r) {
                String name = resolve(r, bound);
                if (name != null && !name.isBlank() && !names.contains(name)) names.add(name);
            }
        }
        return names;
    }

    public static String render(List<Part> parts, List<String> bound, int widgetDecimals, Source source) {
        StringBuilder sb = new StringBuilder();
        for (Part p : parts) {
            if (p instanceof Lit l) {
                sb.append(l.text());
            } else if (p instanceof Ref r) {
                String name = resolve(r, bound);
                int decimals = r.decimals() >= 0 ? r.decimals() : widgetDecimals;
                String text = (name == null || name.isBlank()) ? null : source.format(name, decimals, r.unit());
                sb.append(text == null ? "---" : text);
            }
        }
        return sb.toString();
    }

    /** One tag value as text: BOOL is ON/OFF, FLOAT one decimal, INT/LONG whole numbers, unless decimals is given. */
    public static String formatTag(ScadaTag tag, double value, int decimals, boolean withUnit, String unitOverride) {
        if (!Double.isFinite(value)) return "---";
        if (tag != null && tag.getDataType() == DataType.BOOL) return value != 0.0 ? "ON" : "OFF";
        String text;
        if (decimals >= 0) {
            text = String.format(Locale.ROOT, "%." + decimals + "f", value);
        } else if (tag != null && tag.getDataType() == DataType.FLOAT) {
            text = String.format(Locale.ROOT, "%.1f", value);
        } else if (tag != null) {
            text = String.format(Locale.ROOT, "%.0f", value);
        } else {
            text = Math.abs(value - Math.rint(value)) < 1e-4
                    ? String.format(Locale.ROOT, "%.0f", value) : String.format(Locale.ROOT, "%.2f", value);
        }
        String unit = unitOverride != null && !unitOverride.isBlank() ? unitOverride
                : tag == null ? "" : tag.getEngineeringUnits();
        return withUnit && unit != null && !unit.isBlank() ? text + " " + unit : text;
    }
}
