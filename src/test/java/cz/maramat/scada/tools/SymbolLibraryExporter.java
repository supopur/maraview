package cz.maramat.scada.tools;

import cz.maramat.scada.io.JsonCodec;
import cz.maramat.scada.model.DataType;
import cz.maramat.scada.model.ScadaProject;
import cz.maramat.scada.model.ScadaSymbolInstance;
import cz.maramat.scada.model.SymbolCatalog;
import cz.maramat.scada.render.ScadaShader;
import cz.maramat.scada.render.SymbolLayerCache;
import cz.maramat.scada.render.symbols.EquipmentSymbolRenderer;
import cz.maramat.scada.tags.RuntimeTagProvider;
import cz.maramat.scada.tags.ScadaTag;
import cz.maramat.scada.tags.TagSourceType;
import org.apache.batik.dom.GenericDOMImplementation;
import org.apache.batik.svggen.DefaultExtensionHandler;
import org.apache.batik.svggen.SVGGeneratorContext;
import org.apache.batik.svggen.SVGPaintDescriptor;
import org.apache.batik.svggen.SVGGraphics2D;
import org.w3c.dom.Document;

import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.LinearGradientPaint;
import java.awt.RadialGradientPaint;
import java.awt.MultipleGradientPaint;
import java.awt.Paint;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.awt.image.ImageObserver;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns the desktop's Java2D symbol renderers into an SVG library for the web HMI.
 *
 * <p>Each symbol type is drawn by the real renderer through Batik's SVG device. Which tag values change a
 * symbol's look (running, open, level, ...) is discovered by drawing it with different values and comparing,
 * so new or changed renderers are picked up without maintaining a list. The result per type is a set of
 * state variants (binary states exactly, continuous values quantised) plus animation frames where the
 * drawing moves with time.
 *
 * <p>Run: {@code java ... SymbolLibraryExporter <outDir> [Type ...]}.
 */
public final class SymbolLibraryExporter {

    static final int GPX = 10;
    static final int LEVEL_STEPS = 21;      // 0..100 in 5 % steps
    static final int MAX_VARIANTS = 130;
    static final int FRAMES = 16;
    /** Java's behaviour when a role is not bound, so unbound symbols look the same as on the desktop. */
    static final Map<String, Double> DEFAULTS = Map.of("Value", 21.5, "Setpoint", 0.0, "Run", 0.0, "Level", 65.0,
            "Open", 1.0, "Position", 50.0, "Speed", 0.0);
    /** Tested in the order the desktop prefers them, so aliases collapse onto the first one. */
    static final List<String> ROLES = List.of("Value", "Setpoint", "Run", "Level", "Open", "Position", "Speed");

    // ---- rendering -------------------------------------------------------------------------------------

    /** A cache that never rasterises: it hands back a marker image and the recorder replays the painter as vectors. */
    private static final class VectorCache extends SymbolLayerCache {
        @Override
        public synchronized BufferedImage getOrCreateBackground(CacheKey key, LayerPainter painter) {
            return new VectorImage(key.widthPx(), key.heightPx(), painter);
        }

        @Override
        public synchronized BufferedImage getOrCreateForeground(CacheKey key, LayerPainter painter) {
            return new VectorImage(key.widthPx(), key.heightPx(), painter);
        }
    }

    private static final class VectorImage extends BufferedImage {
        final int w;
        final int h;
        final SymbolLayerCache.LayerPainter painter;

        VectorImage(int w, int h, SymbolLayerCache.LayerPainter painter) {
            super(1, 1, BufferedImage.TYPE_INT_ARGB);
            this.w = w;
            this.h = h;
            this.painter = painter;
        }
    }

