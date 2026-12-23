package hk.chris.proxy;

import java.io.*;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Locale;

/** Downloads an exact signed APK. An unchanged compressed native entry can be copied
 * from the installed base APK. The manifest digest authenticates the whole result. */
final class ApkTransfer {
    static final long LIMIT = 256L << 20;
    private static final int BLOCK = 256 << 10;
    private static final long PREFIX_MARGIN = 512L << 10;
    private static final byte[] CORE = "lib/arm64-v8a/libbox.so".getBytes(StandardCharsets.US_ASCII);

    interface Request {
        HttpURLConnection open() throws IOException;
        default HttpURLConnection redirect(String location) throws IOException {
            throw new IOException("不允許更新站轉址");
        }
        void close(HttpURLConnection connection);
        void check() throws InterruptedIOException;
        void progress(String phase, long ready, long total);
    }

    static final class Core {
        long offset, compressed, unpacked, crc;
        int method;
    }

    // Scan only ordinary local ZIP headers emitted by the Android packager.
    // Data descriptors, ZIP64 or a different layout simply use a full download.
    private static Core findCore(File apk) throws IOException {
        if (!apk.isFile()) return null;
        try (RandomAccessFile in = new RandomAccessFile(apk, "r")) {
            long pos = 0, end = in.length();
            for (int entry = 0; entry < 8192 && pos + 30 <= end; entry++) {
                in.seek(pos);
                if (in.readInt() != 0x504b0304) return null;
                in.skipBytes(2);
                int flags = Short.toUnsignedInt(Short.reverseBytes(in.readShort()));
                if ((flags & 9) != 0) return null;
                Core core = new Core();
                core.method = Short.toUnsignedInt(Short.reverseBytes(in.readShort()));
                in.skipBytes(4);
                core.crc = Integer.toUnsignedLong(Integer.reverseBytes(in.readInt()));
                core.compressed = Integer.toUnsignedLong(Integer.reverseBytes(in.readInt()));
                core.unpacked = Integer.toUnsignedLong(Integer.reverseBytes(in.readInt()));
                int nameLen = Short.toUnsignedInt(Short.reverseBytes(in.readShort()));
                int extraLen = Short.toUnsignedInt(Short.reverseBytes(in.readShort()));
                core.offset = pos + 30 + nameLen + extraLen;
                if (core.offset > end || core.compressed > LIMIT) return null;
                if (nameLen == CORE.length) {
                    byte[] name = new byte[nameLen];
                    in.readFully(name);
                    if (Arrays.equals(name, CORE)) return core;
                }
                pos = core.offset + core.compressed;
            }
            return null;
        }
    }

    static void download(Request request, File installed, File partial, long size, String sha) throws IOException {
        if (size != -1 && (size <= 0 || size > LIMIT)) throw new IOException("更新套件容量無效");
        Core local = null;
        try { local = findCore(installed); } catch (IOException ignored) { /* split or unreadable base */ }
        byte[] buffer = new byte[BLOCK];
        try (RandomAccessFile out = new RandomAccessFile(partial, "rw")) {
            out.setLength(0);
            long prefix = local == null ? 0 : local.offset + PREFIX_MARGIN;
            boolean accelerated = size > prefix && prefix > 0 && local.compressed > 2 * PREFIX_MARGIN
                    && local.offset + local.compressed <= installed.length() && prefix < size / 2;
            if (accelerated) {
                try {
                    // Servers without Range may return 200. Consume that body once.
                    boolean ranged = fetch(request, out, 0, prefix - 1, size, buffer);
                    if (ranged) {
                        Core target = findCore(partial);
                        if (target != null && target.compressed == local.compressed && target.method == local.method
                                && target.crc == local.crc && target.unpacked == local.unpacked
                                && target.offset + target.compressed < size) {
                            try (RandomAccessFile source = new RandomAccessFile(installed, "r")) {
                                source.seek(local.offset);
                                out.seek(target.offset);
                                long left = local.compressed;
                                while (left > 0) {
                                    request.check();
                                    int n = (int) Math.min(left, buffer.length);
                                    source.readFully(buffer, 0, n);
                                    out.write(buffer, 0, n);
                                    left -= n;
                                    request.progress("重用已安裝核心", out.getFilePointer(), size);
                                }
                            }
                        }
                        fetch(request, out, out.getFilePointer(), size - 1, size, buffer);
                    }
                    if (matches(request, partial, size, sha, buffer)) return;
                    if (!ranged) throw new IOException("SHA-256 校驗不符");
                } catch (InvalidRange ignored) {
                    // A mirror can change its Range policy between requests.
                }
                request.check();
                out.setLength(0);
                out.seek(0);
            }
            fetch(request, out, 0, -1, size, buffer);
            if (!matches(request, partial, size, sha, buffer)) throw new IOException("SHA-256 校驗不符");
        }
    }

    private static final class InvalidRange extends IOException {}

    private static boolean fetch(Request request, RandomAccessFile out, long start, long end, long size,
                                 byte[] buffer) throws IOException {
        request.check();
        HttpURLConnection conn = request.open();
        try {
            if (end >= 0) conn.setRequestProperty("Range", "bytes=" + start + "-" + end);
            int status = conn.getResponseCode();
            if (status == 302 || status == 307) {
                String location = conn.getHeaderField("Location");
                request.close(conn);
                conn = null;
                request.check();
                conn = request.redirect(location);
                if (end >= 0) conn.setRequestProperty("Range", "bytes=" + start + "-" + end);
                status = conn.getResponseCode();
            }
            long length = conn.getContentLengthLong();
            boolean ranged = status == 206 && end >= 0;
            long expected = size;
            if (ranged) {
                String range = "bytes " + start + "-" + end + "/" + size;
                expected = end - start + 1;
                if (!range.equals(conn.getHeaderField("Content-Range")) || (length >= 0 && length != expected))
                    throw new InvalidRange();
            } else if (status == 200) {
                if (size > 0 && length >= 0 && size != length) throw new IOException("套件大小與更新清單不符");
                if (start != 0) { out.setLength(0); out.seek(0); }
                if (expected < 0) expected = length;
            } else if (end >= 0 && status == 416) {
                throw new InvalidRange();
            } else {
                throw new IOException("下載站回應 HTTP " + status);
            }
            if (expected > LIMIT) throw new IOException("更新套件過大");
            long copied = 0;
            try (InputStream input = conn.getInputStream()) {
                int n;
                while ((n = input.read(buffer)) != -1) {
                    request.check();
                    copied += n;
                    if ((expected >= 0 && copied > expected) || out.getFilePointer() + n > LIMIT)
                        throw new IOException("下載超過預期大小");
                    out.write(buffer, 0, n);
                    request.progress("下載更新", out.getFilePointer(), size > 0 ? size : expected);
                }
            }
            if (expected >= 0 && copied != expected) throw new IOException("下載不完整");
            return ranged;
        } finally { if (conn != null) request.close(conn); }
    }

    static boolean matches(Request request, File apk, long size, String hash, byte[] buffer) throws IOException {
        long length = apk.length();
        if (!apk.isFile() || length <= 0 || length > LIMIT || (size > 0 && length != size)) return false;
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
        try (InputStream in = new FileInputStream(apk)) {
            long checked = 0;
            int n;
            while ((n = in.read(buffer)) != -1) {
                request.check();
                digest.update(buffer, 0, n);
                checked += n;
                request.progress("驗證安裝檔", checked, length);
            }
        }
        StringBuilder hex = new StringBuilder(64);
        for (byte b : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", b & 255));
        return hash.equalsIgnoreCase(hex.toString());
    }
}
