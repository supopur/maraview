package cz.maramat.scada.web;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class WebHmiDeployerTest {

    private static final HexFormat HEX = HexFormat.of();

    @Test
    void adminAuthMatchesMaraprotWorkedExample() throws Exception {
        byte[] body = HEX.parseHex("4d5010000100010000009f19");
        WebHmiDeployer.AdminAuthHeaders headers = WebHmiDeployer.computeAdminAuth(
                "admin",
                "00112233445566778899aabbccddeeff",
                "POST",
                "/api/mara",
                body);

        assertEquals("a9dc39e36e5d4cff4bbe837ec1a822abdc42e30587b2aa07907eec317f1dd0a1",
                headers.bodySha256Hex());
        assertEquals(
                "00112233445566778899aabbccddeeff:31790e496a6ad89f2171253d3bc5d619b5eb64e2586297d870260beb549a4846",
                headers.adminAuthHeader());
    }

    @Test
    void deploysWithAdminAuthWhenHttpAdminCapabilityPresent() throws Exception {
        byte[] gzip = new byte[]{0x1f, (byte) 0x8b, 0x08, 0x00, 1, 2, 3, 4};
        String nonceHex = "0123456789abcdef0123456789abcdef";
        String adminPw = "superAdmin99";
        AtomicInteger nonceRequests = new AtomicInteger();
        AtomicReference<String> seenBodySha = new AtomicReference<>();
        AtomicReference<String> seenAdminAuth = new AtomicReference<>();
        AtomicReference<String> seenLegacyPin = new AtomicReference<>();
        AtomicReference<byte[]> uploadedBody = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        try {
            server.createContext("/api/mara", ex -> {
                byte[] req = ex.getRequestBody().readAllBytes();
                int seq = (req[4] & 0xFF) | ((req[5] & 0xFF) << 8);
                byte[] info = new byte[48];
                info[0] = 1;
                // CRC-32 = 0x12345678 at [12..15]
                info[12] = 0x78;
                info[13] = 0x56;
                info[14] = 0x34;
                info[15] = 0x12;
                // PROT_CAP_HTTP_ADMIN = 0x00000004 at [44..47]
                info[44] = 0x04;
                sendMaraResp(ex, seq, 0x02, info);
            });
            server.createContext("/api/nonce", ex -> {
                nonceRequests.incrementAndGet();
                byte[] json = ("{\"nonce\":\"" + nonceHex + "\"}").getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, json.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(json);
                }
            });
            server.createContext("/api/hmi", ex -> {
                byte[] body = ex.getRequestBody().readAllBytes();
                uploadedBody.set(body);
                seenBodySha.set(ex.getRequestHeaders().getFirst("X-Body-Sha256"));
                seenAdminAuth.set(ex.getRequestHeaders().getFirst("X-Admin-Auth"));
                seenLegacyPin.set(ex.getRequestHeaders().getFirst("X-Hmi-Pin"));

                byte[] ok = "OK".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, ok.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(ok);
                }
            });
            server.start();
            int port = server.getAddress().getPort();

            assertEquals(0x12345678L, WebHmiDeployer.queryProgramCrc32("127.0.0.1", port));
            WebHmiDeployer.deploy("127.0.0.1", port, adminPw, gzip);

            assertEquals(1, nonceRequests.get());
            assertArrayEquals(gzip, uploadedBody.get());
            byte[] expectedBodyHash = MessageDigest.getInstance("SHA-256").digest(gzip);
            assertEquals(HEX.formatHex(expectedBodyHash), seenBodySha.get());
            assertNull(seenLegacyPin.get());
            byte[] key = sha256(adminPw.getBytes(StandardCharsets.UTF_8), HEX.parseHex(nonceHex));
            byte[] expectedMac = hmacSha256(key, "POST /api/hmi\n".getBytes(StandardCharsets.US_ASCII), expectedBodyHash);
            assertEquals(nonceHex + ":" + HEX.formatHex(expectedMac), seenAdminAuth.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void deploysWithLegacyPinOnOldFirmware() throws Exception {
        byte[] gzip = new byte[]{0x1f, (byte) 0x8b, 0x08, 0x00, 9, 8, 7};
        AtomicInteger nonceRequests = new AtomicInteger();
        AtomicReference<String> seenLegacyPin = new AtomicReference<>();
        AtomicReference<String> seenAdminAuth = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        try {
            server.createContext("/api/mara", ex -> {
                byte[] req = ex.getRequestBody().readAllBytes();
                int seq = (req[4] & 0xFF) | ((req[5] & 0xFF) << 8);
                // 44-byte GET_INFO (no capabilities word, fw 1.1.1)
                sendMaraResp(ex, seq, 0x02, new byte[44]);
            });
            server.createContext("/api/nonce", ex -> {
                nonceRequests.incrementAndGet();
                ex.sendResponseHeaders(404, -1);
            });
            server.createContext("/api/hmi", ex -> {
                ex.getRequestBody().readAllBytes();
                seenLegacyPin.set(ex.getRequestHeaders().getFirst("X-Hmi-Pin"));
                seenAdminAuth.set(ex.getRequestHeaders().getFirst("X-Admin-Auth"));
                byte[] ok = "OK".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, ok.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(ok);
                }
            });
            server.start();
            int port = server.getAddress().getPort();

            WebHmiDeployer.deploy("127.0.0.1", port, "1234", gzip);

            assertEquals(0, nonceRequests.get());
            assertEquals("1234", seenLegacyPin.get());
            assertNull(seenAdminAuth.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void reportsClearErrorsFor401And403() throws Exception {
        byte[] gzip = new byte[]{0x1f, (byte) 0x8b, 0x08, 0x00, 1};
        AtomicInteger hmiStatus = new AtomicInteger(403);
        AtomicInteger infoCaps = new AtomicInteger(0x04);

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        try {
            server.createContext("/api/mara", ex -> {
                byte[] req = ex.getRequestBody().readAllBytes();
                int seq = (req[4] & 0xFF) | ((req[5] & 0xFF) << 8);
                if (infoCaps.get() == 0) {
                    sendMaraResp(ex, seq, 0x02, new byte[44]);
                } else {
                    byte[] info = new byte[48];
                    info[44] = (byte) infoCaps.get();
                    sendMaraResp(ex, seq, 0x02, info);
                }
            });
            server.createContext("/api/nonce", ex -> {
                byte[] json = "{\"nonce\":\"00112233445566778899aabbccddeeff\"}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, json.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(json);
                }
            });
            server.createContext("/api/hmi", ex -> {
                ex.getRequestBody().readAllBytes();
                byte[] body = "denied".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(hmiStatus.get(), body.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(body);
                }
            });
            server.start();
            int port = server.getAddress().getPort();

            IOException err403 = assertThrows(IOException.class,
                    () -> WebHmiDeployer.deploy("127.0.0.1", port, "wrong", gzip));
            assertTrue(err403.getMessage().contains("403"));
            assertTrue(err403.getMessage().toLowerCase().contains("admin password"));

            hmiStatus.set(401);
            IOException err401New = assertThrows(IOException.class,
                    () -> WebHmiDeployer.deploy("127.0.0.1", port, "wrong", gzip));
            assertTrue(err401New.getMessage().contains("401"));

            infoCaps.set(0);
            IOException err401Old = assertThrows(IOException.class,
                    () -> WebHmiDeployer.deploy("127.0.0.1", port, "wrong", gzip));
            assertTrue(err401Old.getMessage().contains("PIN"));
        } finally {
            server.stop(0);
        }
    }

    private static void sendMaraResp(HttpExchange ex, int seq, int op, byte[] payload) throws IOException {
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
        ex.getResponseHeaders().set("Content-Type", "application/octet-stream");
        ex.sendResponseHeaders(200, f.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(f);
        }
    }

    private static byte[] sha256(byte[] a, byte[] b) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(a);
        md.update(b);
        return md.digest();
    }

    private static byte[] hmacSha256(byte[] key, byte[] a, byte[] b) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        mac.update(a);
        mac.update(b);
        return mac.doFinal();
    }
}
