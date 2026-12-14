package cz.maramat.scada.web;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Uploads a gzipped Web HMI to the PLC's {@code POST /api/hmi} endpoint. */
public final class WebHmiDeployer {

    public static final long PROT_CAP_HTTP_ADMIN = 0x00000004L;
    private static final HexFormat HEX = HexFormat.of();
    private static final Pattern NONCE_PATTERN = Pattern.compile("\"nonce\"\\s*:\\s*\"([0-9a-fA-F]{32})\"");

    record AdminAuthHeaders(String bodySha256Hex, String adminAuthHeader) {
    }

    private WebHmiDeployer() {
    }

    /**
     * Queries the PLC's loaded program CRC-32 via {@code POST /api/mara} (OP_GET_INFO),
     * or returns {@code null} if unreachable or unparseable.
     */
    public static Long queryProgramCrc32(String host, int port) {
        if (host == null || host.isBlank()) return null;
        try (HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .build()) {
            byte[] payload = queryGetInfoPayload(client, host.trim(), port, Duration.ofSeconds(3));
            if (payload == null || payload.length < 16) return null;
            return (payload[12] & 0xFFL)
                    | ((payload[13] & 0xFFL) << 8)
                    | ((payload[14] & 0xFFL) << 16)
                    | ((payload[15] & 0xFFL) << 24);
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Deploys the gzipped Web HMI to {@code http://host:port/api/hmi}.
     * Uses {@code GET /api/nonce} + {@code X-Admin-Auth} (and {@code X-Body-Sha256}) when
     * {@code GET_INFO} advertises {@code PROT_CAP_HTTP_ADMIN}, and falls back to {@code X-Hmi-Pin}
     * on older firmware.
     */
    public static void deploy(String host, int port, String adminPassword, byte[] gzip)
            throws IOException, InterruptedException {
        if (host == null || host.isBlank()) throw new IOException("PLC host is not set.");
        if (gzip.length > WebHmiExporter.MAX_GZIP_BYTES) {
            throw new IOException("HMI is " + gzip.length + " B, the PLC holds at most " + WebHmiExporter.MAX_GZIP_BYTES + " B.");
        }
        String trimmedHost = host.trim();
        try (HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .build()) {
            byte[] infoPayload = queryGetInfoPayload(client, trimmedHost, port, Duration.ofSeconds(5));
            boolean useHttpAdmin = hasHttpAdminCapability(infoPayload);

            final HttpRequest request;
            try {
                URI hmiUri = URI.create("http://" + trimmedHost + ":" + port + "/api/hmi");
                HttpRequest.Builder builder = HttpRequest.newBuilder(hmiUri)
                        .timeout(Duration.ofSeconds(30))
                        .header("Content-Type", "application/octet-stream");
                if (useHttpAdmin) {
                    String nonceHex = fetchNonceHex(client, trimmedHost, port);
                    AdminAuthHeaders auth = computeAdminAuth(adminPassword, nonceHex, "POST", "/api/hmi", gzip);
                    builder.header("X-Body-Sha256", auth.bodySha256Hex())
                            .header("X-Admin-Auth", auth.adminAuthHeader());
                } else {
                    builder.header("X-Hmi-Pin", adminPassword == null ? "" : adminPassword);
                }
                request = builder.POST(HttpRequest.BodyPublishers.ofByteArray(gzip)).build();
            } catch (IllegalArgumentException e) {
                throw new IOException("Invalid PLC address or credentials: " + e.getMessage(), e);
            }

            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status == 401) {
                if (useHttpAdmin) {
                    throw new IOException("PLC rejected upload (HTTP 401 Unauthorized): missing admin authentication.");
                }
                throw new IOException("Wrong PIN (or too many attempts; wait 10 s).");
            }
            if (status == 403) {
                if (useHttpAdmin) {
                    throw new IOException("PLC rejected admin authentication (HTTP 403 Forbidden): wrong admin password, "
                            + "expired/reused nonce, Host header mismatch, or locked out for 10 s after too many failed attempts.");
                }
                throw new IOException("PLC rejected the upload (HTTP 403 Forbidden): check Host header or firmware permissions.");
            }
            if (status != 200) {
                throw new IOException("PLC rejected the upload: HTTP " + status + " " + response.body());
            }
        }
    }

    static boolean hasHttpAdminCapability(byte[] getInfoPayload) {
        if (getInfoPayload == null || getInfoPayload.length < 48) {
            return false;
        }
        long caps = (getInfoPayload[44] & 0xFFL)
                | ((getInfoPayload[45] & 0xFFL) << 8)
                | ((getInfoPayload[46] & 0xFFL) << 16)
                | ((getInfoPayload[47] & 0xFFL) << 24);
        return (caps & PROT_CAP_HTTP_ADMIN) != 0L;
    }

    static AdminAuthHeaders computeAdminAuth(String adminPassword, String nonceHex,
                                             String method, String path, byte[] body) throws IOException {
        byte[] nonceBytes = parseHexBytes(nonceHex, 16);
        String normalizedNonce = HEX.formatHex(nonceBytes);
        byte[] bodyBytes = (body == null) ? new byte[0] : body;
        byte[] bodySha256 = sha256(bodyBytes);
        String bodySha256Hex = HEX.formatHex(bodySha256);

        byte[] pwBytes = (adminPassword == null) ? new byte[0] : adminPassword.getBytes(StandardCharsets.UTF_8);
        byte[] key = sha256(pwBytes, nonceBytes);
        byte[] prefix = (method + " " + path + "\n").getBytes(StandardCharsets.US_ASCII);
        byte[] mac = hmacSha256(key, prefix, bodySha256);
        String header = normalizedNonce + ":" + HEX.formatHex(mac);
        return new AdminAuthHeaders(bodySha256Hex, header);
    }

    static String parseNonceHex(String jsonBody) throws IOException {
        if (jsonBody == null) {
            throw new IOException("Empty nonce response from PLC.");
        }
        Matcher m = NONCE_PATTERN.matcher(jsonBody);
        if (!m.find()) {
            throw new IOException("Invalid nonce response from PLC: " + jsonBody);
        }
        return m.group(1).toLowerCase();
    }

    private static String fetchNonceHex(HttpClient client, String host, int port)
            throws IOException, InterruptedException {
        URI nonceUri;
        try {
            nonceUri = URI.create("http://" + host + ":" + port + "/api/nonce");
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid PLC address: " + e.getMessage(), e);
        }
        HttpRequest req = HttpRequest.newBuilder(nonceUri)
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            throw new IOException("Failed to get admin nonce from PLC: HTTP " + resp.statusCode() + " " + resp.body());
        }
        return parseNonceHex(resp.body());
    }

    private static byte[] queryGetInfoPayload(HttpClient client, String host, int port, Duration timeout)
            throws IOException, InterruptedException {
        URI maraUri;
        try {
            maraUri = URI.create("http://" + host + ":" + port + "/api/mara");
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid PLC address: " + e.getMessage(), e);
        }
        byte[] frame = buildGetInfoFrame();
        HttpRequest req = HttpRequest.newBuilder(maraUri)
                .timeout(timeout)
                .header("Content-Type", "application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofByteArray(frame))
                .build();
        HttpResponse<byte[]> resp = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (resp.statusCode() != 200) return null;
        byte[] r = resp.body();
        if (r == null || r.length < 12 || r[0] != 0x4D || r[1] != 0x50 || r[7] != 0) return null;
        int len = (r[8] & 0xFF) | ((r[9] & 0xFF) << 8);
        if (r.length < 12 + len) return null;
        int crcCalc = calcCrc16(r, 10 + len);
        int crcRx = (r[10 + len] & 0xFF) | ((r[11 + len] & 0xFF) << 8);
        if (crcCalc != crcRx) return null;
        byte[] payload = new byte[len];
        System.arraycopy(r, 10, payload, 0, len);
        return payload;
    }

    private static byte[] buildGetInfoFrame() {
        byte[] frame = new byte[12];
        frame[0] = 0x4D;
        frame[1] = 0x50;
        frame[2] = 0x10;
        frame[3] = 0;
        frame[4] = 1;
        frame[5] = 0;
        frame[6] = 0x02; // OP_GET_INFO
        frame[7] = 0;
        frame[8] = 0;
        frame[9] = 0;
        int crc = calcCrc16(frame, 10);
        frame[10] = (byte) (crc & 0xFF);
        frame[11] = (byte) ((crc >>> 8) & 0xFF);
        return frame;
    }

    private static int calcCrc16(byte[] data, int len) {
        int crc = 0xFFFF;
        for (int i = 0; i < len; i++) {
            crc ^= (data[i] & 0xFF) << 8;
            for (int k = 0; k < 8; k++) {
                crc = ((crc & 0x8000) != 0) ? ((crc << 1) ^ 0x1021) & 0xFFFF : (crc << 1) & 0xFFFF;
            }
        }
        return crc;
    }

    private static byte[] parseHexBytes(String hex, int expectedLen) throws IOException {
        if (hex == null) {
            throw new IOException("Missing hex value");
        }
        try {
            byte[] bytes = HEX.parseHex(hex.trim());
            if (bytes.length != expectedLen) {
                throw new IOException("Expected " + expectedLen + " bytes, got " + bytes.length);
            }
            return bytes;
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid hex string: " + e.getMessage(), e);
        }
    }

    private static byte[] sha256(byte[]... parts) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (byte[] p : parts) {
                if (p != null && p.length > 0) md.update(p);
            }
            return md.digest();
        } catch (GeneralSecurityException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
    }

    private static byte[] hmacSha256(byte[] key, byte[]... parts) throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            for (byte[] p : parts) {
                if (p != null && p.length > 0) mac.update(p);
            }
            return mac.doFinal();
        } catch (GeneralSecurityException e) {
            throw new IOException("HmacSHA256 unavailable", e);
        }
    }
}