    /** Batik only knows two-colour gradients; the renderers use multi-stop linear and radial ones. */
    private static final class GradientHandler extends DefaultExtensionHandler {
        @Override
        public SVGPaintDescriptor handlePaint(Paint paint, SVGGeneratorContext gc) {
            if (!(paint instanceof MultipleGradientPaint mg)) return super.handlePaint(paint, gc);
            Document d = gc.getDOMFactory();
            String ns = "http://www.w3.org/2000/svg";
            org.w3c.dom.Element e;
            if (mg instanceof LinearGradientPaint lg) {
                e = d.createElementNS(ns, "linearGradient");
                e.setAttributeNS(null, "x1", String.valueOf(lg.getStartPoint().getX()));
                e.setAttributeNS(null, "y1", String.valueOf(lg.getStartPoint().getY()));
                e.setAttributeNS(null, "x2", String.valueOf(lg.getEndPoint().getX()));
                e.setAttributeNS(null, "y2", String.valueOf(lg.getEndPoint().getY()));
            } else if (mg instanceof RadialGradientPaint rg) {
                e = d.createElementNS(ns, "radialGradient");
                e.setAttributeNS(null, "cx", String.valueOf(rg.getCenterPoint().getX()));
                e.setAttributeNS(null, "cy", String.valueOf(rg.getCenterPoint().getY()));
                e.setAttributeNS(null, "r", String.valueOf(rg.getRadius()));
                e.setAttributeNS(null, "fx", String.valueOf(rg.getFocusPoint().getX()));
                e.setAttributeNS(null, "fy", String.valueOf(rg.getFocusPoint().getY()));
            } else {
                return super.handlePaint(paint, gc);
            }
            e.setAttributeNS(null, "gradientUnits", "userSpaceOnUse");
            java.awt.geom.AffineTransform t = mg.getTransform();
            if (!t.isIdentity()) {
                double[] m = new double[6];
                t.getMatrix(m);
                e.setAttributeNS(null, "gradientTransform",
                        "matrix(" + m[0] + " " + m[1] + " " + m[2] + " " + m[3] + " " + m[4] + " " + m[5] + ")");
            }
            if (mg.getCycleMethod() == MultipleGradientPaint.CycleMethod.REFLECT) e.setAttributeNS(null, "spreadMethod", "reflect");
            if (mg.getCycleMethod() == MultipleGradientPaint.CycleMethod.REPEAT) e.setAttributeNS(null, "spreadMethod", "repeat");
            float[] f = mg.getFractions();
            Color[] c = mg.getColors();
            for (int i = 0; i < f.length; i++) {
                org.w3c.dom.Element stop = d.createElementNS(ns, "stop");
                stop.setAttributeNS(null, "offset", String.valueOf(f[i]));
                stop.setAttributeNS(null, "stop-color", "rgb(" + c[i].getRed() + "," + c[i].getGreen() + "," + c[i].getBlue() + ")");
                if (c[i].getAlpha() < 255) stop.setAttributeNS(null, "stop-opacity", String.valueOf(c[i].getAlpha() / 255.0));
                e.appendChild(stop);
            }
            String id = gc.getIDGenerator().generateID("grad");
            e.setAttributeNS(null, "id", id);
            return new SVGPaintDescriptor("url(#" + id + ")", "1", e);
        }
    }

    private static final class Recorder extends SVGGraphics2D {
        Recorder(SVGGeneratorContext ctx) {
            super(ctx, false);
        }

        Recorder(Recorder parent) {
            super(parent);
        }

        @Override
        public Graphics create() {
            return new Recorder(this);
        }

        @Override
        public boolean drawImage(Image img, int x, int y, ImageObserver observer) {
            if (img instanceof VectorImage v) {
                Graphics2D child = (Graphics2D) create();
                try {
                    child.translate(x, y);
                    v.painter.paint(child, v.w, v.h);
                } finally {
                    child.dispose();
                }
                return true;
            }
            return super.drawImage(img, x, y, observer);
        }
    }

    private static final class MapTags implements RuntimeTagProvider {
        final Map<String, Double> values = new HashMap<>();

        @Override
        public double readTag(ScadaProject project, String tagName) {
            return values.getOrDefault(tagName, 0.0);
        }

        @Override
        public void writeTag(ScadaProject project, String tagName, double value) {
            values.put(tagName, value);
        }

        @Override
        public void syncAll(ScadaProject project) {
        }

        @Override
        public boolean isConnected() {
            return true;
        }

