package cz.maramat.scada.render.symbols;

import cz.maramat.scada.model.DataType;
import cz.maramat.scada.model.ScadaProject;
import cz.maramat.scada.model.ScadaSymbolInstance;
import cz.maramat.scada.model.SymbolCatalog;
import cz.maramat.scada.render.SymbolLayerCache;
import cz.maramat.scada.tags.InternalTagProvider;
import cz.maramat.scada.tags.ScadaTag;
import cz.maramat.scada.tags.TagSourceType;
import org.junit.jupiter.api.Test;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InstrumentationControlRendererTest {

    @Test
    void rendersAllEpoch5SensorsAndControls() {
        ScadaProject project = new ScadaProject();
        ScadaTag val = new ScadaTag("PV_1", DataType.FLOAT, TagSourceType.INTERNAL);
        val.setRuntimeValue(64.5);
        project.putTag(val);

        InternalTagProvider tags = new InternalTagProvider();
        SymbolLayerCache cache = new SymbolLayerCache();
        EquipmentSymbolRenderer renderer = new EquipmentSymbolRenderer();

        List<String> types = List.of(
                "PressureSensor", "TempSensor", "FlowMeter", "LevelSwitch", "ProximitySensor",
                "PushButton", "SelectorSwitch", "EStopMushroom", "PilotLamp",
                "NumericReadout", "NumericSetpoint", "BarGraph", "TrendChart"
        );

        BufferedImage img = new BufferedImage(160, 160, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            for (int i = 0; i < types.size(); i++) {
                ScadaSymbolInstance sym = new ScadaSymbolInstance(types.get(i), "IC-" + i, 2, 2, 6, 6);
                sym.getTagBindings().put("ValueTag", "PV_1");
                sym.getProperties().put("EngineeringUnits", "bar");
                renderer.paintSymbol(g, sym, 10, project, tags, cache, 1000L + i * 50L, true);
            }
        } finally {
            g.dispose();
        }

        int centerArgb = img.getRGB(50, 50);
        assertTrue((centerArgb >>> 24) > 0);
    }

    @Test
    void pilotLampAndPushButtonAreResizableAndColorable() {
        assertTrue(SymbolCatalog.isResizable("PilotLamp"));
        assertTrue(SymbolCatalog.isResizable("PushButton"));

        ScadaProject project = new ScadaProject();
        ScadaTag run = new ScadaTag("RunTag1", DataType.BOOL, TagSourceType.INTERNAL);
        run.setRuntimeValue(1.0);
        project.putTag(run);

        InternalTagProvider tags = new InternalTagProvider();
        SymbolLayerCache cache = new SymbolLayerCache();
        EquipmentSymbolRenderer renderer = new EquipmentSymbolRenderer();

        ScadaSymbolInstance lampGreen = new ScadaSymbolInstance("PilotLamp", "L1", 0, 0, 6, 6);
        lampGreen.getTagBindings().put("RunTag", "RunTag1");
        lampGreen.setProperty("Color", "#00FF00");

        ScadaSymbolInstance lampRed = new ScadaSymbolInstance("PilotLamp", "L1", 0, 0, 6, 6);
        lampRed.getTagBindings().put("RunTag", "RunTag1");
        lampRed.setProperty("Color", "#FF0000");

        ScadaSymbolInstance btnBlue = new ScadaSymbolInstance("PushButton", "PB1", 0, 0, 3, 3);
        btnBlue.getTagBindings().put("RunTag", "RunTag1");
        btnBlue.setProperty("Color", "#0066FF");

        BufferedImage imgGreen = renderSingle(renderer, lampGreen, project, tags, cache);
        BufferedImage imgRed = renderSingle(renderer, lampRed, project, tags, cache);
        BufferedImage imgBtn = renderSingle(renderer, btnBlue, project, tags, cache);

        assertNotEquals(imgGreen.getRGB(30, 30), imgRed.getRGB(30, 30));
        assertTrue((imgBtn.getRGB(15, 15) >>> 24) > 0);
    }

    private static BufferedImage renderSingle(EquipmentSymbolRenderer renderer, ScadaSymbolInstance sym,
                                              ScadaProject project, InternalTagProvider tags, SymbolLayerCache cache) {
        BufferedImage img = new BufferedImage(80, 80, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        try {
            renderer.paintSymbol(g, sym, 10, project, tags, cache, 1000L, true);
        } finally {
            g.dispose();
        }
        return img;
    }

    @Test
    void newStyledWidgetsRenderWithTemplatesAndColours() {
        ScadaProject project = new ScadaProject();
        ScadaTag val = new ScadaTag("PV_1", DataType.FLOAT, TagSourceType.INTERNAL);
        val.setRuntimeValue(42.0);
        project.putTag(val);
        InternalTagProvider tags = new InternalTagProvider();
        SymbolLayerCache cache = new SymbolLayerCache();
        EquipmentSymbolRenderer renderer = new EquipmentSymbolRenderer();

        for (String type : List.of("TextLabel", "StateIndicator", "ToggleSwitch", "Gauge", "Slider", "BarGraph", "NumericReadout")) {
            assertTrue(SymbolCatalog.isResizable(type), type);
            ScadaSymbolInstance sym = new ScadaSymbolInstance(type, "W", 1, 1, 12, 5);
            sym.getTagBindings().put("ValueTag", "PV_1");
            sym.setProperty("Template", "Level %.1f / {{ PV_1 | 0 }}");
            sym.setProperty("BackColor", "#112233");
            sym.setProperty("TextColor", "#FFFFFF");
            sym.setProperty("AccentColor", "#FF8800");
            sym.setProperty("FontSize", "12");
            sym.setProperty("Decimals", "1");
            sym.setProperty("Orientation", "horizontal");

            BufferedImage img = new BufferedImage(200, 100, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = img.createGraphics();
            try {
                renderer.paintSymbol(g, sym, 10, project, tags, cache, 1000L, true);
            } finally {
                g.dispose();
            }
            boolean drawn = false;
            for (int y = 10; y < 60 && !drawn; y++) {
                for (int x = 10; x < 130 && !drawn; x++) {
                    drawn = (img.getRGB(x, y) >>> 24) != 0;
                }
            }
            assertTrue(drawn, type + " painted nothing");
        }
    }
}
