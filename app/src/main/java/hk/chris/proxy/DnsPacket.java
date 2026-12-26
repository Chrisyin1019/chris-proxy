package hk.chris.proxy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.IDN;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;

/** Small bounded DNS reader for A/AAAA diagnostics. No resolver calls while inspecting an answer. */
final class DnsPacket {
    final String name;
    final int type;
    final int rcode;
    final String result;
    final boolean loopback;
    final boolean unspecified;
    final boolean invalidAddress;
    final int cacheSeconds;

    private DnsPacket(String name, int type, int rcode, String result,
                      boolean loopback, boolean unspecified, boolean invalid, int seconds) {
        this.name = name;
        this.type = type;
        this.rcode = rcode;
        this.result = result;
        this.loopback = loopback;
        this.unspecified = unspecified;
        this.invalidAddress = invalid;
        this.cacheSeconds = seconds;
    }

    String family() { return type == 1 ? "A" : type == 28 ? "AAAA" : "TYPE" + type; }

    boolean publicName() {
        if (name.indexOf('.') < 0) return false;
        for (String suffix : new String[]{".localhost", ".local", ".localdomain", ".lan", ".internal",
                ".home", ".corp", ".intranet", ".arpa", ".test", ".invalid", ".onion"}) {
            if (name.endsWith(suffix)) return false;
        }
        return true;
    }

    boolean refuse() { return publicName() && (loopback || unspecified || invalidAddress); }

    private static boolean invalid(InetAddress ip) {
        if (ip.isMulticastAddress()) return true;
        byte[] address = ip.getAddress();
        // Teredo (2001:0000::/32) encodes the IPv4 server in the next
        // 32 bits. An all-zero server cannot identify a Teredo endpoint.
        if (address.length != 16 || address[0] != 0x20 || address[1] != 1) return false;
        for (int i = 2; i < 8; i++) if (address[i] != 0) return false;
        return true;
    }

    // Return a complete NOERROR response with the original question, no address
    // and no SOA. REFUSED is treated as a failed server by Android and retried.
    static byte[] noData(byte[] request) throws IOException {
        int end = nameEnd(request, 12, new StringBuilder()) + 4;
        if (end > request.length || word(request, 4) != 1) throw new IOException();
        byte[] reply = java.util.Arrays.copyOf(request, end);
        reply[2] = (byte) (0x80 | (request[2] & 1));
        reply[3] = (byte) 0x80;
        java.util.Arrays.fill(reply, 6, 12, (byte) 0);
        return reply;
    }

    static boolean listed(String name, Set<String> suffixes) {
        if (suffixes.isEmpty()) return false;
        String candidate = name;
        for (;;) {
            if (suffixes.contains(candidate)) return true;
            int dot = candidate.indexOf('.');
            if (dot < 0) return false;
            candidate = candidate.substring(dot + 1);
        }
    }

    static String host(String input) {
        String name = input.trim();
        if (name.endsWith(".")) name = name.substring(0, name.length() - 1);
        if (name.length() > 253) throw new IllegalArgumentException();
        name = IDN.toASCII(name, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
        if (name.isEmpty() || name.length() > 253 || name.startsWith(".") || name.endsWith(".")
                || name.contains("..") || name.matches("[0-9.]+")) throw new IllegalArgumentException();
        return name;
    }

    static byte[] query(String host, int type, int id) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(id >>> 8);
        out.write(id);
        out.write(1); out.write(0);
        out.write(0); out.write(1);
        for (int i = 0; i < 6; i++) out.write(0);
        for (String label : host(host).split("[.]")) {
            byte[] bytes = label.getBytes(StandardCharsets.US_ASCII);
            out.write(bytes.length);
            out.write(bytes, 0, bytes.length);
        }
        out.write(0);
        out.write(0); out.write(type);
        out.write(0); out.write(1);
        return out.toByteArray();
    }

    private static int word(byte[] b, int offset) throws IOException {
        if (offset < 0 || offset + 2 > b.length) throw new IOException();
        return ((b[offset] & 255) << 8) | (b[offset + 1] & 255);
    }

    // Names of answer records may be compressed. Skip pointers without following them.
    private static int nameEnd(byte[] b, int at, StringBuilder name) throws IOException {
        int limit = Math.min(at + 255, b.length);
        while (at < limit) {
            int len = b[at++] & 255;
            if (len == 0) return at;
            if ((len & 192) == 192 && name == null && at < limit && (word(b, at - 1) & 16383) < at - 1)
                return at + 1;
            if (len > 63 || at + len > limit) throw new IOException();
            if (name != null) {
                if (name.length() != 0) name.append('.');
                for (int i = at; i < at + len; i++) {
                    int c = b[i] & 255;
                    if (c < 33 || c > 126 || c == '.') throw new IOException();
                    name.append((char) c);
                }
            }
            at += len;
        }
        throw new IOException();
    }

    static DnsPacket answer(byte[] request, byte[] b) throws IOException {
        int flags = word(b, 2);
        if (word(request, 0) != word(b, 0) || (flags & 0x8000) == 0 || word(b, 4) != 1
                || word(request, 4) != 1) throw new IOException();
        StringBuilder question = new StringBuilder();
        int q = nameEnd(b, 12, question);
        StringBuilder original = new StringBuilder();
        int oq = nameEnd(request, 12, original);
        int type = word(b, q);
        if (word(b, q + 2) != 1 || word(request, oq + 2) != 1 || word(request, oq) != type
                || !original.toString().equalsIgnoreCase(question.toString())) throw new IOException();
        String name = question.toString().toLowerCase(Locale.ROOT);
        int count = word(b, 6);
        int pos = q + 4;
        boolean loop = false, zero = false, invalid = false;
        int seconds = (flags & 0x020f) == 0 && count > 0 && word(b, 8) == 0 && word(b, 10) == 0 ? 30 : 0;
        StringBuilder summary = new StringBuilder();
        int addresses = 0;
        for (int i = 0; i < count; i++) {
            int head = nameEnd(b, pos, null);
            int kind = word(b, head);
            int length = word(b, head + 8);
            pos = head + 10 + length;
            if (pos > b.length) throw new IOException();
            if (word(b, head + 4) == 0) seconds = Math.min(seconds, word(b, head + 6));
            if (word(b, head + 2) != 1 || (kind != 1 && kind != 28)) { seconds = 0; continue; }
            if (length != (kind == 1 ? 4 : 16)) throw new IOException();
            InetAddress ip = InetAddress.getByAddress(java.util.Arrays.copyOfRange(b, head + 10, pos));
            boolean unusable = invalid(ip);
            boolean abnormal = ip.isLoopbackAddress() || ip.isAnyLocalAddress() || unusable;
            invalid |= unusable;
            loop |= ip.isLoopbackAddress();
            zero |= ip.isAnyLocalAddress();
            if (abnormal || addresses < 2) {
                if (abnormal) summary.setLength(0);
                if (summary.length() != 0) summary.append(", ");
                summary.append(ip.getHostAddress());
            }
            addresses++;
        }
        if (zero || loop || invalid || addresses == 0 || pos != b.length) seconds = 0;
        if (summary.length() == 0) summary.append((flags & 15) == 0 ? "無位址" : "RCODE " + (flags & 15));
        else if (addresses > 2) summary.append(" 等 ").append(addresses).append(" 筆");
        return new DnsPacket(name, type, flags & 15, summary.toString(), loop, zero, invalid, seconds);
    }
}
