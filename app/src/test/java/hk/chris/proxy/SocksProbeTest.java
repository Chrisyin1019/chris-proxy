package hk.chris.proxy;

import static org.junit.Assert.*;
import org.junit.Test;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.*;

public class SocksProbeTest {
    private static boolean valid(String response) throws IOException {
        return SocksProbe.accepted(new ByteArrayInputStream(response.getBytes(StandardCharsets.US_ASCII)));
    }
    @Test public void captivePortalAndTruncatedReplyCannotProveConnectivity() throws Exception {
        assertTrue(valid("HTTP/1.1 204 No Content\r\n"));
        assertTrue(valid("HTTP/1.0 204\r\n"));
        assertFalse(valid("HTTP/1.1 200 OK\r\n"));
        assertFalse(valid("HTTP/1.1 302 Redirect\r\n"));
        assertFalse(valid("HTTP/1.1 204"));
        assertFalse(valid("HTTP/1.1 2049\r\n"));
    }

    @Test public void theOldGreetingOnlyFalsePositiveIsRejected() throws Exception {
        simulate(false);
    }

    @Test public void aWorkingSocksServerWithoutInternetIsNotAHealthyProxy() throws Exception {
        simulate(true);
    }

    private void simulate(boolean authenticate) throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(4000);
            ProbePlan plan = new ProbePlan(server.getLocalPort(), "probe", "pw", "proxy", Collections.emptySet());
            FutureTask<Void> fake = new FutureTask<>(() -> {
                for (int i=0; i<(authenticate ? 2 : 1); i++) {
                    try (Socket s = server.accept()) {
                        s.setSoTimeout(2000);
                        DataInputStream in = new DataInputStream(s.getInputStream());
                        OutputStream out = s.getOutputStream();
                        assertArrayEquals(new byte[]{5,1,2}, in.readNBytes(3));
                        out.write(new byte[]{5,2});
                        if (!authenticate) continue;
                        assertEquals(1, in.read());
                        assertEquals("probe", new String(in.readNBytes(in.readUnsignedByte()), StandardCharsets.US_ASCII));
                        assertEquals("pw", new String(in.readNBytes(in.readUnsignedByte()), StandardCharsets.US_ASCII));
                        out.write(new byte[]{1,0});
                        assertArrayEquals(new byte[]{5,1,0,3}, in.readNBytes(4));
                        String name = new String(in.readNBytes(in.readUnsignedByte()), StandardCharsets.US_ASCII);
                        assertEquals(i == 0 ? "cp.cloudflare.com" : "connectivitycheck.gstatic.com", name);
                        assertEquals(443, in.readUnsignedShort());
                        out.write(new byte[]{5,4,0,1,0,0,0,0,0,0});
                    }
                }
                return null;
            });
            new Thread(fake).start();
            assertEquals(authenticate ? LinkHealth.Result.UNREACHABLE : LinkHealth.Result.LOCAL_FAILURE,
                    new SocksProbe().check(plan, false));
            fake.get(5, TimeUnit.SECONDS);
        }
    }
}
