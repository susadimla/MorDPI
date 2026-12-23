package tr.mordpi;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.SelectableChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bütün TCP bağlantılarını tek iş parçacığında, beklemeden taşır; engelli siteler için yöntem seçer. Açık bağlantılarda
 * uygulamadan gelen veriyi tünel iş parçacığı da doğrudan gönderebilir (pump), bu yüzden durum tek kilitle korunur.
 */
final class Relay extends Thread {
    /** Gelen yerel bağlantının asıl hedefini bilen taraf. */
    interface Targets {
        InetSocketAddress accept(InetSocketAddress from, int[] token);
        void closed(InetSocketAddress from, int token);
    }

    private interface Ready { void ready(SelectionKey k) throws IOException; void failed(); }

    private static final class Timer implements Comparable<Timer> {
        final long at; final Runnable job; boolean dead;
        Timer(long at, Runnable job) { this.at = at; this.job = job; }
        @Override public int compareTo(Timer o) { return Long.compare(at, o.at); }
    }

    private final Host host;
    private final ServerSocketChannel server;
    private final Selector selector = Selector.open();
    private final ByteBuffer buf = ByteBuffer.allocateDirect(64 * 1024);
    private final PriorityQueue<Timer> timers = new PriorityQueue<>();
    private final Set<Flow> flows = new HashSet<>();
    private final ArrayList<Leg> changed = new ArrayList<>();
    private final AtomicLong bytes;
    private final Object lock = new Object();
    private final Flow[] recent = new Flow[8192];       // uygulama portunun son 13 biti -> bağlantı
    private final int port;
    private volatile Targets targets;
    private Runnable tunnel;
    private boolean deaf;                               // dinleme soketi öldü
    private boolean wrote;                              // bu turda uygulamaya veri yazıldı
    private volatile int active;
    private volatile boolean stop;
    private final ConcurrentLinkedQueue<Object> lost = new ConcurrentLinkedQueue<>();

    /** Bu adrese gelen veri aynen geri döner; gecikme ölçümü için. */
    InetAddress echo;
    /** Bu adresteki hiçbir TCP portu yanıt vermez (tünelin sahte DNS'i). */
    InetAddress refuse;

    Relay(Host host, InetAddress bind, AtomicLong bytes) throws IOException {
        super("mordpi-tcp");
        this.host = host;
        this.bytes = bytes;
        server = ServerSocketChannel.open();
        server.configureBlocking(false);
        server.socket().bind(new InetSocketAddress(bind, 0), 512);
        port = server.socket().getLocalPort();
    }

    int port() { return port; }
    int active() { return active; }
    /** tunnel: uygulamalara veri yazılan her turun sonunda çağrılır. */
    void begin(Targets t, Runnable tunnel) { targets = t; this.tunnel = tunnel; start(); }

    /** Uygulamanın yerel sokete az önce ulaşan verisini, relay iş parçacığının uyanmasını beklemeden gönderir. */
    void pump(int ip, int port) {
        synchronized (lock) {
            Flow f = recent[port & recent.length - 1];
            if (f != null && f.ip == ip && f.from.getPort() == port) f.pump();
        }
    }

    /** Bu ağ gitti: üzerindeki ölü bağlantıları hemen kapat ki uygulamalar yenisini kursun. */
    void drop(Object network) { lost.add(network); selector.wakeup(); }

    void end() { stop = true; selector.wakeup(); }

    private static long now() { return System.nanoTime() / 1_000_000; }

    private Timer after(long ms, Runnable job) { Timer t = new Timer(now() + ms, job); timers.add(t); return t; }

    @Override public void run() {
        host.boost();
        Throwable why = null;
        try {
            server.register(selector, SelectionKey.OP_ACCEPT, new Ready() {
                @Override public void ready(SelectionKey k) throws IOException { acceptAll(); }
                @Override public void failed() { deaf = true; }
            });
            while (!stop && !deaf) {
                Timer t;
                synchronized (lock) {
                    for (int i = 0; i < changed.size(); i++) changed.get(i).apply();
                    changed.clear();
                    while ((t = timers.peek()) != null && t.dead) timers.poll();
                }
                selector.select(t == null ? 0 : Math.max(1, t.at - now()));
                boolean help;
                synchronized (lock) { turn(); help = wrote; wrote = false; }
                if (help) tunnel.run();
            }
        } catch (IOException | RuntimeException e) { why = e; }
        synchronized (lock) { for (Flow f : new ArrayList<>(flows)) f.reset(); }
        shut(server);
        try { selector.close(); } catch (IOException ignored) { }
        if (!stop) host.broken(why);
    }