        @Override
        public String getConnectionStatusText() {
            return "";
        }
    }

    /** The symbol's drawing as SVG markup (no root element), with the given roles bound to the given values. */
    static String render(String type, Map<String, Double> roles, long timeMs) throws IOException {
        ScadaSymbolInstance sym = SymbolCatalog.createInstance(type, 0, 0, 1);
        sym.setShowLabel(false);
        sym.setProperty("Min", "0");
        sym.setProperty("Max", "100");
        sym.setProperty("rangeMin", "0");
        sym.setProperty("rangeMax", "100");
        ScadaProject project = new ScadaProject();
        MapTags tags = new MapTags();
        for (Map.Entry<String, Double> e : roles.entrySet()) {
            String tag = "T_" + e.getKey();
            project.putTag(new ScadaTag(tag, DataType.FLOAT, TagSourceType.INTERNAL));
            sym.getTagBindings().put(e.getKey() + "Tag", tag);
            tags.values.put(tag, e.getValue());
        }
        int w = sym.getGridW() * GPX;
        int h = sym.getGridH() * GPX;
        Document doc = GenericDOMImplementation.getDOMImplementation()
                .createDocument("http://www.w3.org/2000/svg", "svg", null);
        SVGGeneratorContext gctx = SVGGeneratorContext.createDefault(doc);
        gctx.setExtensionHandler(new GradientHandler());
        Recorder g = new Recorder(gctx);
        g.setSVGCanvasSize(new Dimension(w, h));
        new EquipmentSymbolRenderer().paintSymbol(g, sym, GPX, project, tags, new VectorCache(), timeMs, false);
        org.w3c.dom.Element root = g.getRoot();
        String rootStyle = root.getAttribute("style");
        StringWriter sw = new StringWriter();
        try {
            javax.xml.transform.Transformer t = javax.xml.transform.TransformerFactory.newInstance().newTransformer();
            t.setOutputProperty(javax.xml.transform.OutputKeys.OMIT_XML_DECLARATION, "yes");
            t.transform(new javax.xml.transform.dom.DOMSource(root), new javax.xml.transform.stream.StreamResult(sw));
        } catch (javax.xml.transform.TransformerException e) {
            throw new IOException(e);
        }
        String svg = sw.toString();
        int open = svg.indexOf('>', svg.indexOf("<svg"));
        int close = svg.lastIndexOf("</svg>");
        // Batik leaves the default presentation attributes on the root; they must travel with the content
        return "<g style=\"" + rootStyle.replace("\"", "'") + "\">" + svg.substring(open + 1, close) + "</g>";
    }

    // ---- analysis --------------------------------------------------------------------------------------

    /** {@code discrete}: the tag takes the values 0..steps-1 (2 = on/off); otherwise 0..100 % in {@code steps} steps. */
    private record Dim(String name, List<String> roles, boolean discrete, int steps) {
        int count() {
            return steps;
        }

        double value(int index) {
            return discrete ? index : index * 100.0 / (steps - 1);
        }

        /** Smaller means more valuable to keep precise. */
        int rank() {
            return switch (roles.get(0)) {
                case "Value" -> 0;
                case "Level" -> 1;
                case "Position" -> 2;
                default -> 3;
            };
        }
    }

    private static Map<String, Double> one(String role, double v) {
        return Map.of(role, v);
    }

    static boolean differs(String a, String b) {
        return !a.equals(b);
    }

