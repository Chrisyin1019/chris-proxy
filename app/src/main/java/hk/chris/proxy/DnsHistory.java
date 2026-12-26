package hk.chris.proxy;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/** Process-local. Never included in AppLogger, logcat, transfers or log exports. */
final class DnsHistory {
    private static final int MAX = 48;
    private static final ArrayDeque<String> rows = new ArrayDeque<>();
    private static final SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss", Locale.ROOT);
    private static long revision;

    static synchronized long revision() { return revision; }

    static synchronized void reset(String reason) {
        revision++;
        add("重新整理 DNS · " + reason);
    }

    static synchronized void add(String line) {
        if (rows.size() == MAX) rows.removeLast();
        rows.addFirst(clock.format(new Date()) + "  " + line);
    }

    static synchronized String text() {
        return rows.isEmpty() ? "尚無 DNS 記錄" : String.join("\n\n", rows);
    }

    static synchronized void clear() { rows.clear(); }

    static String describe(DnsPacket reply, boolean ad, boolean system) {
        if (ad) return "廣告清單 · 保留封鎖";
        if (!reply.publicName()) return "區網名稱";
        if (reply.loopback) return system ? "回環異常 · 已拒絕" : "回環位址 · 可能為過濾";
        if (reply.invalidAddress) return system ? "無效目的位址 · 已拒絕" : "無效目的位址";
        if (reply.unspecified) return system ? "未指定位址 · 已拒絕" : "未指定位址 · 可能為過濾";
        return "";
    }

    static void observed(String source, DnsPacket reply, String state) {
        add(source + " · " + reply.family() + "\n" + reply.name + " → " + reply.result
                + (state.isEmpty() ? "" : "\n" + state));
    }

    private DnsHistory() {}
}
