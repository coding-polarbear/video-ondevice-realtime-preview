package com.example.videorealtimepreviewtest

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.example.videorealtimepreviewtest.ui.theme.VideoRealtimePreviewTestTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            VideoRealtimePreviewTestTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    Box(
                        modifier = Modifier
                            .padding(innerPadding)
                            .fillMaxSize()
                    ) {
                        MainContent()
                    }
                }
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
fun MainContent() {
    val context = LocalContext.current
    val isPreview = LocalInspectionMode.current

    var selectedUri by remember { mutableStateOf<Uri?>(null) }

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        selectedUri = uri
        uri?.let {
            context.contentResolver.takePersistableUriPermission(
                it, Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
    }

    val exoPlayer = remember {
        if (isPreview) null else ExoPlayer.Builder(context).build()
    }

    DisposableEffect(exoPlayer) {
        onDispose { exoPlayer?.release() }
    }

    Column(Modifier.fillMaxSize()) {
        Button(
            onClick = { picker.launch(arrayOf("video/*")) },
            modifier = Modifier
                .padding(horizontal = 16.dp)
                .fillMaxWidth()
        ) { Text("비디오 선택") }

        if (isPreview) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.DarkGray),
                contentAlignment = Alignment.Center
            ) {
                Text("Video Player Preview", color = Color.White)
            }
        } else {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        player = exoPlayer
                        useController = true
                    }
                }
            )
        }
    }

    LaunchedEffect(selectedUri, exoPlayer) {
        val player = exoPlayer ?: return@LaunchedEffect
        val uri = selectedUri ?: return@LaunchedEffect

        val mediaItem = MediaItem.fromUri(uri)
        player.setMediaItem(mediaItem)

        val effect = PersonMaskLandscapeEffect(context)

        player.setVideoEffects(listOf(effect))
        player.prepare()
        player.playWhenReady = true
    }
}

@Preview(showBackground = true)
@Composable
fun GreetingPreview() {
    VideoRealtimePreviewTestTheme {
        MainContent()
    }
}