    /** Roles whose value changes the drawing, as discrete or continuous dimensions, aliases merged. */
    private static List<Dim> analyse(String type) throws IOException {
        List<Dim> dims = new ArrayList<>();
        Map<String, Integer> kind = new LinkedHashMap<>();    // role -> discrete state count, or 0 for continuous
        for (String role : ROLES) {
            String hi = render(type, one(role, 100), 0);
            boolean mid = differs(render(type, one(role, 25), 0), hi) || differs(render(type, one(role, 50), 0), hi)
                    || differs(render(type, one(role, 75), 0), hi);
            String[] low = new String[6];
            for (int k = 0; k < low.length; k++) low[k] = render(type, one(role, k), 0);
            boolean dependent = mid || differs(low[0], hi) || differs(low[1], hi);
            if (!dependent) continue;
            if (mid) {
                kind.put(role, 0);
            } else {
                int n = 2;                                     // first small value that looks like "high", plus one
                while (n <= 5 && differs(low[n - 1], hi)) n++;
                kind.put(role, Math.min(n, 5));
            }
        }
        for (Map.Entry<String, Integer> e : kind.entrySet()) {
            String role = e.getKey();
            boolean discrete = e.getValue() > 0;
            Dim merged = null;
            for (int i = 0; i < dims.size() && merged == null; i++) {
                Dim d = dims.get(i);
                if (d.discrete() != discrete || (discrete && d.steps() != e.getValue())) continue;
                String first = d.roles().get(0);
                boolean same = true;
                for (double v : discrete ? new double[]{0, 1, 2} : new double[]{0, 25, 50, 100}) {
                    if (differs(render(type, one(first, v), 0), render(type, one(role, v), 0))) {
                        same = false;
                        break;
                    }
                }
                if (same) {
                    List<String> roles = new ArrayList<>(d.roles());
                    roles.add(role);
                    dims.set(i, new Dim(d.name(), roles, d.discrete(), d.steps()));
                    merged = dims.get(i);
                }
            }
            if (merged == null) {
                dims.add(new Dim(role.toLowerCase(), new ArrayList<>(List.of(role)), discrete, discrete ? e.getValue() : LEVEL_STEPS));
            }
        }
        return dims;
    }

    // ---- export ----------------------------------------------------------------------------------------

    private static final Pattern TEXT = Pattern.compile("<text\\b([^>]*)>(.*?)</text>", Pattern.DOTALL);

    /** Texts that differ between variants are values (e.g. a sensor reading): blank them so the page can fill them in. */
    private static void blankDynamicText(Map<String, String> variants, String dyn) {
        List<List<String>> texts = new ArrayList<>();
        for (String svg : variants.values()) {
            List<String> t = new ArrayList<>();
            Matcher m = TEXT.matcher(svg);
            while (m.find()) t.add(m.group(2));
            texts.add(t);
        }
        if (texts.isEmpty() || texts.get(0).isEmpty()) return;
        int n = texts.get(0).size();
        if (texts.stream().anyMatch(t -> t.size() != n)) return;
        boolean[] dynamic = new boolean[n];
        for (int i = 0; i < n; i++) {
            for (List<String> t : texts) if (!t.get(i).equals(texts.get(0).get(i))) dynamic[i] = true;
        }
        for (Map.Entry<String, String> e : variants.entrySet()) {
            Matcher m = TEXT.matcher(e.getValue());
            StringBuilder out = new StringBuilder();
            int[] index = {0};
            while (m.find()) {
                int i = index[0]++;
                String repl = dynamic[i]
                        ? "<text data-dyn=\"" + dyn + "\" data-n=\"" + m.group(2).length() + "\"" + m.group(1) + "></text>"
                        : m.group(0);
                m.appendReplacement(out, Matcher.quoteReplacement(repl));
            }
            m.appendTail(out);
            e.setValue(out.toString());
        }
    }

    private static long productOf(List<Dim> dims) {
        long total = 1;
        for (Dim d : dims) total *= d.count();
        return total;
    }

