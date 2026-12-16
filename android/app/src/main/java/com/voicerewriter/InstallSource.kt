package com.voicerewriter

import android.content.Context
import android.os.Build

/**
 * Where this copy of OpenWispr came from.
 *
 * Both of the Play-shaped surfaces in the app — the rating ask and the update notice — are
 * meaningless anywhere else: Play's review sheet cannot submit a review for an app Play did not
 * install, and its update check has nothing to compare against. Rather than let them fail quietly
 * and confusingly off Play, both ask here first.
 *
 * This reports the *installer*, not the origin. An APK from our GitHub releases and an APK from
 * anywhere else both come back as the package installer (or null, for `adb install`), so this
 * cannot tell our sideloaders from anyone else's — only Play from not-Play, which is the whole
 * question being asked.
 */
object InstallSource {

    /** Play Store's package name. Stable since forever; other stores report their own. */
    private const val PLAY = "com.android.vending"

    /**
     * The package that installed us, or null if that is unknown or unavailable.
     *
     * `getInstallerPackageName` was deprecated in API 30 in favour of `getInstallSourceInfo`,
     * which is why this forks — minSdk is 24, so the old call is still the only one on a third
     * of the supported range. Neither needs a permission for our own package.
     */
    fun installer(context: Context): String? = runCatching {
        val pm = context.packageManager
        val pkg = context.packageName
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            pm.getInstallSourceInfo(pkg).installingPackageName
        } else {
            @Suppress("DEPRECATION")
            pm.getInstallerPackageName(pkg)
        }
    }.getOrNull()

    /**
     * True only when Play installed this copy.
     *
     * Deliberately a whitelist of one rather than a blacklist of known sideload installers: an
     * unrecognised installer (another store, an enterprise MDM, an OEM preload) is a case where
     * Play's flows will not work, so treating "not exactly Play" as "not Play" fails safe.
     */
    fun isFromPlay(context: Context): Boolean = installer(context) == PLAY
}
