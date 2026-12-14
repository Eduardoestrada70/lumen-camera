package com.lumen.camera

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

val Yellow = Color(0xFFFFD60A)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Yellow, background = Color.Black, surface = Color.Black)) {
                App()
            }
        }
    }
}

private class Captured(val bitmap: Bitmap, val zoom: Float, val tilt: Float)

@Composable
private fun App() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var hasCamera by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        )
    }
    var captured by remember { mutableStateOf<Captured?>(null) }
    var lastThumb by remember { mutableStateOf<Bitmap?>(null) }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        hasCamera = it
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch {
            val bmp = withContext(Dispatchers.IO) { ImageProcessor.loadBitmap(context, uri) }
            if (bmp != null) captured = Captured(bmp, 1f, 0f)
            else Toast.makeText(context, "Couldn't open that image", Toast.LENGTH_SHORT).show()
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val current = captured
        when {
            current != null -> {
                BackHandler { captured = null }
                EditorScreen(
                    source = current.bitmap,
                    zoom = current.zoom,
                    tilt = current.tilt,
                    onDiscard = { captured = null },
                    onSave = { out, share ->
                        val uri = withContext(Dispatchers.IO) { ImageProcessor.saveToGallery(context, out) }
                        if (uri != null) {
                            lastThumb = withContext(Dispatchers.Default) { ImageProcessor.downscale(out, 200) }
                            Toast.makeText(context, "Saved to Pictures/Lumen", Toast.LENGTH_SHORT).show()
                            captured = null
                            if (share) {
                                val send = Intent(Intent.ACTION_SEND).apply {
                                    type = "image/jpeg"
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(Intent.createChooser(send, "Share photo"))
                            }
                        } else {
                            Toast.makeText(context, "Save failed", Toast.LENGTH_SHORT).show()
                        }
                    },
                )
            }
            hasCamera -> CameraScreen(
                lastThumb = lastThumb,
                onCaptured = { bmp, zoom, tilt -> captured = Captured(bmp, zoom, tilt) },
                onOpenGallery = {
                    picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                },
            )
            else -> Column(
                Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
            ) {
                Text("Lumen needs camera access to take photos.", color = Color.White)
                Button(
                    onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                    colors = ButtonDefaults.buttonColors(containerColor = Yellow, contentColor = Color.Black),
                    modifier = Modifier.then(Modifier),
                ) { Text("Allow camera") }
            }
        }
    }
}
