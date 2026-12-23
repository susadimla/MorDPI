package tr.mordpi;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Uygulamaların DNS sorularını şifreli DNS (DoH) ile yanıtlar. Google önce: en yakın CDN sunucusunu verir. Cloudflare yedek.
 * Süresi yeni dolan kayıt hemen kullanılır, arka planda tazelenir.
 */
final class Dns {
    private static final int A = 1, AAAA = 28, SVCB = 64, HTTPS = 65;
    private static final long STALE_MS = 30 * 60_000;
    /** Uzun süre boş duran bağlantı, mobil ağda sessizce ölmüş olabilir. */
    private static final long IDLE_MS = 45_000;
    private static final String[] SERVERS = {"8.8.8.8", "1.1.1.1"};

    private static final class Entry { byte[] reply; long expires; }

    private static final class Line { Socket raw; SSLSocket tls; InputStream in; long used; }

    private final Host host;
    private final SSLSocketFactory tls = (SSLSocketFactory) SSLSocketFactory.getDefault();
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "mordpi-dns"); t.setDaemon(true); return t; });
    private final ConcurrentHashMap<String, Entry> cache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Future<Entry>> pending = new ConcurrentHashMap<>();
    private final Map<Integer, String> names = Collections.synchronizedMap(new LinkedHashMap<Integer, String>(256, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Integer, String> e) { return size() > 4096; }
    });
    private final Map<String, ConcurrentLinkedDeque<Line>> idle = new ConcurrentHashMap<>();

    Dns(Host host) {
        this.host = host;
        for (String s : SERVERS) idle.put(s, new ConcurrentLinkedDeque<>());
    }

    private static long now() { return System.nanoTime() / 1_000_000; }

    /** Bağlantıyı önceden kurar; ilk site beklemeden açılır. */
    void warm() { for (String s : SERVERS) pool.execute(() -> { try { ask(s, query("example.com", A)); } catch (IOException ignored) { } }); }

    /** Ağ değişti. */
    void clear() {
        cache.clear();
        for (ConcurrentLinkedDeque<Line> q : idle.values()) for (Line l; (l = q.poll()) != null; ) close(l);
    }

    void end() { clear(); pool.shutdownNow(); }

    /** Bir adresin hangi siteye ait olduğu (yanıtladığımız sorulardan). */
    String nameOf(int ip) { return names.get(ip); }

    void answer(byte[] q, Consumer<byte[]> reply) {
        int end = questionEnd(q);
        if (end < 0) return;
        String name = name(q);
        int type = Bypass.u16(q, end - 4);
        // Tünel yalnızca IPv4 taşır; bu türleri hemen "kayıt yok" diye yanıtlamak bir gidiş-dönüş kazandırır.
        if (type == AAAA || type == HTTPS || type == SVCB) { reply.accept(shell(q, end, 0)); return; }

        String key = type + " " + name;
        Entry e = cache.get(key);
        long now = now();
        if (e != null && now < e.expires + STALE_MS) {
            reply.accept(fit(e.reply, q, end));
            if (now < e.expires) return;
            try { refresh(key, name, type); } catch (RuntimeException ignored) { }
            return;
        }
        try {
            pool.execute(() -> {
                byte[] r;
                try { r = fit(refresh(key, name, type).get().reply, q, end); } catch (Exception x) { r = shell(q, end, 2); }
                reply.accept(r);
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) { }
    }

    private Future<Entry> refresh(String key, String name, int type) {
        return pending.computeIfAbsent(key, k -> pool.submit(() -> {
            try {
                Entry e = new Entry();
                e.reply = lookup(query(name, type));
                e.expires = now() + Math.max(60, learn(name, e.reply)) * 1000;
                if (cache.size() > 4000) cache.clear();
                cache.put(key, e);
                return e;
            } finally { pending.remove(key); }
        }));
    }

    /** Önce ilk sunucu; 300 ms içinde yanıt yoksa ikincisi de sorulur, erken gelen kazanır. */
    private byte[] lookup(byte[] q) throws Exception {
        ExecutorCompletionService<byte[]> race = new ExecutorCompletionService<>(pool);
        int asked = 0, failed = 0;
        long until = now() + 5_000;
        while (failed < SERVERS.length) {
            if (asked < SERVERS.length) { String s = SERVERS[asked++]; race.submit(() -> ask(s, q)); }
            Future<byte[]> f = race.poll(asked < SERVERS.length ? 300 : Math.max(1, until - now()), TimeUnit.MILLISECONDS);
            if (f == null) { if (asked < SERVERS.length) continue; break; }
            try { return f.get(); } catch (java.util.concurrent.ExecutionException e) { failed++; }
        }
        return plain(q);
    }

    private byte[] ask(String server, byte[] q) throws IOException {
        byte[] get = ("GET /dns-query?dns=" + Base64.getUrlEncoder().withoutPadding().encodeToString(q)
                + " HTTP/1.1\r\nHost: " + server + "\r\nAccept: application/dns-message\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        ConcurrentLinkedDeque<Line> q2 = idle.get(server);
        Line l;
        while ((l = q2.pollFirst()) != null) {
            if (now() - l.used > IDLE_MS) { close(l); continue; }
            try { return exchange(l, get, q2); } catch (IOException e) { close(l); }
        }
        l = open(server);
        try { return exchange(l, get, q2); } catch (IOException e) { close(l); throw e; }
    }

    private Line open(String server) throws IOException {
        Line l = new Line();
        l.raw = new Socket();
        try {
            l.raw.bind(null);           // soketi gerçekten oluşturur; koruma ancak bundan sonra geçerli
            l.raw.setTcpNoDelay(true);
            host.protect(l.raw);
            l.raw.connect(new InetSocketAddress(InetAddress.getByName(server), 443), 2_500);
            l.raw.setSoTimeout(2_500);
            l.tls = (SSLSocket) tls.createSocket(l.raw, server, 443, true);
            SSLParameters p = l.tls.getSSLParameters();
            p.setEndpointIdentificationAlgorithm("HTTPS");
            l.tls.setSSLParameters(p);
            l.tls.startHandshake();
            l.in = new BufferedInputStream(l.tls.getInputStream(), 4096);
            return l;
        } catch (IOException | RuntimeException e) { close(l); throw e; }
    }

    private static void close(Line l) { try { if (l.tls != null) l.tls.close(); l.raw.close(); } catch (IOException ignored) { } }

    private static byte[] exchange(Line l, byte[] get, ConcurrentLinkedDeque<Line> back) throws IOException {
        l.tls.getOutputStream().write(get);
        String status = line(l.in);
        int length = -1; boolean chunked = false, keep = true;
        for (String h; !(h = line(l.in)).isEmpty(); ) {
            String s = h.toLowerCase(Locale.ROOT);
            if (s.startsWith("content-length:")) length = Integer.parseInt(s.substring(15).trim());
            else if (s.startsWith("transfer-encoding:") && s.contains("chunked")) chunked = true;
            else if (s.startsWith("connection:") && s.contains("close")) keep = false;
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        if (chunked) {
            for (int n; (n = Integer.parseInt(line(l.in).split(";")[0].trim(), 16)) > 0; line(l.in)) copy(l.in, body, n);
            line(l.in);
        } else if (length >= 0 && length < 65536) copy(l.in, body, length);
        else throw new IOException("DNS yaniti uzunluksuz");
        l.used = now();
        if (keep) back.addFirst(l); else close(l);
        byte[] r = body.toByteArray();
        if (!status.contains(" 200") || r.length < 12) throw new IOException("DNS sunucusu: " + status);
        int code = r[3] & 15;
        if (code != 0 && code != 3) throw new IOException("DNS kodu " + code);
        return r;
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder s = new StringBuilder();
        for (int c; (c = in.read()) != '\n'; ) {
            if (c < 0 || s.length() > 8192) throw new EOFException();
            if (c != '\r') s.append((char) c);
        }
        return s.toString();
    }

    private static void copy(InputStream in, ByteArrayOutputStream out, int n) throws IOException {
        byte[] b = new byte[n];
        for (int at = 0; at < n; ) { int r = in.read(b, at, n - at); if (r < 0) throw new EOFException(); at += r; }
        out.write(b, 0, n);
    }

    /** Son çare: ağın kendi DNS'i (okul, iş yeri ya da giriş sayfalı Wi-Fi). */
    private byte[] plain(byte[] q) throws IOException {
        for (InetAddress a : host.networkDns()) {
            try (DatagramSocket s = new DatagramSocket()) {
                host.protect(s);
                s.setSoTimeout(1_500);
                s.send(new DatagramPacket(q, q.length, a, 53));
                DatagramPacket p = new DatagramPacket(new byte[4096], 4096);
                s.receive(p);
                if (p.getLength() >= 12) return java.util.Arrays.copyOf(p.getData(), p.getLength());
            } catch (IOException ignored) { }
        }
        throw new IOException("DNS'e ulasilamadi");
    }

    // --- DNS iletisi

    static byte[] query(String name, int type) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(new byte[]{0, 0, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0}, 0, 12);
        if (!name.isEmpty()) for (String l : name.split("\\.")) {
            byte[] b = l.getBytes(StandardCharsets.ISO_8859_1);
            o.write(b.length);
            o.write(b, 0, b.length);
        }
        o.write(new byte[]{0, (byte) (type >> 8), (byte) type, 0, 1}, 0, 5);
        return o.toByteArray();
    }

    private static int questionEnd(byte[] q) {
        if (q.length < 17 || (q[2] & 0x80) != 0 || Bypass.u16(q, 4) != 1) return -1;
        int p = 12;
        while (p < q.length && q[p] != 0) { if ((q[p] & 0xC0) != 0) return -1; p += q[p] + 1; }
        return p + 5 <= q.length ? p + 5 : -1;
    }

    private static String name(byte[] q) {
        StringBuilder s = new StringBuilder();
        for (int p = 12; q[p] != 0; p += q[p] + 1) {
            if (s.length() > 0) s.append('.');
            s.append(new String(q, p + 1, q[p], StandardCharsets.ISO_8859_1));
        }
        return s.toString().toLowerCase(Locale.ROOT);
    }

    /** Kayıtsız yanıt. */
    private static byte[] shell(byte[] q, int end, int code) {
        byte[] r = java.util.Arrays.copyOf(q, end);
        r[2] = (byte) (0x80 | q[2] & 1);
        r[3] = (byte) (0x80 | code);
        for (int i = 6; i < 12; i++) r[i] = 0;
        return r;
    }

    /** Saklanan yanıtı soranın kimlik numarasına ve yazımına uydurur. */
    private static byte[] fit(byte[] reply, byte[] q, int end) {
        byte[] r = reply.clone();
        r[0] = q[0]; r[1] = q[1];
        if (r.length >= end) System.arraycopy(q, 12, r, 12, end - 12);
        return r;
    }

    /** Yanıttaki adresleri site adıyla eşler, en kısa ömrü (sn) döndürür. */
    private long learn(String name, byte[] r) {
        long ttl = 3600;
        try {
            int p = 12;
            for (int n = Bypass.u16(r, 4); n > 0; n--) p = skip(r, p) + 4;
            for (int n = Bypass.u16(r, 6); n > 0; n--) {
                p = skip(r, p);
                int type = Bypass.u16(r, p), size = Bypass.u16(r, p + 8);
                ttl = Math.min(ttl, Nat.i32(r, p + 4) & 0xFFFFFFFFL);
                if (type == A && size == 4) names.put(Nat.i32(r, p + 10), name);
                p += 10 + size;
            }
        } catch (ArrayIndexOutOfBoundsException ignored) { }
        return ttl;
    }

    private static int skip(byte[] r, int p) {
        while (r[p] != 0) { if ((r[p] & 0xC0) == 0xC0) return p + 2; p += r[p] + 1; }
        return p + 1;
    }
}
