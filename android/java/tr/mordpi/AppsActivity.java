package tr.mordpi;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;
import java.text.Collator;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** MorDPI'yi atlayacak uygulamalar (bankalar, oyunlar). */
public final class AppsActivity extends Activity {
    private static final Locale TR = new Locale("tr", "TR");

    private static final class App { String id, label; Drawable icon; }

    private final List<App> all = new ArrayList<>(), shown = new ArrayList<>();
    private Set<String> before, chosen;
    private EditText search;

    private final BaseAdapter rows = new BaseAdapter() {
        @Override public int getCount() { return shown.size(); }
        @Override public Object getItem(int i) { return shown.get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public View getView(int i, View v, ViewGroup parent) {
            if (v == null) v = getLayoutInflater().inflate(R.layout.app_row, parent, false);
            App a = shown.get(i);
            ((ImageView) v.findViewById(R.id.icon)).setImageDrawable(a.icon);
            ((TextView) v.findViewById(R.id.label)).setText(a.label);
            ((CheckBox) v.findViewById(R.id.check)).setChecked(chosen.contains(a.id));
            return v;
        }
    };

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setContentView(R.layout.apps);
        MainActivity.pad(findViewById(R.id.root));
        before = new HashSet<>(getSharedPreferences(TunnelService.PREFS, 0).getStringSet(TunnelService.EXCLUDED, new HashSet<>()));
        chosen = new HashSet<>(before);
        findViewById(R.id.back).setOnClickListener(v -> finish());
        search = findViewById(R.id.search);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { filter(); }
            @Override public void afterTextChanged(Editable e) { }
        });
        ListView list = findViewById(R.id.list);
        list.setAdapter(rows);
        list.setEmptyView(findViewById(R.id.empty));
        list.setOnItemClickListener((l, v, i, id) -> {
            String app = shown.get(i).id;
            if (!chosen.remove(app)) chosen.add(app);
            ((CheckBox) v.findViewById(R.id.check)).setChecked(chosen.contains(app));
        });
        new Thread(this::load, "uygulamalar").start();
    }

    private void load() {
        PackageManager pm = getPackageManager();
        List<App> found = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (ResolveInfo r : pm.queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)) {
            App a = new App();
            a.id = r.activityInfo.packageName;
            if (a.id.equals(getPackageName()) || !seen.add(a.id)) continue;
            a.label = r.activityInfo.applicationInfo.loadLabel(pm).toString();
            a.icon = r.activityInfo.applicationInfo.loadIcon(pm);
            found.add(a);
        }
        Collator order = Collator.getInstance(TR);
        found.sort((a, b) -> {
            boolean x = before.contains(a.id), y = before.contains(b.id);
            return x != y ? (x ? -1 : 1) : order.compare(a.label, b.label);
        });
        runOnUiThread(() -> { all.addAll(found); ((TextView) findViewById(R.id.empty)).setText(R.string.no_apps); filter(); });
    }

    private void filter() {
        String q = search.getText().toString().trim().toLowerCase(TR);
        shown.clear();
        for (App a : all) if (a.label.toLowerCase(TR).contains(q)) shown.add(a);
        rows.notifyDataSetChanged();
    }

    /** Ana ekran görünmeden önce kaydeder ki oradaki sayı doğru olsun. */
    @Override protected void onPause() {
        super.onPause();
        if (chosen.equals(before)) return;
        getSharedPreferences(TunnelService.PREFS, 0).edit().putStringSet(TunnelService.EXCLUDED, new HashSet<>(chosen)).apply();
        before = new HashSet<>(chosen);
        if (TunnelService.engine != null) TunnelService.restart(this);
    }
}
