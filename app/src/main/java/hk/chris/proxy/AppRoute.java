package hk.chris.proxy;

/** A device-local override, independent of the ordered rules and FINAL. */
final class AppRoute {
    enum Path {
        FOLLOW("遵循規則"), PROXY("使用代理"), DIRECT("本地直連"), BLOCK("禁止連線");
        final String label;
        Path(String label) { this.label = label; }
    }

    enum Family {
        BOTH("IPv4 和 IPv6"), V4("僅 IPv4"), V6("僅 IPv6");
        final String label;
        Family(String label) { this.label = label; }
    }

    static final AppRoute DEFAULT = new AppRoute(Path.FOLLOW, Family.BOTH);
    final Path path;
    final Family family;

    AppRoute(Path path, Family family) {
        this.path = path;
        this.family = path == Path.BLOCK ? Family.BOTH : family;
    }

    boolean isDefault() { return path == Path.FOLLOW && family == Family.BOTH; }

    String summary() {
        return path == Path.BLOCK ? path.label : path.label + " · " + family.label;
    }

    String encode(String signer) {
        return signer + "|" + path.name() + "|" + family.name();
    }

    static AppRoute decode(String value, String signer) {
        if (value == null || signer == null || signer.isEmpty()) return null;
        String[] fields = value.split("[|]", -1);
        if (fields.length != 3 || !signer.equals(fields[0])) return null;
        try {
            return new AppRoute(Path.valueOf(fields[1]), Family.valueOf(fields[2]));
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }
}
