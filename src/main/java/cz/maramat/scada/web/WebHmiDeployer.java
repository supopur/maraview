package cz.maramat.scada.web;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** Uploads a gzipped Web HMI to the PLC's {@code POST /api/hmi} endpoint. */
public final class WebHmiDeployer {

    private WebHmiDeployer() {
    }

    /**
     * Queries the PLC's loaded program CRC-32 via {@code POST /api/mara} (OP_GET_INFO),
     * or returns {@code null} if unreachable or unparseable.
     */
    public static Long queryProgramCrc32(String host, int port) {
        if (host == null || host.isBlank()) return null;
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
        int crc = 0xFFFF;
        for (int i = 0; i < 10; i++) {
            crc ^= (frame[i] & 0xFF) << 8;
            for (int k = 0; k < 8; k++) {
                crc = ((crc & 0x8000) != 0) ? ((crc << 1) ^ 0x1021) & 0xFFFF : (crc << 1) & 0xFFFF;
            }
        }
        frame[10] = (byte) (crc & 0xFF);
        frame[11] = (byte) ((crc >>> 8) & 0xFF);
        try (HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .build()) {
            HttpRequest req = HttpRequest.newBuilder(URI.create("http://" + host.trim() + ":" + port + "/api/mara"))
                    .timeout(Duration.ofSeconds(3))
                    .header("Content-Type", "application/octet-stream")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(frame))
                    .build();
            HttpResponse<byte[]> resp = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() != 200) return null;
            byte[] r = resp.body();
            if (r == null || r.length < 10 + 16 + 2 || r[7] != 0) return null;
            int len = (r[8] & 0xFF) | ((r[9] & 0xFF) << 8);
            if (len < 16 || r.length < 12 + len) return null;
            return ((r[10 + 12] & 0xFFL))
                    | ((r[10 + 13] & 0xFFL) << 8)
                    | ((r[10 + 14] & 0xFFL) << 16)
                    | ((r[10 + 15] & 0xFFL) << 24);
        } catch (Exception ignored) {
            return null;
        }
    }

    public static void deploy(String host, int port, String pin, byte[] gzip) throws IOException, InterruptedException {
        if (host == null || host.isBlank()) throw new IOException("PLC host is not set.");
        if (gzip.length > WebHmiExporter.MAX_GZIP_BYTES) {
            throw new IOException("HMI is " + gzip.length + " B, the PLC holds at most " + WebHmiExporter.MAX_GZIP_BYTES + " B.");
        }
        URI uri;
        HttpRequest request;
        try {
            uri = URI.create("http://" + host.trim() + ":" + port + "/api/hmi");
            request = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/octet-stream")
                    .header("X-Hmi-Pin", pin == null ? "" : pin)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(gzip))
                    .build();
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid PLC address or PIN: " + e.getMessage());
        }
        try (HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .build()) {
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status == 401) {
                throw new IOException("Wrong PIN (or too many attempts; wait 10 s).");
            }
            if (status != 200) {
                throw new IOException("PLC rejected the upload: HTTP " + status + " " + response.body());
            }
        }
    }
}
