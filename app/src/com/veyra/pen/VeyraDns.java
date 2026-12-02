package com.veyra.pen;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import okhttp3.Dns;

/**
 * Name resolution with an optional user override ("host=ip", one per line or
 * separated by ';'). Some networks (a phone hotspot running a fake-ip proxy,
 * captive portals, polluted resolvers) answer every lookup with 198.18.x.x and
 * then terminate the TLS session inside the middlebox, so a service that is
 * perfectly reachable by address cannot be reached by name. Pinning the address
 * only bypasses the lookup: SNI and the certificate check stay intact.
 */
public final class VeyraDns implements Dns {

    private static volatile VeyraDns instance = new VeyraDns("");

    /** for OkHttpClient.Builder.dns(...) */
    public static Dns get() { return instance; }

    /** ConfigStore calls this whenever dns_override changes */
    public static void update(String spec) { instance = new VeyraDns(spec); }

    private final Map<String, String> over;

    private VeyraDns(String spec) {
        Map<String, String> m = new LinkedHashMap<>();
        if (spec != null) {
            for (String line : spec.split("[;\\n]")) {
                int i = line.indexOf('=');
                if (i < 0) continue;
                String h = line.substring(0, i).trim().toLowerCase();
                String ip = line.substring(i + 1).trim();
                if (!h.isEmpty() && !ip.isEmpty()) m.put(h, ip);
            }
        }
        over = m;
    }

    @Override
    public List<InetAddress> lookup(String hostname) throws UnknownHostException {
        String ip = over.get(key(hostname));
        if (ip != null) {
            List<InetAddress> out = new ArrayList<>(1);
            out.add(InetAddress.getByName(ip));   // literal address: no resolver involved
            return out;
        }
        return Dns.SYSTEM.lookup(hostname);
    }

    /** what a connection to this host would actually use, e.g. "156.2.3.4 (覆盖)" */
    public static String describe(String hostname) {
        try {
            List<InetAddress> a = instance.lookup(hostname);
            StringBuilder sb = new StringBuilder();
            for (InetAddress x : a) {
                if (sb.length() > 0) sb.append('/');
                sb.append(x.getHostAddress());
            }
            return sb + (instance.over.containsKey(key(hostname)) ? " (覆盖)" : "");
        } catch (Exception e) {
            return "解析失败 " + e.getClass().getSimpleName();
        }
    }

    public static boolean isPinned(String hostname) {
        return instance.over.containsKey(key(hostname));
    }

    private static String key(String hostname) {
        return hostname == null ? "" : hostname.trim().toLowerCase();
    }
}
