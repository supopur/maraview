package cz.maramat.scada.tags;

import cz.maramat.scada.model.CommSettings;
import cz.maramat.scada.web.HmiSlotMap;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * MaraProt v1 TCP client implementing {@link PlcTagEndpoint} and runtime control
 * against either a running MaraFlow Simulator or a physical F407PLC over TCP/IP.
 */
public class MaraflowSimClient implements PlcTagEndpoint, AutoCloseable {

    public static final int MAGIC_0 = 0x4D;
    public static final int MAGIC_1 = 0x50;
    public static final int VERSION_1 = 0x10;
    public static final int FLAG_RESPONSE = 0x01;
    public static final int FLAG_ERROR = 0x02;
    public static final int FLAG_ENCRYPTED = 0x04;
    public static final int FLAG_MAC = 0x08;
    public static final int HEADER_BYTES = 10;
    public static final int CRC_BYTES = 2;
    public static final int MAX_PAYLOAD_BYTES = 520;
    public static final int V2_CTR_BYTES = 4;
    public static final int V2_TAG_BYTES = 16;
    public static final int V2_OVERHEAD_BYTES = V2_CTR_BYTES + V2_TAG_BYTES;
    public static final int V2_MAX_PLAINTEXT_BYTES = MAX_PAYLOAD_BYTES - V2_OVERHEAD_BYTES;
    public static final int CAP_MAC_FRAMING = 0x00000001;
    public static final int CAP_UNIT_CFG_EXT = 0x00000002;
    public static final int CAP_HTTP_ADMIN = 0x00000004;
    private static final int DIR_REQ = 0x01;
    private static final int DIR_RESP = 0x02;
    private static final byte[] LABEL_MAC_V2 = "MaraProt mac v2".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] LABEL_ENC_V2 = "MaraProt enc v2".getBytes(StandardCharsets.US_ASCII);

    public static final int OP_PING = 0x01;
    public static final int OP_GET_INFO = 0x02;
    public static final int OP_AUTH_CHALLENGE = 0x03;
    public static final int OP_AUTH_VERIFY = 0x04;
    public static final int OP_VM_STATUS = 0x10;
    public static final int OP_VM_CONTROL = 0x11;
    public static final int OP_SLOT_READ_BATCH = 0x32;
    public static final int OP_SLOT_WRITE_BATCH = 0x33;
    public static final int OP_OPERAND_READ_BATCH = 0x60;
    public static final int OP_OPERAND_WRITE_BATCH = 0x61;

    private static final int SLOT_TYPE_SHIFT = 14;
    private static final int TYPE_BOOL = 0;
    private static final int TYPE_INT = 1;
    private static final int TYPE_LONG = 2;
    private static final int TYPE_FLOAT = 3;

    public static final int CTRL_STOP = 0;
    public static final int CTRL_START = 1;
    public static final int CTRL_PAUSE = 2;
    public static final int CTRL_ESTOP_RESET = 5;

    public record SimStatus(
            boolean online,
            String simState,
            boolean eStopActive,
            double speedMultiplier,
            String projectName,
            String errorMessage
    ) {
        public static SimStatus offline(String errorMessage) {
            return new SimStatus(false, "OFFLINE", false, 1.0, "", errorMessage == null ? "" : errorMessage);
        }
    }

    private static final int CONNECT_TIMEOUT_MS = 3000;
    private static final int SO_TIMEOUT_MS = 2000;
    private static final long RECONNECT_COOLDOWN_MS = 1000L;
    private static final long RECONNECT_MAX_COOLDOWN_MS = 15000L;
    private static final int MAX_SLOT_READ_BATCH = 49;

    private final Object ioLock = new Object();
    private final Map<String, Double> cache = new ConcurrentHashMap<>();

    private volatile String host = "127.0.0.1";
    private volatile int port = CommSettings.DEFAULT_MARAFLOW_SIM_PORT;
    private volatile int stationId = 1;
    private volatile String password = "admin";
    private volatile HmiSlotMap slotMap = HmiSlotMap.empty();
    private volatile boolean connected = false;
    private volatile long lastConnectAttemptMs = 0L;
    private volatile long reconnectCooldownMs = RECONNECT_COOLDOWN_MS;
    private volatile SimStatus lastStatus = SimStatus.offline("Not connected");
    private volatile String lastWriteError = "";

    private volatile Socket socket;
    private InputStream in;
    private OutputStream out;
    private int nextSeqId = 1;
    private byte[] sessionKey;
    private byte[] v2MacKey;
    private byte[] v2EncKey;
    private boolean encryptEnabled = false;
    private boolean v2Active = false;
    private long v2Ctr = 1L;
    private boolean capMacFraming = false;
    private int maxMtuBytes = MAX_PAYLOAD_BYTES;
    private boolean legacyEncSent = false;
    private int legacyLastEncSeq = 0;
    private boolean sessionEstablished = false;
    private boolean supportsOperandBatch = true;

    public MaraflowSimClient() {
    }

    public MaraflowSimClient(String host, int port) {
        configure(host, port, 1, "admin");
    }

    public MaraflowSimClient(String host, int port, int stationId, String password) {
        configure(host, port, stationId, password);
    }

    public void configure(String host, int port) {
        configure(host, port, this.stationId, this.password);
    }

    public void configure(String host, int port, int stationId, String password) {
        String normalizedHost = (host == null || host.isBlank()) ? "127.0.0.1" : host.trim();
        int normalizedPort = (port <= 0 || port > 65535) ? CommSettings.DEFAULT_MARAFLOW_SIM_PORT : port;
        int normalizedStation = Math.max(0, Math.min(254, stationId));
        String normalizedPw = (password == null) ? "" : password;
        boolean changed = !normalizedHost.equals(this.host)
                || normalizedPort != this.port
                || normalizedStation != this.stationId
                || !normalizedPw.equals(this.password);
        if (changed) {
            abortActiveSocket();
        }
        synchronized (ioLock) {
            this.host = normalizedHost;
            this.port = normalizedPort;
            this.stationId = normalizedStation;
            this.password = normalizedPw;
            if (changed) {
                closeSocketLocked("Reconfigured");
                this.lastConnectAttemptMs = 0L;
                this.reconnectCooldownMs = RECONNECT_COOLDOWN_MS;
            }
        }
    }

    public void setSlotMap(HmiSlotMap slotMap) {
        this.slotMap = (slotMap == null) ? HmiSlotMap.empty() : slotMap;
    }

    public HmiSlotMap getSlotMap() {
        return slotMap;
    }

    public String getLastWriteError() {
        return lastWriteError;
    }

    public String getHost() { return host; }
    public int getPort() { return port; }
    public int getStationId() { return stationId; }
    public SimStatus getLastStatus() { return lastStatus; }

    @Override
    public boolean isOnline() {
        return connected && lastStatus.online();
    }

    public void disconnect() {
        abortActiveSocket();
        synchronized (ioLock) {
            closeSocketLocked("Disconnected");
            this.reconnectCooldownMs = RECONNECT_COOLDOWN_MS;
        }
    }

    private void abortActiveSocket() {
        connected = false;
        Socket s = this.socket;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) {}
        }
    }

    @Override
    public void close() {
        disconnect();
    }

    private void ensureConnectedLocked() throws IOException {
        if (connected && socket != null && !socket.isClosed()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastConnectAttemptMs < reconnectCooldownMs) {
            throw new IOException(lastStatus.errorMessage().isBlank() ? "Reconnect cooldown" : lastStatus.errorMessage());
        }
        lastConnectAttemptMs = now;

        Socket s = connectWithRetry();
        try {
            s.setTcpNoDelay(true);
            s.setSoTimeout(SO_TIMEOUT_MS);
            this.socket = s;
            this.in = s.getInputStream();
            this.out = s.getOutputStream();
            this.sessionKey = null;
            this.v2MacKey = null;
            this.v2EncKey = null;
            this.encryptEnabled = false;
            this.v2Active = false;
            this.v2Ctr = 1L;
            this.capMacFraming = false;
            this.maxMtuBytes = MAX_PAYLOAD_BYTES;
            this.legacyEncSent = false;
            this.legacyLastEncSeq = 0;
            this.sessionEstablished = false;
            this.supportsOperandBatch = true;
            this.connected = true;
            probeCapabilitiesLocked();
            authenticateLocked();
            this.sessionEstablished = true;
            this.reconnectCooldownMs = RECONNECT_COOLDOWN_MS;
        } catch (IOException ex) {
            try { s.close(); } catch (IOException ignored) {}
            this.socket = null;
            this.in = null;
            this.out = null;
            this.connected = false;
            this.sessionKey = null;
            this.v2MacKey = null;
            this.v2EncKey = null;
            this.encryptEnabled = false;
            this.v2Active = false;
            this.sessionEstablished = false;
            this.reconnectCooldownMs = Math.min(RECONNECT_MAX_COOLDOWN_MS, Math.max(RECONNECT_COOLDOWN_MS, this.reconnectCooldownMs * 2));
            this.lastStatus = SimStatus.offline(ex.getMessage());
            throw ex;
        }
    }

    private Socket connectWithRetry() throws IOException {
        IOException lastErr = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
                return s;
            } catch (java.net.SocketTimeoutException ex) {
                lastErr = ex;
                try { s.close(); } catch (IOException ignored) {}
            } catch (IOException ex) {
                try { s.close(); } catch (IOException ignored) {}
                this.lastStatus = SimStatus.offline(ex.getMessage());
                throw ex;
            }
        }
        this.lastStatus = SimStatus.offline(lastErr != null ? lastErr.getMessage() : "Connect timeout");
        throw lastErr;
    }

    private void probeCapabilitiesLocked() throws IOException {
        try {
            byte[] info = transceiveRawLocked(OP_GET_INFO, new byte[0], false, false);
            applyGetInfo(info);
        } catch (MaraProtErrorException ignored) {
            // Minimal mocks that do not implement GET_INFO before auth fall back to legacy mode.
        }
    }

    private String applyGetInfo(byte[] info) {
        String modelName = "";
        if (info == null) return modelName;
        if (info.length >= 11) {
            int mtu = (info[9] & 0xFF) | ((info[10] & 0xFF) << 8);
            if (mtu > 0) {
                this.maxMtuBytes = mtu;
            }
        }
        if (info.length >= 44) {
            int n = 0;
            while (n < 24 && info[20 + n] != 0) n++;
            modelName = new String(info, 20, n, StandardCharsets.US_ASCII);
            if (!modelName.isBlank() && !modelName.contains("Sim")) {
                this.supportsOperandBatch = false;
            }
        }
        if (info.length >= 48) {
            long caps = (info[44] & 0xFFL)
                    | ((info[45] & 0xFFL) << 8)
                    | ((info[46] & 0xFFL) << 16)
                    | ((info[47] & 0xFFL) << 24);
            this.capMacFraming = (caps & CAP_MAC_FRAMING) != 0L;
        } else {
            this.capMacFraming = false;
        }
        return modelName;
    }

    private void authenticateLocked() throws IOException {
        byte[] chal = transceiveRawLocked(OP_AUTH_CHALLENGE, new byte[0], false, false);
        if (chal.length < 17) {
            throw new IOException("Invalid AUTH_CHALLENGE response");
        }
        boolean authRequired = chal[0] != 0;
        byte[] challenge = new byte[16];
        System.arraycopy(chal, 1, challenge, 0, 16);
        if (!authRequired) {
            this.sessionKey = null;
            this.v2MacKey = null;
            this.v2EncKey = null;
            this.encryptEnabled = false;
            this.v2Active = false;
            this.v2Ctr = 1L;
            this.legacyEncSent = false;
            this.legacyLastEncSeq = 0;
            return;
        }
        byte[] pwBytes = password.getBytes(StandardCharsets.UTF_8);
        byte[] key = deriveSessionKey(pwBytes, challenge);
        byte[] proof = computeAuthProof(key, challenge);
        byte[] authReq;
        if (capMacFraming) {
            authReq = new byte[33];
            System.arraycopy(proof, 0, authReq, 0, 32);
            authReq[32] = 0x01;
        } else {
            authReq = proof;
        }
        final byte[] verify;
        try {
            verify = transceiveRawLocked(OP_AUTH_VERIFY, authReq, false, false);
        } catch (MaraProtErrorException ex) {
            if (ex.status == 7) {
                this.sessionEstablished = false;
                this.lastConnectAttemptMs = System.currentTimeMillis();
                this.reconnectCooldownMs = 5000L;
                throw new IOException("Authentication failed: invalid password");
            }
            throw ex;
        }
        if (verify.length < 1 || verify[0] == 0) {
            this.sessionEstablished = false;
            this.lastConnectAttemptMs = System.currentTimeMillis();
            this.reconnectCooldownMs = 5000L;
            throw new IOException("Authentication failed: invalid password");
        }
        this.sessionKey = key;
        this.encryptEnabled = true;
        this.legacyEncSent = false;
        this.legacyLastEncSeq = 0;
        if (capMacFraming && verify.length >= 2 && verify[1] == 1) {
            this.v2MacKey = deriveV2MacKey(key);
            this.v2EncKey = deriveV2EncKey(key);
            this.v2Active = true;
            this.v2Ctr = 1L;
        } else {
            this.v2MacKey = null;
            this.v2EncKey = null;
            this.v2Active = false;
            this.v2Ctr = 1L;
        }
    }

    private void closeSocketLocked(String reason) {
        connected = false;
        sessionKey = null;
        v2MacKey = null;
        v2EncKey = null;
        encryptEnabled = false;
        v2Active = false;
        v2Ctr = 1L;
        legacyEncSent = false;
        legacyLastEncSeq = 0;
        if (sessionEstablished) {
            lastConnectAttemptMs = 0L;
            sessionEstablished = false;
        }
        if (socket != null) {
            try { socket.close(); } catch (IOException ignored) {}
        }
        socket = null;
        in = null;
        out = null;
        lastStatus = SimStatus.offline(reason);
    }

    public SimStatus refreshStatus() {
        synchronized (ioLock) {
            try {
                ensureConnectedLocked();
                byte[] info = transceiveLocked(OP_GET_INFO, new byte[0], encryptEnabled);
                String modelName = applyGetInfo(info);
                byte[] st = transceiveLocked(OP_VM_STATUS, new byte[0], encryptEnabled);
                String stateName = "STOPPED";
                boolean estop = false;
                if (st.length >= 2) {
                    stateName = switch (st[0] & 0xFF) {
                        case 1 -> "RUNNING";
                        case 2 -> "PAUSED";
                        case 3 -> "FAULT";
                        case 4 -> "ESTOP";
                        case 5 -> "WATCH_MODE";
                        default -> "STOPPED";
                    };
                    estop = st[1] != 0;
                }
                SimStatus status = new SimStatus(true, stateName, estop, 1.0, modelName, "");
                lastStatus = status;
                return status;
            } catch (MaraProtErrorException ex) {
                SimStatus errStatus = new SimStatus(
                        connected,
                        lastStatus.simState(),
                        lastStatus.eStopActive(),
                        lastStatus.speedMultiplier(),
                        lastStatus.projectName(),
                        ex.getMessage()
                );
                lastStatus = errStatus;
                return errStatus;
            } catch (IOException ex) {
                closeSocketLocked(ex.getMessage());
                return lastStatus;
            }
        }
    }

    public SimStatus sendCommand(String cmd) {
        synchronized (ioLock) {
            try {
                ensureConnectedLocked();
                String upper = cmd == null ? "" : cmd.trim().toUpperCase();
                int action = switch (upper) {
                    case "START" -> CTRL_START;
                    case "PAUSE" -> CTRL_PAUSE;
                    case "ESTOP_RESET" -> CTRL_ESTOP_RESET;
                    case "STOP" -> CTRL_STOP;
                    default -> -1;
                };
                if (action < 0) {
                    return new SimStatus(connected, lastStatus.simState(), lastStatus.eStopActive(),
                            lastStatus.speedMultiplier(), lastStatus.projectName(), "Unknown command: " + cmd);
                }
                transceiveLocked(OP_VM_CONTROL, new byte[]{(byte) action}, encryptEnabled);
                return refreshStatus();
            } catch (MaraProtErrorException ex) {
                String msg = (ex.status == 5 || ex.status == 6)
                        ? "Command rejected by PLC (invalid state or no program loaded)"
                        : ex.getMessage();
                return new SimStatus(connected, lastStatus.simState(), lastStatus.eStopActive(),
                        lastStatus.speedMultiplier(), lastStatus.projectName(), msg);
            } catch (IOException ex) {
                closeSocketLocked(ex.getMessage());
                return lastStatus;
            }
        }
    }

    public boolean startSimulation() { return sendCommand("START").online(); }
    public boolean pauseSimulation() { return sendCommand("PAUSE").online(); }
    public boolean stopSimulation() { return sendCommand("STOP").online(); }

    public Map<String, Double> pollStatusAndOperands(Collection<String> keys) {
        refreshStatus();
        return readOperands(keys);
    }

    @Override
    public double readOperand(String operandOrAddress) {
        if (operandOrAddress == null || operandOrAddress.isBlank()) return 0.0;
        Map<String, Double> m = readOperands(List.of(operandOrAddress));
        return m.getOrDefault(operandOrAddress.trim(), 0.0);
    }

    @Override
    public Map<String, Double> readOperands(Collection<String> operandsOrAddresses) {
        Map<String, Double> result = new LinkedHashMap<>();
        if (operandsOrAddresses == null || operandsOrAddresses.isEmpty()) {
            return result;
        }
        List<String> keys = new ArrayList<>();
        for (String k : operandsOrAddresses) {
            if (k != null && !k.isBlank()) keys.add(k.trim());
        }
        if (keys.isEmpty()) return result;

        synchronized (ioLock) {
            try {
                ensureConnectedLocked();
                if (lastStatus == null || !lastStatus.online()) {
                    refreshStatus();
                }
                if (supportsOperandBatch) {
                    try {
                        readOperandsBatchLocked(keys, result);
                        return result;
                    } catch (MaraProtErrorException ex) {
                        if (ex.status == 2) {
                            supportsOperandBatch = false;
                        } else {
                            throw ex;
                        }
                    }
                }
                readSlotsLocked(keys, result);
                return result;
            } catch (MaraProtErrorException ex) {
                return result;
            } catch (IOException ex) {
                closeSocketLocked(ex.getMessage());
                return result;
            }
        }
    }

    private void readOperandsBatchLocked(List<String> keys, Map<String, Double> result) throws IOException {
        int maxPlain = v2Active ? maxV2PlaintextBytes() : MAX_PAYLOAD_BYTES;
        int reqCap = Math.min(480, maxPlain);
        int respCap = v2Active ? maxPlain : Integer.MAX_VALUE;
        int idx = 0;
        while (idx < keys.size()) {
            ByteArrayOutputStream req = new ByteArrayOutputStream();
            int batchStart = idx;
            int batchCount = 0;
            req.write(0);
            req.write(0);
            while (idx < keys.size()) {
                byte[] nameBytes = keys.get(idx).getBytes(StandardCharsets.UTF_8);
                if (batchCount > 0 && (req.size() + 2 + nameBytes.length > reqCap
                        || 2 + (batchCount + 1) * 8 > respCap)) {
                    break;
                }
                req.write(nameBytes.length & 0xFF);
                req.write((nameBytes.length >>> 8) & 0xFF);
                req.write(nameBytes, 0, nameBytes.length);
                batchCount++;
                idx++;
            }
            byte[] reqBytes = req.toByteArray();
            reqBytes[0] = (byte) (batchCount & 0xFF);
            reqBytes[1] = (byte) ((batchCount >>> 8) & 0xFF);
            byte[] resp = transceiveLocked(OP_OPERAND_READ_BATCH, reqBytes, encryptEnabled);
            if (resp.length >= 2) {
                ByteBuffer bb = ByteBuffer.wrap(resp).order(ByteOrder.LITTLE_ENDIAN);
                int respCount = bb.getShort() & 0xFFFF;
                for (int i = 0; i < respCount && bb.remaining() >= 8 && (batchStart + i) < keys.size(); i++) {
                    double val = bb.getDouble();
                    String key = keys.get(batchStart + i);
                    result.put(key, val);
                    cache.put(key, val);
                }
            }
        }
    }

    private void readSlotsLocked(List<String> keys, Map<String, Double> result) throws IOException {
        List<String> slotKeys = new ArrayList<>();
        List<Integer> slotIds = new ArrayList<>();
        for (String k : keys) {
            int sid = resolveSlotId(k);
            if (sid >= 0) {
                slotKeys.add(k);
                slotIds.add(sid);
            }
        }
        int maxPlain = v2Active ? maxV2PlaintextBytes() : MAX_PAYLOAD_BYTES;
        int respCap = v2Active ? Math.min(490, maxPlain) : 490;
        int idx = 0;
        while (idx < slotIds.size()) {
            int batchCount = 0;
            int estRespBytes = 2;
            Map<Integer, List<String>> batchMap = new LinkedHashMap<>();
            while (idx + batchCount < slotIds.size() && batchCount < MAX_SLOT_READ_BATCH) {
                int sid = slotIds.get(idx + batchCount);
                int type = (sid >>> SLOT_TYPE_SHIFT) & 0x3;
                int entryBytes = 2 + slotByteSize(type);
                if (batchCount > 0 && (estRespBytes + entryBytes > respCap
                        || 2 + (batchCount + 1) * 2 > maxPlain)) {
                    break;
                }
                estRespBytes += entryBytes;
                batchMap.computeIfAbsent(sid, ignored -> new ArrayList<>()).add(slotKeys.get(idx + batchCount));
                batchCount++;
            }
            ByteBuffer req = ByteBuffer.allocate(2 + batchCount * 2).order(ByteOrder.LITTLE_ENDIAN);
            req.putShort((short) batchCount);
            for (int i = 0; i < batchCount; i++) {
                req.putShort((short) (int) slotIds.get(idx + i));
            }
            idx += batchCount;
            byte[] resp = transceiveLocked(OP_SLOT_READ_BATCH, req.array(), encryptEnabled);
            if (resp.length < 2) continue;
            ByteBuffer bb = ByteBuffer.wrap(resp).order(ByteOrder.LITTLE_ENDIAN);
            int emitted = bb.getShort() & 0xFFFF;
            for (int i = 0; i < emitted && bb.remaining() >= 2; i++) {
                int sid = bb.getShort() & 0xFFFF;
                int type = (sid >>> SLOT_TYPE_SHIFT) & 0x3;
                int sz = slotByteSize(type);
                if (bb.remaining() < sz) break;
                double val = switch (type) {
                    case TYPE_BOOL -> (bb.get() != 0) ? 1.0 : 0.0;
                    case TYPE_INT -> (double) bb.getInt();
                    case TYPE_LONG -> (double) bb.getLong();
                    case TYPE_FLOAT -> (double) bb.getFloat();
                    default -> 0.0;
                };
                List<String> ks = batchMap.get(sid);
                if (ks != null) {
                    for (String k : ks) {
                        result.put(k, val);
                        cache.put(k, val);
                    }
                }
            }
        }
    }

    @Override
    public void writeOperand(String operandOrAddress, double value) {
        tryWriteOperand(operandOrAddress, value);
    }

    @Override
    public boolean tryWriteOperand(String operandOrAddress, double value) {
        if (operandOrAddress == null || operandOrAddress.isBlank()) return false;
        String key = operandOrAddress.trim();
        synchronized (ioLock) {
            boolean wasConnected = connected && socket != null && !socket.isClosed();
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    ensureConnectedLocked();
                    if (supportsOperandBatch) {
                        try {
                            byte[] nameBytes = key.getBytes(StandardCharsets.UTF_8);
                            ByteBuffer bb = ByteBuffer.allocate(2 + 2 + nameBytes.length + 8).order(ByteOrder.LITTLE_ENDIAN);
                            bb.putShort((short) 1);
                            bb.putShort((short) nameBytes.length);
                            bb.put(nameBytes);
                            bb.putDouble(value);
                            transceiveLocked(OP_OPERAND_WRITE_BATCH, bb.array(), encryptEnabled);
                            cache.put(key, value);
                            lastWriteError = "";
                            return true;
                        } catch (MaraProtErrorException ex) {
                            if (ex.status == 2) {
                                supportsOperandBatch = false;
                            } else {
                                lastWriteError = ex.getMessage();
                                return false;
                            }
                        }
                    }
                    int sid = resolveSlotId(key);
                    if (sid < 0) {
                        lastWriteError = "No slot mapping for '" + key + "' (load .mfl.slots)";
                        return false;
                    }
                    int type = (sid >>> SLOT_TYPE_SHIFT) & 0x3;
                    int sz = slotByteSize(type);
                    ByteBuffer bb = ByteBuffer.allocate(4 + sz).order(ByteOrder.LITTLE_ENDIAN);
                    bb.putShort((short) 1);
                    bb.putShort((short) sid);
                    switch (type) {
                        case TYPE_BOOL -> bb.put((byte) (value != 0.0 ? 1 : 0));
                        case TYPE_INT -> bb.putInt((int) Math.round(value));
                        case TYPE_LONG -> bb.putLong(Math.round(value));
                        case TYPE_FLOAT -> bb.putFloat((float) value);
                    }
                    transceiveLocked(OP_SLOT_WRITE_BATCH, bb.array(), encryptEnabled);
                    cache.put(key, value);
                    lastWriteError = "";
                    return true;
                } catch (MaraProtErrorException ex) {
                    lastWriteError = ex.getMessage();
                    return false;
                } catch (IOException ex) {
                    closeSocketLocked(ex.getMessage());
                    lastWriteError = ex.getMessage() == null ? "I/O error" : ex.getMessage();
                    if (!wasConnected || attempt > 0) {
                        return false;
                    }
                    this.lastConnectAttemptMs = 0L;
                    this.reconnectCooldownMs = RECONNECT_COOLDOWN_MS;
                }
            }
            return false;
        }
    }

    private int resolveSlotId(String key) {
        if (key == null) return -1;
        int sid = slotMap.resolve(key);
        return sid >= 0 ? sid : parseSlotId(key);
    }

    private static int parseSlotId(String key) {
        if (key == null) return -1;
        String u = key.trim().toUpperCase();
        int colon = u.indexOf(':');
        if (colon <= 0) return -1;
        String prefix = u.substring(0, colon);
        int type = switch (prefix) {
            case "BOOL" -> TYPE_BOOL;
            case "INT" -> TYPE_INT;
            case "LONG" -> TYPE_LONG;
            case "FLOAT" -> TYPE_FLOAT;
            default -> -1;
        };
        if (type < 0) return -1;
        try {
            int idx = Integer.parseInt(u.substring(colon + 1).trim());
            if (idx < 0 || idx > 0x3FFF) return -1;
            return (type << SLOT_TYPE_SHIFT) | idx;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static int slotByteSize(int type) {
        return switch (type) {
            case TYPE_BOOL -> 1;
            case TYPE_LONG -> 8;
            default -> 4;
        };
    }

    private static final class MaraProtErrorException extends IOException {
        final int status;
        MaraProtErrorException(int status, int opcode) {
            super("MaraProt error status=" + status + " (op=0x" + Integer.toHexString(opcode) + ")");
            this.status = status;
        }
    }

    public static SimStatus testConnection(String host, int port) {
        return testConnection(host, port, 1, "admin");
    }

    public static SimStatus testConnection(String host, int port, int stationId, String password) {
        try (MaraflowSimClient probe = new MaraflowSimClient(host, port, stationId, password)) {
            return probe.refreshStatus();
        }
    }

    int maxV2PlaintextBytes() {
        int mtu = (maxMtuBytes > 0) ? Math.min(maxMtuBytes, MAX_PAYLOAD_BYTES) : MAX_PAYLOAD_BYTES;
        return Math.max(0, mtu - V2_OVERHEAD_BYTES);
    }

    void setV2CounterForTest(long ctr) {
        synchronized (ioLock) {
            this.v2Ctr = ctr;
        }
    }

    long getV2CounterForTest() {
        synchronized (ioLock) {
            return this.v2Ctr;
        }
    }

    void setNextSeqIdForTest(int seqId) {
        synchronized (ioLock) {
            this.nextSeqId = seqId;
        }
    }

    boolean isV2ActiveForTest() {
        synchronized (ioLock) {
            return this.v2Active;
        }
    }

    private byte[] transceiveLocked(int opcode, byte[] payload, boolean useEncrypt) throws IOException {
        if (!useEncrypt) {
            return transceiveRawLocked(opcode, payload, false, false);
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            if (v2Active) {
                if (v2Ctr >= 0xFFFFFFFFL) {
                    authenticateLocked();
                }
                try {
                    return transceiveRawLocked(opcode, payload, true, true);
                } catch (MaraProtErrorException ex) {
                    if (ex.status == 7 && attempt == 0) {
                        authenticateLocked();
                        continue;
                    }
                    throw ex;
                }
            }
            if (sessionKey != null) {
                if (legacyEncSent && nextSeqId <= legacyLastEncSeq) {
                    authenticateLocked();
                }
                try {
                    return transceiveRawLocked(opcode, payload, true, false);
                } catch (MaraProtErrorException ex) {
                    if (ex.status == 7 && attempt == 0) {
                        authenticateLocked();
                        continue;
                    }
                    throw ex;
                }
            }
            return transceiveRawLocked(opcode, payload, false, false);
        }
        throw new IOException("Authentication failed after retry");
    }

    private byte[] transceiveRawLocked(int opcode, byte[] payload, boolean useEncrypt, boolean useV2) throws IOException {
        int seqId = nextSeqId++;
        if (nextSeqId > 0xFFFF) nextSeqId = 1;
        byte[] plain = (payload == null) ? new byte[0] : payload;
        final byte[] frame;
        long reqCtr = 0L;
        if (useEncrypt && useV2) {
            if (v2MacKey == null || v2EncKey == null) {
                throw new IOException("v2 session keys unavailable");
            }
            int limit = maxV2PlaintextBytes();
            if (plain.length > limit) {
                throw new IOException("v2 plaintext length " + plain.length + " exceeds limit " + limit);
            }
            reqCtr = v2Ctr++;
            frame = buildV2RequestFrame(stationId, seqId, opcode, reqCtr, plain, v2EncKey, v2MacKey);
        } else {
            byte[] wirePayload = plain;
            int verFlags = VERSION_1;
            if (useEncrypt && sessionKey != null) {
                wirePayload = plain.clone();
                if (wirePayload.length > 0) {
                    cryptPayload(sessionKey, seqId, DIR_REQ, wirePayload);
                }
                verFlags |= FLAG_ENCRYPTED;
                legacyEncSent = true;
                legacyLastEncSeq = seqId;
            }
            frame = encodeFrame(stationId, seqId, verFlags, opcode, wirePayload);
        }
        out.write(frame);
        out.flush();

        byte[] hdr = new byte[HEADER_BYTES];
        int state = 0;
        while (state < 2) {
            int b = in.read();
            if (b < 0) throw new IOException("Connection closed by server");
            if (state == 0 && b == MAGIC_0) {
                hdr[0] = (byte) b;
                state = 1;
            } else if (state == 1 && b == MAGIC_1) {
                hdr[1] = (byte) b;
                state = 2;
            } else {
                state = (b == MAGIC_0) ? 1 : 0;
            }
        }
        readExact(in, hdr, 2, HEADER_BYTES - 2);
        int rxVerFlags = hdr[2] & 0xFF;
        int rxSeq = (hdr[4] & 0xFF) | ((hdr[5] & 0xFF) << 8);
        int rxOp = hdr[6] & 0xFF;
        int rxStatus = hdr[7] & 0xFF;
        int rxLen = (hdr[8] & 0xFF) | ((hdr[9] & 0xFF) << 8);
        if (rxLen > 1024) throw new IOException("Invalid payload length: " + rxLen);

        byte[] fullFrame = new byte[HEADER_BYTES + rxLen + CRC_BYTES];
        System.arraycopy(hdr, 0, fullFrame, 0, HEADER_BYTES);
        readExact(in, fullFrame, HEADER_BYTES, rxLen + CRC_BYTES);

        int crcCalc = calcCrc16(fullFrame, HEADER_BYTES + rxLen);
        int crcRx = (fullFrame[HEADER_BYTES + rxLen] & 0xFF) | ((fullFrame[HEADER_BYTES + rxLen + 1] & 0xFF) << 8);
        if (crcCalc != crcRx) throw new IOException("CRC mismatch on MaraProt response");
        if ((rxVerFlags & FLAG_RESPONSE) == 0 || rxSeq != seqId || rxOp != opcode) {
            throw new IOException("Unexpected MaraProt response header");
        }

        if (useEncrypt && useV2) {
            if ((rxVerFlags & FLAG_MAC) == 0) {
                if (rxStatus != 0) {
                    throw new MaraProtErrorException(rxStatus, opcode);
                }
                throw new IOException("Expected authenticated v2 response");
            }
            byte[] respPlain = parseAndVerifyV2ResponseFrame(fullFrame, reqCtr, v2EncKey, v2MacKey);
            if (rxStatus != 0) {
                throw new MaraProtErrorException(rxStatus, opcode);
            }
            return respPlain;
        }

        if ((rxVerFlags & FLAG_MAC) != 0) {
            throw new IOException("Unexpected v2 MAC flag on non-v2 response");
        }
        if (rxStatus != 0) {
            throw new MaraProtErrorException(rxStatus, opcode);
        }

        byte[] respPayload = new byte[rxLen];
        if (rxLen > 0) System.arraycopy(fullFrame, HEADER_BYTES, respPayload, 0, rxLen);
        if ((rxVerFlags & FLAG_ENCRYPTED) != 0 && sessionKey != null && rxLen > 0) {
            cryptPayload(sessionKey, rxSeq, DIR_RESP, respPayload);
        }
        return respPayload;
    }

    static byte[] deriveSessionKey(byte[] passwordUtf8, byte[] challenge) throws IOException {
        return sha256Two(passwordUtf8, challenge);
    }

    static byte[] computeAuthProof(byte[] sessionKey, byte[] challenge) throws IOException {
        return sha256Two(sessionKey, challenge);
    }

    static byte[] deriveV2MacKey(byte[] sessionKey) throws IOException {
        return hmacSha256(sessionKey, LABEL_MAC_V2);
    }

    static byte[] deriveV2EncKey(byte[] sessionKey) throws IOException {
        return hmacSha256(sessionKey, LABEL_ENC_V2);
    }

    static byte[] buildV2RequestFrame(int stationId, int seqId, int opcode, long ctr,
                                      byte[] plaintext, byte[] encKey, byte[] macKey) throws IOException {
        return buildV2Frame(stationId, seqId, VERSION_1 | FLAG_MAC, opcode, 0, ctr, DIR_REQ, plaintext, encKey, macKey);
    }

    static byte[] buildV2Frame(int stationId, int seqId, int verFlags, int opcode, int status, long ctr, int dir,
                               byte[] plaintext, byte[] encKey, byte[] macKey) throws IOException {
        byte[] plain = (plaintext == null) ? new byte[0] : plaintext;
        int wireLen = V2_OVERHEAD_BYTES + plain.length;
        byte[] hdr10 = new byte[HEADER_BYTES];
        hdr10[0] = (byte) MAGIC_0;
        hdr10[1] = (byte) MAGIC_1;
        hdr10[2] = (byte) (verFlags & 0xFF);
        hdr10[3] = (byte) (stationId & 0xFF);
        hdr10[4] = (byte) (seqId & 0xFF);
        hdr10[5] = (byte) ((seqId >>> 8) & 0xFF);
        hdr10[6] = (byte) (opcode & 0xFF);
        hdr10[7] = (byte) (status & 0xFF);
        hdr10[8] = (byte) (wireLen & 0xFF);
        hdr10[9] = (byte) ((wireLen >>> 8) & 0xFF);

        byte[] ctr4 = writeU32Le(ctr);
        byte[] cipher = plain.clone();
        if (cipher.length > 0) {
            cryptV2(encKey, dir, ctr, cipher);
        }
        byte[] tag = computeTagV2(macKey, dir, hdr10, ctr4, cipher);

        byte[] wirePayload = new byte[wireLen];
        System.arraycopy(ctr4, 0, wirePayload, 0, V2_CTR_BYTES);
        if (cipher.length > 0) {
            System.arraycopy(cipher, 0, wirePayload, V2_CTR_BYTES, cipher.length);
        }
        System.arraycopy(tag, 0, wirePayload, V2_CTR_BYTES + cipher.length, V2_TAG_BYTES);
        return encodeFrameWithStatus(hdr10, wirePayload);
    }

    static byte[] parseAndVerifyV2ResponseFrame(byte[] fullFrame, long expectedCtr,
                                                byte[] encKey, byte[] macKey) throws IOException {
        if (fullFrame == null || fullFrame.length < HEADER_BYTES + V2_OVERHEAD_BYTES + CRC_BYTES) {
            throw new IOException("Truncated v2 response frame");
        }
        int rxVerFlags = fullFrame[2] & 0xFF;
        if ((rxVerFlags & FLAG_MAC) == 0 || (rxVerFlags & FLAG_ENCRYPTED) != 0) {
            throw new IOException("Invalid v2 response flags: 0x" + Integer.toHexString(rxVerFlags));
        }
        int rxLen = (fullFrame[8] & 0xFF) | ((fullFrame[9] & 0xFF) << 8);
        if (rxLen < V2_OVERHEAD_BYTES || fullFrame.length < HEADER_BYTES + rxLen + CRC_BYTES) {
            throw new IOException("Invalid v2 payload length: " + rxLen);
        }
        int crcCalc = calcCrc16(fullFrame, HEADER_BYTES + rxLen);
        int crcRx = (fullFrame[HEADER_BYTES + rxLen] & 0xFF) | ((fullFrame[HEADER_BYTES + rxLen + 1] & 0xFF) << 8);
        if (crcCalc != crcRx) {
            throw new IOException("CRC mismatch on v2 response");
        }
        long rxCtr = (fullFrame[HEADER_BYTES] & 0xFFL)
                | ((fullFrame[HEADER_BYTES + 1] & 0xFFL) << 8)
                | ((fullFrame[HEADER_BYTES + 2] & 0xFFL) << 16)
                | ((fullFrame[HEADER_BYTES + 3] & 0xFFL) << 24);
        if (rxCtr != expectedCtr) {
            throw new IOException("v2 counter mismatch: expected " + expectedCtr + ", got " + rxCtr);
        }
        int plainLen = rxLen - V2_OVERHEAD_BYTES;
        byte[] hdr10 = Arrays.copyOf(fullFrame, HEADER_BYTES);
        byte[] ctr4 = Arrays.copyOfRange(fullFrame, HEADER_BYTES, HEADER_BYTES + V2_CTR_BYTES);
        byte[] cipher = Arrays.copyOfRange(fullFrame, HEADER_BYTES + V2_CTR_BYTES, HEADER_BYTES + V2_CTR_BYTES + plainLen);
        byte[] rxTag = Arrays.copyOfRange(fullFrame, HEADER_BYTES + V2_CTR_BYTES + plainLen, HEADER_BYTES + rxLen);
        byte[] expectedTag = computeTagV2(macKey, DIR_RESP, hdr10, ctr4, cipher);
        if (!MessageDigest.isEqual(expectedTag, rxTag)) {
            throw new IOException("Invalid v2 MAC tag on response");
        }
        if (plainLen > 0) {
            cryptV2(encKey, DIR_RESP, rxCtr, cipher);
        }
        return cipher;
    }

    private static byte[] encodeFrameWithStatus(byte[] hdr10, byte[] payload) {
        int pLen = (payload != null) ? payload.length : 0;
        byte[] frame = new byte[HEADER_BYTES + pLen + CRC_BYTES];
        System.arraycopy(hdr10, 0, frame, 0, HEADER_BYTES);
        if (pLen > 0) {
            System.arraycopy(payload, 0, frame, HEADER_BYTES, pLen);
        }
        int crc = calcCrc16(frame, HEADER_BYTES + pLen);
        frame[HEADER_BYTES + pLen] = (byte) (crc & 0xFF);
        frame[HEADER_BYTES + pLen + 1] = (byte) ((crc >>> 8) & 0xFF);
        return frame;
    }

    private static byte[] writeU32Le(long v) {
        return new byte[]{
                (byte) (v & 0xFF),
                (byte) ((v >>> 8) & 0xFF),
                (byte) ((v >>> 16) & 0xFF),
                (byte) ((v >>> 24) & 0xFF)
        };
    }

    static byte[] hmacSha256(byte[] key, byte[]... parts) throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            for (byte[] part : parts) {
                if (part != null && part.length > 0) {
                    mac.update(part);
                }
            }
            return mac.doFinal();
        } catch (GeneralSecurityException e) {
            throw new IOException("HmacSHA256 unavailable", e);
        }
    }

    static void cryptV2(byte[] encKey, int dir, long ctr, byte[] data) throws IOException {
        byte[] msg = new byte[7];
        msg[0] = (byte) (dir & 0xFF);
        msg[1] = (byte) (ctr & 0xFF);
        msg[2] = (byte) ((ctr >>> 8) & 0xFF);
        msg[3] = (byte) ((ctr >>> 16) & 0xFF);
        msg[4] = (byte) ((ctr >>> 24) & 0xFF);
        int off = 0;
        int blk = 0;
        while (off < data.length) {
            msg[5] = (byte) (blk & 0xFF);
            msg[6] = (byte) ((blk >>> 8) & 0xFF);
            blk++;
            byte[] ks = hmacSha256(encKey, msg);
            for (int i = 0; i < 32 && off < data.length; i++, off++) {
                data[off] ^= ks[i];
            }
        }
    }

    static byte[] computeTagV2(byte[] macKey, int dir, byte[] hdr10, byte[] ctr4, byte[] cipher) throws IOException {
        byte[] full = hmacSha256(macKey, new byte[]{(byte) (dir & 0xFF)}, hdr10, ctr4, cipher);
        return Arrays.copyOf(full, V2_TAG_BYTES);
    }

    private static void readExact(InputStream in, byte[] buf, int off, int len) throws IOException {
        int read = 0;
        while (read < len) {
            int n = in.read(buf, off + read, len - read);
            if (n < 0) throw new IOException("Connection closed");
            read += n;
        }
    }

    private static byte[] encodeFrame(int stationId, int seqId, int verFlags, int opcode, byte[] payload) {
        int pLen = (payload != null) ? payload.length : 0;
        byte[] frame = new byte[HEADER_BYTES + pLen + CRC_BYTES];
        frame[0] = (byte) MAGIC_0;
        frame[1] = (byte) MAGIC_1;
        frame[2] = (byte) (verFlags & 0xFF);
        frame[3] = (byte) (stationId & 0xFF);
        frame[4] = (byte) (seqId & 0xFF);
        frame[5] = (byte) ((seqId >>> 8) & 0xFF);
        frame[6] = (byte) (opcode & 0xFF);
        frame[7] = 0;
        frame[8] = (byte) (pLen & 0xFF);
        frame[9] = (byte) ((pLen >>> 8) & 0xFF);
        if (pLen > 0) {
            System.arraycopy(payload, 0, frame, HEADER_BYTES, pLen);
        }
        int crc = calcCrc16(frame, HEADER_BYTES + pLen);
        frame[HEADER_BYTES + pLen] = (byte) (crc & 0xFF);
        frame[HEADER_BYTES + pLen + 1] = (byte) ((crc >>> 8) & 0xFF);
        return frame;
    }

    private static int calcCrc16(byte[] data, int len) {
        int crc = 0xFFFF;
        for (int i = 0; i < len; i++) {
            crc ^= (data[i] & 0xFF) << 8;
            for (int bit = 0; bit < 8; bit++) {
                if ((crc & 0x8000) != 0) crc = ((crc << 1) ^ 0x1021) & 0xFFFF;
                else crc = (crc << 1) & 0xFFFF;
            }
        }
        return crc;
    }

    private static byte[] sha256Two(byte[] a, byte[] b) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            if (a != null && a.length > 0) md.update(a);
            if (b != null && b.length > 0) md.update(b);
            return md.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
    }

    private static void cryptPayload(byte[] key, int seqId, int dir, byte[] data) throws IOException {
        byte[] iv = new byte[]{(byte) (seqId & 0xFF), (byte) ((seqId >>> 8) & 0xFF), (byte) (dir & 0xFF), 0};
        int offset = 0;
        int blk = 0;
        while (offset < data.length) {
            iv[3] = (byte) (blk++ & 0xFF);
            byte[] stream = sha256Two(key, iv);
            for (int i = 0; i < 32 && offset < data.length; i++, offset++) {
                data[offset] ^= stream[i];
            }
        }
    }
}
