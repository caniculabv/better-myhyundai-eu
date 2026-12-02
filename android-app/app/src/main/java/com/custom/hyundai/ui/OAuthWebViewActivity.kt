package com.custom.hyundai.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import com.custom.hyundai.data.auth.EuOAuthManager
import com.custom.hyundai.databinding.ActivityOauthWebviewBinding

/**
 * Interactive WebView OAuth fallback (Flow 2B) for when Hyundai's IDPConnect WAF
 * returns HTTP 403 or presents a reCAPTCHA / consent challenge during headless RSA login.
 */
class OAuthWebViewActivity : AppCompatActivity() {

    private lateinit var binding: ActivityOauthWebviewBinding
    private var completed = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityOauthWebviewBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.toolbar.setNavigationIcon(android.R.drawable.ic_menu_close_clear_cancel)
        binding.toolbar.setNavigationOnClickListener {
            setResult(RESULT_CANCELED)
            finish()
        }

        val authorizeUrl = intent.getStringExtra(EXTRA_AUTHORIZE_URL)
            ?: return finishWithCancel()

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(binding.webView, true)
            if (intent.getBooleanExtra(EXTRA_CLEAR_COOKIES, true)) {
                removeAllCookies(null)
                flush()
            }
        }

        binding.webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            userAgentString = EuOAuthManager.MOZILLA_MOBILE_UA
        }

        binding.webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                val url = request?.url ?: return false
                return handleCallbackUri(url)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                binding.progressBar.visibility = View.VISIBLE
                if (url != null) {
                    handleCallbackUri(Uri.parse(url))
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                binding.progressBar.visibility = View.GONE
            }
        }

        binding.webView.loadUrl(authorizeUrl)
    }

    private fun handleCallbackUri(uri: Uri): Boolean {
        if (completed) return true

        val uriStr = uri.toString()
        val isOneAppCallback = uriStr.startsWith(EuOAuthManager.ONEAPP_REDIRECT_URI)
        val isLegacyCallback = uriStr.startsWith(EuOAuthManager.LEGACY_REDIRECT_URI)

        if (!isOneAppCallback && !isLegacyCallback) {
            return false
        }

        val code = uri.getQueryParameter("code")
        if (!code.isNullOrBlank()) {
            completed = true
            val result = Intent().apply {
                putExtra(EXTRA_AUTH_CODE, code)
                putExtra(EXTRA_IS_LEGACY_OAUTH, isLegacyCallback)
            }
            setResult(RESULT_OK, result)
            finish()
            return true
        }

        val error = uri.getQueryParameter("error")
        if (!error.isNullOrBlank()) {
            completed = true
            val result = Intent().apply {
                putExtra(EXTRA_ERROR, uri.getQueryParameter("error_description") ?: error)
            }
            setResult(RESULT_CANCELED, result)
            finish()
            return true
        }
        return false
    }

    private fun finishWithCancel() {
        setResult(RESULT_CANCELED)
        finish()
    }

    override fun onDestroy() {
        binding.webView.stopLoading()
        binding.webView.destroy()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_AUTHORIZE_URL = "extra_authorize_url"
        const val EXTRA_CLEAR_COOKIES = "extra_clear_cookies"
        const val EXTRA_AUTH_CODE = "extra_auth_code"
        const val EXTRA_IS_LEGACY_OAUTH = "extra_is_legacy_oauth"
        const val EXTRA_ERROR = "extra_error"

        fun createIntent(
            context: Context,
            authorizeUrl: String,
            clearCookies: Boolean = true,
        ): Intent = Intent(context, OAuthWebViewActivity::class.java).apply {
            putExtra(EXTRA_AUTHORIZE_URL, authorizeUrl)
            putExtra(EXTRA_CLEAR_COOKIES, clearCookies)
        }
    }
}
