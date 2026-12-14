package cz.maramat.scada.tags;

import cz.maramat.scada.model.DataType;
import cz.maramat.scada.model.ScadaGraphicElement;
import cz.maramat.scada.model.ScadaProject;
import cz.maramat.scada.model.ScadaScreen;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * RuntimeTagProvider bridging ScadaTags to an external PlcTagEndpoint (such as Maraflow's
 * SimulationEngine or a serial/TCP PlcConnection), falling back to internal memory for INTERNAL tags.
 * <p>
 * {@link #readTag(ScadaProject, String)} is strictly cache-only and never performs socket I/O,
 * keeping Swing painting off the network.
 */
public class MaraflowBridgeTagProvider implements RuntimeTagProvider {

    public record Snapshot(Map<String, Double> values, boolean online) {
    }

    private static final double FLOAT_DEADBAND = 1e-4;

    private final PlcTagEndpoint endpoint;
    private volatile Executor writeExecutor;
    private volatile Consumer<String> writeErrorListener;
    private final AtomicLong revision = new AtomicLong(0L);
    private final Set<String> lastChangedTagNames = new LinkedHashSet<>();
    private final Map<String, Double> extraPinValues = new ConcurrentHashMap<>();

    @Override
    public long getRevision() {
        return revision.get();
    }

    /**
     * Returns an unmodifiable view of tag names whose value or quality changed
     * on the most recent {@link #applySnapshot} call.
     */
    public Set<String> getLastChangedTagNames() {
        return Collections.unmodifiableSet(lastChangedTagNames);
    }

    public MaraflowBridgeTagProvider(PlcTagEndpoint endpoint) {
        this.endpoint = endpoint;
    }

    public void setWriteExecutor(Executor writeExecutor) {
        this.writeExecutor = writeExecutor;
    }

    public void setWriteErrorListener(Consumer<String> writeErrorListener) {
        this.writeErrorListener = writeErrorListener;
    }

    @Override
    public double readTag(ScadaProject project, String tagName) {
        if (project == null || tagName == null) return 0.0;
        ScadaTag tag = project.getTag(tagName);
        if (tag == null) return extraPinValues.getOrDefault(tagName, 0.0);
        return tag.getRuntimeValue();
    }

    @Override
    public void writeTag(ScadaProject project, String tagName, double value) {
        if (project == null || tagName == null) return;
        ScadaTag tag = project.getTag(tagName);
        if (tag == null) return;
        if (tag.getSourceType() == TagSourceType.INTERNAL) {
            tag.setRuntimeValue(value);
            tag.setRuntimeQuality(TagQuality.GOOD);
            revision.incrementAndGet();
            return;
        }
        if (endpoint == null || !endpoint.isOnline()) {
            tag.setRuntimeQuality(TagQuality.DISCONNECTED);
            revision.incrementAndGet();
            notifyWriteError("Cannot write '" + tagName + "': PLC is offline");
            return;
        }
        String ref = resolveEndpointRef(tag);
        double converted = DataType.convertValue(value, DataType.FLOAT, tag.getDataType());
        tag.setRuntimeValue(converted);
        revision.incrementAndGet();
        Runnable task = () -> {
            boolean ok = endpoint.tryWriteOperand(ref, converted);
            if (!ok && converted == 0.0) {
                try {
                    Thread.sleep(100L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                ok = endpoint.tryWriteOperand(ref, converted);
            }
            if (!ok) {
                tag.setRuntimeQuality(endpoint.isOnline() ? TagQuality.BAD : TagQuality.DISCONNECTED);
                revision.incrementAndGet();
                String detail = (endpoint instanceof MaraflowSimClient sc && !sc.getLastWriteError().isBlank())
                        ? sc.getLastWriteError() : "PLC write failed";
                notifyWriteError("Write '" + tagName + "' failed: " + detail);
            }
        };
        Executor exec = this.writeExecutor;
        if (exec != null) {
            exec.execute(task);
        } else {
            task.run();
        }
    }

    private void notifyWriteError(String message) {
        Consumer<String> listener = this.writeErrorListener;
        if (listener != null) {
            listener.accept(message);
        }
    }

    /**
     * Collects external operand references from the project; call on the EDT before {@link #fetchSnapshot(Set)}.
     */
    public Set<String> collectRefs(ScadaProject project) {
        Set<String> refs = new LinkedHashSet<>();
        if (project == null) return refs;
        for (ScadaTag tag : project.getTags().values()) {
            if (tag.getSourceType() != TagSourceType.INTERNAL) {
                refs.add(resolveEndpointRef(tag));
            }
        }
        for (ScadaScreen screen : project.getScreens()) {
            for (ScadaGraphicElement ge : screen.getGraphics()) {
                if (ge.isIndicatorEnabled() && !ge.getIndicatorPin().isBlank()
                        && project.getTag(ge.getIndicatorPin()) == null) {
                    refs.add(ge.getIndicatorPin());
                }
            }
        }
        return refs;
    }

    /**
     * Fetches external operand values from the endpoint; safe to call from a background thread.
     */
    public Snapshot fetchSnapshot(ScadaProject project) {
        if (project == null || endpoint == null) {
            return new Snapshot(Map.of(), false);
        }
        return fetchSnapshot(collectRefs(project));
    }

    /**
     * Fetches pre-collected external operand values from the endpoint; safe to call from a background thread.
     */
    public Snapshot fetchSnapshot(Set<String> refs) {
        if (endpoint == null) {
            return new Snapshot(Map.of(), false);
        }
        Set<String> safeRefs = (refs == null) ? Set.of() : refs;
        if (endpoint instanceof MaraflowSimClient simClient) {
            Map<String, Double> values = simClient.pollStatusAndOperands(safeRefs);
            return new Snapshot(values, simClient.isOnline());
        }
        if (!endpoint.isOnline()) {
            return new Snapshot(Map.of(), false);
        }
        if (safeRefs.isEmpty()) {
            return new Snapshot(Map.of(), true);
        }
        Map<String, Double> values = endpoint.readOperands(safeRefs);
        return new Snapshot(values, endpoint.isOnline());
    }

    /**
     * Applies a previously fetched snapshot to the project tags on the EDT.
     *
     * @return true if any tag value or quality changed
     */
    public boolean applySnapshot(ScadaProject project, Snapshot snapshot) {
        lastChangedTagNames.clear();
        if (project == null) return false;
        boolean online = snapshot != null && snapshot.online();
        Map<String, Double> values = (snapshot != null && snapshot.values() != null) ? snapshot.values() : Map.of();
        boolean changed = false;
        for (ScadaTag tag : project.getTags().values()) {
            if (tag.getSourceType() == TagSourceType.INTERNAL) {
                if (tag.getRuntimeQuality() != TagQuality.GOOD) {
                    tag.setRuntimeQuality(TagQuality.GOOD);
                    lastChangedTagNames.add(tag.getName());
                    changed = true;
                }
                continue;
            }
            if (!online) {
                if (tag.getRuntimeQuality() != TagQuality.DISCONNECTED) {
                    tag.setRuntimeQuality(TagQuality.DISCONNECTED);
                    lastChangedTagNames.add(tag.getName());
                    changed = true;
                }
                continue;
            }
            boolean tagChanged = false;
            String ref = resolveEndpointRef(tag);
            Double val = values.get(ref);
            if (val != null) {
                if (isSignificantChange(tag, val)) {
                    tag.setRuntimeValue(val);
                    tagChanged = true;
                }
                if (tag.getRuntimeQuality() != TagQuality.GOOD) {
                    tag.setRuntimeQuality(TagQuality.GOOD);
                    tagChanged = true;
                }
            } else {
                if (tag.getRuntimeQuality() != TagQuality.BAD) {
                    tag.setRuntimeQuality(TagQuality.BAD);
                    tagChanged = true;
                }
            }
            if (tagChanged) {
                lastChangedTagNames.add(tag.getName());
                changed = true;
            }
        }
        for (ScadaScreen screen : project.getScreens()) {
            for (ScadaGraphicElement ge : screen.getGraphics()) {
                if (!ge.isIndicatorEnabled() || ge.getIndicatorPin().isBlank()) continue;
                String pin = ge.getIndicatorPin();
                if (project.getTag(pin) != null) continue;
                if (!online) {
                    if (extraPinValues.remove(pin) != null) {
                        lastChangedTagNames.add(pin);
                        changed = true;
                    }
                } else {
                    Double val = values.get(pin);
                    if (val != null) {
                        Double prev = extraPinValues.put(pin, val);
                        if (prev == null || Double.compare(prev, val) != 0) {
                            lastChangedTagNames.add(pin);
                            changed = true;
                        }
                    }
                }
            }
        }
        if (changed) {
            revision.incrementAndGet();
        }
        return changed;
    }

    private static boolean isSignificantChange(ScadaTag tag, double nextVal) {
        double prev = tag.getRuntimeValue();
        if (Double.isNaN(prev) || Double.isNaN(nextVal)) {
            return Double.isNaN(prev) != Double.isNaN(nextVal);
        }
        if (tag.getDataType() == DataType.FLOAT) {
            return Math.abs(prev - nextVal) >= FLOAT_DEADBAND;
        }
        return Double.compare(prev, nextVal) != 0;
    }

    @Override
    public void syncAll(ScadaProject project) {
        applySnapshot(project, fetchSnapshot(project));
    }

    @Override
    public boolean isConnected() {
        return endpoint != null && endpoint.isOnline();
    }

    @Override
    public String getConnectionStatusText() {
        return endpoint != null ? endpoint.getStatusLabel() : "OFFLINE";
    }

    private static String resolveEndpointRef(ScadaTag tag) {
        String ref = tag.getAddressOrRef();
        return (ref == null || ref.isBlank()) ? tag.getName() : ref;
    }
}
