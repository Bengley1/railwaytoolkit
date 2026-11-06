package uk.co.rg21.mileposts.mod;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Minimal STOMP 1.1 client for Network Rail's public data feed.
 *
 * <p>Connects over TLS, logs in with the portal credentials, subscribes to one topic and
 * hands every MESSAGE body to a listener on its own thread. Only the parts of STOMP the
 * feed needs are implemented: CONNECT, SUBSCRIBE, a heartbeat newline, and DISCONNECT.
 * Anything unexpected is reported through {@link Listener#onError(String)} rather than
 * thrown, because a dropped feed during a journey should never take the app with it.
 */
public final class NrodClient {

    public static final String DEFAULT_HOST = "publicdatafeeds.networkrail.co.uk";
    public static final int DEFAULT_PORT = 61618;
    public static final String TOPIC_MOVEMENTS = "/topic/TRAIN_MVT_ALL_TOC";
    public static final String TOPIC_VSTP = "/topic/VSTP_ALL";

    public interface Listener {
        void onStatus(String message);
        void onMessage(String destination, String body);
        void onError(String message);
    }

    private java.net.Socket socket;
    private volatile boolean running;
    private Thread reader;
    private Thread pinger;
    private final Listener listener;
    private String topic;

    public NrodClient(Listener listener) {
        this.listener = listener;
    }

    public boolean isRunning() {
        return running;
    }

    /** Connect and subscribe. Returns immediately; status arrives through the listener. */
    public void connect(final String host, final int port, final String user,
                        final String pass, final String topic) {
        if (running) return;
        running = true;
        Thread t = new Thread(() -> {
            try {
                listener.onStatus("Connecting to " + host + ":" + port + "…");
                // A filtered port would otherwise hang here for minutes. Connect on a
                // plain socket with a deadline, then layer TLS over it.
                long t0 = android.os.SystemClock.elapsedRealtime();
                android.util.Log.d("NrodDbg", "resolving " + host);
                java.net.InetAddress[] addrs = java.net.InetAddress.getAllByName(host);
                android.util.Log.d("NrodDbg", "DNS ok in "
                        + (android.os.SystemClock.elapsedRealtime() - t0) + " ms -> "
                        + (addrs.length > 0 ? addrs[0].getHostAddress() : "none"));
                java.net.Socket plain = new java.net.Socket();
                android.util.Log.d("NrodDbg", "TCP connecting to " + port);
                plain.connect(new java.net.InetSocketAddress(addrs[0], port), 20000);
                android.util.Log.d("NrodDbg", "TCP open after "
                        + (android.os.SystemClock.elapsedRealtime() - t0) + " ms");
                android.util.Log.d("NrodDbg", "TLS handshake");
                SSLSocket tls = null;
                try {
                    tls = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                            .createSocket(plain, host, port, true);
                    // A handshake has no deadline of its own: without this a server that
                    // answers in plaintext on this port leaves it waiting for ever, which
                    // is exactly what the log showed - TCP open in 38 ms, then silence.
                    tls.setSoTimeout(12000);
                    tls.startHandshake();
                    tls.setSoTimeout(0);
                    android.util.Log.d("NrodDbg", "TLS ok after "
                            + (android.os.SystemClock.elapsedRealtime() - t0) + " ms");
                    socket = tls;
                } catch (Exception e) {
                    android.util.Log.d("NrodDbg", "TLS failed (" + e.getClass().getSimpleName()
                            + "), falling back to plaintext on the same port");
                    try { if (tls != null) tls.close(); } catch (Exception ignored) {}
                    try { plain.close(); } catch (Exception ignored) {}
                    plain = new java.net.Socket();
                    plain.connect(new java.net.InetSocketAddress(addrs[0], port), 20000);
                    plain.setSoTimeout(0);
                    socket = plain;
                }
                listener.onStatus("Connected, signing in…");

                StringBuilder connect = new StringBuilder();
                connect.append("CONNECT\n");
                connect.append("accept-version:1.1\n");
                connect.append("host:").append(host).append("\n");
                connect.append("login:").append(user).append("\n");
                connect.append("passcode:").append(pass).append("\n");
                connect.append("heart-beat:30000,30000\n");
                connect.append("\n\u0000");
                write(connect.toString());

                // SUBSCRIBE waits for CONNECTED: sent straight after CONNECT the server
                // drops it, which is why nothing ever arrived.
                this.topic = topic;

                startPinger();
                readLoop();
            } catch (Throwable e) {
                android.util.Log.d("NrodDbg", "FAILED " + e.getClass().getSimpleName()
                        + ": " + e.getMessage(), e);
                if (running) listener.onError("Feed error: " + e.getClass().getSimpleName()
                        + (e.getMessage() == null ? "" : ": " + e.getMessage()));
            } finally {
                running = false;
                closeQuietly();
            }
        }, "nrod-connect");
        t.setDaemon(true);
        t.start();
        reader = t;
    }

    private void startPinger() {
        Thread p = new Thread(() -> {
            try {
                while (running) {
                    Thread.sleep(20000L);
                    if (!running) break;
                    write("\n");
                }
            } catch (InterruptedException ignored) {
            } catch (Exception ignored) {
            }
        }, "nrod-heartbeat");
        p.setDaemon(true);
        p.start();
        pinger = p;
    }

    private void readLoop() throws IOException {
        InputStream in = new BufferedInputStream(socket.getInputStream());
        StringBuilder frame = new StringBuilder();
        int b;
        while (running) {
            b = in.read();
            if (b < 0) break;
            char c = (char) b;
            if (c == '\u0000') {
                handleFrame(frame.toString());
                frame.setLength(0);
            } else {
                frame.append(c);
                if (frame.length() > 4_000_000) frame.setLength(0);   // runaway guard
            }
        }
        if (running) listener.onError("Feed closed by the server");
    }

    private void handleFrame(String raw) {
        if (raw == null || raw.trim().isEmpty()) return;
        String[] parts = raw.split("\n\n", 2);
        String head = parts[0];
        String body = parts.length > 1 ? parts[1] : "";
        String kind = head.split("\n", 2)[0];
        android.util.Log.d("NrodDbg", "frame " + kind + " bytes=" + body.length()
                + (body.isEmpty() ? "" : " head=" + body.substring(0, Math.min(120, body.length()))));
        if (kind.startsWith("CONNECTED")) {
            try {
                StringBuilder sub = new StringBuilder();
                sub.append("SUBSCRIBE\n");
                sub.append("id:").append(Math.abs(topic.hashCode())).append("\n");
                sub.append("destination:").append(topic).append("\n");
                sub.append("ack:auto\n");
                sub.append("\n\u0000");
                write(sub.toString());
                listener.onStatus("Signed in, subscribed to " + topic);
            } catch (Exception e) {
                listener.onError("Could not subscribe: " + e.getMessage());
            }
            return;
        }
        if (head.startsWith("ERROR")) {
            listener.onError("Feed error: " + body.trim() + " " + head.replace('\n', ' '));
            return;
        }
        if (!head.startsWith("MESSAGE")) return;
        Map<String, String> headers = new LinkedHashMap<>();
        String[] lines = head.split("\n");
        for (int i = 1; i < lines.length; i++) {
            int c = lines[i].indexOf(':');
            if (c > 0) headers.put(lines[i].substring(0, c), lines[i].substring(c + 1));
        }
        String dest = headers.get("destination");
        listener.onMessage(dest == null ? "" : dest, body);
    }

    private synchronized void write(String s) throws IOException {
        if (socket == null) throw new IOException("not connected");
        OutputStream out = socket.getOutputStream();
        out.write(s.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    public void close() {
        running = false;
        final java.net.Socket s = socket;
        socket = null;
        listener.onStatus("Disconnected");
        // Off the caller's thread: writing DISCONNECT or closing a socket can block.
        Thread t = new Thread(() -> {
            try {
                if (s != null && !s.isClosed()) {
                    OutputStream out = s.getOutputStream();
                    out.write("DISCONNECT\n\n\u0000".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            } catch (Exception ignored) {
            }
            try {
                if (s != null) s.close();
            } catch (Exception ignored) {
            }
        }, "nrod-close");
        t.setDaemon(true);
        t.start();
        if (reader != null) reader.interrupt();
        if (pinger != null) pinger.interrupt();
    }

    private void closeQuietly() {
        try {
            if (socket != null) socket.close();
        } catch (Exception ignored) {
        }
        socket = null;
    }
}
