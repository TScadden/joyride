package inc.`fun`.joyride.skydive

import android.content.Intent

/**
 * The `open_app` fast path (fix1): resolve an app label to its launch
 * intent through PackageManager and fire it from the app process.
 *
 * "Open ⟨app⟩" is the first step of nearly every task. Before this, the
 * only route was launcher archaeology — swipe up to the drawer, find the
 * icon, or tap the drawer search field and type (the step that stalled
 * Tyson's run). Resolution needs the MAIN/LAUNCHER `<queries>` block in
 * the manifest; without it, Android 11+ package-visibility filtering
 * hides launchable apps from the query.
 */
object LocalApps {
    /**
     * Pure label matching over (label, package) candidates: exact
     * case-insensitive match wins, then a label the request prefixes,
     * then a request that prefixes the label. Null when nothing fits.
     */
    fun matchLabel(label: String, candidates: List<Pair<String, String>>): String? {
        val want = label.trim().lowercase()
        if (want.isEmpty()) return null
        candidates.firstOrNull { it.first.trim().lowercase() == want }?.let { return it.second }
        candidates.firstOrNull {
            val have = it.first.trim().lowercase()
            have.isNotEmpty() && have.startsWith(want)
        }?.let { return it.second }
        candidates.firstOrNull {
            val have = it.first.trim().lowercase()
            have.isNotEmpty() && want.startsWith(have)
        }?.let { return it.second }
        return null
    }

    /**
     * fix4: the package [label] resolves to, or null. Split out of
     * [open] because open_app verification (LocalSession) needs the
     * target package too: since fix4, an open is only verified when
     * this package is the foreground window — the fix for the
     * Dec 18, 2026 false negative where a cold app's 2.9 s launch was
     * declared failed by a generic tree-change check at 135 ms.
     */
    fun resolvePackage(ax: SkydiveWindows, label: String): String? {
        val pm = ax.packageManager
        // Packages the stub already knows resolve without a label query.
        for (pkg in StubPlanner.targetPackages(label)) {
            if (pm.getLaunchIntentForPackage(pkg) != null) return pkg
        }
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { pm.queryIntentActivities(query, 0) }.getOrDefault(emptyList())
        val candidates = resolved.map {
            it.loadLabel(pm).toString() to it.activityInfo.packageName
        }
        return matchLabel(label, candidates)
    }

    /** Fire the launch intent for [label]. False when it cannot resolve. */
    fun open(ax: SkydiveWindows, label: String): Boolean {
        val pkg = resolvePackage(ax, label) ?: return false
        val intent = ax.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        return launch(ax, intent)
    }

    private fun launch(ax: SkydiveWindows, intent: Intent): Boolean = runCatching {
        ax.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)
}
