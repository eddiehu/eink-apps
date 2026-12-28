package com.epod.adbbeam;

import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * One-tap Quick Settings tile for manual Wireless ADB beaming on demand.
 */
public final class BeamTileService extends TileService {
    private final Runnable stateListener = this::refreshTile;

    @Override
    public void onStartListening() {
        super.onStartListening();
        BeamRunner.addStateListener(stateListener);
        refreshTile();
    }

    @Override
    public void onStopListening() {
        BeamRunner.removeStateListener(stateListener);
        super.onStopListening();
    }

    @Override
    public void onClick() {
        super.onClick();
        if (BeamRunner.isRunning()) {
            return;
        }
        refreshTile();
        BeamRunner.runAsync(this, true, 0, true, outcome -> refreshTile());
    }

    private void refreshTile() {
        Tile tile = getQsTile();
        if (tile == null) {
            return;
        }
        tile.setLabel("ADB Beam");
        if (BeamRunner.isRunning()) {
            tile.setState(Tile.STATE_ACTIVE);
            tile.setSubtitle("Beaming\u2026");
            tile.updateTile();
            return;
        }

        BeamRunPolicy.Precondition pre = BeamRunPolicy.evaluatePreconditions(
                BeamPrefs.hasTargets(this),
                NetworkInspect.isVpnActive(this),
                NetworkInspect.findTailscaleIp(),
                NetworkInspect.isWirelessAdbEnabled(this),
                NetworkInspect.isWifiConnected(this));

        if (pre != BeamRunPolicy.Precondition.READY) {
            tile.setState(Tile.STATE_INACTIVE);
            tile.setSubtitle(pre.message);
            tile.updateTile();
            return;
        }

        BeamPrefs.LastRun last = BeamPrefs.getLastRun(this);
        tile.setState(Tile.STATE_ACTIVE);
        if (last.timestampMs > 0L && !last.summary.isEmpty()) {
            tile.setSubtitle(last.summary);
        } else {
            tile.setSubtitle("Tap to beam");
        }
        tile.updateTile();
    }
}
