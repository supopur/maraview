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
}
