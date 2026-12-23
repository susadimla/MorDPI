package tr.mordpi;

import java.io.IOException;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/** Parçaları birleştirir ve sanal ağ arayüzünü okur. */
final class Engine extends Thread {
    /** Tünelin 10.111.x.0/24 ağındaki adresleri: telefonun kendisi, sahte DNS ve gecikme ölçümü. */
    static final int SELF = 2, DNS = 3, ECHO = 4;
    static final int MTU = 8500;

    private final Host host;
    private final Host.Tun tun;
    private final int net;
    private final AtomicLong bytes = new AtomicLong();
    private final Dns dns;
    private final Relay relay;
    private final Udp udp;
    private final Nat nat;
    private final ReentrantLock reading = new ReentrantLock();     // tüneli aynı anda tek iş parçacığı okur
    private final byte[] packet = new byte[65535];
    private volatile boolean stop;

    Engine(Host host, Host.Tun tun, int net) throws IOException {
        super("mordpi-tun");
        this.host = host;
        this.tun = tun;
        this.net = net;
        int self = net | SELF;
        dns = new Dns(host);
        relay = new Relay(host, Nat.address(self), bytes);
        relay.echo = Nat.address(net | ECHO);
        relay.refuse = Nat.address(net | DNS);
        nat = new Nat(self, relay.port());
        udp = new Udp(host, tun, self, dns, bytes);
    }

    void begin() {
        dns.warm();
        relay.begin(nat, this::assist);
        udp.start();
        start();
    }

    void end() { stop = true; relay.end(); udp.end(); dns.end(); }

    /** Yeni bağlantılar artık başka ağdan gidiyor. */
    void networkChanged() { dns.clear(); dns.warm(); }

    void networkLost(Object network) { relay.drop(network); }

    InetAddress echo() { return Nat.address(net | ECHO); }
    long bytes() { return bytes.get(); }
    int active() { return relay.active(); }

    @Override public void run() {
        host.boost();
        Throwable why = null;
        try {
            for (boolean open = true; open && !stop && tun.await(); ) {
                reading.lock();
                try { open = drain(Integer.MAX_VALUE); } finally { reading.unlock(); }
            }
        } catch (IOException | RuntimeException e) { why = e; }
        if (!stop) host.broken(why);
    }

    /**
     * Relay uygulamaya veri yazınca paket tünele düşer. Tünel iş parçacığının uyanmasını beklemek yerine relay onu kendisi
     * çevirir. Kilit doluysa tünel iş parçacığı zaten uyanıktır.
     */
    private void assist() {
        if (!reading.tryLock()) return;
        try { drain(64); } catch (IOException | RuntimeException ignored) { } finally { reading.unlock(); }
    }

    /** Bekleyen paketleri işler; tünel kapandıysa false. */
    private boolean drain(int most) throws IOException {
        int n = 0;
        while (!stop && most-- > 0 && (n = tun.read(packet)) > 0) handle(packet, n);
        return n >= 0;
    }

    private void handle(byte[] b, int n) throws IOException {
        if (n < 20 || b[0] >> 4 != 4) return;
        if ((Bypass.u16(b, 6) & 0x3FFF) != 0) return;       // parçalanmış paket
        int t = (b[0] & 15) * 4;
        if (b[9] == 6) {
            if (!nat.tcp(b, t, n)) return;
            tun.write(b, n);
            boolean data = n > t + (b[t + 12] >> 4 & 15) * 4;
            if (data && Bypass.u16(b, t + 2) == relay.port()) relay.pump(Nat.i32(b, 12), Bypass.u16(b, t));
        } else if (b[9] == 17) try { udp.packet(b, t, n); } catch (IOException | RuntimeException ignored) { }
    }

    static int ip(String s) {
        int v = 0;
        for (String p : s.split("\\.")) v = v << 8 | Integer.parseInt(p);
        return v;
    }

    /** Ev ağı ve özel aralıklar dışındaki her yer. {adres, önek uzunluğu} */
    static List<Object[]> routes(int net) {
        List<Object[]> out = new ArrayList<>();
        split(0, 0, new int[][]{{ip("0.0.0.0"), 8}, {ip("10.0.0.0"), 8}, {ip("127.0.0.0"), 8}, {ip("169.254.0.0"), 16},
                {ip("172.16.0.0"), 12}, {ip("192.168.0.0"), 16}, {ip("224.0.0.0"), 3}}, out);
        out.add(new Object[]{Nat.address(net).getHostAddress(), 24});
        return out;
    }

    private static void split(int net, int len, int[][] skip, List<Object[]> out) {
        boolean touches = false;
        for (int[] s : skip) {
            if (s[1] <= len && (net & mask(s[1])) == s[0]) return;
            if (s[1] > len && (s[0] & mask(len)) == net) touches = true;
        }
        if (!touches) { out.add(new Object[]{Nat.address(net).getHostAddress(), len}); return; }
        split(net, len + 1, skip, out);
        split(net | 1 << 31 - len, len + 1, skip, out);
    }

    private static int mask(int len) { return len == 0 ? 0 : -1 << 32 - len; }
}
