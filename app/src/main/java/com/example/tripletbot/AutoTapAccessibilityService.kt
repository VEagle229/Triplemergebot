package com.example.tripletbot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Performs taps with dispatchGesture, watches window changes, and provides the
 * BACK / relaunch actions used by the foreground watchdog.
 *
 * The window guard now only REPORTS (onAdDetected); it no longer disables taps.
 * The bot's own loop decides what to do (close the ad, press BACK, relaunch the game).
 */
class AutoTapAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AutoTapAccessibilityService? = null

        /** Called (on the accessibility thread) when the window / package changes while armed. */
        @Volatile
        var onAdDetected: ((String) -> Unit)? = null

        private val AD_CLASS_KEYWORDS = listOf(
            "adactivity", "gms.ads", "interstitial", "rewarded", "unityads", "applovin",
            "vungle", "ironsource", "chartboost", "inmobi", "mbridge", "mintegral",
            "adcolony", "fyber", "pangle", "bytedance", "customtabs", "browser"
        )
    }

    /** Master switch checked before every single tap. True while the bot is running. */
    @Volatile
    var tapsEnabled = false

    @Volatile
    var lastExternalPackage: String? = null
        private set

    @Volatile
    private var lastExternalActivity: String? = null

    @Volatile
    private var armed = false

    @Volatile
    private var gamePackage: String? = null

    @Volatile
    private var gameActivity: String? = null

    /** Activity class of the game recorded when the bot was armed (may be null). */
    val armedActivity: String?
        get() = gameActivity

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    /** Package that is really in the foreground right now (best effort). */
    fun foregroundPackage(): String? =
        rootInActiveWindow?.packageName?.toString()?.takeIf { it != packageName }
            ?: lastExternalPackage

    fun arm(gamePkg: String) {
        gamePackage = gamePkg
        gameActivity = if (lastExternalPackage == gamePkg) lastExternalActivity else null
        armed = true
        tapsEnabled = true
    }

    fun disarm() {
        armed = false
        tapsEnabled = false
    }

    private fun isIme(pkg: String) =
        pkg.contains("inputmethod", ignoreCase = true) || pkg.contains("keyboard", ignoreCase = true)

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName) return // our own overlay windows
        val cls = event.className?.toString().orEmpty()

        if (!isIme(pkg)) {
            lastExternalPackage = pkg
            if (cls.contains("Activity")) lastExternalActivity = cls
        }
        if (!armed) return
        val game = gamePackage ?: return

        val reason: String? = when {
            isIme(pkg) -> null
            pkg != game -> "Left game -> $pkg"
            AD_CLASS_KEYWORDS.any { cls.lowercase().contains(it) } -> "Ad window -> $cls"
            cls.contains("Activity") && gameActivity != null && cls != gameActivity ->
                "New activity -> $cls"
            else -> null
        }
        if (reason != null) onAdDetected?.invoke(reason)
    }

    /** GLOBAL_ACTION_BACK (closes Play Store / browser / some ads). */
    fun pressBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    /**
     * Brings the game back to the front. Tries the recorded activity first (needs no
     * package-visibility permission), then the package's launcher intent.
     */
    fun relaunchGame(pkg: String, activity: String?): Boolean {
        val intents = ArrayList<Intent>()
        if (!activity.isNullOrEmpty()) {
            intents.add(
                Intent(Intent.ACTION_MAIN)
                    .setClassName(pkg, activity)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            )
        }
        try {
            packageManager.getLaunchIntentForPackage(pkg)?.let {
                intents.add(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        } catch (e: Exception) {
            // package visibility may hide it; the explicit component above is the main path
        }
        for (i in intents) {
            try {
                startActivity(i)
                return true
            } catch (e: Exception) {
                // try the next one
            }
        }
        return false
    }

    /**
     * Dispatches a single short tap. Returns true only if the gesture completed.
     * Returns false immediately when taps are disabled.
     */
    suspend fun tap(x: Float, y: Float, durationMs: Long = 20L): Boolean {
        if (!tapsEnabled) return false
        return suspendCancellableCoroutine { cont ->
            val path = Path().apply { moveTo(x, y) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
                .build()
            val callback = object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            }
            val accepted = try {
                dispatchGesture(gesture, callback, null)
            } catch (e: Exception) {
                false
            }
            if (!accepted && cont.isActive) cont.resume(false)
        }
    }

    override fun onInterrupt() {
        // Intentionally empty: the bot is stopped only by the user's PAUSE button.
    }

    override fun onUnbind(intent: Intent?): Boolean {
        disarm()
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disarm()
        if (instance === this) instance = null
        super.onDestroy()
    }
}