    private void turn() {
        for (Object n; (n = lost.poll()) != null; ) for (Flow f : new ArrayList<>(flows)) if (n.equals(f.via)) f.reset();
        for (Timer t; (t = timers.peek()) != null && (t.dead || t.at <= now()); ) { timers.poll(); if (!t.dead) t.job.run(); }
        Iterator<SelectionKey> it = selector.selectedKeys().iterator();
        while (it.hasNext()) {
            SelectionKey k = it.next();
            it.remove();
            Ready r = (Ready) k.attachment();
            try { if (k.isValid()) r.ready(k); } catch (IOException | RuntimeException e) { r.failed(); }
        }
    }

    private void acceptAll() throws IOException {
        SocketChannel c;
        while ((c = server.accept()) != null) {
            try {
                InetSocketAddress from = (InetSocketAddress) c.getRemoteAddress();
                int[] token = new int[1];
                InetSocketAddress to = targets.accept(from, token);
                if (to == null || to.getAddress().equals(refuse)) { abort(c); continue; }
                c.configureBlocking(false);
                c.socket().setTcpNoDelay(true);
                if (to.getAddress().equals(echo)) { new Echo(c); continue; }
                Flow f = new Flow(c, from, to, token[0]);
                flows.add(f);
                recent[from.getPort() & recent.length - 1] = f;
                active = flows.size();
                f.begin();
            } catch (IOException e) { shut(c); }
        }
    }

    private static void shut(SelectableChannel c) { if (c != null) try { c.close(); } catch (IOException ignored) { } }

    private static void abort(SocketChannel c) {
        try { c.setOption(StandardSocketOptions.SO_LINGER, 0); } catch (IOException | RuntimeException ignored) { }
        shut(c);
    }

    private final class Echo implements Ready {
        final SocketChannel c;
        Echo(SocketChannel c) throws IOException { this.c = c; c.register(selector, SelectionKey.OP_READ, this); }
        @Override public void ready(SelectionKey k) throws IOException {
            buf.clear();
            if (c.read(buf) < 0) { shut(c); return; }
            buf.flip();
            while (buf.hasRemaining()) if (c.write(buf) == 0) break;
            wrote = true;
        }
        @Override public void failed() { shut(c); }
    }

    /** Bağlantının bir ucu. */
    private final class Leg implements Ready {
        final Flow flow; final SocketChannel ch; SelectionKey key; Leg peer;
        int ops = SelectionKey.OP_READ; boolean dirty;
        ByteBuffer pending;     // bu uca yazılmayı bekleyen
        boolean ended;          // bu uçtan gelecek veri bitti

        Leg(Flow flow, SocketChannel ch) { this.flow = flow; this.ch = ch; }

        void want(int op, boolean on) {
            int then = on ? ops | op : ops & ~op;
            if (then == ops) return;
            ops = then;
            if (!dirty) { dirty = true; changed.add(this); }
        }

        /**
         * Değişikliği seçiciye işler; her turda beklemeye girmeden hemen önce çağrılır. Dinlenmeyen soket seçicide
         * bırakılmaz: Android, sıfırlanmış bir soket için hiçbir olayı istenmese de durmadan uyanır.
         */
        void apply() {
            dirty = false;
            if (flow.state == CLOSED) return;
            try {
                if (ops == 0) { if (key != null) key.cancel(); key = null; }
                else if (key == null) key = ch.register(selector, ops, this);
                else key.interestOps(ops);
            } catch (IOException | RuntimeException e) { flow.reset(); }
        }

        @Override public void ready(SelectionKey k) throws IOException {
            if (k.isWritable() && (ops & SelectionKey.OP_WRITE) != 0) flush();
            if (k.isValid() && k.isReadable() && (ops & SelectionKey.OP_READ) != 0) {
                if (peer == null) { flow.opening(); return; }
                buf.clear();
                int n = ch.read(buf);
                if (n < 0) {
                    ended = true;
                    want(SelectionKey.OP_READ, false);
                    if (this == flow.app) flow.linger();
                    if (peer.pending == null) peer.finish();
                } else {
                    buf.flip();
                    peer.put(buf);
                }
            }
        }

