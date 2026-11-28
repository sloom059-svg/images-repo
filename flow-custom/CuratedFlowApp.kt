package io.github.aedev.flow.ui.tv.curated

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.speech.RecognizerIntent
import android.view.KeyEvent
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.aedev.flow.data.model.Video
import io.github.aedev.flow.player.GlobalPlayerState
import io.github.aedev.flow.ui.components.shared.LocalFlowSheetPresenter
import io.github.aedev.flow.ui.screens.player.VideoPlayerViewModel
import io.github.aedev.flow.ui.tv.components.TvSheetPresenter
import io.github.aedev.flow.ui.tv.player.TvPlayerScreen
import io.github.aedev.flow.ui.tv.theme.FlowTvTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.json.JSONObject
import javax.inject.Inject

@HiltViewModel
internal class CuratedFlowViewModel
    @Inject
    constructor(
        val catalog: CuratedCatalog,
    ) : ViewModel()

@Serializable
private data class CatalogMessage(
    val type: String,
    val videos: List<CuratedCard> = emptyList(),
    val channels: List<CuratedChannel> = emptyList(),
    val errors: List<String> = emptyList(),
    val query: String = "",
    val suggestions: List<String> = emptyList(),
    val error: String? = null,
)

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun CuratedFlowApp(
    deeplinkVideoId: String?,
    isShort: Boolean,
    onDeeplinkConsumed: () -> Unit,
) {
    val activity = LocalContext.current as ComponentActivity
    val catalogViewModel: CuratedFlowViewModel = hiltViewModel(activity)
    val playerViewModel: VideoPlayerViewModel = hiltViewModel(activity)
    val activeVideo by GlobalPlayerState.currentVideo.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val web = remember(activity) { CuratedWebView(activity) }
    val voice =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                val text = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
                if (!text.isNullOrBlank()) web.evaluateJavascript("window.appVoiceSearch(${JSONObject.quote(text)});", null)
            }
        }
    val requestVoice by rememberUpdatedState(newValue = {
        try {
            voice.launch(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-SA")
                    .putExtra(RecognizerIntent.EXTRA_PROMPT, "ابحث في YouTube Me"),
            )
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(activity, "التعرف الصوتي غير متاح على هذا الجهاز. استخدم كتابة البحث.", Toast.LENGTH_LONG).show()
        }
    })

    DisposableEffect(web, catalogViewModel) {
        val insets = WindowCompat.getInsetsController(activity.window, web)
        insets.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        insets.hide(WindowInsetsCompat.Type.systemBars())
        web.open(CatalogBridge(web, catalogViewModel.catalog, scope, { requestVoice() }) { video -> playerViewModel.playVideo(video) })
        web.onVoice = { requestVoice() }
        onDispose {
            web.removeJavascriptInterface("NativeBridge")
            insets.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    LaunchedEffect(deeplinkVideoId) {
        val id = deeplinkVideoId ?: return@LaunchedEffect
        if (videoIdPattern.matches(id)) playerViewModel.playVideo(emptyVideo(id, isShort))
        onDeeplinkConsumed()
    }

    FlowTvTheme {
        Box(Modifier.fillMaxSize()) {
            AndroidView(
                factory = { web },
                modifier = Modifier.fillMaxSize(),
                onReset = null,
                onRelease = { it.destroy() },
                update = { view ->
                    val nextVisibility = if (activeVideo == null) View.VISIBLE else View.INVISIBLE
                    if (view.visibility != nextVisibility) view.visibility = nextVisibility
                },
            )
            val video = activeVideo
            if (video == null) {
                LaunchedEffect(Unit) { web.requestFocus() }
            } else {
                CompositionLocalProvider(LocalFlowSheetPresenter provides TvSheetPresenter) {
                    TvPlayerScreen(
                        video = video,
                        viewModel = playerViewModel,
                        onClose = playerViewModel::clearVideo,
                        onOpenChannel = { id ->
                            playerViewModel.clearVideo()
                            web.evaluateJavascript("window.appOpenChannel(${JSONObject.quote(id)});", null)
                        },
                        curated = true,
                    )
                }
            }
        }
    }
}

private fun emptyVideo(
    id: String,
    short: Boolean = false,
) = Video(
    id = id,
    title = "",
    channelName = "",
    channelId = "",
    thumbnailUrl = "",
    duration = 0,
    viewCount = 0,
    uploadDate = "",
    isShort = short,
)

private class CuratedWebView(
    context: Activity,
) : WebView(context) {
    var onVoice: () -> Unit = {}

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        setBackgroundColor(android.graphics.Color.rgb(10, 10, 11))
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun open(bridge: CatalogBridge) {
        settings.javaScriptEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        webViewClient =
            object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest,
                ): Boolean = true
            }
        addJavascriptInterface(bridge, "NativeBridge")
        val document =
            context.assets
                .open("curated_flow_home.html")
                .bufferedReader()
                .use { it.readText() }
        loadDataWithBaseURL("https://appassets.androidplatform.net/", document, "text/html", "UTF-8", null)
    }

    override fun onKeyDown(
        keyCode: Int,
        event: KeyEvent,
    ): Boolean {
        if (keyCode == KeyEvent.KEYCODE_SEARCH) {
            if (event.repeatCount == 0) onVoice()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}

private class CatalogBridge(
    private val web: WebView,
    private val catalog: CuratedCatalog,
    private val scope: CoroutineScope,
    private val requestVoice: () -> Unit,
    private val playVideo: (Video) -> Unit,
) {
    private val knownVideos = mutableMapOf<String, Video>()
    private var homeJob: Job? = null
    private var searchJob: Job? = null
    private var suggestJob: Job? = null

    @JavascriptInterface
    fun home() {
        scope.launch {
            searchJob?.cancel()
            if (homeJob?.isActive == true) return@launch
            homeJob =
                launch {
                    try {
                        val home = catalog.home()
                        send(CatalogMessage("home", cards(home.videos), home.channels, home.errors))
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        send(CatalogMessage("home", errors = listOf("تعذر قراءة قائمة القنوات")))
                    }
                }
        }
    }

    @JavascriptInterface
    fun search(query: String) {
        val text = query.trim().take(256)
        if (text.isEmpty()) return
        scope.launch {
            searchJob?.cancel()
            suggestJob?.cancel()
            searchJob =
                launch {
                    try {
                        send(CatalogMessage("search", cards(catalog.search(text)), query = text))
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        send(CatalogMessage("search", query = text, error = "تعذر البحث في يوتيوب. حاول مرة ثانية."))
                    }
                }
        }
    }

    @JavascriptInterface
    fun suggest(query: String) {
        val text = query.trim().take(256)
        if (text.isEmpty()) return
        scope.launch {
            suggestJob?.cancel()
            suggestJob = launch { send(CatalogMessage("suggest", query = text, suggestions = catalog.suggestions(text))) }
        }
    }

    @JavascriptInterface
    fun history() {
        scope.launch {
            try {
                send(CatalogMessage("history", cards(catalog.history())))
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                send(CatalogMessage("history", error = "تعذر تحميل سجل المشاهدة"))
            }
        }
    }

    @JavascriptInterface
    fun voice() {
        scope.launch { requestVoice() }
    }

    @JavascriptInterface
    fun play(
        id: String,
        title: String,
        channel: String,
        thumbnail: String,
    ) {
        if (!videoIdPattern.matches(id)) return
        scope.launch {
            if (web.visibility != View.VISIBLE) return@launch
            val video = knownVideos[id] ?: emptyVideo(id).copy(title = title, channelName = channel, thumbnailUrl = thumbnail)
            playVideo(video)
        }
    }

    private fun cards(videos: List<Video>): List<CuratedCard> {
        videos.forEach { knownVideos[it.id] = it }
        return videos.map(Video::toCuratedCard)
    }

    private fun send(message: CatalogMessage) {
        web.evaluateJavascript("window.appReceive(${JSONObject.quote(Json.encodeToString(message))});", null)
    }
}
