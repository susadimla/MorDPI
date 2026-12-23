package tr.mordpi;

import android.app.PendingIntent;
import android.content.Intent;
import android.net.VpnService;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/** Bildirim panelindeki hızlı ayarlar düğmesi. */
public final class ToggleTile extends TileService {
    private final Runnable refresh = this::show;

    @Override public void onStartListening() { TunnelService.listeners.add(refresh); show(); }
    @Override public void onStopListening() { TunnelService.listeners.remove(refresh); }

    @Override public void onClick() {
        if (TunnelService.engine != null) { TunnelService.stop(this); return; }
        if (VpnService.prepare(this) == null) { TunnelService.start(this); return; }
        // İlk kullanımda VPN izni gerekir; onu ekran ister.
        Intent i = new Intent(this, MainActivity.class).putExtra(MainActivity.START, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 2, i, PendingIntent.FLAG_IMMUTABLE));
        else startActivityAndCollapse(i);
    }

    private void show() {
        Tile t = getQsTile();
        if (t == null) return;
        t.setState(TunnelService.engine != null ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        t.updateTile();
    }
}
