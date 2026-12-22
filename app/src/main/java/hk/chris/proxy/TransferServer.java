package hk.chris.proxy;

import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Exporter side of the two-stage transfer, following Chris Secure's pairing:
 * show QR and wait → the new phone asks (name + six-digit check code) →
 * the owner approves and an OTP is shown → the new phone types the OTP →
 * only then is the bundle sent, encrypted. The QR carries no settings, only
 * an address, a one-time token and this session's public key. The first
 * phone with a valid token is bound; nobody else can claim, even with the OTP.
 */
public final class TransferServer {
    public static final String SCHEME_PREFIX = "chrisproxy://transfer?";
    static final long SESSION_MILLIS = 10 * 60 * 1000;
    static final long OTP_MILLIS = 5 * 60 * 1000;
    static final int MAX_OTP_ATTEMPTS = 5;

    public interface Listener {
        void onRequest(String deviceName, String checkCode);
        void onApproved(String otp);
        void onOtpWrong(int attemptsLeft);
        void onDone();
        void onFailed(String reason);
    }

    private static final int HELLO_TIMEOUT_MS = 5000;
    private static final int MAX_PENDING = 4;
    private final java.util.Set<Socket> pending = new java.util.HashSet<>();
    private final java.util.concurrent.ScheduledThreadPoolExecutor timers =
            new java.util.concurrent.ScheduledThreadPoolExecutor(1);

    private final Supplier<String> bundle;
    private final Listener listener;
    private volatile String deviceName = "";

    /** This phone's own name, shown on the new phone so the user knows where the settings come from. */
    public void setDeviceName(String name) { deviceName = name == null ? "" : name; }
    private final BlockingQueue<Boolean> decision = new LinkedBlockingQueue<>();
    private volatile ServerSocket server;
    private volatile Socket client;
    private volatile boolean finished;

    public TransferServer(Supplier<String> bundle, Listener listener) {
        timers.setRemoveOnCancelPolicy(true);
        this.bundle = bundle;
        this.listener = listener;
    }

    /** Binds to the given LAN address and returns the QR text. */
    public String start(InetAddress address) throws Exception {
        KeyPair keys = TransferCrypto.newKeyPair();
        byte[] publicKey = keys.getPublic().getEncoded();
        byte[] token = TransferCrypto.random(16);
        server = new ServerSocket();
        server.bind(new InetSocketAddress(address, 0));
        server.setSoTimeout((int) SESSION_MILLIS);
        Thread thread = new Thread(() -> run(keys, publicKey, token), "transfer-export");
        thread.setDaemon(true);
        thread.start();
        String host = address.getHostAddress();
        if (host.contains(":")) host = "[" + host + "]";
        return SCHEME_PREFIX + "v=1&h=" + java.net.URLEncoder.encode(host, "UTF-8") + "&p=" + server.getLocalPort()
                + "&k=" + b64(publicKey) + "&s=" + b64(token);
    }

    private final java.util.concurrent.atomic.AtomicBoolean decided = new java.util.concurrent.atomic.AtomicBoolean();

    /** Only the first approve/reject counts; a double tap must not queue a second decision. */
    public void approve() { if (decided.compareAndSet(false, true)) decision.offer(true); }

    public void reject() { if (decided.compareAndSet(false, true)) decision.offer(false); }

    public synchronized void close() {
        finished = true;
        decision.offer(false);
        closeQuietly(client);
        stopAccepting();
    }

    private synchronized void stopAccepting() {
        try { if (server != null) server.close(); } catch (Exception ignored) {}
        for (Socket socket : pending) closeQuietly(socket);
        timers.shutdownNow();
    }

