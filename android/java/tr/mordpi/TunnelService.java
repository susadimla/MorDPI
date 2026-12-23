package tr.mordpi;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.VpnService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.SystemClock;
import android.service.quicksettings.TileService;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.util.Log;
import java.io.FileDescriptor;
import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.channels.SocketChannel;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

/** Trafiği telefonun içindeki motora yönlendiren yerel VPN servisi. Uzak bir VPN sunucusu yoktur. */
public final class TunnelService extends VpnService {
    static final String STOP = "tr.mordpi.STOP", RESTART = "tr.mordpi.RESTART";
    static final String PREFS = "ayarlar", EXCLUDED = "kapsamDisi";

    /** Ana iş parçacığında, durum değişince çağrılır. */
    static final Set<Runnable> listeners = new CopyOnWriteArraySet<>();
    static volatile Engine engine;
    static volatile String error;

    private static int round = new Random().nextInt(250);
    private final Handler main = new Handler(Looper.getMainLooper());
    private long opened;
    private FdTun tun;
    private ConnectivityManager networks;
    private ConnectivityManager.NetworkCallback callback;
    private volatile Network current;
    private volatile List<InetAddress> networkDns = Collections.emptyList();

    static void start(Context c) { error = null; c.startForegroundService(new Intent(c, TunnelService.class)); }
    static void stop(Context c) { c.startService(new Intent(c, TunnelService.class).setAction(STOP)); }
    static void restart(Context c) { c.startService(new Intent(c, TunnelService.class).setAction(RESTART)); }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        String action = intent == null ? null : intent.getAction();
        if (STOP.equals(action)) { shutdown(); return START_NOT_STICKY; }
        if (RESTART.equals(action) && engine == null) { stopSelf(); return START_NOT_STICKY; }
        try {
            foreground();
            if (engine == null || RESTART.equals(action)) open();
        } catch (IOException | RuntimeException e) {
            fail(e);
            return START_NOT_STICKY;
        }
        changed();
        return START_STICKY;
    }

    private void fail(Exception e) {
        error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        shutdown();
    }

    @Override public void onRevoke() { shutdown(); }

    @Override public void onDestroy() { teardown(); changed(); super.onDestroy(); }

    private void shutdown() {
        teardown();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        changed();
    }

    private void open() throws IOException {
        // Android eski tünelin adresini silerken o adresteki bütün soketleri kapatır; yeni tünel bu yüzden hep farklı ağ kullanır.
        int net = Engine.ip("10.111.0.0") | (round = (round + 1) % 250) << 8;
        Builder b = new Builder()
                .setSession(getString(R.string.app_name))
                .setMtu(Engine.MTU)
                .addAddress(Nat.address(net | Engine.SELF), 24)
                .addDnsServer(Nat.address(net | Engine.DNS))
                .setMetered(false)
                .setConfigureIntent(screen());
        for (Object[] r : Engine.routes(net)) b.addRoute((String) r[0], (int) r[1]);
        for (String p : getSharedPreferences(PREFS, 0).getStringSet(EXCLUDED, new HashSet<>()))
            try { b.addDisallowedApplication(p); } catch (PackageManager.NameNotFoundException ignored) { }

        ParcelFileDescriptor fd = b.establish();
        if (fd == null) throw new IOException(getString(R.string.no_permission));
        teardown();     // yeniden başlatmada eski tünel, yenisi kurulduktan sonra kapanır
        try {
            watchNetworks();
            tun = new FdTun(fd);
            Phone phone = new Phone();
            Engine e = new Engine(phone, tun, net);
            phone.engine = e;
            engine = e;
            opened = SystemClock.elapsedRealtime();
            e.begin();
        } catch (IOException | RuntimeException x) {
            if (tun == null) fd.close();
            throw x;
        }
    }

    private void teardown() {
        if (callback != null) { networks.unregisterNetworkCallback(callback); callback = null; }
        Engine e = engine;
        FdTun t = tun;
        engine = null;
        tun = null;
        if (t == null) return;
        // Şifreli bağlantıları kapatmak ağ işlemidir, ana iş parçacığında yapılamaz.
        new Thread(() -> {
            if (e != null) e.end();
            t.wake();
            if (e != null) try { e.join(1500); } catch (InterruptedException ignored) { }
            t.close();
        }, "mordpi-kapat").start();
    }

    private void changed() {
        main.post(() -> { for (Runnable r : listeners) r.run(); });
        TileService.requestListeningState(this, new ComponentName(this, ToggleTile.class));
    }

    private void watchNetworks() {
        networks = getSystemService(ConnectivityManager.class);
        current = null;
        callback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network n) {
                Network old = current;
                current = n;
                if (old != null && !old.equals(n)) later(Engine::networkChanged);
            }

            @Override public void onLinkPropertiesChanged(Network n, LinkProperties p) { if (n.equals(current)) networkDns = p.getDnsServers(); }

            @Override public void onLost(Network n) { later(e -> e.networkLost(n)); }
        };
        NetworkRequest any = new NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build();
        if (Build.VERSION.SDK_INT >= 31) networks.registerBestMatchingNetworkCallback(any, callback, main);
        else networks.registerNetworkCallback(any, callback, main);
    }

    private static void later(java.util.function.Consumer<Engine> job) {
        Engine e = engine;
        if (e != null) new Thread(() -> job.accept(e), "mordpi-ag").start();
    }

    private PendingIntent screen() {
        return PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
    }

    private void foreground() {
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel("durum", getString(R.string.channel), NotificationManager.IMPORTANCE_LOW));
        PendingIntent off = PendingIntent.getService(this, 1, new Intent(this, TunnelService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, "durum")
                .setSmallIcon(R.drawable.ic_power)
                .setColor(getColor(R.color.violet))
                .setContentTitle(getString(R.string.notification))
                .setContentIntent(screen())
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_power), getString(R.string.turn_off), off).build())
                .build();
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED);
        else startForeground(1, n);
    }

    /** Motorun Android'e açılan kapısı. */
    private final class Phone implements Host {
        volatile Engine engine;

        /** Kendiliğinden duran tüneli yeniler; hemen yine bozulursa ya da VPN izni gittiyse kapatır. */
        @Override public void broken(Throwable why) {
            Log.w("MorDPI", "motor durdu", why);
            main.post(() -> {
                if (engine != TunnelService.engine) return;
                try {
                    if (SystemClock.elapsedRealtime() - opened < 5_000 || prepare(TunnelService.this) != null) throw new IOException(getString(R.string.broken));
                    open();
                } catch (IOException | RuntimeException e) { fail(e); }
                changed();
            });
        }

        @Override public void protect(Socket s) throws IOException {
            if (!TunnelService.this.protect(s)) throw new IOException("soket korunamadi");
        }

        @Override public void protect(DatagramSocket s) throws IOException {
            if (!TunnelService.this.protect(s)) throw new IOException("soket korunamadi");
        }

        @Override public void sendOob(SocketChannel c, byte[] b) throws IOException {
            try (ParcelFileDescriptor p = ParcelFileDescriptor.fromSocket(c.socket())) {
                if (Os.sendto(p.getFileDescriptor(), b, 0, b.length, OsConstants.MSG_OOB, null, 0) != b.length) throw new IOException("eksik gonderim");
            } catch (ErrnoException e) { throw new IOException(e); }
        }

        @Override public List<InetAddress> networkDns() { return networkDns; }
        @Override public Object network() { return current; }
        @Override public void boost() { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY); }
    }

    private static final class FdTun implements Host.Tun {
        private final ParcelFileDescriptor pfd;
        private final FileDescriptor fd, wakeIn, wakeOut;
        private final StructPollfd[] polls = {new StructPollfd(), new StructPollfd()};
        private volatile boolean closed;

        FdTun(ParcelFileDescriptor pfd) throws IOException {
            this.pfd = pfd;
            fd = pfd.getFileDescriptor();
            try {
                FileDescriptor[] p = Os.pipe();
                wakeIn = p[0];
                wakeOut = p[1];
            } catch (ErrnoException e) { throw new IOException(e); }
            polls[0].fd = fd;
            polls[1].fd = wakeIn;
            polls[0].events = polls[1].events = (short) OsConstants.POLLIN;
        }

        @Override public boolean await() {
            while (!closed) {
                try {
                    Os.poll(polls, -1);
                    return polls[1].revents == 0 && (polls[0].revents & OsConstants.POLLIN) != 0;
                } catch (ErrnoException e) { if (e.errno != OsConstants.EINTR) return false; }
            }
            return false;
        }

        @Override public int read(byte[] b) {
            if (closed) return -1;
            try {
                int n = Os.read(fd, b, 0, b.length);
                return n > 0 ? n : -1;
            } catch (ErrnoException e) {
                return e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR ? 0 : -1;
            } catch (IOException e) { return -1; }
        }

        /** Yazılamayan paket düşer; TCP kendisi yeniden gönderir. */
        @Override public void write(byte[] b, int len) {
            if (!closed) try { Os.write(fd, b, 0, len); } catch (ErrnoException | IOException ignored) { }
        }

        void wake() { closed = true; try { Os.write(wakeOut, new byte[1], 0, 1); } catch (ErrnoException | IOException ignored) { } }

        void close() {
            try { pfd.close(); } catch (IOException ignored) { }
            try { Os.close(wakeIn); Os.close(wakeOut); } catch (ErrnoException ignored) { }
        }
    }
}
