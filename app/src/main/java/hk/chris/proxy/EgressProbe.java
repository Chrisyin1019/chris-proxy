package hk.chris.proxy;


import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import javax.net.ssl.SSLSocket;
import org.json.JSONObject;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Explicit exit lookup, using the same pinned inlet as the current verified path. */
final class EgressProbe {
    static final String HOST = "ipinfo.io";
    static final String PATH = "/json";
    private static final Pattern ID = Pattern.compile("\\[(\\d+) ");

    private EgressProbe() {}

    static final class Result {
        String ip = "";
        String place = "";
        String error = "";
        final long time = System.currentTimeMillis();
    }

    static Result run(ProxyVpnService.State expected) {
        Result result = new Result();
        ProbePlan plan = ProxyVpnService.probePlan();
        boolean wifi = ProxyVpnService.wifiMatched();
        try (Socket socket = new Socket(java.net.Proxy.NO_PROXY)) {
            if (ProxyVpnService.state() != expected || !canProbe(expected, plan == null ? 0 : plan.port)) {
                throw new IllegalStateException("連線切換中或檢測入口尚未就緒");
            }
            if (plan != null) {
                new SocksProbe().tunnel(socket, plan, wifi, HOST, 8000);
            } else {
                socket.connect(new InetSocketAddress(HOST, 443), 8000);
                socket.setSoTimeout(8000);
            }
            try (SSLSocket tls = SocksProbe.secure(socket, HOST)) {
                parseBody(httpGet(tls), result);
            }
        } catch (Exception e) {
            result.error = e.getClass().getSimpleName();
        }
        return result;
    }

    static boolean canProbe(ProxyVpnService.State state, int port) {
        if (state == ProxyVpnService.State.RUNNING) return port > 0;
        return port == 0 && state == ProxyVpnService.State.STOPPED;
    }

    static void parseBody(String body, Result result) throws Exception {
        JSONObject data = new JSONObject(body);
        String ip = data.getString("ip");
        if (!(ip.matches("\\d{1,3}(\\.\\d{1,3}){3}") || ip.matches("[a-fA-F0-9:]*:[a-fA-F0-9:]+"))) {
            throw new IllegalStateException("查詢服務未提供有效 IP");
        }
        java.util.List<String> place = new java.util.ArrayList<>();
        for (String key : new String[]{"country", "city", "org"}) {
            String value = data.optString(key).trim();
            if (!value.isEmpty()) place.add(value);
        }
        result.ip = ip;
        result.place = String.join(" · ", place);
    }

    private static String httpGet(SSLSocket socket) throws Exception {
        OutputStream out = socket.getOutputStream();
        out.write(("GET " + PATH + " HTTP/1.0\r\nHost: " + HOST + "\r\nUser-Agent: ChrisProxy\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        out.flush();
        InputStream in = socket.getInputStream();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int n;
        while ((n = in.read(buffer)) != -1 && body.size() < 65536) body.write(buffer, 0, n);
        String response = body.toString("UTF-8");
        int split = response.indexOf("\r\n\r\n");
        if (!response.startsWith("HTTP/1.") || split < 0) throw new IllegalStateException("查詢服務回應格式錯誤");
        if (!response.startsWith("HTTP/1.1 200") && !response.startsWith("HTTP/1.0 200")) {
            throw new IllegalStateException(response.substring(0, Math.min(response.indexOf('\r'), 40)));
        }
        return response.substring(split + 4);
    }

    /** Pure parser, unit-tested: finds the probe connection id and its outbound. */
    static String routeFromLog(String log, List<ProxyProfile> profiles) {
        String[] lines = log.split("\\R");
        String id = null;
        for (int i = lines.length - 1; i >= 0 && id == null; i--) {
            if (lines[i].contains("inbound/" + ProxyVpnService.PROBE_TYPE + "[" + ProxyVpnService.PROBE_TAG + "]")) {
                Matcher m = ID.matcher(lines[i]);
                if (m.find()) id = m.group(1);
            }
        }
        if (id == null) return "";
        for (String line : lines) {
            if (!line.contains("[" + id + " ") || !line.contains("outbound/")) continue;
            int at = line.indexOf("outbound/");
            int open = line.indexOf('[', at);
            int close = line.indexOf(']', open);
            if (open < 0 || close < 0) continue;
            String tag = line.substring(open + 1, close);
            if (SingBoxConfig.DIRECT.equals(tag)) return "直連";
            if (tag.startsWith("node-")) {
                String nodeId = tag.substring("node-".length());
                for (ProxyProfile p : profiles) if (p.id().equals(nodeId)) return "經由 " + p.label;
                return "經由節點";
            }
            return "經由 " + tag;
        }
        return "";
    }
}
