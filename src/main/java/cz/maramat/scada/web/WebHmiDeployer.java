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