    private void run(KeyPair keys, byte[] publicKey, byte[] token) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SESSION_MILLIS);
        try {
            while (!finished && client == null) {
                long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remaining <= 0) throw new SocketTimeoutException();
                server.setSoTimeout((int) remaining);
                Socket socket = server.accept();
                synchronized (this) {
                    if (finished || client != null || pending.size() >= MAX_PENDING) {
                        closeQuietly(socket);
                        continue;
                    }
                    pending.add(socket);
                    java.util.concurrent.ScheduledFuture<?> timeout = timers.schedule(
                            () -> expireHello(socket), Math.min(HELLO_TIMEOUT_MS, remaining), TimeUnit.MILLISECONDS);
                    Thread worker = new Thread(() -> handleHello(socket, keys, publicKey, token, timeout), "transfer-hello");
                    worker.setDaemon(true);
                    worker.start();
                }
            }
        } catch (Exception e) {
            synchronized (this) {
                if (!finished && client == null) fail(e instanceof SocketTimeoutException ? "轉移已逾時，請重新開始" : "連線中斷");
            }
        } finally {
            stopAccepting();
        }
    }

    private synchronized void expireHello(Socket socket) {
        if (pending.contains(socket)) closeQuietly(socket);
    }

    private void handleHello(Socket socket, KeyPair keys, byte[] publicKey, byte[] token,
                             java.util.concurrent.ScheduledFuture<?> timeout) {
        try (Socket connection = socket) {
            DataInputStream in = new DataInputStream(connection.getInputStream());
            JSONObject hello = new JSONObject(new String(TransferCrypto.readFrame(in, 4096), StandardCharsets.UTF_8));
            if (!"hello".equals(hello.optString("t")) || !MessageDigest.isEqual(unb64(hello.optString("s")), token)) return;
            synchronized (this) {
                if (finished || client != null || socket.isClosed() || server.isClosed()) return;
                pending.remove(socket);
                client = socket;
                stopAccepting();
            }
            connection.setSoTimeout((int) SESSION_MILLIS);
            serve(keys, publicKey, token, hello, in, new DataOutputStream(connection.getOutputStream()));
        } catch (Exception e) {
            if (client == socket && !finished) fail("連線中斷");
        } finally {
            timeout.cancel(false);
            synchronized (this) { pending.remove(socket); }
        }
    }

    private void serve(KeyPair keys, byte[] publicKey, byte[] token, JSONObject hello,
                       DataInputStream in, DataOutputStream out) throws Exception {
        byte[] importerKey = unb64(hello.getString("k"));
        TransferCrypto.Session session = TransferCrypto.derive(keys, publicKey, importerKey, token, true);
        String name = hello.optString("n", "另一支手機");
        if (name.length() > 60) name = name.substring(0, 60);
        session.send(out, new JSONObject().put("t", "wait").put("n", deviceName).toString());
        listener.onRequest(name, session.checkCode);

        Boolean approved = decision.poll(SESSION_MILLIS, TimeUnit.MILLISECONDS);
        if (approved == null || !approved || finished) {
            session.send(out, new JSONObject().put("t", "rejected").toString());
            fail(approved == null ? "等待核准逾時" : "已拒絕這次轉移");
            return;
        }
        String otp = TransferCrypto.otp();
        long otpDeadline = System.currentTimeMillis() + OTP_MILLIS;
        session.send(out, new JSONObject().put("t", "approved").toString());
        listener.onApproved(otp);

        for (int attempts = 0; attempts < MAX_OTP_ATTEMPTS; ) {
            client.setSoTimeout((int) Math.max(1000, otpDeadline - System.currentTimeMillis()));
            JSONObject message;
            try {
                message = new JSONObject(session.receive(in));
            } catch (SocketTimeoutException e) {
                session.send(out, new JSONObject().put("t", "expired").toString());
                fail("OTP 已過期，請重新開始");
                return;
            }
            if (!"otp".equals(message.optString("t"))) continue;
            if (System.currentTimeMillis() > otpDeadline) {
                session.send(out, new JSONObject().put("t", "expired").toString());
                fail("OTP 已過期，請重新開始");
                return;
            }
            if (TransferCrypto.constantTimeEquals(otp, message.optString("otp"))) {
                session.send(out, new JSONObject().put("t", "bundle").put("data", bundle.get()).toString());
                finished = true;
                listener.onDone();
                return;
            }
            attempts++;
            int left = MAX_OTP_ATTEMPTS - attempts;
            if (left > 0) {
                session.send(out, new JSONObject().put("t", "otp_wrong").put("left", left).toString());
                listener.onOtpWrong(left);
            }
        }
        session.send(out, new JSONObject().put("t", "cancelled").toString());
        fail("OTP 錯誤次數過多，已取消");
    }

    private void fail(String reason) {
        if (finished) return;
        finished = true;
        listener.onFailed(reason);
    }

    static String b64(byte[] data) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
    }

    static byte[] unb64(String value) {
        try {
            return Base64.getUrlDecoder().decode(value);
        } catch (IllegalArgumentException e) {
            return new byte[0];
        }
    }

    private static void closeQuietly(Socket socket) {
        try { if (socket != null) socket.close(); } catch (Exception ignored) {}
    }
}
