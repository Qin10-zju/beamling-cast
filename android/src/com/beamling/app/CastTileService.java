package com.beamling.app;

import android.content.Intent;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/** 系统快捷设置磁贴（v0.11.0）：未投屏时点击打开发送页；投屏中点击停止投屏 */
public class CastTileService extends TileService {
    @Override
    public void onStartListening() {
        updateTile();
    }

    @Override
    public void onClick() {
        super.onClick();
        if (CastService.active) {
            try {
                Intent stop = new Intent(this, CastService.class);
                stop.setAction(CastService.ACTION_STOP);
                startService(stop);
            } catch (Throwable ignore) { }
        } else {
            try {
                Intent open = new Intent(this, SenderActivity.class);
                open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivityAndCollapse(open);
            } catch (Throwable ignore) { }
        }
        updateTile();
    }

    private void updateTile() {
        try {
            Tile t = getQsTile();
            if (t == null) return;
            boolean active = CastService.active;
            t.setLabel(active ? "停止投屏" : "Beamling 投屏");
            t.setState(active ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
            t.updateTile();
        } catch (Throwable ignore) { }
    }
}
