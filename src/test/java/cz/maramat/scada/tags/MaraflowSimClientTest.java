package cz.maramat.scada.tags;

import cz.maramat.scada.web.HmiSlotMap;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MaraflowSimClientTest {

    @Test
    void connectsAuthenticatesReadsWritesAndControlsOverMaraProt() throws Exception {
        Map<String, Double> tags = new ConcurrentHashMap<>();
        tags.put("DI0", 1.0);
        tags.put("TankLevel", 42.5);
        AtomicBoolean running = new AtomicBoolean(true);

        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            int port = ss.getLocalPort();
            Thread serverThread = Thread.ofVirtual().start(() -> {
                try (Socket s = ss.accept();
                     InputStream in = s.getInputStream();
                     OutputStream out = s.getOutputStream()) {
                    while (running.get()) {
                        byte[] hdr = in.readNBytes(10);
                        if (hdr.length < 10) break;
                        int seq = (hdr[4] & 0xFF) | ((hdr[5] & 0xFF) << 8);
                        int op = hdr[6] & 0xFF;
                        int len = (hdr[8] & 0xFF) | ((hdr[9] & 0xFF) << 8);
                        byte[] payload = in.readNBytes(len);
                        in.readNBytes(2); // crc

                        byte[] resp = switch (op) {
                            case MaraflowSimClient.OP_AUTH_CHALLENGE -> new byte[17]; // authRequired=0
                            case MaraflowSimClient.OP_GET_INFO -> new byte[44];
                            case MaraflowSimClient.OP_VM_STATUS -> new byte[32];
                            case MaraflowSimClient.OP_VM_CONTROL -> new byte[]{1, 0};
                            case MaraflowSimClient.OP_OPERAND_WRITE_BATCH -> {
                                ByteBuffer bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
                                bb.getShort(); // count
                                int nLen = bb.getShort() & 0xFFFF;
                                byte[] nb = new byte[nLen];
                                bb.get(nb);
                                tags.put(new String(nb, StandardCharsets.UTF_8), bb.getDouble());
                                yield new byte[]{1, 0};
                            }
                            case MaraflowSimClient.OP_OPERAND_READ_BATCH -> {
                                ByteBuffer bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
                                int count = bb.getShort() & 0xFFFF;
                                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                                bos.write(count & 0xFF);
                                bos.write((count >>> 8) & 0xFF);
                                for (int i = 0; i < count; i++) {
                                    int nLen = bb.getShort() & 0xFFFF;
                                    byte[] nb = new byte[nLen];
                                    bb.get(nb);
                                    double v = tags.getOrDefault(new String(nb, StandardCharsets.UTF_8), 0.0);
                                    byte[] vb = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putDouble(v).array();
                                    bos.write(vb, 0, 8);
                                }
                                yield bos.toByteArray();
                            }
                            default -> new byte[0];
                        };
                        out.write(buildResp(seq, op, resp));
                        out.flush();
                    }
                } catch (IOException ignored) {
                }
            });

            try (MaraflowSimClient client = new MaraflowSimClient("127.0.0.1", port, 1, "admin")) {
                MaraflowSimClient.SimStatus st = client.refreshStatus();
                assertTrue(st.online());

                Map<String, Double> read = client.readOperands(List.of("DI0", "TankLevel"));
                assertEquals(1.0, read.get("DI0"));
                assertEquals(42.5, read.get("TankLevel"));

                client.writeOperand("TankLevel", 88.0);
                assertEquals(88.0, tags.get("TankLevel"));
            } finally {
                running.set(false);
                serverThread.interrupt();
            }
        }

        MaraflowSimClient.SimStatus offline = MaraflowSimClient.testConnection("127.0.0.1", 1, 1, "admin");
        assertFalse(offline.online());
    }

    @Test
    void fallsBackToSlotReadWriteOnPhysicalPlc() throws Exception {
        Map<Integer, Integer> intSlots = new ConcurrentHashMap<>();
        intSlots.put((1 << 14) | 3, 77);
        AtomicBoolean running = new AtomicBoolean(true);

        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            int port = ss.getLocalPort();
            Thread serverThread = Thread.ofVirtual().start(() -> {
                try (Socket s = ss.accept();
                     InputStream in = s.getInputStream();
                     OutputStream out = s.getOutputStream()) {
                    while (running.get()) {
                        byte[] hdr = in.readNBytes(10);
                        if (hdr.length < 10) break;
                        int seq = (hdr[4] & 0xFF) | ((hdr[5] & 0xFF) << 8);
                        int op = hdr[6] & 0xFF;
                        int len = (hdr[8] & 0xFF) | ((hdr[9] & 0xFF) << 8);
                        byte[] payload = in.readNBytes(len);
                        in.readNBytes(2);

                        int status = 0;
                        byte[] resp = switch (op) {
                            case MaraflowSimClient.OP_AUTH_CHALLENGE -> new byte[17];
                            case MaraflowSimClient.OP_GET_INFO -> {
                                byte[] info = new byte[44];
                                byte[] name = "F407PLC".getBytes(StandardCharsets.US_ASCII);
                                System.arraycopy(name, 0, info, 20, name.length);
                                yield info;
                            }
                            case MaraflowSimClient.OP_VM_STATUS -> new byte[32];
                            case MaraflowSimClient.OP_SLOT_READ_BATCH -> {
                                ByteBuffer bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
                                int count = bb.getShort() & 0xFFFF;
                                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                                bos.write(count & 0xFF);
                                bos.write((count >>> 8) & 0xFF);
                                for (int i = 0; i < count; i++) {
                                    int sid = bb.getShort() & 0xFFFF;
                                    int val = intSlots.getOrDefault(sid, 0);
                                    byte[] entry = ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN)
                                            .putShort((short) sid).putInt(val).array();
                                    bos.write(entry);
                                }
                                yield bos.toByteArray();
                            }
                            case MaraflowSimClient.OP_SLOT_WRITE_BATCH -> {
                                ByteBuffer bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
                                bb.getShort();
                                int sid = bb.getShort() & 0xFFFF;
                                int val = bb.getInt();
                                intSlots.put(sid, val);
                                yield new byte[]{1, 0};
                            }
                            default -> {
                                status = 2; // ERR_OPCODE
                                yield new byte[0];
                            }
                        };
                        byte[] frame = buildResp(seq, op, resp);
                        frame[7] = (byte) status;
                        int crc = 0xFFFF;
                        for (int i = 0; i < 10 + resp.length; i++) {
                            crc ^= (frame[i] & 0xFF) << 8;
                            for (int b = 0; b < 8; b++) {
                                crc = ((crc & 0x8000) != 0) ? ((crc << 1) ^ 0x1021) & 0xFFFF : (crc << 1) & 0xFFFF;
                            }
                        }
                        frame[10 + resp.length] = (byte) (crc & 0xFF);
                        frame[11 + resp.length] = (byte) ((crc >>> 8) & 0xFF);
                        out.write(frame);
                        out.flush();
                    }
                } catch (IOException ignored) {
                }
            });

            try (MaraflowSimClient client = new MaraflowSimClient("127.0.0.1", port, 1, "admin")) {
                MaraflowSimClient.SimStatus st = client.refreshStatus();
                assertTrue(st.online());
                assertEquals("F407PLC", st.projectName());

                Map<String, Double> read = client.readOperands(List.of("INT:3", "SymbolicIgnored"));
                assertEquals(77.0, read.get("INT:3"));
                assertTrue(client.isOnline());

                client.writeOperand("INT:3", 123.0);
                assertEquals(123, intSlots.get((1 << 14) | 3));
                assertTrue(client.isOnline());

                // C1: symbolic name resolved via HmiSlotMap
                java.util.Properties p = new java.util.Properties();
                p.setProperty("slot.MotorCmd", "INT:3");
                client.setSlotMap(HmiSlotMap.fromProperties(p));
                Map<String, Double> symRead = client.readOperands(List.of("MotorCmd"));
                assertEquals(123.0, symRead.get("MotorCmd"));
                assertTrue(client.tryWriteOperand("MotorCmd", 456.0));
                assertEquals(456, intSlots.get((1 << 14) | 3));
                assertFalse(client.tryWriteOperand("NoSuchTag", 1.0));
                assertTrue(client.isOnline());
            } finally {
                running.set(false);
                serverThread.interrupt();
            }
        }
    }

    @Test
    void v2FixedTestVectorsByteForByte() throws Exception {
        HexFormat hex = HexFormat.of();

        // Vector 1: Key Derivation & Login Proof
        byte[] pw = "testpass".getBytes(StandardCharsets.UTF_8);
        byte[] challenge = hex.parseHex("000102030405060708090a0b0c0d0e0f");
        byte[] sessionKey = MaraflowSimClient.deriveSessionKey(pw, challenge);
        byte[] proof = MaraflowSimClient.computeAuthProof(sessionKey, challenge);
        byte[] macKey = MaraflowSimClient.deriveV2MacKey(sessionKey);
        byte[] encKey = MaraflowSimClient.deriveV2EncKey(sessionKey);

        assertEquals("1f56a75c91009b16111eb91ca00be4768798d7855155883e634915a585723441", hex.formatHex(sessionKey));
        assertEquals("aef5e987bf1c74a9bb85609287278c163003436781bee937a282828efeb84371", hex.formatHex(proof));
        assertEquals("fdaafe9d0c422c17cfbf763df6de6c267a0ff3a747f962688ff1959228306445", hex.formatHex(macKey));
        assertEquals("8e3497237738d9ada3bd859fe7fa19f1f279eaa49b443f35fa388359ce49c4eb", hex.formatHex(encKey));

        // Vector 2: Single-Block Request & Response (VM_CONTROL, START)
        byte[] req2 = MaraflowSimClient.buildV2RequestFrame(
                0x01, 0x002A, MaraflowSimClient.OP_VM_CONTROL, 1L,
                new byte[]{0x01}, encKey, macKey);
        assertEquals("4d5018012a0011001500010000004be0bf50bc4a8ef1aa9770c60f27c57bee09c2", hex.formatHex(req2));

        byte[] resp2Frame = hex.parseHex("4d5019012a0011001600010000006d0533cacc9fdbf46b7fa1ec2c2dff9271bb175d");
        byte[] resp2Plain = MaraflowSimClient.parseAndVerifyV2ResponseFrame(resp2Frame, 1L, encKey, macKey);
        assertArrayEquals(new byte[]{0x01, 0x00}, resp2Plain);

        // Vector 3: Multi-Block Request & Response (SLOT_WRITE_BATCH, 38-byte plaintext)
        byte[] req3Plain = hex.parseHex(
                "0600000044332211010045332211020046332211030047332211040048332211050049332211");
        byte[] req3 = MaraflowSimClient.buildV2RequestFrame(
                0x01, 0x002B, MaraflowSimClient.OP_SLOT_WRITE_BATCH, 2L,
                req3Plain, encKey, macKey);
        assertEquals(
                "4d5018012b0033003a00020000001735930e2c5b17a9455788b18333820edddadd74bd2ff6ebc6ba29708a6834068ae2104403fb8c381cce94c6ab11f310fb09f9ec4b850500",
                hex.formatHex(req3));

        byte[] resp3Frame = hex.parseHex("4d5019012b0033001600020000003cefded6ac2255325978ce936e1017c509a001f2");
        byte[] resp3Plain = MaraflowSimClient.parseAndVerifyV2ResponseFrame(resp3Frame, 2L, encKey, macKey);
        assertArrayEquals(new byte[]{0x06, 0x00}, resp3Plain);

        // Bad MAC tag must throw IOException
        byte[] badTagResp = resp3Frame.clone();
        badTagResp[badTagResp.length - 3] ^= 0x01;
        fixCrc(badTagResp);
        assertThrows(IOException.class,
                () -> MaraflowSimClient.parseAndVerifyV2ResponseFrame(badTagResp, 2L, encKey, macKey));
    }

    @Test
    void v2SessionAuthenticatesEnforcesBatchLimitsAndReloginsBeforeCounterExhaustion() throws Exception {
        Map<Integer, Integer> intSlots = new ConcurrentHashMap<>();
        for (int i = 0; i < 120; i++) {
            intSlots.put((1 << 14) | i, i * 10);
        }
        byte[] challenge = new byte[]{0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15};
        byte[] pwBytes = "secret".getBytes(StandardCharsets.UTF_8);
        AtomicInteger authVerifyCount = new AtomicInteger();
        AtomicInteger maxPlainSeen = new AtomicInteger();
        List<Long> observedCtrs = new ArrayList<>();
        AtomicBoolean running = new AtomicBoolean(true);

        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            int port = ss.getLocalPort();
            Thread serverThread = Thread.ofVirtual().start(() -> {
                try (Socket s = ss.accept();
                     InputStream in = s.getInputStream();
                     OutputStream out = s.getOutputStream()) {
                    boolean authValid = false;
                    boolean v2 = false;
                    byte[] macKey = null;
                    byte[] encKey = null;
                    long lastCtr = 0;

                    while (running.get()) {
                        byte[] hdr = in.readNBytes(10);
                        if (hdr.length < 10) break;
                        int verFlags = hdr[2] & 0xFF;
                        int seq = (hdr[4] & 0xFF) | ((hdr[5] & 0xFF) << 8);
                        int op = hdr[6] & 0xFF;
                        int len = (hdr[8] & 0xFF) | ((hdr[9] & 0xFF) << 8);
                        byte[] payload = in.readNBytes(len);
                        in.readNBytes(2);

                        boolean reqV2 = (verFlags & MaraflowSimClient.FLAG_MAC) != 0;
                        long reqCtr = 0;
                        if (reqV2) {
                            assertTrue(v2 && authValid);
                            assertTrue(len >= MaraflowSimClient.V2_OVERHEAD_BYTES);
                            reqCtr = (payload[0] & 0xFFL) | ((payload[1] & 0xFFL) << 8)
                                    | ((payload[2] & 0xFFL) << 16) | ((payload[3] & 0xFFL) << 24);
                            int plainLen = len - MaraflowSimClient.V2_OVERHEAD_BYTES;
                            assertTrue(plainLen <= MaraflowSimClient.V2_MAX_PLAINTEXT_BYTES,
                                    "v2 plaintext exceeded 500 bytes: " + plainLen);
                            maxPlainSeen.accumulateAndGet(plainLen, Math::max);

                            byte[] ctr4 = Arrays.copyOfRange(payload, 0, 4);
                            byte[] cipher = Arrays.copyOfRange(payload, 4, 4 + plainLen);
                            byte[] rxTag = Arrays.copyOfRange(payload, 4 + plainLen, len);
                            byte[] expTag = MaraflowSimClient.computeTagV2(macKey, 0x01, hdr, ctr4, cipher);
                            assertTrue(MessageDigest.isEqual(expTag, rxTag));
                            assertTrue(reqCtr > lastCtr, "ctr must strictly increase");
                            lastCtr = reqCtr;
                            observedCtrs.add(reqCtr);
                            if (plainLen > 0) {
                                MaraflowSimClient.cryptV2(encKey, 0x01, reqCtr, cipher);
                            }
                            payload = cipher;
                        }

                        int status = 0;
                        byte[] resp;
                        if (op == MaraflowSimClient.OP_GET_INFO) {
                            resp = buildGetInfo48("F407PLC", 520, MaraflowSimClient.CAP_MAC_FRAMING);
                        } else if (op == MaraflowSimClient.OP_AUTH_CHALLENGE) {
                            resp = new byte[17];
                            resp[0] = 1;
                            System.arraycopy(challenge, 0, resp, 1, 16);
                        } else if (op == MaraflowSimClient.OP_AUTH_VERIFY) {
                            assertEquals(33, payload.length);
                            assertEquals(0x01, payload[32]);
                            byte[] sk = MaraflowSimClient.deriveSessionKey(pwBytes, challenge);
                            byte[] expectedProof = MaraflowSimClient.computeAuthProof(sk, challenge);
                            assertArrayEquals(expectedProof, Arrays.copyOf(payload, 32));
                            macKey = MaraflowSimClient.deriveV2MacKey(sk);
                            encKey = MaraflowSimClient.deriveV2EncKey(sk);
                            authValid = true;
                            v2 = true;
                            lastCtr = 0;
                            authVerifyCount.incrementAndGet();
                            resp = new byte[]{1, 1};
                        } else if (op == MaraflowSimClient.OP_VM_STATUS) {
                            resp = new byte[32];
                            resp[0] = 1;
                        } else if (op == MaraflowSimClient.OP_SLOT_READ_BATCH) {
                            ByteBuffer bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
                            int count = bb.getShort() & 0xFFFF;
                            ByteArrayOutputStream bos = new ByteArrayOutputStream();
                            bos.write(count & 0xFF);
                            bos.write((count >>> 8) & 0xFF);
                            for (int i = 0; i < count; i++) {
                                int sid = bb.getShort() & 0xFFFF;
                                int val = intSlots.getOrDefault(sid, 0);
                                bos.writeBytes(ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN)
                                        .putShort((short) sid).putInt(val).array());
                            }
                            resp = bos.toByteArray();
                            assertTrue(resp.length <= MaraflowSimClient.V2_MAX_PLAINTEXT_BYTES);
                        } else if (op == MaraflowSimClient.OP_SLOT_WRITE_BATCH) {
                            ByteBuffer bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
                            bb.getShort();
                            int sid = bb.getShort() & 0xFFFF;
                            intSlots.put(sid, bb.getInt());
                            resp = new byte[]{1, 0};
                        } else {
                            status = 2;
                            resp = new byte[0];
                        }

                        if (reqV2) {
                            out.write(MaraflowSimClient.buildV2Frame(
                                    1, seq, MaraflowSimClient.VERSION_1 | MaraflowSimClient.FLAG_RESPONSE | MaraflowSimClient.FLAG_MAC,
                                    op, status, reqCtr, 0x02, resp, encKey, macKey));
                        } else {
                            byte[] frame = buildResp(seq, op, resp);
                            frame[7] = (byte) status;
                            fixCrc(frame);
                            out.write(frame);
                        }
                        out.flush();
                    }
                } catch (IOException ignored) {
                }
            });

            try (MaraflowSimClient client = new MaraflowSimClient("127.0.0.1", port, 1, "secret")) {
                MaraflowSimClient.SimStatus st = client.refreshStatus();
                assertTrue(st.online());
                assertTrue(client.isV2ActiveForTest());
                assertEquals(1, authVerifyCount.get());

                List<String> manyKeys = new ArrayList<>();
                for (int i = 0; i < 120; i++) manyKeys.add("INT:" + i);
                Map<String, Double> vals = client.readOperands(manyKeys);
                assertEquals(120, vals.size());
                assertEquals(1190.0, vals.get("INT:119"));
                assertTrue(maxPlainSeen.get() <= MaraflowSimClient.V2_MAX_PLAINTEXT_BYTES);

                assertTrue(client.tryWriteOperand("INT:5", 999.0));
                assertEquals(999, intSlots.get((1 << 14) | 5));

                // Approach 32-bit counter limit: 0xFFFFFFFE succeeds, next request re-authenticates to ctr=1
                client.setV2CounterForTest(0xFFFFFFFEL);
                assertTrue(client.tryWriteOperand("INT:6", 123.0));
                assertEquals(0xFFFFFFFEL, observedCtrs.getLast());
                assertEquals(0xFFFFFFFFL, client.getV2CounterForTest());

                assertTrue(client.tryWriteOperand("INT:7", 456.0));
                assertEquals(2, authVerifyCount.get());
                assertEquals(1L, observedCtrs.getLast());
                assertEquals(2L, client.getV2CounterForTest());
                assertEquals(456, intSlots.get((1 << 14) | 7));
            } finally {
                running.set(false);
                serverThread.interrupt();
            }
        }
    }

    @Test
    void v2BadMacTagCausesDisconnectAndReconnect() throws Exception {
        byte[] challenge = new byte[]{10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25};
        byte[] pwBytes = "admin".getBytes(StandardCharsets.UTF_8);
        AtomicInteger connectionCount = new AtomicInteger();
        AtomicBoolean corruptNextTag = new AtomicBoolean(false);
        AtomicBoolean running = new AtomicBoolean(true);

        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            int port = ss.getLocalPort();
            Thread serverThread = Thread.ofVirtual().start(() -> {
                while (running.get()) {
                    try (Socket s = ss.accept();
                         InputStream in = s.getInputStream();
                         OutputStream out = s.getOutputStream()) {
                        connectionCount.incrementAndGet();
                        byte[] macKey = null;
                        byte[] encKey = null;
                        while (running.get()) {
                            byte[] hdr = in.readNBytes(10);
                            if (hdr.length < 10) break;
                            int verFlags = hdr[2] & 0xFF;
                            int seq = (hdr[4] & 0xFF) | ((hdr[5] & 0xFF) << 8);
                            int op = hdr[6] & 0xFF;
                            int len = (hdr[8] & 0xFF) | ((hdr[9] & 0xFF) << 8);
                            byte[] payload = in.readNBytes(len);
                            in.readNBytes(2);

                            boolean reqV2 = (verFlags & MaraflowSimClient.FLAG_MAC) != 0;
                            long reqCtr = 0;
                            if (reqV2) {
                                reqCtr = (payload[0] & 0xFFL) | ((payload[1] & 0xFFL) << 8)
                                        | ((payload[2] & 0xFFL) << 16) | ((payload[3] & 0xFFL) << 24);
                                int plainLen = len - MaraflowSimClient.V2_OVERHEAD_BYTES;
                                byte[] cipher = Arrays.copyOfRange(payload, 4, 4 + plainLen);
                                if (plainLen > 0) MaraflowSimClient.cryptV2(encKey, 0x01, reqCtr, cipher);
                                payload = cipher;
                            }

                            byte[] resp = switch (op) {
                                case MaraflowSimClient.OP_GET_INFO -> buildGetInfo48("F407PLC", 520, MaraflowSimClient.CAP_MAC_FRAMING);
                                case MaraflowSimClient.OP_AUTH_CHALLENGE -> {
                                    byte[] c = new byte[17];
                                    c[0] = 1;
                                    System.arraycopy(challenge, 0, c, 1, 16);
                                    yield c;
                                }
                                case MaraflowSimClient.OP_AUTH_VERIFY -> {
                                    byte[] sk = MaraflowSimClient.deriveSessionKey(pwBytes, challenge);
                                    macKey = MaraflowSimClient.deriveV2MacKey(sk);
                                    encKey = MaraflowSimClient.deriveV2EncKey(sk);
                                    yield new byte[]{1, 1};
                                }
                                case MaraflowSimClient.OP_VM_STATUS -> new byte[]{1, 0};
                                case MaraflowSimClient.OP_SLOT_WRITE_BATCH -> new byte[]{1, 0};
                                default -> new byte[0];
                            };

                            if (reqV2) {
                                byte[] frame = MaraflowSimClient.buildV2Frame(
                                        1, seq, MaraflowSimClient.VERSION_1 | MaraflowSimClient.FLAG_RESPONSE | MaraflowSimClient.FLAG_MAC,
                                        op, 0, reqCtr, 0x02, resp, encKey, macKey);
                                if (op == MaraflowSimClient.OP_VM_STATUS && corruptNextTag.compareAndSet(true, false)) {
                                    frame[frame.length - 3] ^= 0x55;
                                    fixCrc(frame);
                                }
                                out.write(frame);
                            } else {
                                out.write(buildResp(seq, op, resp));
                            }
                            out.flush();
                        }
                    } catch (IOException ignored) {
                    }
                }
            });

            try (MaraflowSimClient client = new MaraflowSimClient("127.0.0.1", port, 1, "admin")) {
                assertTrue(client.refreshStatus().online());
                assertEquals(1, connectionCount.get());

                // Corrupt tag on next VM_STATUS -> IOException -> client disconnects
                corruptNextTag.set(true);
                MaraflowSimClient.SimStatus failed = client.refreshStatus();
                assertFalse(failed.online());
                assertFalse(client.isOnline());
                assertTrue(failed.errorMessage().contains("MAC tag"));

                // Next call reconnects on a fresh TCP connection and succeeds
                MaraflowSimClient.SimStatus recovered = client.refreshStatus();
                assertTrue(recovered.online());
                assertEquals(2, connectionCount.get());
            } finally {
                running.set(false);
                serverThread.interrupt();
            }
        }
    }

    @Test
    void legacySessionReAuthenticatesOnErrAuthAndSeqWrap() throws Exception {
        Map<Integer, Integer> intSlots = new ConcurrentHashMap<>();
        intSlots.put((1 << 14) | 1, 10);
        byte[] pwBytes = "legacy".getBytes(StandardCharsets.UTF_8);
        AtomicInteger authCount = new AtomicInteger();
        AtomicBoolean forceErrAuthOnce = new AtomicBoolean(false);
        AtomicBoolean running = new AtomicBoolean(true);

        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            int port = ss.getLocalPort();
            Thread serverThread = Thread.ofVirtual().start(() -> {
                try (Socket s = ss.accept();
                     InputStream in = s.getInputStream();
                     OutputStream out = s.getOutputStream()) {
                    byte[] challenge = new byte[16];
                    byte[] sessionKey = null;
                    boolean authValid = false;
                    boolean encSeen = false;
                    int lastEncSeq = 0;

                    while (running.get()) {
                        byte[] hdr = in.readNBytes(10);
                        if (hdr.length < 10) break;
                        int verFlags = hdr[2] & 0xFF;
                        int seq = (hdr[4] & 0xFF) | ((hdr[5] & 0xFF) << 8);
                        int op = hdr[6] & 0xFF;
                        int len = (hdr[8] & 0xFF) | ((hdr[9] & 0xFF) << 8);
                        byte[] payload = in.readNBytes(len);
                        in.readNBytes(2);

                        assertEquals(0, verFlags & MaraflowSimClient.FLAG_MAC, "legacy firmware must not get v2");
                        boolean isEnc = (verFlags & MaraflowSimClient.FLAG_ENCRYPTED) != 0;

                        int status = 0;
                        boolean encryptReply = false;
                        byte[] resp = new byte[0];

                        if (isEnc) {
                            if (!authValid || (encSeen && seq <= lastEncSeq) || forceErrAuthOnce.compareAndSet(true, false)) {
                                authValid = false;
                                encSeen = false;
                                lastEncSeq = 0;
                                status = 7; // ERR_AUTH
                            } else {
                                encSeen = true;
                                lastEncSeq = seq;
                                if (len > 0) legacyCrypt(sessionKey, seq, 0x01, payload);
                                encryptReply = true;
                            }
                        }

                        if (status == 0) {
                            if (op == MaraflowSimClient.OP_GET_INFO) {
                                // 44-byte GET_INFO (no capabilities word, like fw 1.1.1)
                                byte[] info = new byte[44];
                                byte[] name = "F407PLC".getBytes(StandardCharsets.US_ASCII);
                                System.arraycopy(name, 0, info, 20, name.length);
                                resp = info;
                            } else if (op == MaraflowSimClient.OP_AUTH_CHALLENGE) {
                                int n = authCount.get() + 1;
                                Arrays.fill(challenge, (byte) n);
                                resp = new byte[17];
                                resp[0] = 1;
                                System.arraycopy(challenge, 0, resp, 1, 16);
                            } else if (op == MaraflowSimClient.OP_AUTH_VERIFY) {
                                assertEquals(32, payload.length, "legacy AUTH_VERIFY must be 32 bytes");
                                byte[] sk = MaraflowSimClient.deriveSessionKey(pwBytes, challenge);
                                byte[] exp = MaraflowSimClient.computeAuthProof(sk, challenge);
                                assertArrayEquals(exp, payload);
                                sessionKey = sk;
                                authValid = true;
                                encSeen = false;
                                lastEncSeq = 0;
                                authCount.incrementAndGet();
                                resp = new byte[]{1};
                            } else if (op == MaraflowSimClient.OP_VM_STATUS) {
                                resp = new byte[]{1, 0};
                            } else if (op == MaraflowSimClient.OP_SLOT_READ_BATCH) {
                                ByteBuffer bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
                                int count = bb.getShort() & 0xFFFF;
                                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                                bos.write(count & 0xFF);
                                bos.write((count >>> 8) & 0xFF);
                                for (int i = 0; i < count; i++) {
                                    int sid = bb.getShort() & 0xFFFF;
                                    bos.writeBytes(ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN)
                                            .putShort((short) sid).putInt(intSlots.getOrDefault(sid, 0)).array());
                                }
                                resp = bos.toByteArray();
                            } else if (op == MaraflowSimClient.OP_SLOT_WRITE_BATCH) {
                                ByteBuffer bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
                                bb.getShort();
                                int sid = bb.getShort() & 0xFFFF;
                                intSlots.put(sid, bb.getInt());
                                resp = new byte[]{1, 0};
                            } else {
                                status = 2;
                            }
                        }

                        byte[] wireResp = resp.clone();
                        if (encryptReply && wireResp.length > 0) {
                            legacyCrypt(sessionKey, seq, 0x02, wireResp);
                        }
                        byte[] frame = buildResp(seq, op, wireResp);
                        frame[2] = (byte) (0x11 | (encryptReply ? MaraflowSimClient.FLAG_ENCRYPTED : 0)
                                | (status != 0 ? 0x02 : 0));
                        frame[7] = (byte) status;
                        fixCrc(frame);
                        out.write(frame);
                        out.flush();
                    }
                } catch (Exception ignored) {
                }
            });

            try (MaraflowSimClient client = new MaraflowSimClient("127.0.0.1", port, 1, "legacy")) {
                assertTrue(client.refreshStatus().online());
                assertFalse(client.isV2ActiveForTest());
                assertEquals(1, authCount.get());

                // Firmware answers ERR_AUTH on next legacy encrypted request -> client re-authenticates and succeeds
                forceErrAuthOnce.set(true);
                assertTrue(client.tryWriteOperand("INT:1", 42.0));
                assertEquals(2, authCount.get());
                assertEquals(42, intSlots.get((1 << 14) | 1));

                // 16-bit seq wrap from 0xFFFF -> 1 triggers proactive re-auth instead of failing
                client.setNextSeqIdForTest(0xFFFF);
                assertEquals(42.0, client.readOperand("INT:1"));
                assertTrue(client.tryWriteOperand("INT:1", 99.0));
                assertEquals(3, authCount.get());
                assertEquals(99, intSlots.get((1 << 14) | 1));
            } finally {
                running.set(false);
                serverThread.interrupt();
            }
        }
    }

    private static byte[] buildGetInfo48(String modelName, int maxMtu, int caps) {
        byte[] info = new byte[48];
        info[0] = 1;
        info[9] = (byte) (maxMtu & 0xFF);
        info[10] = (byte) ((maxMtu >>> 8) & 0xFF);
        byte[] name = modelName.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(name, 0, info, 20, Math.min(name.length, 23));
        info[44] = (byte) (caps & 0xFF);
        info[45] = (byte) ((caps >>> 8) & 0xFF);
        info[46] = (byte) ((caps >>> 16) & 0xFF);
        info[47] = (byte) ((caps >>> 24) & 0xFF);
        return info;
    }

    private static void legacyCrypt(byte[] key, int seqId, int dir, byte[] data) throws Exception {
        byte[] iv = new byte[]{(byte) (seqId & 0xFF), (byte) ((seqId >>> 8) & 0xFF), (byte) (dir & 0xFF), 0};
        int off = 0, blk = 0;
        while (off < data.length) {
            iv[3] = (byte) (blk++ & 0xFF);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(key);
            md.update(iv);
            byte[] ks = md.digest();
            for (int i = 0; i < 32 && off < data.length; i++, off++) {
                data[off] ^= ks[i];
            }
        }
    }

    private static void fixCrc(byte[] frame) {
        int n = frame.length - 2;
        int crc = 0xFFFF;
        for (int i = 0; i < n; i++) {
            crc ^= (frame[i] & 0xFF) << 8;
            for (int b = 0; b < 8; b++) {
                crc = ((crc & 0x8000) != 0) ? ((crc << 1) ^ 0x1021) & 0xFFFF : (crc << 1) & 0xFFFF;
            }
        }
        frame[n] = (byte) (crc & 0xFF);
        frame[n + 1] = (byte) ((crc >>> 8) & 0xFF);
    }

    private static byte[] buildResp(int seq, int op, byte[] payload) {
        byte[] f = new byte[12 + payload.length];
        f[0] = 0x4D;
        f[1] = 0x50;
        f[2] = 0x11;
        f[3] = 1;
        f[4] = (byte) (seq & 0xFF);
        f[5] = (byte) ((seq >>> 8) & 0xFF);
        f[6] = (byte) op;
        f[7] = 0;
        f[8] = (byte) (payload.length & 0xFF);
        f[9] = (byte) ((payload.length >>> 8) & 0xFF);
        System.arraycopy(payload, 0, f, 10, payload.length);
        int crc = 0xFFFF;
        for (int i = 0; i < 10 + payload.length; i++) {
            crc ^= (f[i] & 0xFF) << 8;
            for (int b = 0; b < 8; b++) {
                crc = ((crc & 0x8000) != 0) ? ((crc << 1) ^ 0x1021) & 0xFFFF : (crc << 1) & 0xFFFF;
            }
        }
        f[10 + payload.length] = (byte) (crc & 0xFF);
        f[11 + payload.length] = (byte) ((crc >>> 8) & 0xFF);
        return f;
    }
}
