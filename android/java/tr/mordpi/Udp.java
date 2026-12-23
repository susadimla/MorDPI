package tr.mordpi;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.util.Iterator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

/** Oyun, sesli görüşme ve QUIC trafiği. Giden paket ek iş parçacığına uğramadan doğrudan gönderilir. */
final class Udp extends Thread {
    private static final long IDLE_MS = 120_000;
    private static final int MAX = 1024;

    private static final class Session {
        final int port; final DatagramChannel ch;
        volatile long used;
        int ip, toPort; InetSocketAddress to;       // son hedef; her pakette yeniden üretilmesin
        Session(int port, DatagramChannel ch) { this.port = port; this.ch = ch; }
    }

    private final Host host;
    private final Host.Tun tun;
    private final int self;
    private final Dns dns;
    private final AtomicLong bytes;
    private final Selector selector = Selector.open();
    private final ConcurrentHashMap<Integer, Session> sessions = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Session> fresh = new ConcurrentLinkedQueue<>();
    private volatile boolean stop;

    Udp(Host host, Host.Tun tun, int self, Dns dns, AtomicLong bytes) throws IOException {
        super("mordpi-udp");
        this.host = host; this.tun = tun; this.self = self; this.dns = dns; this.bytes = bytes;
    }

    void end() { stop = true; selector.wakeup(); }

    private void dropAll() { for (Session s : sessions.values()) close(s); }

    private static long now() { return System.nanoTime() / 1_000_000; }

    /** Tünelden gelen UDP paketi (tünel iş parçacığında çalışır). */
    void packet(byte[] b, int t, int n) throws IOException {
        if (n < t + 8) return;
        int dst = Nat.i32(b, 16), sp = Bypass.u16(b, t), dp = Bypass.u16(b, t + 2), len = Math.min(n - t, Bypass.u16(b, t + 4)) - 8;
        if (len < 0) return;
        if (dp == 53) {
            byte[] q = new byte[len];
            System.arraycopy(b, t + 8, q, 0, len);
            dns.answer(q, r -> send(dst, 53, sp, r, r.length));
            return;
        }
        if (dp == 443 && Learned.blocked(dns.nameOf(dst))) { unreachable(b, t); return; }

        Session s = sessions.get(sp);
        if (s == null || !s.ch.isOpen()) s = open(sp);
        if (s.to == null || s.ip != dst || s.toPort != dp) { s.to = new InetSocketAddress(Nat.address(dst), dp); s.ip = dst; s.toPort = dp; }
        s.used = now();
        bytes.addAndGet(len);
        try { s.ch.send(ByteBuffer.wrap(b, t + 8, len), s.to); } catch (IOException e) { close(s); }
    }

    private Session open(int port) throws IOException {
        if (sessions.size() >= MAX) {
            Session old = null;
            for (Session s : sessions.values()) if (old == null || s.used < old.used) old = s;
            if (old != null) close(old);
        }
        DatagramChannel c = DatagramChannel.open();
        try {
            c.configureBlocking(false);
            c.socket().bind(null);
            host.protect(c.socket());
        } catch (IOException e) { c.close(); throw e; }
        Session s = new Session(port, c);
        s.used = now();
        sessions.put(port, s);
        fresh.add(s);
        selector.wakeup();
        return s;
    }

    private void close(Session s) {
        sessions.remove(s.port, s);
        try { s.ch.close(); } catch (IOException ignored) { }
    }

    @Override public void run() {
        host.boost();
        ByteBuffer in = ByteBuffer.allocateDirect(65535);
        byte[] out = new byte[65535];
        long swept = now();
        Throwable why = null;
        try {
            while (!stop) {
                selector.select(sessions.isEmpty() ? 0 : 30_000);
                Session f;
                while ((f = fresh.poll()) != null) try { f.ch.register(selector, SelectionKey.OP_READ, f); } catch (ClosedChannelException ignored) { }
                Iterator<SelectionKey> it = selector.selectedKeys().iterator();
                while (it.hasNext()) {
                    SelectionKey k = it.next();
                    it.remove();
                    Session s = (Session) k.attachment();
                    try {
                        InetSocketAddress from;
                        for (int i = 0; i < 64; i++) {
                            in.clear();
                            if ((from = (InetSocketAddress) s.ch.receive(in)) == null) break;
                            in.flip();
                            int len = Math.min(in.remaining(), out.length - 28);
                            in.get(out, 28, len);
                            s.used = now();
                            bytes.addAndGet(len);
                            build(out, Nat.i32(from.getAddress().getAddress(), 0), from.getPort(), s.port, len);
                            tun.write(out, 28 + len);
                        }
                    } catch (IOException | RuntimeException e) { if (!stop) close(s); }
                }
                long now = now();
                if (now - swept > 30_000) { swept = now; for (Session s : sessions.values()) if (now - s.used > IDLE_MS) close(s); }
            }
        } catch (IOException | RuntimeException e) { why = e; }
        dropAll();
        try { selector.close(); } catch (IOException ignored) { }
        if (!stop) host.broken(why);
    }

    private void send(int from, int fromPort, int toPort, byte[] data, int len) {
        byte[] p = new byte[28 + len];
        System.arraycopy(data, 0, p, 28, len);
        build(p, from, fromPort, toPort, len);
        try { tun.write(p, p.length); } catch (IOException ignored) { }
    }

    /** 28 baytlık IP ve UDP başlığını yazar; veri 28. bayttan başlar. */
    private void build(byte[] p, int from, int fromPort, int toPort, int len) {
        header(p, 28 + len, 17, from);
        Nat.put16(p, 20, fromPort);
        Nat.put16(p, 22, toPort);
        Nat.put16(p, 24, 8 + len);
        Nat.put16(p, 26, 0);            // IPv4'te sağlama toplamı isteğe bağlı; paket telefondan çıkmıyor
    }

    private void header(byte[] p, int total, int proto, int from) {
        Nat.put16(p, 0, 0x4500);
        Nat.put16(p, 2, total);
        Nat.put32(p, 4, 0x4000);        // bölme yok
        Nat.put16(p, 8, 64 << 8 | proto);
        Nat.put16(p, 10, 0);
        Nat.put32(p, 12, from);
        Nat.put32(p, 16, self);
        Nat.put16(p, 10, Nat.checksum(p, 0, 20));
    }

    /** "Port kapalı" yanıtı: uygulama QUIC'ten hemen vazgeçip TCP'ye geçer. */
    private void unreachable(byte[] b, int t) throws IOException {
        byte[] p = new byte[28 + t + 8];
        System.arraycopy(b, 0, p, 28, t + 8);
        header(p, p.length, 1, Nat.i32(b, 16));
        Nat.put16(p, 20, 0x0303);
        Nat.put16(p, 22, 0);
        Nat.put32(p, 24, 0);
        Nat.put16(p, 22, Nat.checksum(p, 20, p.length - 20));
        tun.write(p, p.length);
    }
}
