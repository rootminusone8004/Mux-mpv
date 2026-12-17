package com.mhrahmankwoshik.muxmpv;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * mpv's JSON IPC over a loopback TCP connection.
 *
 * <p>The app listens on 127.0.0.1:{@code port}; the hook in Termux runs socat, which connects
 * mpv's IPC socket to that port. Before trusting a connection the bridge asks it for
 * {@code user-data/mux-mpv/token} and compares the answer with the token the hook passed
 * in the launch intent, so another app can't pose as mpv. mpv itself never listens on TCP.
 *
 * <p>All callbacks run on the main thread.
 */
final class MpvBridge {

    interface Listener {
        void onAttached();
        void onEvent(JSONObject event);
        /** The connection ended or never came; {@code error} is null for a normal close. */
        void onClosed(String error);
    }

    interface Reply {
        /** {@code error} is "success" when the command worked. */
        void onReply(Object data, String error);
    }

    private static final String TAG = "MpvBridge";
    private static final int ACCEPT_TIMEOUT_MS = 20_000;
    private static final int HANDSHAKE_TIMEOUT_MS = 3_000;
    private static final int HANDSHAKE_ID = 1;

    private final int port;
    private final String token;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private final Map<Integer, Reply> pending = new ConcurrentHashMap<>();
    private final AtomicInteger nextId = new AtomicInteger(100);

    private volatile boolean closed;
    private volatile ServerSocket server;
    private volatile Socket socket;
    private volatile OutputStream out;

    MpvBridge(int port, String token, Listener listener) {
        this.port = port;
        this.token = token;
        this.listener = listener;
    }

    int port() {
        return port;
    }

    void start() {
        Thread t = new Thread(this::run, "mpv-bridge-" + port);
        t.setDaemon(true);
        t.start();
    }

    /** Sends a command; {@code reply} may be null. */
    void command(Reply reply, Object... args) {
        JSONArray cmd = new JSONArray();
        for (Object a : args) cmd.put(a);
        int id = nextId.getAndIncrement();
        if (reply != null) pending.put(id, reply);
        JSONObject msg = new JSONObject();
        try {
            msg.put("command", cmd);
            msg.put("request_id", id);
        } catch (JSONException e) {
            throw new IllegalArgumentException(e);
        }
        write(msg.toString());
    }

    void command(Object... args) {
        command(null, args);
    }

    void close() {
        if (closed) return;
        closed = true;
        closeQuietly(server);
        closeQuietly(socket);
        writer.shutdownNow();
        pending.clear();
    }

    /** Closes once every command sent so far has been written. */
    void closeAfterPending() {
        if (closed) return;
        try {
            writer.execute(this::close);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            close();
        }
    }

    boolean isClosed() {
        return closed;
    }

    // ---- connection ------------------------------------------------------------------------

    private void run() {
        String error = null;
        try {
            ServerSocket ss = new ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"));
            server = ss;
            long deadline = System.currentTimeMillis() + ACCEPT_TIMEOUT_MS;
            Socket s = null;
            BufferedReader in = null;
            while (!closed) {
                int left = (int) (deadline - System.currentTimeMillis());
                if (left <= 0) throw new SocketTimeoutException("no connection");
                ss.setSoTimeout(left);
                Socket candidate = ss.accept();
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(candidate.getInputStream(), StandardCharsets.UTF_8));
                if (handshake(candidate, reader)) {
                    s = candidate;
                    in = reader;
                    break;
                }
                Log.w(TAG, "rejected a connection that did not know the token");
                closeQuietly(candidate);
            }
            closeQuietly(ss);
            if (closed || s == null) return;
            socket = s;
            out = s.getOutputStream();
            main.post(() -> {
                if (!closed) listener.onAttached();
            });
            readLoop(in);
        } catch (SocketTimeoutException e) {
            error = "timeout";
        } catch (IOException e) {
            if (!closed) error = e.getMessage() != null ? e.getMessage() : e.toString();
        } finally {
            boolean wasOpen = !closed;
            close();
            if (wasOpen) {
                String err = error;
                main.post(() -> listener.onClosed(err));
            }
        }
    }

    private boolean handshake(Socket s, BufferedReader in) throws IOException {
        s.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
        String request = "{\"command\":[\"get_property\",\"user-data/mux-mpv/token\"],\"request_id\":"
                + HANDSHAKE_ID + "}\n";
        s.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
        s.getOutputStream().flush();
        try {
            String line;
            while ((line = in.readLine()) != null) {
                JSONObject msg = parse(line);
                if (msg == null || msg.optInt("request_id", -1) != HANDSHAKE_ID) continue;
                boolean ok = token != null && token.equals(msg.optString("data", null));
                if (ok) s.setSoTimeout(0);
                return ok;
            }
        } catch (SocketTimeoutException ignored) {
            // fall through: not mpv, or not ours
        }
        return false;
    }

    private void readLoop(BufferedReader in) throws IOException {
        String line;
        while (!closed && (line = in.readLine()) != null) {
            JSONObject msg = parse(line);
            if (msg == null) continue;
            if (msg.has("event")) {
                main.post(() -> {
                    if (!closed) listener.onEvent(msg);
                });
            } else if (msg.has("request_id")) {
                Reply reply = pending.remove(msg.optInt("request_id"));
                if (reply != null) {
                    Object data = msg.opt("data");
                    String err = msg.optString("error", "success");
                    main.post(() -> {
                        if (!closed) reply.onReply(data == JSONObject.NULL ? null : data, err);
                    });
                }
            }
        }
    }

    private void write(String line) {
        if (closed) return;
        try {
            writer.execute(() -> {
                OutputStream o = out;
                if (o == null || closed) return;
                try {
                    o.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                    o.flush();
                } catch (IOException e) {
                    Log.w(TAG, "write failed", e);
                    closeQuietly(socket);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // closing
        }
    }

    private static JSONObject parse(String line) {
        try {
            return new JSONObject(line);
        } catch (JSONException e) {
            return null;
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (IOException ignored) {
        }
    }
}
