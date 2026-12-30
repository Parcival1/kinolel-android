package org.jellyfin.mobile.webapp

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.net.http.SslError
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.webkit.WebResourceErrorCompat
import androidx.webkit.WebViewAssetLoader.AssetsPathHandler
import androidx.webkit.WebViewClientCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jellyfin.mobile.MainViewModel
import org.jellyfin.mobile.data.entity.ServerEntity
import org.jellyfin.mobile.kinolel.Oberflaeche
import org.jellyfin.mobile.utils.Constants
import org.jellyfin.mobile.utils.initLocale
import org.jellyfin.mobile.utils.inject
import org.jellyfin.sdk.model.serializer.toUUIDOrNull
import timber.log.Timber
import java.io.Reader
import java.net.HttpURLConnection
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

abstract class JellyfinWebViewClient(
    private val coroutineScope: CoroutineScope,
    private val server: ServerEntity,
    private val assetsPathHandler: AssetsPathHandler,
    private val mainViewModel: MainViewModel,
    private val oberflaeche: Oberflaeche,
) : WebViewClientCompat() {
    /** KinoLel: Startseite kam aus der App, der Server hat sich noch nicht gemeldet */
    @Volatile private var wartetAufServer = false

    abstract fun onConnectedToWebapp()

    abstract fun onErrorReceived()

    /** KinoLel: Startseite kommt gerade aus der App – parallel prüfen, ob der Server erreichbar ist */
    abstract fun onStartseiteAusApp()

    /**
     * KinoLel: Links zu anderen Seiten nicht im Jellyfin-WebView öffnen, sondern über Android. So öffnet ein Link auf
     * KinoLel Wünsche (wuensche.kinolel.de / kivansagok.kinolel.de) direkt die App „KinoLel Wünsche“ (App-Link),
     * alles andere den Browser.
     */
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val url = request.url
        if (!request.isForMainFrame || (url.scheme != "http" && url.scheme != "https")) return false
        val eigenerServer = Uri.parse(server.hostname).host
        if (eigenerServer == null || url.host.equals(eigenerServer, ignoreCase = true)) return false
        return try {
            view.context.startActivity(Intent(Intent.ACTION_VIEW, url).addCategory(Intent.CATEGORY_BROWSABLE))
            true
        } catch (e: ActivityNotFoundException) {
            Timber.w(e, "Kein Programm für %s", url)
            false
        }
    }

    override fun shouldInterceptRequest(webView: WebView, request: WebResourceRequest): WebResourceResponse? {
        val url = request.url
        val path = url.path?.lowercase(Locale.ROOT) ?: return null
        return when {
            path.matches(Constants.MAIN_BUNDLE_PATH_REGEX) && "deferred" !in url.query.orEmpty() -> {
                onConnectedToWebapp()
                assetsPathHandler.inject("native/injectionScript.js")
            }
            // Load injected scripts from application assets
            path.contains("/native/") -> assetsPathHandler.inject("native/${url.lastPathSegment}")
            // Load the chrome.cast.js library instead
            path.endsWith(Constants.CAST_SDK_PATH) -> assetsPathHandler.inject("native/chrome.cast.js")
            path.endsWith(Constants.SESSION_CAPABILITIES_PATH) -> {
                wartetAufServer = false
                coroutineScope.launch {
                    val credentials = suspendCoroutine { continuation ->
                        webView.evaluateJavascript(
                            "JSON.parse(window.localStorage.getItem('jellyfin_credentials'))",
                        ) { result ->
                            try {
                                continuation.resume(Json.parseToJsonElement(result).jsonObject)
                            } catch (e: Exception) {
                                val message = "Failed to extract credentials"
                                Timber.e(e, message)
                                continuation.resumeWithException(Exception(message, e))
                            }
                        }
                    }

                    val storedServer = credentials["Servers"]?.jsonArray?.get(0)?.jsonObject
                    val user = storedServer?.get("UserId")?.jsonPrimitive?.contentOrNull?.toUUIDOrNull()
                    val token = storedServer?.get("AccessToken")?.jsonPrimitive?.contentOrNull

                    if (user == null || token == null) {
                        Timber.e("Unable to find user in webview credentials")
                        onErrorReceived()
                        return@launch
                    }

                    mainViewModel.setupUser(server.id, user, token)
                    webView.initLocale(user)
                }
                null
            }
            else -> null
        } ?: ausDerApp(request)
    }

    /** KinoLel (Lel 30.12.2026): Dateien der Oberfläche aus der App statt vom Server (kinolel/Oberflaeche.kt) */
    private fun ausDerApp(request: WebResourceRequest): WebResourceResponse? {
        val antwort = oberflaeche.antwort(request) ?: return null
        if (request.isForMainFrame) {
            wartetAufServer = true
            onStartseiteAusApp()
        }
        return antwort
    }

    override fun onReceivedHttpError(
        view: WebView,
        request: WebResourceRequest,
        errorResponse: WebResourceResponse,
    ) {
        val errorMessage = errorResponse.data?.run { bufferedReader().use(Reader::readText) }
        Timber.e("Received WebView HTTP %d error: %s", errorResponse.statusCode, errorMessage)

        if (request.isForMainFrame) {
            onErrorReceived()
        } else if (errorResponse.statusCode == HttpURLConnection.HTTP_NOT_FOUND) {
            // KinoLel: Datei eines alten Standes -> der Server wurde aktualisiert, auf den neuen Stand wechseln
            coroutineScope.launch {
                if (oberflaeche.nachFehlenderDatei(request.url.toString())) view.reload()
            }
        }
    }

    override fun onReceivedError(
        view: WebView,
        request: WebResourceRequest,
        error: WebResourceErrorCompat,
    ) {
        val description = when {
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_RESOURCE_ERROR_GET_DESCRIPTION) -> error.description
            else -> null
        }
        val errorCode = when {
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_RESOURCE_ERROR_GET_CODE) -> error.errorCode
            else -> ERROR_UNKNOWN
        }
        Timber.e("Received WebView error %d at %s: %s", errorCode, request.url.toString(), description)

        // KinoLel: Oberfläche aus der App, aber Jellyfins erste Anfrage kommt nicht durch -> sonst bliebe „Server nicht
        // verfügbar“ stehen; so erscheint der Hinweis mit automatischem Neuversuch (FesterServer)
        val serverFehlt = wartetAufServer && errorCode in KEINE_VERBINDUNG &&
            request.url.path?.endsWith("/System/Info/Public", ignoreCase = true) == true
        if (serverFehlt) wartetAufServer = false

        // Abort on some specific error codes or when the request url matches the server url
        if (request.isForMainFrame || serverFehlt) onErrorReceived()
    }

    override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
        Timber.e("Received SSL error: %s", error.toString())
        handler.cancel()
    }

    private companion object {
        val KEINE_VERBINDUNG = setOf(ERROR_HOST_LOOKUP, ERROR_CONNECT, ERROR_IO, ERROR_TIMEOUT)
    }
}
