package cz.maramat.scada.web;

import cz.maramat.scada.model.DataType;
import cz.maramat.scada.model.ScadaGraphicElement;
import cz.maramat.scada.model.ScadaProject;
import cz.maramat.scada.model.ScadaScreen;
import cz.maramat.scada.model.ScadaSymbolInstance;
import cz.maramat.scada.tags.ScadaTag;
import cz.maramat.scada.tags.TagSourceType;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.*;

class WebHmiExporterTest {

    private static HmiSlotMap slots() throws Exception {
        Properties p = new Properties();
        p.setProperty("crc32", "deadbeef");
        p.setProperty("slot.Pump.Y", "BOOL:3");
        p.setProperty("slot.Main.level", "FLOAT:2");
        p.setProperty("slot.REG:VR1", "INT:7");
        p.setProperty("slot.A.x", "INT:1");
        p.setProperty("slot.B.x", "INT:2");
        return HmiSlotMap.fromProperties(p);
    }

    @Test
    void resolvesReferences() throws Exception {
        HmiSlotMap m = slots();
        assertEquals(3, m.resolve("pump.y"));
        assertEquals((3 << 14) | 2, m.resolve("level"));
        assertEquals((1 << 14) | 7, m.resolve("vr1"));
        assertEquals((3 << 14) | 12, m.resolve("FLOAT:12"));
        assertEquals(-1, m.resolve("x"), "ambiguous suffix must not guess");
        assertEquals(-1, m.resolve("missing"));
        assertEquals(0xDEADBEEFL, m.programCrc32());
    }

