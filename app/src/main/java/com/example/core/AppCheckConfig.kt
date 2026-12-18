package com.example.core

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.example.BuildConfig
import com.google.firebase.FirebaseApp
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.appcheck.debug.DebugAppCheckProviderFactory
import com.google.firebase.appcheck.recaptcha.RecaptchaAppCheckProviderFactory

private const val TAG = "AppCheckInit"

private const val DEBUG_TOKEN_EXTRA = "FIREBASE_APPCHECK_DEBUG_TOKEN"
private const val DEBUG_STORE_PREFIX = "com.google.firebase.appcheck.debug.store."
private const val DEBUG_SECRET_KEY = "com.google.firebase.appcheck.debug.DEBUG_SECRET"
private const val SADO_APPCHECK_META_PREFS = "sado_appcheck_meta"
private const val KEY_INTENT_BOUND_SECRET = "intent_bound_debug_secret"
private const val RECAPTCHA_SITE_KEY_RES = "recaptcha_site_key"

private fun isEmulatorDevice(): Boolean {
    return (Build.BRAND.startsWith("generic") && Build.DEVICE.startsWith("generic")) ||
        Build.FINGERPRINT.startsWith("generic") ||
        Build.FINGERPRINT.startsWith("unknown") ||
        Build.HARDWARE.contains("goldfish") ||
        Build.HARDWARE.contains("ranchu") ||
        Build.MODEL.contains("google_sdk") ||
        Build.MODEL.contains("Emulator") ||
        Build.MODEL.contains("Android SDK built for x86") ||
        Build.MANUFACTURER.contains("Genymotion") ||
        Build.PRODUCT.contains("sdk_gphone") ||
        Build.PRODUCT.contains("emulator") ||
        Build.PRODUCT.contains("simulator")
}

fun configureAppCheck(context: Context, intent: Intent?) {
    val appContext = context.applicationContext ?: context
    try {
        if (FirebaseApp.getApps(appContext).isEmpty()) {
            FirebaseApp.initializeApp(appContext)
        }

        val persistenceKey = FirebaseApp.getInstance().persistenceKey
        val debugStorePrefs = appContext.getSharedPreferences(
            "$DEBUG_STORE_PREFIX$persistenceKey",
            Context.MODE_PRIVATE
        )
        val metaPrefs = appContext.getSharedPreferences(
            SADO_APPCHECK_META_PREFS,
            Context.MODE_PRIVATE
        )

        val debugToken = intent?.getStringExtra(DEBUG_TOKEN_EXTRA)
        if (!debugToken.isNullOrEmpty()) {
            // Synchronous commit() ensures the debug secret is persisted before DebugAppCheckProviderFactory initializes.
            debugStorePrefs.edit()
                .putString(DEBUG_SECRET_KEY, debugToken)
                .commit()
            metaPrefs.edit()
                .putBoolean(KEY_INTENT_BOUND_SECRET, true)
                .commit()
            Log.d(TAG, "App Check debug secret configured from launch intent.")
        }

        val hasIntentBoundSecret = metaPrefs.getBoolean(KEY_INTENT_BOUND_SECRET, false) &&
            !debugStorePrefs.getString(DEBUG_SECRET_KEY, null).isNullOrBlank()

        if (BuildConfig.DEBUG && (!debugToken.isNullOrEmpty() || hasIntentBoundSecret || isEmulatorDevice())) {
            FirebaseAppCheck.getInstance().installAppCheckProviderFactory(
                DebugAppCheckProviderFactory.getInstance()
            )
            Log.d(TAG, "DebugAppCheckProviderFactory installed.")
            return
        }

        // Physical device without an intent-provided debug secret: clear any stale random UUID
        // left behind by an earlier DebugAppCheckProviderFactory install so it cannot poison attestation.
        if (debugStorePrefs.contains(DEBUG_SECRET_KEY)) {
            debugStorePrefs.edit().remove(DEBUG_SECRET_KEY).commit()
            Log.d(TAG, "Cleared stale unregistered debug App Check secret on physical device.")
        }

        val resId = appContext.resources.getIdentifier(
            RECAPTCHA_SITE_KEY_RES,
            "string",
            appContext.packageName
        )
        val siteKey = if (resId != 0) appContext.getString(resId) else ""
        if (siteKey.isNotBlank()) {
            FirebaseAppCheck.getInstance().installAppCheckProviderFactory(
                RecaptchaAppCheckProviderFactory.getInstance(siteKey)
            )
            Log.d(TAG, "RecaptchaAppCheckProviderFactory installed.")
        } else if (BuildConfig.DEBUG) {
            Log.w(TAG, "recaptcha_site_key missing; falling back to DebugAppCheckProviderFactory.")
            FirebaseAppCheck.getInstance().installAppCheckProviderFactory(
                DebugAppCheckProviderFactory.getInstance()
            )
        } else {
            Log.e(TAG, "recaptcha_site_key string resource not found or blank in package.")
        }
    } catch (t: Throwable) {
        Log.e(TAG, "Failed to initialize Firebase App Check", t)
    }
}
