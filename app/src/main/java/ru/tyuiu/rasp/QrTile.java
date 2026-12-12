package ru.tyuiu.rasp;

import android.app.Activity;
import android.app.PendingIntent;
import android.app.StatusBarManager;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.widget.Toast;

/** Android Quick Settings tile to open the native TIU QR attendance scanner from any screen. */
public final class QrTile extends TileService {
    @Override public void onStartListening() {
        Tile tile = getQsTile();
        if (tile == null) return;
        tile.setState(Tile.STATE_INACTIVE);
        tile.setSubtitle("Посещаемость");
        tile.updateTile();
    }

    @Override public void onTileAdded() {
        requestListeningState(this, new ComponentName(this, QrTile.class));
    }

    @Override public void onClick() {
        Intent launch = AttendanceQrActivity.intent(this)
                .setAction("ru.tyuiu.rasp.OPEN_QR_TILE")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (Build.VERSION.SDK_INT >= 34) {
            PendingIntent pending = PendingIntent.getActivity(this, 43, launch,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            startActivityAndCollapse(pending);
        } else {
            launchLegacy(launch);
        }
    }

    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated")
    @SuppressWarnings("deprecation")
    private void launchLegacy(Intent launch) {
        startActivityAndCollapse(launch);
    }

    static void requestAdd(Activity activity) {
        var statusBar = activity.getSystemService(StatusBarManager.class);
        if (statusBar == null) return;
        try {
            statusBar.requestAddTileService(new ComponentName(activity, QrTile.class), "QR ТИУ",
                    Icon.createWithResource(activity, R.drawable.ic_qr_widget), activity.getMainExecutor(), result -> {
                        if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) {
                            Toast.makeText(activity, "Плитка «QR ТИУ» уже в шторке", Toast.LENGTH_SHORT).show();
                        }
                    });
        } catch (RuntimeException unavailable) {
            Toast.makeText(activity, "Добавь «QR ТИУ» через меню плиток в шторке", Toast.LENGTH_LONG).show();
        }
    }
}
