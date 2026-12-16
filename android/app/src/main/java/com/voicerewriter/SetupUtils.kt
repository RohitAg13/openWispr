package com.voicerewriter

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings as AndroidSettings
import androidx.core.content.ContextCompat

/**
 * Shared helpers for the setup surfaces (onboarding + Settings): permission/state checks
 * and the deep-link intents into the relevant system Settings screens. Special-access grants
 * (overlay, accessibility, restricted-settings) never give a result callback, so
 * callers must re-check state on resume.
 */
object SetupUtils {

    // ---- state checks ----

    fun micGranted(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    fun notificationsGranted(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.POST_NOTIFICATIONS) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        else true

    fun canDrawOverlays(ctx: Context): Boolean = AndroidSettings.canDrawOverlays(ctx)

    fun accessibilityEnabled(ctx: Context): Boolean {
        val expected = ComponentName(ctx, OpenWisprAccessibilityService::class.java)
        val enabled = AndroidSettings.Secure.getString(
            ctx.contentResolver,
            AndroidSettings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ).orEmpty()
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == expected }
    }

    // ---- bubble service ----

    /**
     * Start the bubble and remember that the user wants it, so [BootReceiver] can bring it back
     * after a reboot. Recording the intent here rather than in the service means every existing
     * caller (onboarding, Settings, the debug receiver) gets the persistence for free.
     */
    fun startBubble(ctx: Context) {
        BubblePrefs.setEnabled(ctx, true)
        // Either way the user has now made their own choice, so there is nothing left to restore.
        BubblePrefs.setSuspendedForBanking(ctx, false)
        ContextCompat.startForegroundService(ctx, Intent(ctx, BubbleService::class.java))
    }

    fun stopBubble(ctx: Context) {
        BubblePrefs.setEnabled(ctx, false)
        BubblePrefs.setSuspendedForBanking(ctx, false)
        ctx.stopService(Intent(ctx, BubbleService::class.java))
    }

    /**
     * Stop the bubble on the banking off-switch's behalf, remembering that we were the ones
     * who stopped it so [resumeBubbleIfSuspended] can put it back when dictation is re-enabled.
     */
    fun suspendBubbleForBanking(ctx: Context) {
        stopBubble(ctx) // clears the flag...
        BubblePrefs.setSuspendedForBanking(ctx, true) // ...so set it after, not before.
    }

    /**
     * Bring the bubble back if the banking off-switch was what stopped it. A no-op otherwise,
     * which is what keeps this from overriding a user who wants the bubble off.
     */
    fun resumeBubbleIfSuspended(ctx: Context) {
        if (!BubblePrefs.suspendedForBanking(ctx)) return
        startBubble(ctx)
    }

    // ---- deep-link intents ----

    fun overlaySettingsIntent(ctx: Context) = Intent(
        AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION,
        Uri.parse("package:${ctx.packageName}"),
    )

    fun accessibilitySettingsIntent() = Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS)

    /** App info screen — also where "Allow restricted settings" lives for sideloaded APKs. */
    fun appInfoIntent(ctx: Context) = Intent(
        AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.parse("package:${ctx.packageName}"),
    )

    fun appPermissionsIntent(ctx: Context) = appInfoIntent(ctx)

    /**
     * Best-effort deep links to common OEM auto-start / background-permission managers
     * (MIUI, ColorOS/Oppo, Vivo, OnePlus, Samsung). Try each until one resolves; the caller
     * should fall back to [appInfoIntent] if none can be launched.
     */
    fun oemAutoStartIntents(): List<Intent> {
        fun c(pkg: String, cls: String) = Intent().setClassName(pkg, cls)
        return listOf(
            c("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            c("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            c("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
            c("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
            c("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            c("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
            c("com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"),
            c("com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity"),
        )
    }
}
