package cz.maramat.scada.alarms;

import cz.maramat.scada.alarms.AlarmEntry.Severity;
import cz.maramat.scada.model.ScadaProject;
import cz.maramat.scada.tags.AlarmConfig;
import cz.maramat.scada.tags.ScadaTag;
import cz.maramat.scada.tags.TagQuality;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Evaluates tag values against configured High/Low/Fault alarm thresholds and tracks acknowledgment state.
 */
public class AlarmEngine {

    private final Map<String, AlarmEntry> entries = new LinkedHashMap<>();

    public synchronized void clear() {
        entries.clear();
    }

    public synchronized void evaluate(ScadaProject project, long nowMs) {
        if (project == null) return;
        entries.keySet().retainAll(project.getTags().keySet());
        for (ScadaTag tag : project.getTags().values()) {
            AlarmConfig cfg = tag.getAlarmConfig();
            if (cfg == null || !cfg.isEnabled()) {
                entries.remove(tag.getName());
                continue;
            }
            if (tag.getRuntimeQuality() == TagQuality.DISCONNECTED || tag.getRuntimeQuality() == TagQuality.BAD) {
                continue;
            }
            double val = tag.getRuntimeValue();
            if (!Double.isFinite(val)) {
                continue;
            }
            AlarmEntry existing = entries.get(tag.getName());
            double deadband = Math.max(0.0, cfg.getDeadband());
            Severity sev = checkThreshold(cfg, val, existing, deadband);

            if (sev != null) {
                String msg = (cfg.getAlarmMessage() != null && !cfg.getAlarmMessage().isBlank())
                        ? cfg.getAlarmMessage()
                        : tag.getName() + " " + sev.name() + " (" + tag.getFormattedValue(true) + ")";
                if (existing == null) {
                    entries.put(tag.getName(), new AlarmEntry(tag.getName(), sev, msg, val, nowMs));
                } else {
                    if (!existing.isActive() || isHigherSeverity(sev, existing.getSeverity())) {
                        existing.setAcknowledged(false);
                        existing.setTimestampMs(nowMs);
                    }
                    existing.setActive(true);
                    existing.setSeverity(sev);
                    existing.setMessage(msg);
                    existing.setTriggerValue(val);
                }
            } else if (existing != null) {
                if (existing.isAcknowledged()) {
                    entries.remove(tag.getName());
                } else {
                    existing.setActive(false);
                }
            }
        }
    }

    public synchronized void acknowledge(String tagName) {
        AlarmEntry entry = entries.get(tagName);
        if (entry != null) {
            entry.setAcknowledged(true);
            if (!entry.isActive()) {
                entries.remove(tagName);
            }
        }
    }

    public synchronized void acknowledgeAll() {
        List<String> toRemove = new ArrayList<>();
        for (AlarmEntry entry : entries.values()) {
            entry.setAcknowledged(true);
            if (!entry.isActive()) {
                toRemove.add(entry.getTagName());
            }
        }
        toRemove.forEach(entries::remove);
    }

    public synchronized List<AlarmEntry> getAlarms() {
        return new ArrayList<>(entries.values());
    }

    public synchronized boolean hasUnacknowledged() {
        for (AlarmEntry e : entries.values()) {
            if (!e.isAcknowledged()) return true;
        }
        return false;
    }

    private static boolean isHigherSeverity(Severity next, Severity prev) {
        return severityRank(next) > severityRank(prev);
    }

    private static int severityRank(Severity s) {
        return switch (s) {
            case LOW, HIGH -> 1;
            case LOW_LOW, HIGH_HIGH -> 2;
            case FAULT -> 3;
        };
    }

    private static Severity checkThreshold(AlarmConfig cfg, double val, AlarmEntry existing, double deadband) {
        if (!Double.isFinite(val)) {
            return null;
        }
        if (cfg.isFaultOnTrue() && val != 0.0) {
            return Severity.FAULT;
        }
        Severity prev = (existing != null && existing.isActive()) ? existing.getSeverity() : null;
        if (cfg.getHighHighLimit() != null) {
            double lim = cfg.getHighHighLimit() - (prev == Severity.HIGH_HIGH ? deadband : 0.0);
            if (val >= lim) return Severity.HIGH_HIGH;
        }
        if (cfg.getLowLowLimit() != null) {
            double lim = cfg.getLowLowLimit() + (prev == Severity.LOW_LOW ? deadband : 0.0);
            if (val <= lim) return Severity.LOW_LOW;
        }
        if (cfg.getHighLimit() != null) {
            double lim = cfg.getHighLimit() - ((prev == Severity.HIGH || prev == Severity.HIGH_HIGH) ? deadband : 0.0);
            if (val >= lim) return Severity.HIGH;
        }
        if (cfg.getLowLimit() != null) {
            double lim = cfg.getLowLimit() + ((prev == Severity.LOW || prev == Severity.LOW_LOW) ? deadband : 0.0);
            if (val <= lim) return Severity.LOW;
        }
        return null;
    }
}
