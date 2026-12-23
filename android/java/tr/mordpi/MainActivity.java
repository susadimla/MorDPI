package tr.mordpi;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import java.io.IOException;
import java.util.HashSet;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    static final String START = "baslat";
    private static final int ASK = 1;
    private static final Locale TR = new Locale("tr", "TR");

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService meter = Executors.newSingleThreadExecutor(), tester = Executors.newSingleThreadExecutor();
    private final Checks.Probe probe = new Checks.Probe();
    private final Runnable changed = () -> show(true), tick = this::tick;
    private PowerButton power;
    private TextView state, hint, delay, links, data, result, excluded;
    private EditText site;
    private Button tryIt;
    private boolean visible, shown;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setContentView(R.layout.main);
        pad(findViewById(R.id.root));
        power = findViewById(R.id.power);
        state = findViewById(R.id.state);
        hint = findViewById(R.id.hint);
        delay = findViewById(R.id.delay);
        links = findViewById(R.id.links);
        data = findViewById(R.id.data);
        site = findViewById(R.id.site);
        tryIt = findViewById(R.id.try_it);
        result = findViewById(R.id.result);
        excluded = findViewById(R.id.excluded_count);
        power.setOnClickListener(v -> { v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); toggle(); });
        tryIt.setOnClickListener(v -> trySite());
        site.setOnEditorActionListener((v, action, e) -> { if (action == EditorInfo.IME_ACTION_GO) trySite(); return action == EditorInfo.IME_ACTION_GO; });
        findViewById(R.id.excluded).setOnClickListener(v -> startActivity(new Intent(this, AppsActivity.class)));
        if (saved == null && getIntent().getBooleanExtra(START, false) && TunnelService.engine == null) toggle();
    }

    /** İçeriği durum çubuğu, gezinme çubuğu ve klavyenin altında bırakmaz. */
    static void pad(View root) {
        root.setOnApplyWindowInsetsListener((v, in) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets i = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                v.setPadding(i.left, i.top, i.right, i.bottom);
            } else v.setPadding(in.getSystemWindowInsetLeft(), in.getSystemWindowInsetTop(), in.getSystemWindowInsetRight(), in.getSystemWindowInsetBottom());
            return in;
        });
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        TunnelService.listeners.add(changed);
        int n = getSharedPreferences(TunnelService.PREFS, 0).getStringSet(TunnelService.EXCLUDED, new HashSet<>()).size();
        excluded.setText(n == 0 ? getString(R.string.none) : String.valueOf(n));
        show(false);
    }

    @Override protected void onStop() {
        visible = false;
        TunnelService.listeners.remove(changed);
        ui.removeCallbacks(tick);
        meter.execute(probe::close);
        super.onStop();
    }

    @Override protected void onDestroy() { meter.shutdown(); tester.shutdown(); super.onDestroy(); }

    private void toggle() {
        if (TunnelService.engine != null) { TunnelService.stop(this); return; }
        Intent ask = VpnService.prepare(this);
        if (ask == null) start(); else startActivityForResult(ask, ASK);
    }

    @Override protected void onActivityResult(int request, int code, Intent i) {
        if (request != ASK) return;
        if (code == RESULT_OK) start(); else hint.setText(R.string.no_permission);
    }

    /** "Kapat" düğmeli bildirim için izin yalnızca bir kez istenir; verilmese de program çalışır. */
    private void start() {
        TunnelService.start(this);
        SharedPreferences s = getSharedPreferences(TunnelService.PREFS, 0);
        if (Build.VERSION.SDK_INT < 33 || s.getBoolean("bildirimSoruldu", false)
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return;
        s.edit().putBoolean("bildirimSoruldu", true).apply();
        requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, ASK);
    }

    /** İzin sonradan verildiyse bildirimi yeniden gönderir; açık tünele dokunmaz. */
    @Override public void onRequestPermissionsResult(int request, String[] names, int[] grants) {
        if (grants.length > 0 && grants[0] == PackageManager.PERMISSION_GRANTED && TunnelService.engine != null) TunnelService.start(this);
    }

    private void show(boolean animate) {
        boolean on = TunnelService.engine != null;
        String error = TunnelService.error;
        state.setText(on ? R.string.on : error != null ? R.string.failed : R.string.off);
        hint.setText(on ? getString(R.string.tap_to_stop) : error != null ? error : getString(R.string.tap_to_start));
        power.setContentDescription(getString(on ? R.string.turn_off : R.string.turn_on));
        power.setOn(on, animate && shown);
        shown = true;
        if (animate) say(getString(R.string.try_hint), R.color.muted);
        ui.removeCallbacks(tick);
        if (on) tick(); else { delay.setText("–"); links.setText("–"); data.setText("–"); }
    }

    /** Yalnızca ekran açıkken saniyede bir; arka planda hiçbir şey ölçülmez. */
    private void tick() {
        Engine e = TunnelService.engine;
        if (!visible || e == null) return;
        links.setText(String.valueOf(e.active()));
        data.setText(size(e.bytes()));
        meter.execute(() -> {
            try {
                double ms = probe.measure(e.echo());
                ui.post(() -> { if (TunnelService.engine != null) delay.setText(String.format(TR, ms < 10 ? "%.2f ms" : "%.0f ms", ms)); });
            } catch (IOException ignored) { }
        });
        ui.postDelayed(tick, 1000);
    }

    private static String size(long b) {
        if (b < 1 << 20) return b / 1024 + " KB";
        double mb = b / 1048576.0;
        return mb < 1024 ? String.format(TR, mb < 10 ? "%.1f MB" : "%.0f MB", mb) : String.format(TR, "%.1f GB", mb / 1024);
    }

    private void trySite() {
        String h = site.getText().toString().trim().toLowerCase(Locale.ROOT).replaceFirst("^[a-z]+://", "").split("[/?:]", 2)[0];
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(site.getWindowToken(), 0);
        if (!h.matches("[^\\s.]+(\\.[^\\s.]+)+")) { say(getString(R.string.bad_site), R.color.alarm); return; }
        boolean on = TunnelService.engine != null;
        tryIt.setEnabled(false);
        say(getString(R.string.trying, h), R.color.muted);
        tester.execute(() -> {
            int ms = Checks.site(h);
            ui.post(() -> {
                tryIt.setEnabled(true);
                String text = ms >= 0 ? getString(R.string.opens, h, ms) : getString(ms == Checks.REDIRECTED ? R.string.redirected : R.string.no_reply, h);
                say(on ? text : text + " " + getString(R.string.while_off), ms >= 0 ? R.color.lilac : R.color.alarm);
            });
        });
    }

    private void say(String text, int color) { result.setText(text); result.setTextColor(getColor(color)); }
}
