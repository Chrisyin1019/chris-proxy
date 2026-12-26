package hk.chris.proxy;

import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A small positive-answer cache owned by exactly one physical link and policy.
 * Direct Android lookups bypass the OS cache. Only simple address queries can
 * be reused here. The core returns TTL zero to TUN callers, including on a hit.
 */
final class DnsSession {
    private static final int MAX = 128;
    private static final class Entry {
        final byte[] wire;
        final long until;
        Entry(byte[] wire, long until) { this.wire = wire; this.until = until; }
    }
    private final Map<ByteBuffer, Entry> answers = new LinkedHashMap<>(16, .75f, true);

    private static ByteBuffer key(byte[] q) {
        // No options, additional records, non-standard flags or multi-question packets.
        if (q.length < 17 || q.length > 271 || q[2] != 1 || q[3] != 0 || q[4] != 0 || q[5] != 1) return null;
        for (int i = 6; i < 12; i++) if (q[i] != 0) return null;
        return ByteBuffer.wrap(q, 2, q.length - 2).asReadOnlyBuffer();
    }

    synchronized byte[] lookup(byte[] request, long time) {
        ByteBuffer k = key(request);
        if (k == null) return null;
        Entry e = answers.get(k);
        if (e == null) return null;
        if (time >= e.until) { answers.remove(k); return null; }
        byte[] copy = e.wire.clone();
        copy[0] = request[0];
        copy[1] = request[1];
        return copy;
    }

    synchronized void store(byte[] request, byte[] answer, DnsPacket packet, long time) {
        if (packet.cacheSeconds <= 0 || answer.length > 2048 || (packet.type != 1 && packet.type != 28)) return;
        ByteBuffer k = key(request);
        if (k == null) return;
        if (answers.size() >= MAX) answers.remove(answers.keySet().iterator().next());
        answers.put(k, new Entry(answer.clone(), time + 1000L * packet.cacheSeconds));
    }
}
