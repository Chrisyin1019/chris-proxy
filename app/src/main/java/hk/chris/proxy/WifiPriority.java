package hk.chris.proxy;

/** Where the SSID exception sits relative to app paths and ordered rules. */
enum WifiPriority {
    WIFI("Wi-Fi 直連優先", "離開後套用所選模式", "連上指定 Wi-Fi 時直連，離開後才使用所選模式"),
    APPS("應用分流優先", "指定 App 優先，其餘直連", "先套用個別 App 的連線方式，其餘直連"),
    RULES("規則優先", "先看 App 和規則，其餘直連", "先套用 App 和分流規則，未命中才直連。全局代理不套用 Wi-Fi 直連");

    final String label;
    final String summary;
    final String detail;

    WifiPriority(String label, String summary, String detail) {
        this.label = label;
        this.summary = summary;
        this.detail = detail;
    }

    static WifiPriority parse(String name) {
        for (WifiPriority priority : values()) if (priority.name().equals(name)) return priority;
        return WIFI;
    }

    // An explicit all-direct mode can never send an app to a proxy.
    boolean applies(Routing.Mode mode) {
        return this == WIFI || mode == Routing.Mode.RULE || (mode == Routing.Mode.GLOBAL && this == APPS);
    }
}
