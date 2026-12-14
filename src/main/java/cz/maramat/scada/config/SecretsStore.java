package cz.maramat.scada.config;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

/**
 * Stores sensitive values (server passwords) in the OS secrets store
 * (macOS Keychain, Windows DPAPI, Linux secret-tool) with a plain-text fallback
 * in the OS-specific app config directory.
 */
public final class SecretsStore {
    private static final String SERVICE_PREFIX = "cz.maramat.";
    private final String appName;
    private final Path fallbackFile;

    public SecretsStore(String appName) {
        this.appName = appName;
        this.fallbackFile = OsPaths.getConfigDir(appName).resolve("secrets.properties");
    }

    public void saveSecret(String key, String value) {
        if (key == null || key.isBlank()) return;
        String val = (value == null) ? "" : value;
        if (tryOsSave(key, val)) {
            removeFallback(key);
            return;
        }
        saveFallback(key, val);
    }

    public String loadSecret(String key, String defaultValue) {
        if (key == null || key.isBlank()) return defaultValue;
        String osVal = tryOsLoad(key);
        if (osVal != null) {
            return osVal;
        }
        return loadFallback(key, defaultValue);
    }

    private boolean tryOsSave(String key, String value) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String service = SERVICE_PREFIX + appName.toLowerCase(Locale.ROOT);
        try {
            if (os.contains("mac")) {
                Process p = new ProcessBuilder("/usr/bin/security", "-i")
                        .redirectErrorStream(true).start();
                try (OutputStream out = p.getOutputStream()) {
                    String hex = toHex(value.getBytes(StandardCharsets.UTF_8));
                    String cmd = "add-generic-password -U -a " + quoteSecurityArg(key)
                            + " -s " + quoteSecurityArg(service) + " -X " + hex + "\n";
                    out.write(cmd.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
                if (p.waitFor(3, TimeUnit.SECONDS)) {
                    return p.exitValue() == 0;
                }
                p.destroyForcibly();
            } else if (os.contains("nux") || os.contains("nix")) {
                Process p = new ProcessBuilder(
                        "secret-tool", "store", "--label=" + appName + " " + key,
                        "service", service, "account", key
                ).redirectErrorStream(true).start();
                try (OutputStream out = p.getOutputStream()) {
                    out.write(value.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
                if (p.waitFor(3, TimeUnit.SECONDS)) {
                    return p.exitValue() == 0;
                }
                p.destroyForcibly();
            } else if (os.contains("win")) {
                String psCmd = "$sec = ConvertTo-SecureString -String $env:MARA_SEC -AsPlainText -Force; "
                        + "[Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes((ConvertFrom-SecureString $sec)))";
                ProcessBuilder pb = new ProcessBuilder("powershell", "-NoProfile", "-Command", psCmd);
                pb.environment().put("MARA_SEC", value);
                Process p = pb.start();
                String out = readAllWithTimeout(p, 4, TimeUnit.SECONDS);
                if (out != null && p.exitValue() == 0 && !out.trim().isEmpty()) {
                    saveFallback(key + ".dpapi", out.trim());
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private String tryOsLoad(String key) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String service = SERVICE_PREFIX + appName.toLowerCase(Locale.ROOT);
        try {
            if (os.contains("mac")) {
                Process p = new ProcessBuilder(
                        "/usr/bin/security", "find-generic-password",
                        "-a", key, "-s", service, "-w"
                ).start();
                String out = readAllWithTimeout(p, 3, TimeUnit.SECONDS);
                if (out != null && p.exitValue() == 0) {
                    return decodeMacSecurityOutput(out.replaceAll("[\\r\\n]+$", ""));
                }
            } else if (os.contains("nux") || os.contains("nix")) {
                Process p = new ProcessBuilder(
                        "secret-tool", "lookup", "service", service, "account", key
                ).start();
                String out = readAllWithTimeout(p, 3, TimeUnit.SECONDS);
                if (out != null && p.exitValue() == 0) {
                    return out.replaceAll("[\\r\\n]+$", "");
                }
            } else if (os.contains("win")) {
                String enc = loadFallback(key + ".dpapi", null);
                if (enc == null || enc.isEmpty()) return null;
                String psCmd = "$raw = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($env:MARA_DPAPI)); "
                        + "$sec = ConvertTo-SecureString $raw; "
                        + "[Runtime.InteropServices.Marshal]::PtrToStringAuto("
                        + "[Runtime.InteropServices.Marshal]::SecureStringToBSTR($sec))";
                ProcessBuilder pb = new ProcessBuilder("powershell", "-NoProfile", "-Command", psCmd);
                pb.environment().put("MARA_DPAPI", enc);
                Process p = pb.start();
                String out = readAllWithTimeout(p, 4, TimeUnit.SECONDS);
                if (out != null && p.exitValue() == 0) {
                    return out.replaceAll("[\\r\\n]+$", "");
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private synchronized void saveFallback(String key, String value) {
        if (!key.endsWith(".dpapi")) {
            System.err.println("Warning: OS secret store unavailable; storing secret '" + key
                    + "' in " + fallbackFile);
        }
        Properties props = loadProps();
        props.setProperty(key, value);
        storeProps(props);
    }

    private synchronized void removeFallback(String key) {
        if (!Files.exists(fallbackFile)) return;
        Properties props = loadProps();
        if (props.remove(key) != null) {
            storeProps(props);
        }
    }

    private synchronized String loadFallback(String key, String defaultValue) {
        Properties props = loadProps();
        return props.getProperty(key, defaultValue);
    }

    private Properties loadProps() {
        Properties props = new Properties();
        if (Files.exists(fallbackFile)) {
            try (InputStream in = Files.newInputStream(fallbackFile)) {
                props.load(in);
            } catch (IOException ignored) {
            }
        }
        return props;
    }

    private void storeProps(Properties props) {
        try {
            Path parent = fallbackFile.getParent();
            Files.createDirectories(parent);
            Path tmp = Files.createTempFile(parent, ".secrets_", ".tmp");
            try {
                try {
                    Files.setPosixFilePermissions(tmp, EnumSet.of(
                            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
                } catch (UnsupportedOperationException | IOException ignored) {
                }
                try (OutputStream out = Files.newOutputStream(tmp)) {
                    props.store(out, appName + " secrets fallback");
                }
                Files.move(tmp, fallbackFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException ignored) {
        }
    }

    private static String readAllWithTimeout(Process p, long timeout, TimeUnit unit) {
        final ByteArrayOutputStream bos = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> {
            try (InputStream in = p.getInputStream()) {
                byte[] buf = new byte[256];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    bos.write(buf, 0, n);
                }
            } catch (IOException ignored) {
            }
        }, "SecretsStore-Reader");
        reader.setDaemon(true);
        reader.start();
        try {
            if (!p.waitFor(timeout, unit)) {
                p.destroyForcibly();
                return null;
            }
            reader.join(500L);
            return bos.toString(StandardCharsets.UTF_8);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
            return null;
        }
    }

    static String decodeMacSecurityOutput(String raw) {
        if (raw == null || raw.isEmpty() || (raw.length() & 1) != 0) return raw;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) {
                return raw;
            }
        }
        byte[] bytes = new byte[raw.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(raw.substring(i * 2, i * 2 + 2), 16);
        }
        final String decoded;
        try {
            decoded = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes))
                    .toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            return raw;
        }
        boolean hasNonAscii = false;
        for (int i = 0; i < decoded.length(); i++) {
            if (decoded.charAt(i) >= 0x80) {
                hasNonAscii = true;
                break;
            }
        }
        return hasNonAscii ? decoded : raw;
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static String quoteSecurityArg(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
