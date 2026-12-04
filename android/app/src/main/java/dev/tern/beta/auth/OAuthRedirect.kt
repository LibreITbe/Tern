package dev.tern.beta.auth

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import kotlinx.coroutines.CompletableDeferred

/** The browser's sign-in redirect (`be.libreit.tern:/oauth/callback?...`): handed to the waiting sign-in. */
object OAuthRedirect {
    const val URI = "be.libreit.tern:/oauth/callback"
    @Volatile var waiting: CompletableDeferred<Map<String, String>>? = null
}

class OAuthRedirectActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent?.data
        if (uri != null) {
            val params = uri.queryParameterNames.associateWith { uri.getQueryParameter(it) ?: "" }
            OAuthRedirect.waiting?.complete(params)
        }
        // Back to Tern, over the browser tab.
        startActivity(Intent(this, dev.tern.beta.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }
}
