package tr.mordpi;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;

/**
 * TCP paketlerini telefonun kendi çekirdeğindeki yerel sunucumuza çevirir. Adresler yer değiştirir, tek bir port alanı
 * değişir; sıralama, onay ve akış denetimini Linux yapar. Paket başına maliyet birkaç bellek işlemidir.
 */
final class Nat implements Relay.Targets {
    private static final long KEEP_MS = 60_000;

    private final int self;
    private final int serverPort;

    // (karşı adres, uygulama portu) -> hedef port. Doğrusal aramalı, nesne üretmeyen tablo.
    private long[] keys = new long[1024];
    private int[] ports = new int[1024];
    private int[] gens = new int[1024];
    private long[] idle = new long[1024];   // 0: kullanımda
    private int size, gen;
    private long swept;

    Nat(int self, int serverPort) { this.self = self; this.serverPort = serverPort; }

    /** Paketi yerinde çevirir. Yazılacaksa true. */
    boolean tcp(byte[] b, int t, int n) {
        if (n < t + 20) return false;
        int src = i32(b, 12), dst = i32(b, 16), sp = Bypass.u16(b, t), dp = Bypass.u16(b, t + 2);
        if (src != self) return false;
        if (sp == serverPort) {
            int real = find(key(dst, dp));
            if (real < 0) return false;
            swap(b, src, dst);
            port(b, t, t + 16, sp, real);
        } else {
            long k = key(dst, sp);
            if ((b[t + 13] & 0x12) == 0x02) open(k, dp);
            else if (find(k) != dp) return false;
            swap(b, src, dst);
            port(b, t + 2, t + 16, dp, serverPort);
        }
        return true;
    }

    // --- Relay.Targets

    @Override public synchronized InetSocketAddress accept(InetSocketAddress from, int[] token) {
        int i = slot(key(i32(from.getAddress().getAddress(), 0), from.getPort()));
        if (keys[i] == 0) return null;
        idle[i] = 0;
        token[0] = gens[i];
        return new InetSocketAddress(from.getAddress(), ports[i]);
    }

    @Override public synchronized void closed(InetSocketAddress from, int token) {
        int i = slot(key(i32(from.getAddress().getAddress(), 0), from.getPort()));
        if (keys[i] != 0 && gens[i] == token) idle[i] = now();
    }

    // --- tablo

    private static long key(int ip, int port) { return (ip & 0xFFFFFFFFL) << 16 | port; }
    private static long now() { return Math.max(1, System.nanoTime() / 1_000_000); }

    private int home(long k) { long h = k * 0x9E3779B97F4A7C15L; return (int) (h >>> 40) & keys.length - 1; }

    private int slot(long k) {
        int i = home(k);
        while (keys[i] != 0 && keys[i] != k) i = i + 1 & keys.length - 1;
        return i;
    }

    private synchronized int find(long k) { int i = slot(k); return keys[i] == 0 ? -1 : ports[i]; }

    private synchronized void open(long k, int port) {
        long now = now();
        if (now - swept > 10_000) { swept = now; sweep(now); }
        if (size * 2 > keys.length) grow();
        int i = slot(k);
        if (keys[i] == 0) { keys[i] = k; size++; } else if (ports[i] == port && idle[i] != 0 && now - idle[i] < 3_000) return; // yinelenen SYN
        ports[i] = port;
        gens[i] = ++gen;
        idle[i] = now;
    }

    private void sweep(long now) {
        for (int i = 0; i < keys.length; ) if (keys[i] != 0 && idle[i] != 0 && now - idle[i] > KEEP_MS) remove(i); else i++;
    }

    private void remove(int i) {
        size--;
        int j = i, mask = keys.length - 1;
        while (true) {
            keys[i] = 0;
            int h;
            do {
                j = j + 1 & mask;
                if (keys[j] == 0) return;
                h = home(keys[j]);
            } while (i <= j ? i < h && h <= j : i < h || h <= j);
            keys[i] = keys[j]; ports[i] = ports[j]; gens[i] = gens[j]; idle[i] = idle[j];
            i = j;
        }
    }

    private void grow() {
        long[] k = keys, d = idle; int[] p = ports, g = gens;
        int n = k.length * 2;
        keys = new long[n]; ports = new int[n]; gens = new int[n]; idle = new long[n];
        for (int i = 0; i < k.length; i++) if (k[i] != 0) { int s = slot(k[i]); keys[s] = k[i]; ports[s] = p[i]; gens[s] = g[i]; idle[s] = d[i]; }
    }

    synchronized int size() { return size; }

    // --- paket yardımcıları

    private static void swap(byte[] b, int src, int dst) { put32(b, 12, dst); put32(b, 16, src); }

    /** Portu değiştirir, sağlama toplamını baştan hesaplamadan günceller (RFC 1624). */
    private static void port(byte[] b, int at, int sum, int from, int to) {
        put16(b, at, to);
        int s = (~Bypass.u16(b, sum) & 0xFFFF) + (~from & 0xFFFF) + to;
        s = (s & 0xFFFF) + (s >>> 16);
        s = (s & 0xFFFF) + (s >>> 16);
        put16(b, sum, ~s);
    }

    static int i32(byte[] b, int at) { return (b[at] & 255) << 24 | (b[at + 1] & 255) << 16 | (b[at + 2] & 255) << 8 | b[at + 3] & 255; }
    static void put16(byte[] b, int at, int v) { b[at] = (byte) (v >> 8); b[at + 1] = (byte) v; }
    static void put32(byte[] b, int at, int v) { put16(b, at, v >>> 16); put16(b, at + 2, v); }

    static int checksum(byte[] b, int at, int len) {
        int s = 0;
        for (int i = 0; i + 1 < len; i += 2) s += Bypass.u16(b, at + i);
        if ((len & 1) != 0) s += (b[at + len - 1] & 255) << 8;
        while (s >>> 16 != 0) s = (s & 0xFFFF) + (s >>> 16);
        return ~s & 0xFFFF;
    }

    static InetAddress address(int ip) {
        byte[] a = new byte[4];
        put32(a, 0, ip);
        try { return InetAddress.getByAddress(a); } catch (UnknownHostException e) { throw new IllegalStateException(e); }
    }
}
