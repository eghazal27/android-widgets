package com.elias.lockbar;

import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/** Quick Settings tile "Sleep": one tap locks and turns the screen off. */
public class SleepTile extends TileService {
    @Override
    public void onStartListening() {
        Tile t = getQsTile();
        if (t == null) return;
        t.setState(Tile.STATE_INACTIVE);
        t.updateTile();
    }

    @Override
    public void onClick() {
        Sleep.now(this, "tile");
    }
}
