package cz.maramat.scada.web;

import cz.maramat.scada.io.JsonCodec;
import cz.maramat.scada.model.ConnectionType;
import cz.maramat.scada.model.DataType;
import cz.maramat.scada.model.GridPoint;
import cz.maramat.scada.model.ScadaGraphicElement;
import cz.maramat.scada.model.ScadaPipe;
import cz.maramat.scada.model.ScadaProject;
import cz.maramat.scada.model.ScadaScreen;
import cz.maramat.scada.model.ScadaSymbolInstance;
import cz.maramat.scada.model.TextTemplate;
import cz.maramat.scada.model.WidgetStyle;
import cz.maramat.scada.tags.AlarmConfig;
import cz.maramat.scada.tags.ScadaTag;

import java.awt.Color;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPOutputStream;

/**
 * Renders a SCADA project as a self-contained ISA-101 (high-performance) Web HMI: grey process
 * graphics as inline SVG, colour reserved for abnormal states, plus a small MaraProt-over-HTTP
 * client ({@code /web/hmi.js}).
 */
public final class WebHmiExporter {

    /** Flash sector 7 of the PLC minus its 16-byte header. */
    public static final int MAX_GZIP_BYTES = 128 * 1024 - 16;

    private static final Set<String> TOGGLE_VALVES = Set.of(
            "SolenoidValve", "HandValve", "BallValve", "GateValve", "GlobeValve", "ButterflyValve",
            "ZoneValve", "CircuitBreaker", "Contactor");
    private static final String[] WRITE_ROLES = {"TargetTag", "SetpointTag", "ValueTag", "OpenTag", "ClosedTag", "RunTag"};
    private static final String[] CONTROL_ROLES =
            {"TargetTag", "SetpointTag", "ValueTag", "OpenTag", "ClosedTag", "RunTag", "LevelTag"};
    /** Operator controls and indicators: drawn as flat widgets instead of equipment outlines. */
    private static final Set<String> WIDGETS = Set.of("PushButton", "SelectorSwitch", "EStopMushroom",
            "PilotLamp", "NumericReadout", "NumericSetpoint", "BarGraph", "TrendChart",
            "TextLabel", "StateIndicator", "ToggleSwitch", "Gauge", "Slider");
    private static final String[] READOUT_ROLES = {"ValueTag", "TempTag", "LevelTag", "PositionTag", "SpeedTag", "SetpointTag", "TargetTag"};

    public record Result(String html, byte[] gzip, List<String> warnings) {
    }

    /**
     * Lets the page fetch a richer, signed renderer from a company server. The page works without it:
     * when the server cannot be reached the built-in drawing stays.
     */
    public record Enhanced(String url, String publicKeyHex) {
        public static final String DEFAULT_URL = "https://hmicdn.maramat.cz/v1";

        public static Enhanced standard() throws IOException {
            return new Enhanced(DEFAULT_URL, resource("hmicdn.pub").trim());
        }
    }

    private final ScadaProject project;
    private final HmiSlotMap slotMap;
    private final Enhanced enhanced;
    private final List<Object> modelScreens = new ArrayList<>();
    private List<Object> modelPipes;
    private final Set<String> warnings = new LinkedHashSet<>();
    private final Map<String, Object> tags = new LinkedHashMap<>();
    private final List<Object> bindings = new ArrayList<>();
    private int nextId;
    /** Grid size in px of the screen being exported; slider geometry depends on it. */
    private int grid = 10;

    private WebHmiExporter(ScadaProject project, HmiSlotMap slotMap, Enhanced enhanced) {
        this.project = project;
        this.slotMap = slotMap;
        this.enhanced = enhanced;
    }

    public static Result export(ScadaProject project, HmiSlotMap slotMap) throws IOException {
        return export(project, slotMap, null);
    }

    public static Result export(ScadaProject project, HmiSlotMap slotMap, Enhanced enhanced) throws IOException {
        return new WebHmiExporter(project, slotMap, enhanced).build();
    }