        /** Veriyi hemen yazar; sığmazsa kalanı saklar ve kaynağı bekletir. */
        void put(ByteBuffer b) throws IOException {
            bytes.addAndGet(b.remaining());
            flow.moved++;
            if (this == flow.app) wrote = true;
            if (pending == null) ch.write(b);
            if (!b.hasRemaining()) return;
            ByteBuffer rest = ByteBuffer.allocate((pending == null ? 0 : pending.remaining()) + b.remaining());
            if (pending != null) rest.put(pending);
            rest.put(b).flip();
            pending = rest;
            want(SelectionKey.OP_WRITE, true);
            peer.want(SelectionKey.OP_READ, false);
        }

        private void flush() throws IOException {
            if (pending != null) {
                ch.write(pending);
                if (this == flow.app) wrote = true;
                if (pending.hasRemaining()) return;
                pending = null;
            }
            want(SelectionKey.OP_WRITE, false);
            if (peer == null) return;
            if (peer.ended) finish(); else peer.want(SelectionKey.OP_READ, true);
        }

        private void finish() throws IOException {
            if (ended) flow.close(); else ch.shutdownOutput();
        }

        @Override public void failed() { flow.reset(); }
    }

    private final class Attempt implements Ready {
        final Flow flow; final int index; int method; final SocketChannel ch; SelectionKey key;
        final long born = now(); boolean connected, watched;

        Attempt(Flow flow, int index, int method) throws IOException {
            this.flow = flow; this.index = index; this.method = method;
            ch = SocketChannel.open();
            try {
                ch.configureBlocking(false);
                host.protect(ch.socket());
                ch.socket().setTcpNoDelay(true);
                boolean at = ch.connect(flow.to);
                key = ch.register(selector, at ? SelectionKey.OP_READ : SelectionKey.OP_CONNECT, this);
                connected = at;
            } catch (IOException | RuntimeException e) { shut(ch); throw e; }
        }

        @Override public void ready(SelectionKey k) throws IOException {
            if (k.isConnectable() && ch.finishConnect()) {
                connected = true;
                k.interestOps(SelectionKey.OP_READ);
                flow.connected(this);
            } else if (k.isReadable()) flow.answered(this);
        }

        @Override public void failed() { flow.lost(this); }
    }

    private static final int OPENING = 0, RAW = 1, RACE = 2, OPEN = 3, CLOSED = 4;

    private final class Flow {
        final InetSocketAddress from, to; final int token; final Object via = host.network();
        final Leg app; final int ip;
        final List<Attempt> live = new ArrayList<>();
        int state = OPENING, tried;
        byte[] first = new byte[2048]; int got;
        String name; int[] order; long rtt, moved; int patience;
        Timer timer;

        Flow(SocketChannel c, InetSocketAddress from, InetSocketAddress to, int token) {
            this.from = from; this.to = to; this.token = token;
            app = new Leg(this, c);
            ip = Nat.i32(from.getAddress().getAddress(), 0);
        }

        /** Başka iş parçacığından, kilit altında. Seçiciyi ilgilendiren her değişiklikten sonra o uyandırılır. */
        void pump() {
            if (state != OPEN || app.ended || app.peer.pending != null) return;
            try {
                buf.clear();
                if (app.ch.read(buf) <= 0) return;      // kapanışı relay iş parçacığı görür
                buf.flip();
                app.peer.put(buf);
                if (app.peer.pending != null) selector.wakeup();
            } catch (IOException e) { reset(); selector.wakeup(); }
        }

        void begin() throws IOException {
            try {
                app.key = app.ch.register(selector, SelectionKey.OP_READ, app);
                // Hedefe bağlanma, uygulamanın ilk paketini beklemeden başlar.
                Attempt a = new Attempt(this, 0, Bypass.PLAIN);
                live.add(a);
                timer = after(10_000, this::reset);
                if (a.connected) connected(a);
            } catch (IOException e) { reset(); }
        }

        /** Uygulamanın ilk verisi. */
        void opening() throws IOException {
            buf.clear();
            int n = app.ch.read(buf);
            if (n < 0) { reset(); return; }
            buf.flip();
            if (got + n > first.length) first = java.util.Arrays.copyOf(first, Math.max(got + n, first.length * 2));
            buf.get(first, got, n);
            got += n;
            if (got == 0) return;
            if (first[0] == 0x16) {
                if (got < 5) return;
                int need = 5 + Bypass.u16(first, 3);
                if (got < need && need <= 16_389) return;
                state = RACE;
            } else state = RAW;
            app.want(SelectionKey.OP_READ, false);
            first = java.util.Arrays.copyOf(first, got);
            if (state == RACE) {
                name = Bypass.hostOf(first);
                if (name == null) name = to.getAddress().getHostAddress();
                order = Learned.order(name);
            }
            if (!live.isEmpty() && live.get(0).connected) proceed(live.get(0));
        }

