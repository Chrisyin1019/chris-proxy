package hk.chris.proxy;

import org.junit.Test;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import javax.net.ssl.SSLHandshakeException;
import static org.junit.Assert.*;

public class UpdateFeedTest {
    private long now;
    private final UpdateFeed feed = new UpdateFeed(() -> now);
    private final URL url;
    private final List<Integer> attempts = new ArrayList<>();
    private int closed;
    private int status = 200;
    private IOException failure;
    private boolean cancelled;
    private String policy = "max-age=30";
    private int length = 2;

    public UpdateFeedTest() throws Exception {
        url = new URL("https://example.test/assets/app.json");
    }

    private final UpdateFeed.Request request = new UpdateFeed.Request() {
        public HttpURLConnection open() {
            return new HttpURLConnection(UpdateFeedTest.this.url) {
                public void connect() {}
                public boolean usingProxy() { return false; }
                public void disconnect() { closed++; }
                public int getResponseCode() throws IOException {
                    assertEquals(getReadTimeout(), getConnectTimeout());
                    attempts.add(getConnectTimeout());
                    if (failure != null) throw failure;
                    return status;
                }
                public int getContentLength() { return length; }
                public String getHeaderField(String key) {
                    return "Cache-Control".equals(key) ? policy : null;
                }
                public InputStream getInputStream() {
                    return new ByteArrayInputStream(new byte[]{'{', '}'});
                }
            };
        }

        public void close(HttpURLConnection connection) { connection.disconnect(); }
        public void check() throws IOException {
            if (cancelled) throw new InterruptedIOException();
        }
    };

    @Test public void validatedResultsExpireEvenWhenReadOften() throws Exception {
        feed.read(url, request); // App rejected it.
        feed.read(url, request).remember();
        now = 29999;
        feed.read(url, request).remember();
        assertEquals(2, closed);
        now = 30000;
        feed.read(url, request).remember();
        assertEquals(3, closed);
        feed.read(new URL("https://elsewhere.test/assets/app.json"), request);
        assertEquals(4, closed);
    }

    @Test public void noStoreAndQueryUrlsNeverEnterMemoryCache() throws Exception {
        policy = "no-store";
        feed.read(url, request).remember();
        feed.read(url, request).remember();
        policy = "max-age=30";
        URL query = new URL(url + "?test=1");
        feed.read(query, request).remember();
        feed.read(query, request).remember();
        assertEquals(4, closed);
    }

    @Test public void oneRetryOnlyForTransportFailures() {
        failure = new SocketTimeoutException();
        assertThrows(SocketTimeoutException.class, () -> feed.read(url, request));
        assertEquals(java.util.Arrays.asList(3000, 5000), attempts);
        assertEquals(2, closed);
    }

    @Test public void partialBodyGetsOneRetryButOversizeFailsImmediately() {
        length = 3;
        assertThrows(java.io.EOFException.class, () -> feed.read(url, request));
        assertEquals(2, closed);
        length = 32769;
        assertThrows(IOException.class, () -> feed.read(url, request));
        assertEquals(3, closed);
    }

    @Test public void tlsHttpErrorsAndCancellationDoNotRetry() {
        failure = new SSLHandshakeException("test");
        assertThrows(SSLHandshakeException.class, () -> feed.read(url, request));
        failure = null;
        status = 403;
        assertThrows(IOException.class, () -> feed.read(url, request));
        cancelled = true;
        assertThrows(InterruptedIOException.class, () -> feed.read(url, request));
        assertEquals(2, closed);
    }
}
