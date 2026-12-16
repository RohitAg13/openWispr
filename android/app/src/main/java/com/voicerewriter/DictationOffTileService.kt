package com.voicerewriter

import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.annotation.RequiresApi

/**
 * One-tap "turn dictation off" from the Quick Settings panel.
 *
 * This exists for one situation: an app that refuses to run while any accessibility service is
 * enabled. Banking and payment apps do this — ICICI iMobile names the offending app and closes
 * itself after a three-second countdown; Google Pay fails the transaction after the PIN. They
 * read the system's list of *enabled* services and do not care whether ours is doing anything,
 * so there is no setting we can change inside the service that satisfies them. The only answer
 * is to actually leave that list.
 *
 * Quick Settings rather than an in-app button or a notification action, because the moment you
 * need this you are *inside* the app that is blocking you — often on a countdown — and the
 * shade is the one surface that pulls down over it. It also does not depend on the bubble
 * running, which is a separate setting from the accessibility permission.
 *
 * Switching back on is deliberately not here. No app can enable its own accessibility service,
 * by design, so the tile offers the trip to Settings instead of pretending it can do it.
 */
@RequiresApi(Build.VERSION_CODES.N)
class DictationOffTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refresh()
    }

    override fun onClick() {
        super.onClick()
        // Both halves, because which one a given app objects to is not knowable from here.
        // ICICI iMobile names the accessibility service outright. Google Pay fails the payment
        // after the PIN without saying why, and the most likely reader there is Play Integrity's
        // app-access-risk verdict, which counts apps that can draw overlays as well as apps that
        // can control input. One button that leaves either half running is a button that
        // sometimes does nothing, which is worse than no button at all.
        val wasOn = OpenWisprAccessibilityService.disableFromUser()
        SetupUtils.suspendBubbleForBanking(applicationContext)
        if (wasOn) {
            Toast.makeText(
                applicationContext,
                getString(R.string.tile_dictation_turned_off),
                Toast.LENGTH_LONG,
            ).show()
        } else {
            // Already off: the useful action is the way back on, which only Settings can do.
            openSettings()
        }
        // The service tears down asynchronously, so re-read rather than assuming.
        refresh()
    }

    private fun openSettings() {
        val intent = Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(
                android.app.PendingIntent.getActivity(
                    this, 0, intent,
                    android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
                )
            )
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun refresh() {
        val tile: Tile = qsTile ?: return
        val on = OpenWisprAccessibilityService.isEnabled
        tile.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.tile_label)
        tile.icon = Icon.createWithResource(this, R.drawable.ic_aperture)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = getString(
                if (on) R.string.tile_sub_on else R.string.tile_sub_off
            )
        }
        tile.updateTile()
    }
}