        void connected(Attempt a) throws IOException {
            if (a.index == 0) {
                rtt = Math.min(now() - a.born, 300);
                timer.dead = true;
                if (state != OPENING) proceed(a);
            } else Bypass.send(host, a.ch, first, a.method);
        }

        /** Hem ilk veri hem bağlantı hazır. */
        private void proceed(Attempt a) throws IOException {
            if (state == RAW) {
                adopt(a);
                int cut = to.getPort() == 80 ? Bypass.httpCut(first) : 0;
                if (cut > 0) { Bypass.write(a.ch, first, 0, cut); bytes.addAndGet(cut); }
                app.peer.put(ByteBuffer.wrap(first, cut, got - cut));
                first = null;
                return;
            }
            patience = (Learned.known(name) ? 600 : 200) + 3 * (int) rtt;
            a.method = order[0];
            bytes.addAndGet(got);
            timer = after(patience, this::next);
            Bypass.send(host, a.ch, first, a.method);
        }

        /** Yanıt gecikti ya da reddedildi: öncekini kapatmadan sıradaki yöntemi başlat. */
        private void next() {
            timer.dead = true;
            if (state != RACE) return;
            if (++tried >= order.length) { reset(); return; }
            boolean last = tried == order.length - 1;
            timer = after(last ? 6_000 : patience + rtt, this::next);
            try {
                Attempt a = new Attempt(this, tried, order[tried]);
                live.add(a);
                if (a.connected) connected(a);
            } catch (IOException e) { reset(); }
        }

        void answered(Attempt a) throws IOException {
            buf.clear();
            int n = a.ch.read(buf);
            if (n == 0) return;
            if (state == OPENING && n > 0) {            // önce sunucunun konuştuğu protokoller
                adopt(a);
                buf.flip();
                app.put(buf);
                if (got > 0) app.peer.put(ByteBuffer.wrap(first, 0, got));
                return;
            }
            // 0x16: el sıkışma. 0x15 (uyarı) yalnızca düz bağlantıda sunucunun gerçek yanıtı sayılır.
            int kind = n > 0 ? buf.get(0) : -1;
            boolean ok = kind == 0x16 || kind == 0x15 && a.method == Bypass.PLAIN;
            if (a.watched) { if (ok) Learned.remember(name, Bypass.PLAIN); shut(a.ch); return; }
            if (!ok || state != RACE) { lost(a); return; }
            timer.dead = true;
            Learned.remember(name, a.method);
            adopt(a);
            first = null;
            buf.flip();
            app.put(buf);
        }

        /** Kazanan bağlantıyı yerleştirir. Düz bağlantı yalnızca yavaş kalmışsa site engelli sayılmasın diye biraz izlenir. */
        private void adopt(Attempt a) {
            state = OPEN;
            timer.dead = true;
            live.remove(a);
            for (Attempt x : live) {
                if (x.method == Bypass.PLAIN && x.connected) { x.watched = true; after(3_000, () -> shut(x.ch)); } else shut(x.ch);
            }
            live.clear();
            Leg up = new Leg(this, a.ch);
            up.key = a.key;
            a.key.attach(up);
            up.peer = app;
            app.peer = up;
            app.want(SelectionKey.OP_READ, true);
        }

        void lost(Attempt a) {
            shut(a.ch);
            if (a.watched || !live.remove(a)) return;
            if (a.index == 0 && !a.connected || state != RACE) { reset(); return; }
            if (tried < order.length - 1) next(); else if (live.isEmpty()) reset();
        }

        /** Uygulama göndermeyi bitirdi. Belki tümden gitti; iki dakika hiç veri akmazsa bağlantı bırakılır. */
        void linger() {
            long seen = moved;
            timer = after(120_000, () -> { if (moved == seen) reset(); else linger(); });
        }

        void close() { end(false); }
        void reset() { end(true); }

        private void end(boolean hard) {
            if (state == CLOSED) return;
            if (state == RACE) Learned.forget(name);
            state = CLOSED;
            if (timer != null) timer.dead = true;
            for (Attempt a : live) shut(a.ch);
            live.clear();
            if (hard) { abort(app.ch); if (app.peer != null) abort(app.peer.ch); }
            else { shut(app.ch); if (app.peer != null) shut(app.peer.ch); }
            flows.remove(this);
            int i = from.getPort() & recent.length - 1;
            if (recent[i] == this) recent[i] = null;
            active = flows.size();
            targets.closed(from, token);
        }
    }
}
