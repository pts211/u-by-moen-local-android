package org.showersetup.app;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;

/**
 * Phone side of stock Wi-Fi setup. Plain Java, no Android classes, so the same
 * code runs in a desktop check. Mirrors emulator/phone.py in the project.
 *
 * Two generations are known. The PIN length tells them apart.
 *   Four characters (3.3.0): fetch an RSA session key, then post sealed fields.
 *   Six characters (1.0.6): post the fields directly, optionally under AES-CTR
 *   keyed by the padded PIN.
 * Anything else is reported as unsupported instead of guessed at.
 * Never logs or stores the PIN, password, invitation or request body.
 */
public final class SetupClient {
    public static final String ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";

    /** A problem to show the person holding the phone. */
    public static final class SetupException extends Exception {
        public SetupException(String message) { super(message); }
    }

    /** Opens a connection on the network that reaches the controller. */
    public interface Opener {
        HttpURLConnection open(URL url) throws IOException;
    }

    private SetupClient() {}

    static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
        return out.toString();
    }

    static byte[] digest(String algorithm, String text) throws GeneralSecurityException {
        return MessageDigest.getInstance(algorithm).digest(text.getBytes(StandardCharsets.UTF_8));
    }

    /** How the six-character generation sends its fields. */
    public enum Legacy { PLAIN, AES }

    /** Receives one line per step for a debug log. Lines never carry the PIN, password or invitation. */
    public interface Trace {
        void note(String line);
    }

    public static String cleanPin(String pin) throws SetupException {
        String value = pin == null ? "" : pin.trim().toUpperCase();
        if (value.length() != 4 && value.length() != 6)
            throw new SetupException("Enter the PIN exactly as the controller shows it: four or six characters.");
        for (char c : value.toCharArray())
            if (ALPHABET.indexOf(c) < 0) throw new SetupException("The PIN never uses 0, 1, I or O. Check it and try again.");
        return value;
    }

    /** The controller's secret is the shown PIN padded with ASCII zeros to sixteen characters. */
    static String secret(String pin) throws SetupException {
        StringBuilder out = new StringBuilder(cleanPin(pin));
        while (out.length() < 16) out.append('0');
        return out.toString();
    }

    public static String authHash(String pin, String serial) throws SetupException, GeneralSecurityException {
        String secret = secret(pin);
        return hex(digest("SHA-256", secret + ":" + serial + ":" + secret));
    }

    /**
     * Body for the six-character generation under AES-128-CTR. The key is the padded PIN.
     * The counter block is the first sixteen hex characters of SHA-256 of the Timestamp header.
     */
    public static byte[] legacyEncrypt(String pin, String timestamp, byte[] body)
            throws SetupException, GeneralSecurityException {
        byte[] iv = hex(digest("SHA-256", timestamp)).substring(0, 16).getBytes(StandardCharsets.US_ASCII);
        Cipher cipher = Cipher.getInstance("AES/CTR/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new javax.crypto.spec.SecretKeySpec(
                secret(pin).getBytes(StandardCharsets.US_ASCII), "AES"), new javax.crypto.spec.IvParameterSpec(iv));
        return cipher.doFinal(body);
    }

    /** One sealed field: RSA PKCS#1 v1.5 over value:hex(sha512(value)). */
    public static String seal(PublicKey key, String value) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        cipher.init(Cipher.ENCRYPT_MODE, key);
        String plain = value + ":" + hex(digest("SHA-512", value));
        return Base64.getEncoder().encodeToString(cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8)));
    }

    static String quote(String text) {
        StringBuilder out = new StringBuilder("\"");
        for (char c : text.toCharArray()) {
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
            else out.append(c);
        }
        return out.append('"').toString();
    }

    static void limit(String value, int max, boolean colonAllowed, String problem) throws SetupException {
        if (value == null || value.isEmpty() || value.getBytes(StandardCharsets.UTF_8).length > max
                || (!colonAllowed && value.indexOf(':') >= 0)) throw new SetupException(problem);
    }

    /** Checks everything that can be checked before touching the controller. */
    public static void validate(String pin, String ssid, String password, String name, String invitation,
                                String server) throws SetupException {
        // The four-character generation splits each sealed field at its first colon.
        boolean colons = cleanPin(pin).length() == 6;
        limit(ssid, 32, colons, "That Wi-Fi name is not supported (32 characters at most"
                + (colons ? ")." : ", no colon)."));
        limit(password, 64, colons, "That Wi-Fi password is not supported (64 characters at most"
                + (colons ? ")." : ", no colon)."));
        limit(name, 30, true, "Give the shower a name of 30 characters or fewer.");
        limit(invitation, 64, false, "The setup link from Home Assistant is incomplete. Open it again.");
        limit(server, 63, true, "The setup link from Home Assistant is incomplete. Open it again.");
    }

    static PublicKey sessionKey(String body) throws SetupException {
        try {
            Matcher match = Pattern.compile("\"session_key\"\\s*:\\s*\"([A-Za-z0-9+/=]+)\"").matcher(body);
            if (!match.find()) throw new SetupException("The controller sent an unexpected reply.");
            String pem = new String(Base64.getDecoder().decode(match.group(1)), StandardCharsets.US_ASCII);
            String inner = pem.replace("-----BEGIN PUBLIC KEY-----", "").replace("-----END PUBLIC KEY-----", "")
                    .replaceAll("\\s", "");
            return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(inner)));
        } catch (GeneralSecurityException | IllegalArgumentException error) {
            throw new SetupException("The controller sent an unexpected reply.");
        }
    }

    /** The start of a controller reply, on one line. Replies to registration hold no secrets. */
    static String brief(String body) {
        String line = body.replaceAll("\\s+", " ").trim();
        return line.isEmpty() ? "(empty)" : line.length() > 160 ? line.substring(0, 160) + "..." : line;
    }

    private static String read(InputStream in) throws IOException {
        if (in == null) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] chunk = new byte[2048];
        for (int n; (n = in.read(chunk)) > 0 && out.size() < 16384; ) out.write(chunk, 0, n);
        return out.toString("UTF-8");
    }

    private static String[] call(Opener opener, String base, String path, String auth, String body) throws IOException {
        return call(opener, base, path, auth, body == null ? null : body.getBytes(StandardCharsets.UTF_8), null);
    }

    private static String[] call(Opener opener, String base, String path, String auth, byte[] bytes, String timestamp)
            throws IOException {
        HttpURLConnection http = opener.open(new URL(base + path));
        try {
            http.setConnectTimeout(8000);
            http.setReadTimeout(45000);  // the controller decrypts three fields before it answers
            http.setUseCaches(false);
            http.setRequestProperty("Auth-Hash", auth);
            http.setRequestProperty("Connection", "close");
            if (timestamp != null) http.setRequestProperty("Timestamp", timestamp);
            if (bytes != null) {
                http.setRequestMethod("POST");
                http.setDoOutput(true);
                http.setRequestProperty("Content-Type", "application/json");
                http.setFixedLengthStreamingMode(bytes.length);  // the controller needs Content-Length
                try (OutputStream out = http.getOutputStream()) { out.write(bytes); }
            }
            int status = http.getResponseCode();
            return new String[] {String.valueOf(status), read(status < 400 ? http.getInputStream() : http.getErrorStream())};
        } finally {
            http.disconnect();
        }
    }

    /**
     * Runs the whole exchange. Returns normally once the controller has accepted
     * the details. It then leaves setup mode and joins the Wi-Fi network by itself.
     */
    public static void run(Opener opener, String controller, String serial, String pin, String ssid, String password,
                           String name, String invitation, String server) throws SetupException {
        run(opener, controller, serial, pin, ssid, password, name, invitation, server, Legacy.PLAIN);
    }

    public static void run(Opener opener, String controller, String serial, String pin, String ssid, String password,
                           String name, String invitation, String server, Legacy legacy) throws SetupException {
        run(opener, controller, serial, pin, ssid, password, name, invitation, server, legacy, line -> { });
    }

    public static void run(Opener opener, String controller, String serial, String pin, String ssid, String password,
                           String name, String invitation, String server, Legacy legacy, Trace trace)
            throws SetupException {
        validate(pin, ssid, password, name, invitation, server);
        if (serial == null || !serial.matches("[0-9A-Za-z]{4,16}"))
            throw new SetupException("The controller's serial number is missing.");
        try {
            String auth = authHash(pin, serial);
            if (cleanPin(pin).length() == 6) {
                String plain = "{\"user_token\":" + quote(invitation) + ",\"shower_name\":" + quote(name)
                        + ",\"ssid\":" + quote(ssid) + ",\"password\":" + quote(password)
                        + ",\"api_server\":" + quote(server) + "}";
                byte[] bytes = plain.getBytes(StandardCharsets.UTF_8);
                String timestamp = null;
                if (legacy == Legacy.AES) {
                    timestamp = String.valueOf(System.currentTimeMillis());
                    bytes = legacyEncrypt(pin, timestamp, bytes);
                }
                trace.note("six-character PIN: POST /v2/prov/registration, " + (timestamp == null ? "plain" : "AES")
                        + ", " + bytes.length + " bytes");
                String[] sent = call(opener, controller, "/v2/prov/registration", auth, bytes, timestamp);
                trace.note("registration answered HTTP " + sent[0] + ": " + brief(sent[1]));
                if ("404".equals(sent[0]))
                    throw new SetupException("The controller did not accept the PIN, or it is not in setup mode. "
                            + "Check the six characters and try again.");
                if (!"200".equals(sent[0]))
                    throw new SetupException("The controller refused the details. Start setup mode on the controller and try again.");
                return;
            }
            trace.note("four-character PIN: GET /v1/prov/session at " + controller);
            String[] session = call(opener, controller, "/v1/prov/session", auth, null);
            trace.note("session answered HTTP " + session[0] + ", " + session[1].length() + " characters");
            if (!"200".equals(session[0]))
                throw new SetupException("The controller did not accept the PIN. Check the four characters and try again. (HTTP "
                        + session[0] + ")");
            PublicKey key = sessionKey(session[1]);
            trace.note("session key read: " + key.getAlgorithm()
                    + (key instanceof java.security.interfaces.RSAPublicKey
                    ? " " + ((java.security.interfaces.RSAPublicKey) key).getModulus().bitLength() + " bits" : ""));
            String body = "{\"ssid\":" + quote(seal(key, ssid)) + ",\"password\":" + quote(seal(key, password))
                    + ",\"user_token\":" + quote(seal(key, invitation)) + ",\"shower_name\":" + quote(name)
                    + ",\"api_server\":" + quote(server) + "}";
            trace.note("POST /v2/prov/registration, " + body.length() + " characters, three sealed fields");
            String[] sent = call(opener, controller, "/v2/prov/registration", auth, body);
            trace.note("registration answered HTTP " + sent[0] + ": " + brief(sent[1]));
            if (!"200".equals(sent[0]))
                throw new SetupException("The controller refused the details and left setup mode. "
                        + "Start setup mode on the controller and try again. (HTTP " + sent[0] + ")");
        } catch (IOException error) {
            trace.note("network error: " + error.getClass().getSimpleName() + ": " + error.getMessage());
            throw new SetupException("Could not reach the controller. Stay close to it and check it still shows the PIN. ("
                    + error.getClass().getSimpleName() + ")");
        } catch (GeneralSecurityException error) {
            throw new SetupException("This phone could not prepare the setup details.");
        }
    }
}