    private Result build() throws IOException {
        StringBuilder tabs = new StringBuilder();
        StringBuilder screens = new StringBuilder();
        int index = 0;
        for (ScadaScreen screen : project.getScreens()) {
            tabs.append("<button class=\"tab\" data-screen=\"").append(index).append("\">")
                    .append(esc(screen.getName())).append("</button>");
            screens.append(screenSvg(screen, index));
            index++;
        }

        if (slotMap.programCrc32() == null && !tags.isEmpty()) {
            warnings.add("No .mfl.slots CRC32: the Web HMI cannot verify that the PLC program matches.");
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("crc", slotMap.programCrc32());
        data.put("tags", tags);
        data.put("bind", bindings);
        if (enhanced != null) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("url", enhanced.url());
            e.put("key", enhanced.publicKeyHex());
            e.put("api", 1);
            data.put("enhanced", e);
            data.put("model", Map.of("screens", modelScreens));
        }
        // "<" must not appear raw inside <script>.
        String json = JsonCodec.stringify(data).replace("<", "\\u003c");

        String html = "<!DOCTYPE html><html><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<meta name=\"referrer\" content=\"no-referrer\">"
                + "<title>" + esc(project.getProjectName()) + "</title><style>" + resource("hmi.css") + "</style></head><body>"
                + "<header><b>" + esc(project.getProjectName()) + "</b><nav>" + tabs + "</nav>"
                // Filled and shown by the script when the project has trend charts.
                + "<label id=\"rangeBox\" hidden>Trend range <select id=\"range\"></select></label>"
                + "<span id=\"conn\">connecting</span></header>"
                + "<div id=\"banner\" hidden></div><div id=\"alarms\"></div>"
                + "<main>" + screens + "</main>"
                + "<dialog id=\"dlg\"><form method=\"dialog\"><p id=\"dlgText\"></p><input id=\"dlgInput\" autocomplete=\"off\">"
                + "<div><button value=\"cancel\">Cancel</button><button value=\"ok\">OK</button></div></form></dialog>"
                + "<script>const HMI=" + json + ";\n" + (enhanced != null ? resource("verify.js") + "\n" : "")
                + resource("hmi.js") + "</script></body></html>";

        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(bytes)) {
            gz.write(html.getBytes(StandardCharsets.UTF_8));
        }
        if (bytes.size() > MAX_GZIP_BYTES) {
            warnings.add("Compressed HMI is " + bytes.size() + " B and exceeds the PLC limit of " + MAX_GZIP_BYTES + " B.");
        }
        return new Result(html, bytes.toByteArray(), List.copyOf(warnings));
    }

    static String resource(String name) throws IOException {
        try (InputStream in = WebHmiExporter.class.getResourceAsStream("/web/" + name)) {
            if (in == null) throw new IOException("Missing resource /web/" + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    // ---- tags and bindings --------------------------------------------------------------------

    /** Registers a tag for polling and returns its name, or null when it cannot be mapped to a slot. */
    private String useTag(String name) {
        if (name == null || name.isBlank()) return null;
        if (tags.containsKey(name)) return name;
        ScadaTag tag = project.getTag(name);
        String ref = (tag == null || tag.getAddressOrRef().isBlank()) ? name : tag.getAddressOrRef();
        int slot = slotMap.resolve(ref);
        if (slot < 0) {
            warnings.add("Tag '" + name + "' (" + ref + ") has no PLC slot; it will show no data.");
            return null;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("s", slot);
        if (tag != null) {
            m.put("u", tag.getEngineeringUnits());
            m.put("bool", tag.getDataType() == DataType.BOOL);
            AlarmConfig alarm = tag.getAlarmConfig();
            if (alarm.isEnabled()) {
                Map<String, Object> a = new LinkedHashMap<>();
                putIfSet(a, "hh", alarm.getHighHighLimit());
                putIfSet(a, "h", alarm.getHighLimit());
                putIfSet(a, "l", alarm.getLowLimit());
                putIfSet(a, "ll", alarm.getLowLowLimit());
                a.put("fault", alarm.isFaultOnTrue());
                a.put("msg", alarm.getAlarmMessage().isBlank() ? name + " alarm" : alarm.getAlarmMessage());
                m.put("a", a);
            }
        }
        tags.put(name, m);
        return name;
    }

    private static void putIfSet(Map<String, Object> m, String key, Double value) {
        if (value != null && Double.isFinite(value)) m.put(key, value);
    }

    private Map<String, Object> binding(String kind, String elementId) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("k", kind);
        b.put("id", elementId);
        bindings.add(b);
        return b;
    }

    private String newId() {
        return "e" + (nextId++);
    }

    // ---- screens ------------------------------------------------------------------------------

    private String screenSvg(ScadaScreen screen, int index) {
        int g = screen.getGridSizePx();
        grid = g;
        int[] box = {Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE};
        for (ScadaSymbolInstance s : screen.getSymbols()) {
            grow(box, s.getGridX(), s.getGridY());
            grow(box, s.getGridX() + s.getEffectiveGridW(), s.getGridY() + s.getEffectiveGridH());
        }
        for (ScadaGraphicElement e : screen.getGraphics()) {
            grow(box, e.getGridX(), e.getGridY());
            grow(box, e.getGridX() + e.getGridW(), e.getGridY() + e.getGridH());
        }
        for (ScadaPipe p : screen.getPipes()) {
            for (GridPoint v : p.getVertices()) grow(box, v.x(), v.y());
        }
        if (box[0] > box[2]) box = new int[]{0, 0, 40, 30};
        int x = (box[0] - 4) * g;
        int y = (box[1] - 4) * g;
        int w = (box[2] - box[0] + 8) * g;
        int h = (box[3] - box[1] + 8) * g;

        StringBuilder sb = new StringBuilder();
        Color bg = screen.getBackgroundColor();
        boolean dark = 0.299 * bg.getRed() + 0.587 * bg.getGreen() + 0.114 * bg.getBlue() < 128;
        sb.append("<svg class=\"screen").append(dark ? " dark" : "").append("\" data-screen=\"").append(index).append("\" viewBox=\"")
                .append(x).append(' ').append(y).append(' ').append(w).append(' ').append(h)
                .append("\" style=\"max-width:").append(Math.round(w * 1.6))
                .append("px;background:").append(hex(screen.getBackgroundColor())).append("\">");
        modelPipes = new ArrayList<>();
        for (ScadaGraphicElement e : screen.getGraphics()) graphic(sb, e, g);
        for (ScadaPipe p : screen.getPipes()) pipe(sb, p, g);
        List<ScadaSymbolInstance> ordered = screen.getSymbols().stream()
                .sorted(Comparator.comparingInt(ScadaSymbolInstance::getZIndex)).toList();
        ordered.forEach(s -> symbol(sb, s, g));
        if (enhanced != null) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", screen.getName());
            m.put("dark", dark);
            m.put("pipes", modelPipes);
            List<Object> symbols = new ArrayList<>();
            for (ScadaSymbolInstance s : ordered) {
                if (!builtInOnly(s)) symbols.add(modelSymbol(s, g));
            }
            m.put("symbols", symbols);
            modelScreens.add(m);
        }
        return sb.append("</svg>").toString();
    }

    private static void grow(int[] box, int x, int y) {
        box[0] = Math.min(box[0], x);
        box[1] = Math.min(box[1], y);
        box[2] = Math.max(box[2], x);
        box[3] = Math.max(box[3], y);
    }

    private void pipe(StringBuilder sb, ScadaPipe pipe, int g) {
        List<GridPoint> verts = pipe.getVertices();
        if (verts.size() < 2) return;
        StringBuilder points = new StringBuilder();
        for (GridPoint v : verts) points.append(v.x() * g).append(',').append(v.y() * g).append(' ');
        String id = newId();
        String css = pipe.getConnectionType() == ConnectionType.PIPE ? "pipe" : "wire";
        sb.append("<polyline id=\"").append(id).append("\" class=\"").append(css)
                .append("\" points=\"").append(points.toString().trim()).append("\"/>");
        String flow = useTag(pipe.getFlowTag());
        if (flow != null) binding("flow", id).put("t", flow);
        if (enhanced != null) {
            Color custom = ScadaScreen.parseHexColor(pipe.getCustomColorHex(), null);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("kind", css);
            m.put("color", hex(custom != null ? custom : pipe.getFluidType().getBaseColor()));
            m.put("shine", hex(custom != null ? custom.brighter() : pipe.getFluidType().getHighlightColor()));
            m.put("width", Math.max(3.0, pipe.getDiameter().getGridUnits() * g));
            modelPipes.add(m);
        }
        if (pipe.isShowLabel() && !pipe.getLabel().isBlank()) {
            GridPoint a = verts.get(verts.size() / 2 - 1);
            GridPoint b = verts.get(verts.size() / 2);
            text(sb, "label", (a.x() + b.x()) * g / 2.0, (a.y() + b.y()) * g / 2.0 - 4, pipe.getLabel(), null);
        }
    }

    /** Same geometry and colours as the desktop {@code GraphicElementRenderer}. */
    private void graphic(StringBuilder sb, ScadaGraphicElement e, int g) {
        double x1 = e.getGridX() * (double) g;
        double y1 = e.getGridY() * (double) g;
        double x2 = (e.getGridX() + e.getGridW()) * (double) g;
        double y2 = (e.getGridY() + e.getGridH()) * (double) g;
        double x = Math.min(x1, x2);
        double y = Math.min(y1, y2);
        double w = Math.max(g, Math.abs(x2 - x1));
        double h = Math.max(g, Math.abs(y2 - y1));
        ScadaGraphicElement.Kind kind = e.getKind();
        if (kind == ScadaGraphicElement.Kind.IMAGE) {
            warnings.add("Pictures are not exported to the Web HMI.");
            return;
        }
        String id = newId();
        String opacity = e.getOpacity() < 0.99 ? " opacity=\"" + n2(e.getOpacity()) + "\"" : "";

        if (kind == ScadaGraphicElement.Kind.TEXT) {
            if (e.isFilled()) {
                rect(sb, " style=\"fill:" + hex(e.getFillColor()) + "\"" + opacity, x, y, w, h, 0);
            }
            double size = Math.max(7, Math.round(e.getFontSize() * Math.max(0.6, g / 10.0)));
            sb.append("<text id=\"").append(id).append('"').append(opacity)
                    .append(" style=\"fill:").append(hex(e.getStrokeColor())).append(";font-size:").append(n(size))
                    .append("px\" x=\"").append(n(x + 2)).append("\" y=\"").append(n(y + 2 + size)).append("\">")
                    .append(esc(e.getText())).append("</text>");
            return;
        }

        String pin = e.isIndicatorEnabled() && kind != ScadaGraphicElement.Kind.LINE ? useTag(e.getIndicatorPin()) : null;
        boolean indicator = e.isIndicatorEnabled() && !e.getIndicatorPin().isBlank() && kind != ScadaGraphicElement.Kind.LINE;
        StringBuilder style = new StringBuilder("stroke:").append(hex(e.getStrokeColor()))
                .append(";stroke-width:").append(Math.max(1, e.getStrokeWidth()));
        if (indicator) {
            // Fill is chosen by the stylesheet so the script can switch it.
            style.append(";--off:").append(hex(e.getIndicatorInactiveColor()))
                    .append(";--on:").append(hex(e.getIndicatorActiveColor()));
        } else {
            style.append(";fill:").append(e.isFilled() && kind != ScadaGraphicElement.Kind.LINE
                    ? hex(e.getFillColor()) : "none");
        }
        String attrs = " id=\"" + id + "\"" + (indicator ? " class=\"ind\"" : "") + " style=\"" + style + "\""
                + (e.isDashed() ? " stroke-dasharray=\"6 4\"" : "") + opacity;
        double cx = x + w / 2;
        double cy = y + h / 2;
        double rx = w / 2;
        double ry = h / 2;
        switch (kind) {
            case LINE -> sb.append("<line").append(attrs).append(" x1=\"").append(n(x1)).append("\" y1=\"").append(n(y1))
                    .append("\" x2=\"").append(n(x2)).append("\" y2=\"").append(n(y2)).append("\"/>");
            case RECTANGLE -> rect(sb, attrs, x, y, w, h, 0);
            case ROUNDED_RECTANGLE -> rect(sb, attrs, x, y, w, h, Math.min(w, h) * 0.125);
            case CIRCLE -> ellipse(sb, attrs, cx, cy, Math.min(rx, ry), Math.min(rx, ry));
            case ELLIPSE -> ellipse(sb, attrs, cx, cy, rx, ry);
            case ARC -> {
                double dx = rx * Math.cos(Math.PI / 6);
                double dy = ry * Math.sin(Math.PI / 6);
                sb.append("<path").append(attrs).append(" d=\"M").append(n(cx + dx)).append(' ').append(n(cy - dy))
                        .append('A').append(n(rx)).append(' ').append(n(ry)).append(" 0 0 0 ")
                        .append(n(cx - dx)).append(' ').append(n(cy - dy)).append("\"/>");
            }
            case SECTOR -> sb.append("<path").append(attrs).append(" d=\"M").append(n(cx)).append(' ').append(n(cy))
                    .append('H').append(n(cx + rx)).append('A').append(n(rx)).append(' ').append(n(ry))
                    .append(" 0 1 0 ").append(n(cx)).append(' ').append(n(cy + ry)).append("Z\"/>");
            case TRIANGLE, PENTAGON, HEXAGON, OCTAGON, CUSTOM_NGON -> {
                int sides = switch (kind) {
                    case TRIANGLE -> 3;
                    case PENTAGON -> 5;
                    case HEXAGON -> 6;
                    case OCTAGON -> 8;
                    default -> Math.max(3, e.getNgonSides());
                };
                sb.append("<polygon").append(attrs).append(" points=\"");
                for (int i = 0; i < sides; i++) {
                    double a = -Math.PI / 2 + 2 * Math.PI * i / sides;
                    sb.append(n(cx + rx * Math.cos(a))).append(',').append(n(cy + ry * Math.sin(a))).append(' ');
                }
                sb.append("\"/>");
            }
            case TEXT, IMAGE -> { }
        }
        if (pin != null) binding("ind", id).put("t", pin);
    }

    // ---- symbols ------------------------------------------------------------------------------

    private void symbol(StringBuilder sb, ScadaSymbolInstance sym, int g) {
        String type = sym.getSymbolType();
        if (WIDGETS.contains(type)) {
            widget(sb, sym, g);
            return;
        }
        double x = sym.getGridX() * (double) g;
        double y = sym.getGridY() * (double) g;
        double effW = sym.getEffectiveGridW() * (double) g;
        double effH = sym.getEffectiveGridH() * (double) g;
        double w = sym.getGridW() * (double) g;
        double h = sym.getGridH() * (double) g;

        String tf = transform(sym, g);

        String id = newId();
        sb.append("<g id=\"").append(id).append("\" class=\"sym\">");
        if (!sym.getTooltip().isBlank()) sb.append("<title>").append(esc(sym.getTooltip())).append("</title>");
        sb.append("<g transform=\"").append(tf).append("\">");
        String levelId = glyph(sb, type, w, h);
        sb.append("</g>");

        Map<String, String> roles = sym.getTagBindings();
        String inner = glyphText(sym);
        if (inner != null) {
            text(sb, "inner", x + effW / 2, y + effH / 2, inner, null);
        }

        Map<String, Object> state = new LinkedHashMap<>();
        putTag(state, "fault", roles.get("FaultTag"));
        putTag(state, "warn", roles.get("WarningTag"));
        putTag(state, "run", roles.get("RunTag"));
        putTag(state, "open", roles.get("OpenTag"));
        putTag(state, "speed", roles.get("SpeedTag"));
        String valueTag = null;
        for (String role : READOUT_ROLES) {
            valueTag = useTag(roles.get(role));
            if (valueTag != null) break;
        }
        // Alarm limits of the displayed value colour the whole symbol too.
        if (valueTag != null) state.put("value", valueTag);
        if ((type.equals("LevelSwitch") || type.equals("ProximitySensor")) && valueTag != null) {
            state.put("run", valueTag);
        }
        if (!state.isEmpty()) binding("state", id).putAll(state);

        String levelTag = useTag(roles.get("LevelTag"));
        if (levelId != null && levelTag != null) {
            Map<String, Object> b = binding("level", levelId);
            b.put("t", levelTag);
            b.put("min", number(sym.getProperty("Min", sym.getProperty("rangeMin", "0")), 0));
            b.put("max", number(sym.getProperty("Max", sym.getProperty("rangeMax", "100")), 100));
            b.put("h", h);
        }

        double below = y + effH + 12;
        if (sym.isShowLabel() && !sym.getName().isBlank() && !sym.getName().equals(inner)) {
            text(sb, "label", x + effW / 2 + sym.getLabelOffsetX(), below + sym.getLabelOffsetY(), sym.getName(), null);
            below += 13;
        }
        if (sym.isShowValueReadout() && valueTag != null) {
            String readoutId = newId();
            text(sb, "readout", x + effW / 2, below, "---", readoutId);
            binding("text", readoutId).put("t", valueTag);
        }

        control(sym, type, id);
        sb.append("</g>");
    }

    // ---- operator controls and indicators -----------------------------------------------------

    /**
     * Widgets the downloaded (enhanced) renderer must leave alone: the ones it has no artwork for, and any
     * widget the user restyled, because its generated artwork cannot follow colours, fonts or captions.
     */
    private static boolean builtInOnly(ScadaSymbolInstance sym) {
        return WIDGETS.contains(sym.getSymbolType())
                && (WidgetStyle.isNewType(sym.getSymbolType()) || WidgetStyle.isCustomized(sym));
    }

    /** Flat widget with its value inside and its name underneath; never rotated, so text stays upright. */
    private void widget(StringBuilder sb, ScadaSymbolInstance sym, int g) {
        String type = sym.getSymbolType();
        double x = sym.getGridX() * (double) g;
        double y = sym.getGridY() * (double) g;
        double w = sym.getEffectiveGridW() * (double) g;
        double h = sym.getEffectiveGridH() * (double) g;
        double cx = w / 2;
        double cy = h / 2;
        double r = Math.min(w, h) / 2;
        double scale = g / 10.0;

        String tagName = null;
        for (String role : CONTROL_ROLES) {
            String bound = sym.getTagBindings().get(role);
            if (bound != null && !bound.isBlank()) {
                tagName = bound;
                break;
            }
        }
        boolean label = type.equals("TextLabel");
        List<TextTemplate.Part> parts = label
                ? TextTemplate.parse(sym.getProperty(WidgetStyle.TEMPLATE, WidgetStyle.DEFAULT_TEMPLATE)) : List.of();
        List<String> labelTags = new ArrayList<>();
        for (String role : TextTemplate.ROLES) {
            String t = sym.getTagBindings().get(role);
            labelTags.add(t == null ? "" : t.trim());
        }
        if (label) {
            for (TextTemplate.Part part : parts) {
                if (part instanceof TextTemplate.Ref ref && ref.tag() == null
                        && (ref.index() >= labelTags.size() || labelTags.get(ref.index()).isEmpty())) {
                    warnings.add("'" + sym.getName() + "': placeholder " + (ref.index() + 1) + " has no tag ("
                            + TextTemplate.ROLES.get(Math.min(ref.index(), TextTemplate.ROLES.size() - 1)) + "); it will show ---.");
                }
            }
        } else if (tagName == null) {
            warnings.add("'" + sym.getName() + "' has no tag assigned; it will show no data.");
        }
        String tag = useTag(tagName);

        String id = newId();
        sb.append("<g id=\"").append(id).append("\" class=\"").append(builtInOnly(sym) ? "widget wg nodata" : "sym widget nodata").append('"');
        StringBuilder vars = new StringBuilder();
        cssVar(vars, "--on", WidgetStyle.color(sym, "Color"));
        cssVar(vars, "--tx", WidgetStyle.color(sym, WidgetStyle.TEXT_COLOR));
        cssVar(vars, "--bg", WidgetStyle.color(sym, WidgetStyle.BACK_COLOR));
        cssVar(vars, "--bd", WidgetStyle.color(sym, WidgetStyle.BORDER_COLOR));
        cssVar(vars, "--ac", WidgetStyle.color(sym, WidgetStyle.ACCENT_COLOR));
        if (vars.length() > 0) sb.append(" style=\"").append(vars).append('"');
        sb.append('>');
        if (!sym.getTooltip().isBlank()) sb.append("<title>").append(esc(sym.getTooltip())).append("</title>");
        sb.append("<g id=\"").append(id).append("g\" transform=\"translate(").append(n(x)).append(' ').append(n(y)).append(")\">");

        double min = number(sym.getProperty("Min", sym.getProperty("rangeMin", "0")), 0);
        double max = number(sym.getProperty("Max", sym.getProperty("rangeMax", "100")), 100);
        if (max <= min) max = min + 100;
        boolean customFont = WidgetStyle.fontSize(sym) > 0;
        double font = customFont ? WidgetStyle.fontSize(sym) * scale : Math.max(8, Math.min(15, Math.min(h * 0.4, w * 0.2)));
        String weight = sym.getProperty(WidgetStyle.BOLD, "").isEmpty() ? ""
                : ";font-weight:" + (WidgetStyle.flag(sym, WidgetStyle.BOLD, true) ? "700" : "400");
        Map<String, Object> extra = new LinkedHashMap<>();
        boolean showValue = WidgetStyle.flag(sym, WidgetStyle.SHOW_VALUE, true);

        switch (type) {
            case "PushButton" -> {
                rect(sb, " class=\"box lit\"", 1, 1, w - 2, h - 2, Math.min(w, h) * 0.18);
                valueText(sb, id + "t", cx, cy, font, weight, "");
            }
            case "PilotLamp" -> circle(sb, "box lit", cx, cy, r - 1);
            case "EStopMushroom" -> {
                circle(sb, "box collar", cx, cy, r - 1);
                circle(sb, "cap", cx, cy, (r - 1) * 0.72);
                valueText(sb, id + "t", cx, cy, Math.max(7, r * 0.34), "", "");
            }
            case "SelectorSwitch" -> {
                circle(sb, "box", cx, cy, r - 1);
                sb.append("<line id=\"").append(id).append("k\" class=\"knob\" x1=\"").append(n(cx)).append("\" y1=\"")
                        .append(n(cy + r * 0.35)).append("\" x2=\"").append(n(cx)).append("\" y2=\"").append(n(cy - r * 0.7))
                        .append("\"/>");
            }
            case "NumericReadout", "NumericSetpoint" -> {
                rect(sb, type.equals("NumericSetpoint") ? " class=\"box input\"" : " class=\"box\"", 1, 1, w - 2, h - 2, 2);
                String[] a = anchor(sym, w, "center");
                valueText(sb, id + "t", Double.parseDouble(a[0]), cy, font, ";text-anchor:" + a[1] + weight, "");
            }
            case "BarGraph" -> {
                rect(sb, " class=\"box\"", 1, 1, w - 2, h - 2, 2);
                if (WidgetStyle.horizontal(sym)) {
                    sb.append("<rect id=\"").append(id).append("l\" class=\"bar\" x=\"3\" y=\"3\" width=\"0\" height=\"")
                            .append(n(Math.max(0, h - 6))).append("\"/>");
                    extra.put("o", "h");
                } else {
                    sb.append("<rect id=\"").append(id).append("l\" class=\"bar\" x=\"3\" y=\"").append(n(h - 3))
                            .append("\" width=\"").append(n(Math.max(0, w - 6))).append("\" height=\"0\"/>");
                }
                if (!sym.getProperties().containsKey(WidgetStyle.SHOW_VALUE) || showValue) {
                    String[] a = anchor(sym, w, "center");
                    valueText(sb, id + "t", Double.parseDouble(a[0]), cy,
                            customFont ? font : Math.max(8, Math.min(13, w * 0.25)), ";text-anchor:" + a[1] + weight, "");
                }
            }
            case "TextLabel" -> {
                if (WidgetStyle.color(sym, WidgetStyle.BACK_COLOR) != null || WidgetStyle.color(sym, WidgetStyle.BORDER_COLOR) != null) {
                    rect(sb, " class=\"tlbox\"", 1, 1, w - 2, h - 2, 2);
                }
                String[] a = anchor(sym, w, "left");
                double labelFont = customFont ? font : Math.max(9, Math.min(40, h * 0.55));
                valueText(sb, id + "t", Double.parseDouble(a[0]), cy, labelFont, ";text-anchor:" + a[1] + weight, "tl");
                if (!customFont) {   // automatic size: shrink a long text to the widget width
                    extra.put("fs", labelFont);
                    extra.put("fit", Math.max(1, w - 8));
                }
                List<Object> compiled = new ArrayList<>();
                for (TextTemplate.Part part : parts) {
                    if (part instanceof TextTemplate.Lit lit) {
                        compiled.add(lit.text());
                    } else if (part instanceof TextTemplate.Ref ref) {
                        Map<String, Object> m = new LinkedHashMap<>();
                        String resolved = TextTemplate.resolve(ref, labelTags);
                        m.put("t", resolved == null || resolved.isEmpty() ? null : useTag(resolved));
                        int d = ref.decimals() >= 0 ? ref.decimals() : WidgetStyle.decimals(sym);
                        if (d >= 0) m.put("d", d);
                        if (ref.unit()) m.put("u", 1);
                        compiled.add(m);
                    }
                }
                extra.put("parts", compiled);
            }
            case "StateIndicator" -> {
                rect(sb, " id=\"" + id + "f\" class=\"box\"", 1, 1, w - 2, h - 2, Math.min(w, h) * 0.25);
                String[] a = anchor(sym, w, "center");
                valueText(sb, id + "t", Double.parseDouble(a[0]), cy, customFont ? font : Math.max(8, Math.min(30, h * 0.45)),
                        ";text-anchor:" + a[1] + weight, "");
                List<Object> states = new ArrayList<>();
                for (WidgetStyle.State st : WidgetStyle.parseStates(sym.getProperty(WidgetStyle.STATES, WidgetStyle.DEFAULT_STATES))) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    if (st.any()) m.put("any", 1);
                    else m.put("v", st.value());
                    m.put("t", st.text());
                    if (st.color() != null) m.put("c", hex(st.color()));
                    states.add(m);
                }
                extra.put("states", states);
                if (WidgetStyle.color(sym, WidgetStyle.TEXT_COLOR) != null) extra.put("tc", 1);
            }
            case "ToggleSwitch" -> {
                double th = Math.min(h - 4.0, (w - 4.0) * 0.55);
                double tw = Math.min(w - 4.0, th * 2.0);
                double x0 = (w - tw) / 2.0;
                rect(sb, " id=\"" + id + "f\" class=\"track\"", x0, (h - th) / 2.0, tw, th, th / 2);
                valueText(sb, id + "t", cx, cy, customFont ? font : Math.max(6, th * 0.38), weight, "tg");
                sb.append("<circle id=\"").append(id).append("m\" class=\"thumb\" cx=\"").append(n(x0 + th / 2))
                        .append("\" cy=\"").append(n(cy)).append("\" r=\"").append(n((th - 4) / 2)).append("\"/>");
                extra.put("tg", List.of(x0, (h - th) / 2.0, tw, th));
            }
            case "Gauge" -> {
                double stroke = Math.max(3, Math.min(w, h) * 0.12);
                double gr = Math.min(w, h) / 2 - stroke / 2 - 1;
                sb.append("<path class=\"g-track\" style=\"stroke-width:").append(n(stroke)).append("px\" d=\"")
                        .append(arc(cx, cy, gr, 135, 405)).append("\"/>");
                sb.append("<path id=\"").append(id).append("l\" class=\"g-val\" style=\"stroke-width:").append(n(stroke))
                        .append("px\" d=\"\"/>");
                if (showValue) {
                    valueText(sb, id + "t", cx, cy, customFont ? font : Math.max(8, gr * 0.5), weight, "");
                }
            }
            case "Slider" -> {
                boolean horizontal = !WidgetStyle.vertical(sym);
                double[] geo = WidgetStyle.sliderGeometry(w, h, horizontal, scale);
                double track = Math.max(3, geo[4] * 0.6);
                sb.append("<line class=\"s-track\" style=\"stroke-width:").append(n(track)).append("px\" x1=\"").append(n(geo[0]))
                        .append("\" y1=\"").append(n(geo[1])).append("\" x2=\"").append(n(geo[2])).append("\" y2=\"").append(n(geo[3])).append("\"/>");
                sb.append("<line id=\"").append(id).append("l\" class=\"s-fill\" style=\"stroke-width:").append(n(track))
                        .append("px\" x1=\"").append(n(geo[0])).append("\" y1=\"").append(n(geo[1])).append("\" x2=\"").append(n(geo[0]))
                        .append("\" y2=\"").append(n(geo[1])).append("\"/>");
                sb.append("<circle id=\"").append(id).append("m\" class=\"thumb\" cx=\"").append(n(geo[0]))
                        .append("\" cy=\"").append(n(geo[1])).append("\" r=\"").append(n(geo[4])).append("\"/>");
                if (showValue) {
                    valueText(sb, id + "t", geo[5], geo[6],
                            customFont ? font : Math.max(8, Math.min(15, Math.min(w, h) * (horizontal ? 0.28 : 0.3))), weight, "");
                }
                extra.put("geo", java.util.Arrays.stream(geo).limit(4).boxed().toList());
            }
            default -> {   // TrendChart
                rect(sb, " class=\"box input\"", 1, 1, w - 2, h - 2, 2);
                sb.append("<path id=\"").append(id).append("l\" class=\"trend\" d=\"\"/>");
                text(sb, "scale", 4, 11, n(max), null);
                text(sb, "scale", 4, h - 4, n(min), null);
                sb.append("<text id=\"").append(id).append("r\" class=\"scale end\" x=\"").append(n(w - 4))
                        .append("\" y=\"").append(n(h - 4)).append("\"></text>");
                sb.append("<text id=\"").append(id).append("t\" class=\"value end\" x=\"").append(n(w - 4))
                        .append("\" y=\"12\">---</text>");
            }
        }
        sb.append("</g>");

        double below = y + h + 12;
        if (sym.isShowLabel() && !sym.getName().isBlank() && !label) {
            text(sb, "label", x + cx + sym.getLabelOffsetX(), below + sym.getLabelOffsetY(), sym.getName(), null);
            below += 13;
        }
        // Switch position is shown as text too, so it does not rely on the knob angle alone.
        if (type.equals("SelectorSwitch")) {
            text(sb, "readout", x + cx, below, "---", id + "t");
        }

        Map<String, Object> state = new LinkedHashMap<>();
        putTag(state, "fault", sym.getTagBindings().get("FaultTag"));
        putTag(state, "warn", sym.getTagBindings().get("WarningTag"));
        if (tag != null) state.put("value", tag);
        if (!state.isEmpty()) binding("state", id).putAll(state);

        Map<String, Object> b = binding("w", id);
        b.put("w", type);
        if (tag != null) b.put("t", tag);
        b.put("min", min);
        b.put("max", max);
        b.put("width", w);
        b.put("height", h);
        int decimals = WidgetStyle.decimals(sym);
        if (decimals >= 0) b.put("dec", decimals);
        String unit = sym.getProperty("EngineeringUnits", sym.getProperty("unit", ""));
        if (!unit.isBlank()) b.put("u", unit);
        String on = sym.getProperty(WidgetStyle.ON_TEXT, "");
        String off = sym.getProperty(WidgetStyle.OFF_TEXT, "");
        if (!on.isBlank()) b.put("on", on);
        if (!off.isBlank()) b.put("off", off);
        b.putAll(extra);

        control(sym, type, id);
        sb.append("</g>");
    }

    private static void cssVar(StringBuilder vars, String name, Color color) {
        if (color != null) vars.append(name).append(':').append(hex(color)).append(';');
    }

    /** x position and text-anchor for the widget's alignment. */
    private static String[] anchor(ScadaSymbolInstance sym, double w, String fallback) {
        return switch (WidgetStyle.align(sym, fallback)) {
            case "left" -> new String[]{"4", "start"};
            case "right" -> new String[]{n(w - 4), "end"};
            default -> new String[]{n(w / 2), "middle"};
        };
    }

    /** SVG arc along a circle from angle a0 to a1 (degrees, clockwise from 3 o'clock). */
    private static String arc(double cx, double cy, double r, double a0, double a1) {
        double x0 = cx + r * Math.cos(Math.toRadians(a0));
        double y0 = cy + r * Math.sin(Math.toRadians(a0));
        double x1 = cx + r * Math.cos(Math.toRadians(a1));
        double y1 = cy + r * Math.sin(Math.toRadians(a1));
        return "M" + n(x0) + ' ' + n(y0) + 'A' + n(r) + ' ' + n(r) + " 0 " + (a1 - a0 > 180 ? 1 : 0) + " 1 " + n(x1) + ' ' + n(y1);
    }

    private static void valueText(StringBuilder sb, String id, double x, double y, double size, String extraStyle, String extraClass) {
        sb.append("<text id=\"").append(id).append("\" class=\"value").append(extraClass.isEmpty() ? "" : " " + extraClass)
                .append("\" style=\"font-size:").append(n(size)).append("px").append(extraStyle)
                .append("\" x=\"").append(n(x)).append("\" y=\"").append(n(y)).append("\">---</text>");
    }

    private void putTag(Map<String, Object> m, String key, String tagName) {
        String used = useTag(tagName);
        if (used != null) m.put(key, used);
    }

    /** Same operator actions as the desktop runtime's click handling. */
    private void control(ScadaSymbolInstance sym, String type, String id) {
        Map<String, Object> spec = controlSpec(sym, type);
        if (spec != null) binding("ctl", id).putAll(spec);
    }

    private static String transform(ScadaSymbolInstance sym, int g) {
        double x = sym.getGridX() * (double) g;
        double y = sym.getGridY() * (double) g;
        double effW = sym.getEffectiveGridW() * (double) g;
        double effH = sym.getEffectiveGridH() * (double) g;
        double w = sym.getGridW() * (double) g;
        double h = sym.getGridH() * (double) g;
        StringBuilder tf = new StringBuilder("translate(").append(n(x)).append(' ').append(n(y)).append(')');
        if (WIDGETS.contains(sym.getSymbolType())) return tf.toString();
        switch (sym.getRotationDeg()) {
            case 90 -> tf.append(" translate(").append(n(effW)).append(" 0) rotate(90)");
            case 180 -> tf.append(" translate(").append(n(effW)).append(' ').append(n(effH)).append(") rotate(180)");
            case 270 -> tf.append(" translate(0 ").append(n(effH)).append(") rotate(-90)");
            default -> { }
        }
        if (sym.isFlipH()) tf.append(" translate(").append(n(w)).append(" 0) scale(-1 1)");
        if (sym.isFlipV()) tf.append(" translate(0 ").append(n(h)).append(") scale(1 -1)");
        return tf.toString();
    }

    private static final Set<String> MODEL_PROPERTIES = Set.of("ButtonMode", "Color", "Min", "Max", "rangeMin", "rangeMax",
            "EngineeringUnits", "unit", "Open", "Running", "Closed", "Pressed", "DefaultValue");

    /** What an enhanced renderer needs to draw one symbol and operate it; tag names are those in {@code tags}. */
    private Map<String, Object> modelSymbol(ScadaSymbolInstance sym, int g) {
        String type = sym.getSymbolType();
        boolean widget = WIDGETS.contains(type);
        Map<String, String> roles = sym.getTagBindings();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", sym.getId());
        m.put("type", type);
        m.put("name", sym.getName());
        m.put("transform", transform(sym, g));
        m.put("x", sym.getGridX() * (double) g);
        m.put("y", sym.getGridY() * (double) g);
        m.put("w", (widget ? sym.getEffectiveGridW() : sym.getGridW()) * (double) g);
        m.put("h", (widget ? sym.getEffectiveGridH() : sym.getGridH()) * (double) g);
        m.put("outerW", sym.getEffectiveGridW() * (double) g);
        m.put("outerH", sym.getEffectiveGridH() * (double) g);
        m.put("label", sym.isShowLabel() && !sym.getName().isBlank());
        m.put("labelDx", sym.getLabelOffsetX());
        m.put("labelDy", sym.getLabelOffsetY());
        m.put("readout", sym.isShowValueReadout() && !widget);
        if (!sym.getTooltip().isBlank()) m.put("tooltip", sym.getTooltip());

        Map<String, Object> props = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : sym.getProperties().entrySet()) {
            if (MODEL_PROPERTIES.contains(e.getKey())) props.put(e.getKey(), e.getValue());
        }
        m.put("props", props);

        Map<String, Object> state = new LinkedHashMap<>();
        putTag(state, "fault", roles.get("FaultTag"));
        putTag(state, "warn", roles.get("WarningTag"));
        putTag(state, "run", roles.get("RunTag"));
        putTag(state, "open", roles.get("OpenTag"));
        putTag(state, "closed", roles.get("ClosedTag"));
        putTag(state, "speed", roles.get("SpeedTag"));
        putTag(state, "level", roles.get("LevelTag"));
        String value = null;
        for (String role : widget ? CONTROL_ROLES : READOUT_ROLES) {
            value = useTag(roles.get(role));
            if (value != null) break;
        }
        if (value != null) state.put("value", value);
        m.put("tags", state);
        // every bound role by its Maraview name (RunTag -> Run), for renderers that follow the desktop's rules
        Map<String, Object> raw = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : roles.entrySet()) {
            String used = useTag(e.getValue());
            if (used != null && e.getKey().endsWith("Tag")) raw.put(e.getKey().substring(0, e.getKey().length() - 3), used);
        }
        m.put("roles", raw);

        Map<String, Object> ctl = controlSpec(sym, type);
        if (ctl != null) m.put("control", ctl);
        return m;
    }

    private Map<String, Object> controlSpec(ScadaSymbolInstance sym, String type) {
        boolean motor = type.endsWith("Pump") || type.contains("Boiler") || type.equals("Chiller")
                || type.contains("HeatPump") || type.contains("Fan") || type.equals("AirBlower");
        String action = switch (type) {
            case "PushButton", "EStopMushroom" ->
                    "Momentary".equalsIgnoreCase(sym.getProperties().getOrDefault("ButtonMode", "Toggle")) ? "momentary" : "toggle";
            case "SelectorSwitch" -> "selector";
            case "NumericSetpoint" -> "set";
            case "ToggleSwitch" -> "toggle";
            case "Slider" -> "slider";
            default -> (motor || TOGGLE_VALVES.contains(type)) ? "toggle" : null;
        };
        if (action == null) return null;
        for (String role : WRITE_ROLES) {
            String tagName = sym.getTagBindings().get(role);
            if (tagName == null || tagName.isBlank()) continue;
            String used = useTag(tagName);
            if (used == null) return null;
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("t", used);
            b.put("a", action);
            b.put("name", sym.getName());
            double min = number(sym.getProperty("Min", sym.getProperty("rangeMin", "0")), 0);
            double max = number(sym.getProperty("Max", sym.getProperty("rangeMax", "100")), 100);
            if (max <= min) max = min + 100;
            if (action.equals("slider")) {
                b.put("min", min);
                b.put("max", max);
                double step = WidgetStyle.number(sym, WidgetStyle.STEP, 0);
                if (step > 0) b.put("step", step);
                b.put("geo", java.util.Arrays.stream(WidgetStyle.sliderGeometry(
                        sym.getEffectiveGridW() * (double) grid, sym.getEffectiveGridH() * (double) grid,
                        !WidgetStyle.vertical(sym), grid / 10.0)).limit(4).boxed().toList());
            } else if (action.equals("set") && WidgetStyle.flag(sym, WidgetStyle.CLAMP, false)) {
                b.put("min", min);
                b.put("max", max);
            }
            return b;
        }
        return null;
    }

    private static String glyphText(ScadaSymbolInstance sym) {
        String t = sym.getSymbolType();
        return switch (t) {
            case "TempSensor", "OutdoorTempSensor", "RoomThermostat" -> "TT";
            case "PressureSensor" -> "PT";
            case "DiffPressureSensor" -> "PDT";
            case "HumiditySensor" -> "MT";
            case "Co2Sensor" -> "AT";
            case "LevelSwitch" -> "LS";
            case "ElectricMotor" -> "M";
            default -> {
                if (t.contains("FlowMeter") || t.equals("Rotameter")) yield "FT";
                if (isPump(t) || isValve(t) || isVessel(t) || t.endsWith("Fitting")) yield null;
                yield t.replaceAll("(?<=[a-z])(?=[A-Z])", " ");
            }
        };
    }

    private static boolean isPump(String t) {
        return t.endsWith("Pump") && !t.contains("HeatPump") || t.contains("Fan") && !t.equals("FanCoilUnit")
                || t.equals("AirBlower") || t.endsWith("Compressor");
    }

    private static boolean isValve(String t) {
        return t.endsWith("Valve") || t.equals("Damper");
    }

    private static boolean isVessel(String t) {
        return t.endsWith("Tank") || t.endsWith("Silo") || t.endsWith("Basin") || t.endsWith("Vessel")
                || t.endsWith("Hopper") || t.endsWith("Clarifier") || t.equals("Reactor")
                || t.endsWith("Receiver") || t.endsWith("Digester") || t.endsWith("Thickener");
    }

    private static boolean isSensor(String t) {
        return t.endsWith("Sensor") || t.contains("Meter") && !t.equals("MeteringPump")
                || t.equals("RoomThermostat") || t.equals("LevelSwitch") || t.equals("ElectricMotor");
    }

    /** Draws the equipment outline in local coordinates; returns the id of the level bar, if any. */
    private String glyph(StringBuilder sb, String type, double w, double h) {
        double cx = w / 2;
        double cy = h / 2;
        double r = Math.min(w, h) / 2;
        if (isPump(type)) {
            circle(sb, cx, cy, r);
            poly(sb, cx - r * .5, cy - r * .7, cx + r * .8, cy, cx - r * .5, cy + r * .7);
        } else if (isValve(type)) {
            double top = h * .35;
            poly(sb, 0, top, w, h, w, top, 0, h);
            if (!type.equals("HandValve") && !type.equals("CheckValve")) {
                sb.append("<path class=\"eq\" d=\"M").append(n(cx)).append(' ').append(n((top + h) / 2)).append('V').append(n(h * .18)).append("\"/>");
                rect(sb, " class=\"eq\"", w * .3, 0, w * .4, h * .18, 2);
            }
        } else if (isVessel(type)) {
            String level = newId();
            rect(sb, " class=\"eq\"", 0, 0, w, h, Math.min(10, r / 2));
            sb.append("<rect id=\"").append(level).append("\" class=\"level\" x=\"2\" y=\"").append(n(h - 2))
                    .append("\" width=\"").append(n(Math.max(0, w - 4))).append("\" height=\"0\"/>");
            return level;
        } else if (isSensor(type)) {
            circle(sb, cx, cy, r);
        } else if (type.endsWith("Fitting")) {
            circle(sb, cx, cy, r / 3);
        } else {
            rect(sb, " class=\"eq\"", 0, 0, w, h, type.endsWith("Button") ? 6 : 2);
        }
        return null;
    }

    // ---- SVG helpers --------------------------------------------------------------------------

    private static void rect(StringBuilder sb, String attrs, double x, double y, double w, double h, double radius) {
        sb.append("<rect").append(attrs).append(" x=\"").append(n(x)).append("\" y=\"").append(n(y))
                .append("\" width=\"").append(n(w)).append("\" height=\"").append(n(h))
                .append("\" rx=\"").append(n(radius)).append("\"/>");
    }

    private static void circle(StringBuilder sb, double cx, double cy, double r) {
        circle(sb, "eq", cx, cy, r);
    }

    private static void ellipse(StringBuilder sb, String attrs, double cx, double cy, double rx, double ry) {
        sb.append("<ellipse").append(attrs).append(" cx=\"").append(n(cx)).append("\" cy=\"").append(n(cy))
                .append("\" rx=\"").append(n(rx)).append("\" ry=\"").append(n(ry)).append("\"/>");
    }

    private static String hex(Color c) {
        return String.format(Locale.ROOT, "#%02x%02x%02x", c.getRed(), c.getGreen(), c.getBlue());
    }

    private static String n2(double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }

    private static void circle(StringBuilder sb, String css, double cx, double cy, double r) {
        sb.append("<circle class=\"").append(css).append("\" cx=\"").append(n(cx)).append("\" cy=\"").append(n(cy))
                .append("\" r=\"").append(n(r)).append("\"/>");
    }

    private static void poly(StringBuilder sb, double... xy) {
        sb.append("<polygon class=\"eq\" points=\"");
        for (int i = 0; i < xy.length; i += 2) sb.append(n(xy[i])).append(',').append(n(xy[i + 1])).append(' ');
        sb.append("\"/>");
    }

    private static void text(StringBuilder sb, String css, double x, double y, String value, String id) {
        sb.append("<text class=\"").append(css).append('"');
        if (id != null) sb.append(" id=\"").append(id).append('"');
        sb.append(" x=\"").append(n(x)).append("\" y=\"").append(n(y)).append("\">").append(esc(value)).append("</text>");
    }

    private static String n(double v) {
        return v == Math.rint(v) ? Long.toString((long) v) : String.format(Locale.ROOT, "%.1f", v);
    }

    private static double number(String text, double fallback) {
        try {
            double v = Double.parseDouble(text.trim());
            return Double.isFinite(v) ? v : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
