package cz.maramat.scada.web;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/**
 * Maps SCADA tag references to MaraVM slot ids for the Web HMI, which talks to the PLC by slot.
 * <p>
 * The map comes from the {@code <project>.mfl.slots} file Maraflow writes after each program upload.
 * References of the form {@code BOOL:3}, {@code INT:0}, {@code LONG:1} or {@code FLOAT:12} resolve
 * without it.
 */
public final class HmiSlotMap {

    public static final String FILE_SUFFIX = ".slots";
    private static final String[] TYPES = {"BOOL", "INT", "LONG", "FLOAT"};
    private static final int[] MAX_SLOTS = {2048, 1024, 256, 1024};

    private final Map<String, Integer> slots;
    private final Long programCrc32;

    private HmiSlotMap(Map<String, Integer> slots, Long programCrc32) {
        this.slots = slots;
        this.programCrc32 = programCrc32;
    }

    public static HmiSlotMap empty() {
        return new HmiSlotMap(Map.of(), null);
    }

    /** Loads the slot map next to the linked .mfl file, or an empty map when there is none. */
    public static HmiSlotMap forMfl(String linkedMflPath) throws IOException {
        if (linkedMflPath == null || linkedMflPath.isBlank()) return empty();
        File file = new File(linkedMflPath + FILE_SUFFIX);
        if (!file.isFile()) return empty();
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(file.toPath())) {
            props.load(in);
        }
        return fromProperties(props);
    }

    public static HmiSlotMap fromProperties(Properties props) throws IOException {
        Map<String, Integer> map = new LinkedHashMap<>();
        Long crc = null;
        for (String key : props.stringPropertyNames()) {
            String value = props.getProperty(key).trim();
            if (key.equals("crc32")) {
                try {
                    crc = Long.parseLong(value, 16);
                } catch (NumberFormatException e) {
                    throw new IOException("Invalid crc32 in slot map: " + value);
                }
            } else if (key.startsWith("slot.")) {
                int id = parseDirect(value);
                if (id >= 0) map.put(key.substring(5), id);
            }
        }
        return new HmiSlotMap(map, crc);
    }

    /** CRC-32 of the PLC program the map belongs to, or {@code null} if unknown. */
    public Long programCrc32() {
        return programCrc32;
    }

    public boolean isEmpty() {
        return slots.isEmpty();
    }

    /** Returns the slot id for a tag reference, or -1 if it cannot be resolved unambiguously. */
    public int resolve(String ref) {
        if (ref == null || ref.isBlank()) return -1;
        String r = ref.trim();
        int direct = parseDirect(r);
        if (direct >= 0) return direct;
        Integer exact = slots.get(r);
        if (exact != null) return exact;
        Integer reg = slots.get("REG:" + r.toUpperCase(Locale.ROOT));
        if (reg != null) return reg;
        int caseless = unique(r, false);
        // ST variables are exported as "Page.var" while tags may carry only "var".
        return caseless != -1 ? caseless : unique("." + r, true);
    }

    private int unique(String needle, boolean suffix) {
        int found = -1;
        for (Map.Entry<String, Integer> e : slots.entrySet()) {
            String k = e.getKey();
            boolean hit = suffix
                    ? k.length() > needle.length() && k.regionMatches(true, k.length() - needle.length(), needle, 0, needle.length())
                    : k.equalsIgnoreCase(needle);
            if (!hit) continue;
            if (found >= 0 && found != e.getValue()) return -1;
            found = e.getValue();
        }
        return found;
    }

    private static int parseDirect(String text) {
        int colon = text.indexOf(':');
        if (colon <= 0) return -1;
        String prefix = text.substring(0, colon).toUpperCase(Locale.ROOT);
        for (int type = 0; type < TYPES.length; type++) {
            if (!TYPES[type].equals(prefix)) continue;
            try {
                int idx = Integer.parseInt(text.substring(colon + 1).trim());
                return (idx < 0 || idx >= MAX_SLOTS[type]) ? -1 : (type << 14) | idx;
            } catch (NumberFormatException e) {
                return -1;
            }
        }
        return -1;
    }
}
