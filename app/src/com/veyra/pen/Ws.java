package com.veyra.pen;

/** Normalizes user-supplied endpoint bases ("host[:port][/path]") into absolute URLs. */
public final class Ws {
    private Ws() {}

    /** Ensure an http(s):// prefix (for plain HTTP/SSE clients). */
    public static String http(String base) {
        String b = base == null ? "" : base.trim();
        if (b.isEmpty()) return "";
        if (!b.startsWith("http://") && !b.startsWith("https://")) b = "http://" + b;
        return b;
    }

    /** Ensure a ws(s):// prefix; converts http(s) bases to their ws equivalent. */
    public static String ws(String base) {
        String b = base == null ? "" : base.trim();
        if (b.isEmpty()) return "";
        if (b.startsWith("ws://") || b.startsWith("wss://")) return b;
        if (b.startsWith("https://")) return "wss://" + b.substring(8);
        if (b.startsWith("http://")) return "ws://" + b.substring(7);
        return "ws://" + b;
    }
}
