package cz.maramat.scada.model;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TextTemplateTest {

    private static String render(String template, String bound, int decimals, Map<String, String> values) {
        return renderAll(template, bound == null ? List.of() : List.of(bound), decimals, values);
    }

    private static String renderAll(String template, List<String> bound, int decimals, Map<String, String> values) {
        return TextTemplate.render(TextTemplate.parse(template), bound, decimals,
                (tag, d, unit) -> values.get(tag + "|" + d + "|" + unit));
    }

    @Test
    void percentSAndBracesBothWork() {
        Map<String, String> values = Map.of(
                "SHT40.Tmp|-1|false", "21.5",
                "SHT40.Hum|1|true", "40.2 %RH");
        assertEquals("The current temperature is: 21.5 degrees",
                render("The current temperature is: %s degrees", "SHT40.Tmp", -1, values));
        assertEquals("The current temperature is: 21.5 degrees",
                render("The current temperature is: {{ SHT40.Tmp }} degrees", null, -1, values));
        assertEquals("H=40.2 %RH", render("H={{SHT40.Hum | 1, unit}}", null, -1, values));
    }

    @Test
    void decimalsAndEscapes() {
        List<TextTemplate.Part> parts = TextTemplate.parse("%.2f | %d | 100%% | {{A|3}}");
        assertEquals(new TextTemplate.Ref(null, 2, false, 0), parts.get(0));
        assertEquals(new TextTemplate.Ref(null, 0, false, 1), parts.get(2));
        assertEquals(new TextTemplate.Lit(" | 100% | "), parts.get(3));
        assertEquals(new TextTemplate.Ref("A", 3, false, -1), parts.get(4));
    }

    @Test
    void brokenInputStaysText() {
        assertEquals("a {{ b", render("a {{ b", null, -1, Map.of()));
        assertEquals("50% done", render("50% done", null, -1, Map.of()));
        assertEquals("{{ }}", render("{{ }}", null, -1, Map.of()));
    }

    @Test
    void missingValuesShowDashes() {
        assertEquals("T=---", render("T=%s", "X", -1, Map.of()));
        assertEquals("T=---", render("T=%s", null, -1, Map.of()));
    }

    @Test
    void listsEveryReferencedTag() {
        List<TextTemplate.Part> parts = TextTemplate.parse("%s {{A}} {{A}} {{ B | 1 }}");
        assertEquals(List.of("Own", "A", "B"), TextTemplate.tagNames(parts, List.of("Own")));
        assertTrue(TextTemplate.tagNames(TextTemplate.parse("static"), List.of("Own")).isEmpty());
    }

    @Test
    void statesParseAndMatch() {
        List<WidgetStyle.State> states = WidgetStyle.parseStates("0=Stopped:#8F98A3;on=Running:#2ECC71\n*=Unknown");
        assertEquals(3, states.size());
        assertEquals("Stopped", WidgetStyle.pickState(states, 0).text());
        assertEquals("Running", WidgetStyle.pickState(states, 1).text());
        assertEquals("Unknown", WidgetStyle.pickState(states, 7).text());
        assertEquals(null, WidgetStyle.pickState(states, 7).color());
    }

    @Test
    void positionalPlaceholdersTakeTagsInOrderWithOwnDecimals() {
        Map<String, String> values = Map.of("T|0|false", "21", "H|1|false", "40.2");
        assertEquals("Temp 21 Humidity: 40.2",
                renderAll("Temp %f0 Humidity: %f1", List.of("T", "H"), -1, values));
        assertEquals("Temp 21 Humidity: ---", renderAll("Temp %f0 Humidity: %f1", List.of("T"), -1, values));
        assertEquals(List.of("T", "H"), TextTemplate.tagNames(TextTemplate.parse("%f0 / %.1f"), List.of("T", "H")));
    }
}