    static Map<String, Object> export(String type) throws IOException {
        SymbolCatalog.SymbolDef def = SymbolCatalog.getDefinition(type);
        List<Dim> dims = analyse(type);
        // Keep the variant count bounded: make the least important continuous dimension coarser, then drop it.
        long total = productOf(dims);
        while (total > MAX_VARIANTS) {
            int worst = -1;
            for (int i = 0; i < dims.size(); i++) {
                if (!dims.get(i).discrete() && (worst < 0 || dims.get(i).rank() >= dims.get(worst).rank())) worst = i;
            }
            if (worst < 0) break;
            Dim d = dims.get(worst);
            int next = d.steps() > 11 ? 11 : d.steps() > 6 ? 6 : d.steps() > 3 ? 3 : 0;
            if (next == 0) dims.remove(worst);
            else dims.set(worst, new Dim(d.name(), d.roles(), false, next));
            total = productOf(dims);
        }
        boolean allDiscrete = dims.stream().allMatch(Dim::discrete);

        Map<String, String> variants = new LinkedHashMap<>();
        int[] idx = new int[dims.size()];
        long period = 0;
        for (long n = 0; n < total; n++) {
            Map<String, Double> roles = new LinkedHashMap<>();
            StringBuilder key = new StringBuilder();
            for (int i = 0; i < dims.size(); i++) {
                Dim d = dims.get(i);
                roles.put(d.roles().get(0), d.value(idx[i]));
                key.append(i == 0 ? "" : ",").append(idx[i]);
            }
            String still = render(type, roles, 0);
            variants.put(key.toString(), still);
            if (allDiscrete && !render(type, roles, 130).equals(still)) {
                if (period == 0) period = findPeriod(type, roles, still);
                for (int f = 1; f < FRAMES; f++) {
                    variants.put(key + "@" + f, render(type, roles, period * f / FRAMES));
                }
            }
            for (int i = dims.size() - 1; i >= 0; i--) {
                if (++idx[i] < dims.get(i).count()) break;
                idx[i] = 0;
            }
        }
        // what an unbound symbol looks like on the desktop
        variants.put("unbound", render(type, Map.of(), 0));
        blankDynamicText(variants, dims.stream().filter(d -> !d.discrete()).map(Dim::name).findFirst().orElse("value"));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", type);
        out.put("w", def == null ? 60 : def.defaultW() * GPX);
        out.put("h", def == null ? 60 : def.defaultH() * GPX);
        List<Object> dimJson = new ArrayList<>();
        for (Dim d : dims) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", d.name());
            m.put("roles", d.roles());
            m.put("discrete", d.discrete());
            m.put("steps", d.count());
            m.put("rank", d.rank());
            m.put("default", DEFAULTS.get(d.roles().get(0)));
            dimJson.add(m);
        }
        out.put("dims", dimJson);
        if (period > 0) {
            out.put("period", period);
            out.put("frames", FRAMES);
        }
        out.put("variants", variants);
        return out;
    }

    /** Smallest time after which the drawing repeats, or a default when it never does within a few seconds. */
    private static long findPeriod(String type, Map<String, Double> roles, String at0) throws IOException {
        for (long t = 40; t <= 3000; t += 20) {
            if (render(type, roles, t).equals(at0)) return t;
        }
        return 2000;
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("java.awt.headless", "true");
        ScadaShader.setVectorNozzles(true);
        EquipmentSymbolRenderer.setGlobalShowLabels(false);
        Path out = Path.of(args.length > 0 ? args[0] : "symbols");
        Files.createDirectories(out);
        List<String> types = new ArrayList<>();
        if (args.length > 1) {
            for (int i = 1; i < args.length; i++) types.add(args[i]);
        } else {
            SymbolCatalog.getCategorizedTypes().values().forEach(types::addAll);
        }
        Map<String, Object> index = new LinkedHashMap<>();
        long totalBytes = 0;
        for (String type : types) {
            long t0 = System.nanoTime();
            Map<String, Object> lib = export(type);
            String json = JsonCodec.stringify(lib);
            Files.writeString(out.resolve(type + ".json"), json, StandardCharsets.UTF_8);
            totalBytes += json.length();
            @SuppressWarnings("unchecked") Map<String, String> v = (Map<String, String>) lib.get("variants");
            index.put(type, Map.of("variants", v.size(), "bytes", json.length()));
            System.out.printf("%-28s %4d variants %8d B  %4d ms%n", type, v.size(), json.length(), (System.nanoTime() - t0) / 1_000_000);
        }
        Files.writeString(out.resolve("index.json"), JsonCodec.stringify(index), StandardCharsets.UTF_8);
        System.out.println("total " + totalBytes + " B for " + types.size() + " types");
    }
}
