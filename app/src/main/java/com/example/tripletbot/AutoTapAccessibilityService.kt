package com.example.tripletbot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Performs taps with dispatchGesture and watches window changes.
 * Layer 1 of the anti-ad guard lives in onAccessibilityEvent: if the foreground
 * package/activity changes while armed, taps are disabled instantly and the
 * bot service is told to pause.
 */
class AutoTapAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AutoTapAccessibilityService? = null

        /** Called (on the accessibility thread) when the guard trips. */
        @Volatile
        var onAdDetected: ((String) -> Unit)? = null

        private val AD_CLASS_KEYWORDS = listOf(
            "adactivity", "gms.ads", "interstitial", "rewarded", "unityads", "applovin",
            "vungle", "ironsource", "chartboost", "inmobi", "mbridge", "mintegral",
            "adcolony", "fyber", "pangle", "bytedance", "customtabs", "browser"
        )
    }

    /** Master switch checked before every single tap. */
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
        if (reason != null) trip(reason)
    }

    private fun trip(reason: String) {
        tapsEnabled = false
        armed = false
        onAdDetected?.invoke(reason)
    }

    /**
     * Dispatches a single short tap. Returns true only if the gesture completed.
     * Returns false immediately when taps are disabled.
     */
    suspend fun tap(x: Float, y: Float, durationMs: Long = 25L): Boolean {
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
        disarm()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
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
