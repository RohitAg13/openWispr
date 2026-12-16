package com.voicerewriter

import android.app.Activity
import android.content.Context
import android.widget.Toast
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability

/**
 * "There is a newer version" — in the app, for people whose Play auto-update is off.
 *
 * Play already updates most installs silently, so this is not for most installs. It is for the
 * people who turned auto-update off, or who are on metered data for weeks, and who therefore sit
 * on an old build without knowing that the bug they are about to report was fixed two releases
 * ago. That is a support cost as much as a growth one.
 *
 * Off Play this does nothing at all (see [InstallSource]): there is no update channel to query,
 * and a dead row saying "check for updates" that can never find one is worse than no row.
 * Sideloaded copies are deliberately not served — they would need the GitHub releases API, and
 * sideloading an update silently revokes the accessibility grant (#75), so nudging that audience
 * into updating would quietly break the thing they installed the app for.
 *
 * FLEXIBLE rather than IMMEDIATE: an immediate update is a blocking full-screen takeover, which
 * is for shipping a fix so urgent that the old build must not keep running. A version being old
 * is not that.
 */
object AppUpdate {

    /** The newest versionCode Play has for us, or null when there is nothing newer. */
    fun check(context: Context, onResult: (Int?) -> Unit) {
        if (!InstallSource.isFromPlay(context)) {
            onResult(null)
            return
        }
        runCatching {
            val manager = AppUpdateManagerFactory.create(context)
            manager.appUpdateInfo
                .addOnSuccessListener { info ->
                    val available =
                        info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE &&
                            info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE)
                    onResult(if (available) info.availableVersionCode() else null)
                }
                // A failed check is indistinguishable from "nothing newer" as far as the UI is
                // concerned, and it is not worth a visible error: the user did not ask.
                .addOnFailureListener { onResult(null) }
        }.onFailure { onResult(null) }
    }

    /**
     * Start the download, and install it once it lands.
     *
     * A flexible update downloads in the background and then needs [AppUpdateManager.completeUpdate]
     * to actually apply it — without that listener the download finishes and nothing ever happens,
     * which is the classic way this API is got wrong.
     */
    fun start(activity: Activity) {
        runCatching {
            val manager = AppUpdateManagerFactory.create(activity)
            lateinit var listener: InstallStateUpdatedListener
            listener = InstallStateUpdatedListener { state ->
                when (state.installStatus()) {
                    InstallStatus.DOWNLOADED -> {
                        manager.unregisterListener(listener)
                        Toast.makeText(activity, "Update ready — installing", Toast.LENGTH_SHORT).show()
                        manager.completeUpdate()
                    }
                    InstallStatus.FAILED, InstallStatus.CANCELED ->
                        manager.unregisterListener(listener)
                    else -> Unit
                }
            }
            manager.registerListener(listener)
            manager.appUpdateInfo.addOnSuccessListener { info ->
                if (info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE) {
                    runCatching {
                        manager.startUpdateFlowForResult(info, AppUpdateType.FLEXIBLE, activity, REQUEST_CODE)
                    }.onFailure { manager.unregisterListener(listener) }
                } else {
                    manager.unregisterListener(listener)
                }
            }
        }
    }

    /** Arbitrary; we never read the result, since the listener is what drives the install. */
    private const val REQUEST_CODE = 4711
}
