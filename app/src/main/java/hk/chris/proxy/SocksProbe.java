package hk.chris.proxy;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** One cancellable test. No resolver or direct connection outside the running Go core. */
final class SocksProbe {
    private volatile Socket active;
    private volatile boolean cancelled;
    private volatile boolean authenticated;

    void cancel() {
        cancelled = true;
        Socket s = active;
        if (s != null) try { s.close(); } catch (IOException ignored) { }
    }

    LinkHealth.Result failure() {
        return authenticated ? LinkHealth.Result.UNREACHABLE : LinkHealth.Result.LOCAL_FAILURE;
    }

    LinkHealth.Result check(ProbePlan plan, boolean wifi) {
        for (String host : new String[]{"cp.cloudflare.com", "connectivitycheck.gstatic.com"}) {
            if (cancelled) break;
            try (Socket socket = new Socket(Proxy.NO_PROXY)) {
                active = socket;
                if (cancelled) break;
                tunnel(socket, plan, wifi, host, 3500);
                try (SSLSocket tls = secure(socket, host)) {
                    OutputStream out = tls.getOutputStream();
                    out.write(("GET /generate_204 HTTP/1.1\r\nHost: " + host
                            + "\r\nConnection: close\r\nCache-Control: no-cache\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    if (accepted(tls.getInputStream())) return LinkHealth.Result.ONLINE;
                }
            } catch (IOException | RuntimeException ignored) {
                if (!authenticated) break;
            } finally {
                active = null;
            }
        }
        return failure();
    }

    static boolean accepted(InputStream stream) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (int i = 0; i < 256; i++) {
            int b = stream.read();
            if (b < 0) break;
            if (b == '\n') return line.toString("US-ASCII").matches("HTTP/1[.][01] 204( [^\\r]*)?\\r?");
            line.write(b);
        }
        return false;
    }

    static SSLSocket secure(Socket socket, String host) throws IOException {
        SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
        SSLSocket tls = (SSLSocket) factory.createSocket(socket, host, 443, true);
        try {
            SSLParameters params = tls.getSSLParameters();
            params.setEndpointIdentificationAlgorithm("HTTPS");
            tls.setSSLParameters(params);
            tls.startHandshake();
            return tls;
        } catch (IOException | RuntimeException failure) {
            tls.close();
            throw failure;
        }
    }

    void tunnel(Socket socket, ProbePlan plan, boolean wifi, String host, int timeout) throws IOException {
        connect(socket, plan, plan.username(wifi), host, timeout);
    }

    void dns(Socket socket, ProbePlan plan) throws IOException {
        connect(socket, plan, plan.user + "-dns", null, 5500);
    }

    private void connect(Socket socket, ProbePlan plan, String user, String host, int timeout) throws IOException {
        socket.connect(new InetSocketAddress("127.0.0.1", plan.port), 1500);
        socket.setSoTimeout(1500);
        DataInputStream in = new DataInputStream(socket.getInputStream());
        OutputStream out = socket.getOutputStream();
        out.write(new byte[]{5, 1, 2});
        if (in.readUnsignedByte() != 5 || in.readUnsignedByte() != 2) throw new IOException("檢測入口拒絕");
        byte[] u = user.getBytes(StandardCharsets.US_ASCII);
        byte[] p = plan.password.getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        data.write(1);
        data.write(u.length);
        data.write(u);
        data.write(p.length);
        data.write(p);
        out.write(data.toByteArray());
        if (in.readUnsignedByte() != 1 || in.readUnsignedByte() != 0) throw new IOException("檢測入口驗證失敗");
        authenticated = true;
        socket.setSoTimeout(timeout);
        data.reset();
        if (host == null) {
            data.write(new byte[]{5, 1, 0, 1, (byte) 172, 19, 0, 2, 0, 53});
        } else {
            byte[] address = host.getBytes(StandardCharsets.US_ASCII);
            data.write(new byte[]{5, 1, 0, 3, (byte) address.length});
            data.write(address);
            data.write(new byte[]{1, (byte) 187});
        }
        out.write(data.toByteArray());
        if (in.readUnsignedByte() != 5 || in.readUnsignedByte() != 0 || in.readUnsignedByte() != 0)
            throw new IOException("出口連線失敗");
        int type = in.readUnsignedByte();
        int size = type == 1 ? 4 : type == 4 ? 16 : type == 3 ? in.readUnsignedByte() : -1;
        if (size <= 0) throw new IOException("無效的出口回應");
        in.readFully(new byte[size + 2]);
    }
}
