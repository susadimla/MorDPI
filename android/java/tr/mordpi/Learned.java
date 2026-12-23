package tr.mordpi;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Hangi sitede hangi yöntemin çalıştığını yalnızca bellekte tutar, telefona yazmaz. */
final class Learned {
    private static final ConcurrentHashMap<String, Integer> hosts = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Integer> domains = new ConcurrentHashMap<>();
    private static final Set<String> secondLevel = new HashSet<>(Arrays.asList(
            "com", "co", "org", "net", "gov", "edu", "gen", "web", "ac", "bel", "k12", "av", "dr", "info", "biz"));

    static { reset(); }

    private Learned() { }

    static void reset() {
        hosts.clear();
        domains.clear();
        // Engelli olduğu bilinen siteler ilk açılışta da beklemesin.
        for (String d : new String[]{"discord.com", "discord.gg", "discordapp.com", "discordapp.net", "discord.media",
                "roblox.com", "rbxcdn.com", "wattpad.com"}) domains.put(d, Bypass.OOB_FIRST);
    }

    static boolean known(String host) { return hosts.containsKey(host); }

    static int[] order(String host) {
        Integer first = hosts.get(host);
        if (first == null) first = domains.get(domain(host));
        if (first == null) first = Bypass.PLAIN;
        int[] order = new int[Bypass.COUNT];
        order[0] = first;
        for (int m = 0, i = 1; m < Bypass.COUNT; m++) if (m != first) order[i++] = m;
        return order;
    }

    static void remember(String host, int method) {
        if (hosts.size() > 5000) hosts.clear();
        hosts.put(host, method);
        if (method != Bypass.PLAIN) domains.put(domain(host), method);
    }

    static void forget(String host) { hosts.remove(host); }

    static int methodOf(String host) { Integer m = hosts.get(host); return m == null ? -1 : m; }

    /** Engelli sitelerde QUIC kapatılır ki uygulama, engeli aşabildiğimiz TCP'ye dönsün. */
    static boolean blocked(String host) { return host != null && domains.containsKey(domain(host.toLowerCase(Locale.ROOT))); }

    private static String domain(String host) {
        String[] p = host.split("\\.");
        int n = p.length;
        if (n <= 2) return host;
        boolean three = p[n - 1].length() == 2 && secondLevel.contains(p[n - 2]);
        return (three ? p[n - 3] + "." : "") + p[n - 2] + "." + p[n - 1];
    }
}
