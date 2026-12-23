package hk.chris.proxy;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.function.LongSupplier;

/** Small public version manifests only. The APK transfer has its own timeouts and integrity checks. */
final class UpdateFeed {
    interface Request {
        HttpURLConnection open() throws Exception;
        void close(HttpURLConnection connection);
        void check() throws IOException;
    }

    private final LongSupplier elapsedMillis;
    private volatile Response cached;

    UpdateFeed(LongSupplier elapsedMillis) {
        this.elapsedMillis = elapsedMillis;
    }

    final class Response {
        final String body;
        private final String address;
        private final long expiresAt;

        private Response(String body, String address, long expiresAt) {
            this.body = body;
            this.address = address;
            this.expiresAt = expiresAt;
        }

        // Call only after the app validates package, download URL, version and digest.
        void remember() {
            if (expiresAt > elapsedMillis.getAsLong()) cached = this;
        }
    }

    Response read(URL url, Request request) throws Exception {
        request.check();
        Response previous = cached;
        if (previous != null && previous.address.equals(url.toExternalForm())
                && elapsedMillis.getAsLong() < previous.expiresAt) return previous;
        try {
            return fetch(url, request, 3000);
        } catch (SocketTimeoutException | SocketException | EOFException transientFailure) {
            request.check();
            return fetch(url, request, 5000);
        }
    }

    private Response fetch(URL url, Request request, int timeout) throws Exception {
        long started = elapsedMillis.getAsLong();
        HttpURLConnection connection = request.open();
        try {
            connection.setConnectTimeout(timeout);
            connection.setReadTimeout(timeout);
            int status = connection.getResponseCode();
            if (GitHubRelease.API.equals(url.toExternalForm()) && (status == 403 || status == 429))
                throw new IOException("GitHub 暫時限制請求，請稍後再試");
            if (status != 200) throw new IOException("更新站回應 HTTP " + status);
            int length = connection.getContentLength();
            if (length > 32768) throw new IOException("更新資訊過大");
            try (InputStream input = connection.getInputStream()) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    request.check();
                    if (bytes.size() + count > 32768) throw new IOException("更新資訊過大");
                    bytes.write(buffer, 0, count);
                }
                if (length >= 0 && bytes.size() < length) throw new EOFException("更新資訊傳輸中斷");
                request.check();
                // Honor only the mirror's exact short freshness policy. Never extend on cache hits.
                boolean reusable = url.getQuery() == null
                        && "max-age=30".equalsIgnoreCase(connection.getHeaderField("Cache-Control"))
                        && connection.getHeaderField("Age") == null
                        && connection.getHeaderField("Vary") == null
                        && connection.getHeaderField("Set-Cookie") == null;
                return new Response(bytes.toString(StandardCharsets.UTF_8.name()), url.toExternalForm(),
                        reusable ? started + 30000 : 0);
            }
        } finally {
            request.close(connection);
        }
    }
}