    @Test
    void exportsEscapedGzippedPage() throws Exception {
        ScadaProject project = new ScadaProject();
        project.setProjectName("</script><b>");
        ScadaScreen screen = new ScadaScreen();
        project.getScreens().clear();
        project.getScreens().add(screen);
        ScadaTag run = new ScadaTag("Pump.Y", DataType.BOOL, TagSourceType.MFL_LINK);
        ScadaTag lost = new ScadaTag("Nowhere", DataType.BOOL, TagSourceType.MFL_LINK);
        project.putTag(run);
        project.putTag(lost);
        ScadaSymbolInstance pump = new ScadaSymbolInstance("CentrifugalPump", "P<1>", 4, 4, 6, 6);
        pump.getTagBindings().put("RunTag", "Pump.Y");
        pump.getTagBindings().put("FaultTag", "Nowhere");
        screen.getSymbols().add(pump);

        WebHmiExporter.Result r = WebHmiExporter.export(project, slots());
        String unzipped = new String(new GZIPInputStream(new ByteArrayInputStream(r.gzip())).readAllBytes(), StandardCharsets.UTF_8);

        assertEquals(r.html(), unzipped);
        assertTrue(r.html().contains("P&lt;1&gt;"));
        assertFalse(r.html().contains("</script><b>"));
        assertTrue(r.html().contains("\"a\": \"toggle\"") || r.html().contains("\"a\":\"toggle\""));
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("Nowhere")));
    }

    @Test
    void exportsOperatorWidgetsAndShapeColours() throws Exception {
        ScadaProject project = new ScadaProject();
        ScadaScreen screen = new ScadaScreen();
        project.getScreens().clear();
        project.getScreens().add(screen);
        project.putTag(new ScadaTag("Pump.Y", DataType.BOOL, TagSourceType.MFL_LINK));
        ScadaSymbolInstance lamp = new ScadaSymbolInstance("PilotLamp", "Lamp", 2, 2, 4, 4);
        lamp.getTagBindings().put("RunTag", "Pump.Y");
        screen.getSymbols().add(lamp);
        screen.getSymbols().add(new ScadaSymbolInstance("NumericReadout", "Empty", 8, 2, 8, 4));
        ScadaGraphicElement box = new ScadaGraphicElement(ScadaGraphicElement.Kind.RECTANGLE, 2, 10, 6, 4);
        box.setFilled(true);
        box.setFillColor(new java.awt.Color(0x123456));
        screen.getGraphics().add(box);

        WebHmiExporter.Result r = WebHmiExporter.export(project, slots());

        assertTrue(r.html().contains("class=\"box lit\""));
        assertTrue(r.html().contains("fill:#123456"));
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("'Empty' has no tag")));
    }

    @Test
    void enhancedExportCarriesModelAndKeyOnlyWhenRequested() throws Exception {
        ScadaProject project = new ScadaProject();
        ScadaScreen screen = new ScadaScreen();
        project.getScreens().clear();
        project.getScreens().add(screen);
        project.putTag(new ScadaTag("Pump.Y", DataType.BOOL, TagSourceType.MFL_LINK));
        ScadaSymbolInstance pump = new ScadaSymbolInstance("CentrifugalPump", "P1", 4, 4, 6, 6);
        pump.getTagBindings().put("RunTag", "Pump.Y");
        screen.getSymbols().add(pump);

        String plain = WebHmiExporter.export(project, slots()).html();
        String rich = WebHmiExporter.export(project, slots(), WebHmiExporter.Enhanced.standard()).html();

        assertFalse(plain.contains("\"enhanced\""));
        assertFalse(plain.contains(WebHmiExporter.Enhanced.DEFAULT_URL));
        assertFalse(plain.contains("const HMI_VERIFY"));
        assertTrue(rich.contains("\"enhanced\""));
        assertTrue(rich.contains(WebHmiExporter.Enhanced.DEFAULT_URL));
        assertTrue(rich.contains("\"type\": \"CentrifugalPump\"") || rich.contains("\"type\":\"CentrifugalPump\""));
        assertTrue(rich.contains("const HMI_VERIFY"));
    }

    private static ScadaProject widgetProject(ScadaSymbolInstance... widgets) {
        ScadaProject project = new ScadaProject();
        ScadaScreen screen = new ScadaScreen();
        project.getScreens().clear();
        project.getScreens().add(screen);
        project.putTag(new ScadaTag("Pump.Y", DataType.BOOL, TagSourceType.MFL_LINK));
        ScadaTag level = new ScadaTag("Main.level", DataType.FLOAT, TagSourceType.MFL_LINK);
        level.setEngineeringUnits("m");
        project.putTag(level);
        for (ScadaSymbolInstance w : widgets) screen.getSymbols().add(w);
        return project;
    }

    @Test
    void textLabelCompilesTemplateAndTags() throws Exception {
        ScadaSymbolInstance label = new ScadaSymbolInstance("TextLabel", "Info", 2, 2, 16, 3);
        label.setProperty("Template", "Level %s of {{ Pump.Y }} / {{Main.level | 1, unit}}");
        label.getTagBindings().put("ValueTag", "Main.level");
        label.setProperty("TextColor", "#FF8800");

        WebHmiExporter.Result r = WebHmiExporter.export(widgetProject(label), slots());

        assertTrue(r.html().contains("--tx:#ff8800"));
        assertTrue(r.html().contains("\"TextLabel\""));
        assertTrue(r.html().contains("Level "));
        assertTrue(r.html().contains("\"Pump.Y\""));
        assertTrue(r.html().contains("class=\"widget wg nodata\""), "new widgets are drawn by the page itself");
        assertTrue(r.warnings().isEmpty(), r.warnings().toString());
    }

    @Test
    void textLabelWithoutOwnTagDoesNotWarn() throws Exception {
        ScadaSymbolInstance label = new ScadaSymbolInstance("TextLabel", "Info", 2, 2, 16, 3);
        label.setProperty("Template", "Pump is {{ Pump.Y }}");
        WebHmiExporter.Result r = WebHmiExporter.export(widgetProject(label), slots());
        assertTrue(r.warnings().isEmpty(), r.warnings().toString());
    }

    @Test
    void restyledClassicWidgetStaysOutOfEnhancedModel() throws Exception {
        ScadaSymbolInstance plain = new ScadaSymbolInstance("NumericReadout", "Plain", 2, 2, 8, 4);
        plain.getTagBindings().put("ValueTag", "Main.level");
        ScadaSymbolInstance styled = new ScadaSymbolInstance("NumericReadout", "Styled", 12, 2, 8, 4);
        styled.getTagBindings().put("ValueTag", "Main.level");
        styled.setProperty("BackColor", "#001122");
        styled.setProperty("Decimals", "2");

        String html = WebHmiExporter.export(widgetProject(plain, styled), slots(), WebHmiExporter.Enhanced.standard()).html();

        assertTrue(html.contains("--bg:#001122"));
        assertTrue(html.contains("\"dec\": 2") || html.contains("\"dec\":2"));
        assertTrue(html.contains("\"name\": \"Plain\"") || html.contains("\"name\":\"Plain\""));
        assertFalse(html.contains("\"name\": \"Styled\"") || html.contains("\"name\":\"Styled\""));
        assertTrue(html.contains("widget wg"));
        assertTrue(html.contains("sym widget"));
    }

    @Test
    void sliderAndToggleAreOperable() throws Exception {
        ScadaSymbolInstance slider = new ScadaSymbolInstance("Slider", "SP", 2, 2, 14, 4);
        slider.getTagBindings().put("ValueTag", "Main.level");
        slider.setProperty("Min", "10");
        slider.setProperty("Max", "50");
        slider.setProperty("Step", "5");
        ScadaSymbolInstance toggle = new ScadaSymbolInstance("ToggleSwitch", "Run", 2, 8, 6, 3);
        toggle.getTagBindings().put("ValueTag", "Pump.Y");
        ScadaSymbolInstance setpoint = new ScadaSymbolInstance("NumericSetpoint", "Limit", 2, 14, 6, 3);
        setpoint.getTagBindings().put("ValueTag", "Main.level");
        setpoint.setProperty("Clamp", "true");

        String html = WebHmiExporter.export(widgetProject(slider, toggle, setpoint), slots()).html();

        assertTrue(html.contains("\"a\": \"slider\"") || html.contains("\"a\":\"slider\""));
        assertTrue(html.contains("\"step\": 5") || html.contains("\"step\":5"));
        assertTrue(html.contains("\"a\": \"toggle\"") || html.contains("\"a\":\"toggle\""));
        assertTrue(html.contains("\"a\": \"set\"") || html.contains("\"a\":\"set\""));
    }

    @Test
    void stateIndicatorExportsStates() throws Exception {
        ScadaSymbolInstance state = new ScadaSymbolInstance("StateIndicator", "Mode", 2, 2, 10, 3);
        state.getTagBindings().put("ValueTag", "Pump.Y");
        state.setProperty("States", "0=Idle:#336699;1=Busy:#ff0000");
        String html = WebHmiExporter.export(widgetProject(state), slots()).html();
        assertTrue(html.contains("Idle"));
        assertTrue(html.contains("#ff0000"));
    }

    @Test
    void textLabelWithSeveralPositionalValues() throws Exception {
        ScadaSymbolInstance label = new ScadaSymbolInstance("TextLabel", "Info", 2, 2, 20, 3);
        label.setProperty("Template", "Pump %d level %f1 and %f0");
        label.getTagBindings().put("ValueTag", "Pump.Y");
        label.getTagBindings().put("Value2Tag", "Main.level");
        WebHmiExporter.Result r = WebHmiExporter.export(widgetProject(label), slots());
        assertTrue(r.html().contains("\"Main.level\""));
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("placeholder 3")), r.warnings().toString());
        assertEquals(1, r.warnings().size(), r.warnings().toString());
    }

    @Test
    void enforcesFirmwareSlotLimitsWarnsWithoutCrcAndSetsNoReferrer() throws Exception {
        HmiSlotMap empty = HmiSlotMap.empty();
        assertEquals(-1, empty.resolve("LONG:300"));
        assertEquals((2 << 14) | 255, empty.resolve("LONG:255"));
        assertEquals(-1, empty.resolve("BOOL:2048"));
        assertEquals(-1, empty.resolve("INT:1024"));
        assertEquals(-1, empty.resolve("FLOAT:1024"));

        ScadaSymbolInstance lamp = new ScadaSymbolInstance("PilotLamp", "L1", 2, 2, 4, 4);
        lamp.getTagBindings().put("RunTag", "BOOL:0");
        ScadaProject proj = new ScadaProject();
        proj.getScreens().clear();
        ScadaScreen scr = new ScadaScreen();
        scr.getSymbols().add(lamp);
        proj.getScreens().add(scr);
        ScadaTag t = new ScadaTag("BOOL:0", DataType.BOOL, TagSourceType.MFL_LINK);
        t.setAddressOrRef("BOOL:0");
        proj.putTag(t);

        WebHmiExporter.Result res = WebHmiExporter.export(proj, empty);
        assertTrue(res.html().contains("name=\"referrer\" content=\"no-referrer\""));
        assertTrue(res.warnings().stream().anyMatch(w -> w.contains("CRC32")));
    }
}
