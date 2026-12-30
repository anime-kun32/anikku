package eu.kanade.tachiyomi.ui.player

import android.content.Context
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.components.AdaptiveSheet
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.ui.main.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.sin

/** Picks a quality, shows loading, and comes back after the external player closes. */
object ExternalPlayerSheet {

    sealed interface State {
        data class Loading(val text: String) : State
        data class Choose(val videos: List<Video>) : State
        data class Failed(val message: String) : State
    }

    val state = MutableStateFlow<State?>(null)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var videos = emptyList<Video>()
    private var context: Context? = null
    private var ids: Pair<Long, Long>? = null

    fun open(appContext: Context, animeId: Long, episodeId: Long) {
        context = appContext
        ids = animeId to episodeId
        reload()
    }

    fun reload() {
        val (animeId, episodeId) = ids ?: return
        run("Finding qualities") {
            videos = ExternalIntents.externalIntents.listVideos(animeId, episodeId)
            when (videos.size) {
                0 -> state.value = State.Failed("No videos found")
                1 -> start(videos.first())
                else -> state.value = State.Choose(videos)
            }
        }
    }

    fun play(video: Video) = run("Getting ready") { start(video) }

    fun step(text: String) {
        if (state.value is State.Loading) state.value = State.Loading(text)
    }

    fun returned() {
        if (videos.size > 1) state.value = State.Choose(videos)
    }

    fun dismiss() {
        job?.cancel()
        state.value = null
    }

    private fun run(text: String, block: suspend () -> Unit) {
        job?.cancel()
        state.value = State.Loading(text)
        job = scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state.value = State.Failed(e.message ?: "Something went wrong")
            }
        }
    }

    private suspend fun start(video: Video) {
        val app = context ?: return
        val (animeId, episodeId) = ids ?: return
        val intent = ExternalIntents.newIntent(app, animeId, episodeId, video)
        if (intent == null) {
            state.value = State.Failed("Couldn't open that one")
            return
        }
        withContext(Dispatchers.Main) {
            state.value = null
            MainActivity.launchExternalPlayer(intent)
        }
    }
}

@Composable
fun ExternalPlayerSheetHost() {
    val state by ExternalPlayerSheet.state.collectAsState()
    val current = state ?: return
    AdaptiveSheet(onDismissRequest = ExternalPlayerSheet::dismiss) {
        AnimatedContent(targetState = current, contentKey = { it::class }, label = "sheet") { target ->
            Column(
                modifier = Modifier.fillMaxWidth().padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                when (target) {
                    is ExternalPlayerSheet.State.Loading -> {
                        Title("Cooking your stream")
                        WavyProgress()
                        Text(target.text, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    is ExternalPlayerSheet.State.Choose -> {
                        Title("Pick your quality")
                        QualityList(target.videos)
                    }
                    is ExternalPlayerSheet.State.Failed -> {
                        Title("That didn't work")
                        Text(target.message, color = MaterialTheme.colorScheme.error)
                        FilledTonalButton(onClick = ExternalPlayerSheet::reload) { Text("Retry") }
                    }
                }
            }
        }
    }
}

@Composable
private fun Title(text: String) {
    Text(text, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Black)
}

@Composable
private fun QualityList(videos: List<Video>) {
    val colors = MaterialTheme.colorScheme
    LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        itemsIndexed(videos) { index, video ->
            val top = if (index == 0) 28.dp else 8.dp
            val bottom = if (index == videos.lastIndex) 28.dp else 8.dp
            Surface(
                onClick = { ExternalPlayerSheet.play(video) },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(top, top, bottom, bottom),
                color = if (video.preferred) colors.primaryContainer else colors.surfaceContainerHighest,
            ) {
                Column(modifier = Modifier.padding(horizontal = 24.dp, vertical = 18.dp)) {
                    video.resolution?.let {
                        Text("${it}p", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    }
                    Text(video.videoTitle, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun WavyProgress() {
    val phase by rememberInfiniteTransition(label = "wave").animateFloat(
        initialValue = 0f,
        targetValue = (2 * PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing)),
        label = "phase",
    )
    val color = MaterialTheme.colorScheme.primary
    Canvas(modifier = Modifier.fillMaxWidth().height(24.dp)) {
        val wave = 40.dp.toPx()
        val path = Path()
        var x = 0f
        while (x <= size.width) {
            val y = size.height / 2 + sin(x / wave * 2 * PI.toFloat() - phase) * 5.dp.toPx()
            if (x == 0f) path.moveTo(x, y) else path.lineTo(x, y)
            x += 4f
        }
        drawPath(path, color, style = Stroke(width = 6.dp.toPx(), cap = StrokeCap.Round))
    }
}
