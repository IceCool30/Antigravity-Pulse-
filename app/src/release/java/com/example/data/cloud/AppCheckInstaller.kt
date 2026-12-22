package com.example.data.cloud

import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.R
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.appcheck.recaptcha.RecaptchaAppCheckProviderFactory

/**
 * Release-only Firebase App Check installer.
 * Uses [RecaptchaAppCheckProviderFactory] directly via compile-time resource reference
 * with zero reflection and zero debug-provider code in release artifacts.
 */
internal object AppCheckInstaller {
    private const val TAG = "AppCheckInit"

    fun install(context: Context, launchIntent: Intent?) {
        val siteKey = context.applicationContext.getString(R.string.recaptcha_site_key).trim()
        if (siteKey.isNotBlank()) {
            FirebaseAppCheck.getInstance().installAppCheckProviderFactory(
                RecaptchaAppCheckProviderFactory.getInstance(siteKey)
            )
        } else {
            Log.e(TAG, "recaptcha_site_key is blank; App Check provider not installed.")
        }
    }
}
