package dev.transcribehelper.camera;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class ServerClient implements Closeable {
    record Progress(int position, int total) {
        boolean active() { return total > 0 && position < total; }
    }
    enum FrameReply { READ, WAITING, DONE, STALE, MODEL_ERROR }
    interface ProgressListener { void update(Progress progress); }

    private final URI base;
    private final Set<HttpsURLConnection> requests = new HashSet<>();
    private boolean closed;

    ServerClient(URI base) { this.base = base; }

    static URI address(String text) throws IllegalArgumentException {
        try {
            String input = text.trim();
            if (input.isEmpty()) throw new IllegalArgumentException("Paste the server link first.");
            URI uri = new URI(input.contains("://") ? input : "https://" + input);
            String path = uri.getRawPath();
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                    || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                    || uri.getRawFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535
                    || !(path.isEmpty() || "/".equals(path) || "/phone".equals(path)
                         || "/phone/".equals(path))) {
                throw new IllegalArgumentException("Enter the HTTPS display or phone link from your PC.");
            }
            return new URI("https", null, uri.getHost(), uri.getPort(), "/", null, null);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Enter the HTTPS display or phone link from your PC.");
        }
    }

    static Progress parseProgress(String json) throws JSONException {
        JSONObject data = new JSONObject(json);
        JSONArray words = data.getJSONArray("words");
        int position = data.getInt("pos");
        if (position < 0 || position > words.length()) throw new JSONException("Invalid progress");
        return new Progress(position, words.length());
    }

    static FrameReply parseFrameReply(String json) throws JSONException {
        if (json == null) throw new JSONException("Missing frame response");
        JSONObject data = new JSONObject(json);
        if (data.optBoolean("stale")) return FrameReply.STALE;
        if (data.optBoolean("done") || "done".equals(data.optString("confidence"))) {
            return FrameReply.DONE;
        }
        if (data.has("waiting")) return FrameReply.WAITING;
        if (data.has("error")) return FrameReply.MODEL_ERROR;
        data.getInt("pos");
        return FrameReply.READ;
    }

    void watch(ProgressListener listener) throws IOException {
        HttpsURLConnection connection = open("events");
        try {
            connection.setRequestProperty("Accept", "text/event-stream");
            String type;
            if (connection.getResponseCode() != 200
                    || (type = connection.getContentType()) == null
                    || !type.startsWith("text/event-stream")) {
                throw new IOException("Not a Transcribe Helper progress stream");
            }
            try (BufferedReader reader = reader(connection)) {
                String line;
                while ((line = readLine(reader, 8_000_000)) != null) {
                    if (line.startsWith("data:")) listener.update(parseProgress(line.substring(5)));
                }
                throw new IOException("Progress stream closed");
            }
        } catch (JSONException e) {
            throw new IOException("Invalid progress stream");
        } finally {
            release(connection);
        }
    }

    FrameReply send(byte[] jpeg) throws IOException {
        HttpsURLConnection connection = open("frame");
        try {
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(jpeg.length);
            connection.setRequestProperty("Content-Type", "image/jpeg");
            requireOpen();
            try (var out = connection.getOutputStream()) {
                requireOpen();
                out.write(jpeg);
            }
            int code = connection.getResponseCode();
            if (code == 502) return FrameReply.MODEL_ERROR;
            if (code != 200) throw new IOException("Frame rejected");
            try (BufferedReader reader = reader(connection)) {
                return parseFrameReply(readLine(reader, 16_384));
            }
        } catch (JSONException e) {
            throw new IOException("Invalid frame response");
        } finally {
            release(connection);
        }
    }

    private synchronized HttpsURLConnection open(String route) throws IOException {
        requireOpen();
        HttpsURLConnection connection = (HttpsURLConnection) base.resolve(route).toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setConnectTimeout(5_000);
        connection.setReadTimeout(35_000);
        requests.add(connection);
        return connection;
    }

    private synchronized void requireOpen() throws IOException {
        if (closed) throw new IOException("Connection closed");
    }

    // Stop queued work immediately; disconnect open sockets on the network executor.
    synchronized void cancel() { closed = true; }

    private void release(HttpsURLConnection connection) {
        synchronized (this) { requests.remove(connection); }
        connection.disconnect();
    }

    @Override public void close() {
        HttpsURLConnection[] pending;
        synchronized (this) {
            closed = true;
            pending = requests.toArray(new HttpsURLConnection[0]);
            requests.clear();
        }
        for (HttpsURLConnection connection : pending) connection.disconnect();
    }

    private static BufferedReader reader(HttpsURLConnection connection) throws IOException {
        return new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8));
    }

    // Rust emits each SSE event as one JSON data line. Bound memory on a wrong server.
    private static String readLine(BufferedReader reader, int limit) throws IOException {
        StringBuilder line = new StringBuilder();
        for (int c; (c = reader.read()) != -1; ) {
            if (c == '\n') return line.toString();
            if (line.length() == limit) throw new IOException("Server response too large");
            line.append((char) c);
        }
        if (line.length() == 0) return null;
        return line.toString();
    }
}
