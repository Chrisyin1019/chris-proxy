package hk.chris.proxy;

import static org.junit.Assert.*;
import java.io.*;
import java.net.HttpURLConnection;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.*;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ApkTransferTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private static byte[] apk(byte[] core, int headerSize) throws Exception {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(result)) {
            for (String name : new String[]{"header", "lib/arm64-v8a/libbox.so", "tail"}) {
                byte[] data = name.equals("header") ? new byte[headerSize] : name.equals("tail") ? new byte[1234] : core;
                CRC32 crc = new CRC32();
                crc.update(data);
                ZipEntry entry = new ZipEntry(name);
                entry.setSize(data.length);
                entry.setMethod(ZipEntry.STORED);
                entry.setCrc(crc.getValue());
                zip.putNextEntry(entry);
                zip.write(data);
                zip.closeEntry();
            }
        }
        return result.toByteArray();
    }

    static class Source implements ApkTransfer.Request {
        final byte[] bytes;
        boolean range = true, cancel, badHeader;
        int calls, received;
        Source(byte[] bytes) { this.bytes = bytes; }
        public HttpURLConnection open() {
            calls++;
            return new HttpURLConnection(null) {
                int start, end = bytes.length - 1;
                public int getResponseCode() {
                    String value = getRequestProperty("Range");
                    if (!range || value == null) return 200;
                    String[] parts = value.substring(6).split("-");
                    start = Integer.parseInt(parts[0]);
                    end = Integer.parseInt(parts[1]);
                    return 206;
                }
                public InputStream getInputStream() {
                    received += end - start + 1;
                    return new ByteArrayInputStream(bytes, start, end-start+1);
                }
                public String getHeaderField(String field) {
                    return badHeader ? "" : "bytes " + start + "-" + end + "/" + bytes.length;
                }
                public long getContentLengthLong() { return end-start+1; }
                public void connect() {}
                public void disconnect() {}
                public boolean usingProxy() { return false; }
            };
        }
        public void close(HttpURLConnection c) { c.disconnect(); }
        public void check() throws InterruptedIOException { if (cancel) throw new InterruptedIOException(); }
        public void progress(String phase,long done,long total) {}
    }
    private static String hash(byte[] data) throws Exception {
        StringBuilder value = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(data)) value.append(String.format("%02x", b));
        return value.toString();
    }
    private final byte[] core = new byte[2 << 20];
    private void transfer(Source src, boolean corruptLocal) throws Exception {
        File installed = tmp.newFile();
        byte[] before = apk(core, 512);
        if (corruptLocal) before[100000] ^= 1;
        Files.write(installed.toPath(), before);
        File out = tmp.newFile();
        ApkTransfer.download(src, installed, out, src.bytes.length, hash(src.bytes));
        assertArrayEquals(src.bytes, Files.readAllBytes(out.toPath()));
    }
    @Test public void reusesCoreAtChangedOffset() throws Exception {
        Source src = new Source(apk(core, 1024));
        transfer(src, false);
        assertEquals(2, src.calls);
        assertTrue(src.received < src.bytes.length/2);
    }
    @Test public void serverIgnoringRangeStreamsOnlyOnce() throws Exception {
        Source src = new Source(apk(core, 1024));
        src.range=false;
        transfer(src, false);
        assertEquals(1,src.calls);
        assertEquals(src.bytes.length,src.received);
    }
    @Test public void changedCoreFetchesRemainder() throws Exception {
        byte[] changed = core.clone(); changed[80000]=1;
        Source src = new Source(apk(changed, 1024));
        transfer(src,false);
        assertEquals(src.bytes.length,src.received);
    }
    @Test public void incorrectRangeFallsBackToWholeFile() throws Exception {
        Source src = new Source(apk(core, 1024));
        src.badHeader=true;
        transfer(src,false);
        assertEquals(2,src.calls);
    }
    @Test public void badLocalBytesRetryFullAndValidate() throws Exception {
        Source src = new Source(apk(core, 1024));
        transfer(src,true);
        assertEquals(3,src.calls);
    }
    @Test public void cancellationDuringCopyStopsRequests() throws Exception {
        Source src = new Source(apk(core,1024)) {
            public void progress(String phase,long n,long total) { cancel=true; }
        };
        assertThrows(InterruptedIOException.class, () -> transfer(src,false));
        assertEquals(1,src.calls);
    }

    private static HttpURLConnection moved() {
        return new HttpURLConnection(null) {
            public int getResponseCode() { return 302; }
            public String getHeaderField(String field) { return "test"; }
            public void connect() {}
            public void disconnect() {}
            public boolean usingProxy() { return false; }
        };
    }

    @Test public void redirectPreservesBothRanges() throws Exception {
        Source src = new Source(apk(core,1024)) {
            public HttpURLConnection open() { return moved(); }
            public HttpURLConnection redirect(String location) {
                assertEquals("test", location);
                return super.open();
            }
        };
        transfer(src, false);
        assertEquals(2, src.calls);
        assertTrue(src.received < src.bytes.length / 2);
    }

    @Test public void rejectsRedirectOnCustomFeedAndSecondHop() throws Exception {
        Source custom = new Source(apk(core,1024)) {
            public HttpURLConnection open() { return moved(); }
        };
        assertThrows(IOException.class, () -> transfer(custom, false));
        Source loop = new Source(apk(core,1024)) {
            public HttpURLConnection open() { return moved(); }
            public HttpURLConnection redirect(String ignored) { return moved(); }
        };
        assertThrows(IOException.class, () -> transfer(loop, false));
    }
}
