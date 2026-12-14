package com.lumen.camera

import android.graphics.Bitmap
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class Tab(val label: String) {
    Looks("Looks"), Adjust("Adjust"), Crop("Crop"), Effects("Effects"), Frames("Frames")
}

private class Param(
    val label: String,
    val range: ClosedFloatingPointRange<Float>,
    val get: (EditState) -> Float,
    val set: (EditState, Float) -> EditState,
    val show: (Float) -> String = { "${(it * 100).toInt()}" },
)

private val adjustParams = listOf(
    Param("Brightness", -1f..1f, { it.brightness }, { s, v -> s.copy(brightness = v) }),
    Param("Contrast", -1f..1f, { it.contrast }, { s, v -> s.copy(contrast = v) }),
    Param("Saturation", -1f..1f, { it.saturation }, { s, v -> s.copy(saturation = v) }),
    Param("Warmth", -1f..1f, { it.warmth }, { s, v -> s.copy(warmth = v) }),
)
private val effectParams = listOf(
    Param("Sharpen", 0f..1f, { it.sharpen }, { s, v -> s.copy(sharpen = v) }),
    Param("Vignette", 0f..1f, { it.vignette }, { s, v -> s.copy(vignette = v) }),
    Param("Grain", 0f..1f, { it.grain }, { s, v -> s.copy(grain = v) }),
)
private val straightenParam = Param(
    "Straighten", -15f..15f, { it.straighten }, { s, v -> s.copy(straighten = v) },
    show = { String.format(Locale.US, "%.1f°", it) },
)
private val strengthParam = Param("Strength", 0f..1f, { it.lookStrength }, { s, v -> s.copy(lookStrength = v) })

@Composable
fun EditorScreen(
    source: Bitmap,
    zoom: Float,
    tilt: Float,
    onDiscard: () -> Unit,
    onSave: suspend (Bitmap, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()

    var state by remember { mutableStateOf(EditState()) }
    val undo = remember { mutableStateListOf<EditState>() }
    val redo = remember { mutableStateListOf<EditState>() }
    var dragBase by remember { mutableStateOf<EditState?>(null) }
    var tab by remember { mutableStateOf(Tab.Looks) }
    var paramIndex by remember { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    var showOriginal by remember { mutableStateOf(false) }

    val caption = remember {
        val maker = Build.MANUFACTURER.replaceFirstChar { it.uppercase() }
        listOf(
            "Shot on $maker ${Build.MODEL}",
            "${formatZoom(zoom)} · ${SimpleDateFormat("d MMM yyyy", Locale.getDefault()).format(Date())}",
        )
    }

    val work = remember(source) { ImageProcessor.downscale(source, 1400) }
    var preview by remember { mutableStateOf(work) }
    LaunchedEffect(state, work) {
        preview = withContext(Dispatchers.Default) { ImageProcessor.render(work, state, caption) }
    }

    val thumbs by produceState<Map<Look, Bitmap>>(emptyMap(), work) {
        value = withContext(Dispatchers.Default) {
            val small = ImageProcessor.downscale(work, 180)
            Look.entries.associateWith { ImageProcessor.render(small, EditState(look = it), emptyList()) }
        }
    }

    fun commit(next: EditState) {
        if (next == state) return
        undo.add(state)
        redo.clear()
        state = next
    }

    fun slide(p: Param, v: Float) {
        if (dragBase == null) dragBase = state
        state = p.set(state, v)
    }

    fun slideDone() {
        val base = dragBase
        if (base != null && base != state) { undo.add(base); redo.clear() }
        dragBase = null
    }

    Column(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding()) {
        // Image (hold to compare with the original)
        Box(
            Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                .pointerInput(Unit) {
                    detectTapGestures(onPress = {
                        showOriginal = true
                        tryAwaitRelease()
                        showOriginal = false
                    })
                },
            Alignment.Center,
        ) {
            Image(
                (if (showOriginal) work else preview).asImageBitmap(), null,
                Modifier.fillMaxSize(), contentScale = ContentScale.Fit,
            )
            if (showOriginal) {
                Text(
                    "ORIGINAL", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.align(Alignment.TopCenter).clip(RoundedCornerShape(50))
                        .background(Color.Black.copy(alpha = 0.6f)).padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }
        Text(
            "Hold the photo to compare", color = Color.White.copy(alpha = 0.35f), fontSize = 10.sp,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        )

        // Tabs
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            Tab.entries.forEach { t ->
                val sel = t == tab
                Text(
                    t.label,
                    color = if (sel) Color.White else Color.White.copy(alpha = 0.5f),
                    fontSize = 13.sp,
                    modifier = Modifier.clip(RoundedCornerShape(50))
                        .background(if (sel) Color(0xFF2C2C2E) else Color.Transparent)
                        .clickable { tab = t; paramIndex = 0 }
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                )
            }
        }

        // Panel
        Box(Modifier.fillMaxWidth().height(142.dp).padding(horizontal = 12.dp)) {
            when (tab) {
                Tab.Looks -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        items(Look.entries.toList()) { look ->
                            val sel = state.look == look
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Box(
                                    Modifier.size(width = 58.dp, height = 72.dp).clip(RoundedCornerShape(8.dp))
                                        .border(if (sel) 2.dp else 0.dp, if (sel) Yellow else Color.Transparent, RoundedCornerShape(8.dp))
                                        .background(Color(0xFF1C1C1E))
                                        .clickable { commit(state.copy(look = look)) },
                                ) {
                                    thumbs[look]?.let {
                                        Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                                    }
                                }
                                Text(
                                    look.label, fontSize = 10.sp, modifier = Modifier.padding(top = 3.dp),
                                    color = if (sel) Color.White else Color.White.copy(alpha = 0.5f),
                                )
                            }
                        }
                    }
                    if (state.look != Look.Original) {
                        SliderRow(strengthParam, state, ::slide, ::slideDone)
                    }
                }

                Tab.Adjust -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "✨ Auto", fontSize = 12.sp, color = Color.Black, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.clip(RoundedCornerShape(50)).background(Yellow)
                                .clickable { commit(ImageProcessor.autoEnhance(work, state)) }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                        adjustParams.forEachIndexed { i, q ->
                            Text(
                                q.label, fontSize = 12.sp,
                                color = if (i == paramIndex) Yellow else Color.White.copy(alpha = 0.6f),
                                modifier = Modifier.clickable { paramIndex = i }.padding(6.dp),
                            )
                        }
                    }
                    SliderRow(adjustParams[paramIndex], state, ::slide, ::slideDone)
                }

                Tab.Crop -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        items(Aspect.entries.toList()) { a ->
                            val sel = state.aspect == a
                            Text(
                                a.label, fontSize = 12.sp, color = if (sel) Color.Black else Color.White,
                                modifier = Modifier.clip(RoundedCornerShape(50))
                                    .background(if (sel) Yellow else Color(0xFF2C2C2E))
                                    .clickable { commit(state.copy(aspect = a)) }
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                            )
                        }
                        if (kotlin.math.abs(tilt) >= 0.5f) {
                            item {
                                Text(
                                    "Auto level", fontSize = 12.sp, color = Color.White,
                                    modifier = Modifier.clip(RoundedCornerShape(50))
                                        .border(1.dp, Yellow, RoundedCornerShape(50))
                                        .clickable { commit(state.copy(straighten = tilt.coerceIn(-15f, 15f))) }
                                        .padding(horizontal = 14.dp, vertical = 8.dp),
                                )
                            }
                        }
                    }
                    SliderRow(straightenParam, state, ::slide, ::slideDone)
                }

                Tab.Effects -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        effectParams.forEachIndexed { i, q ->
                            Text(
                                q.label, fontSize = 12.sp,
                                color = if (i == paramIndex) Yellow else Color.White.copy(alpha = 0.6f),
                                modifier = Modifier.clickable { paramIndex = i }.padding(8.dp),
                            )
                        }
                    }
                    SliderRow(effectParams[paramIndex], state, ::slide, ::slideDone)
                }

                Tab.Frames -> LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(FrameStyle.entries.toList()) { f ->
                        val sel = state.frame == f
                        Text(
                            f.label,
                            color = if (sel) Color.Black else Color.White,
                            fontSize = 13.sp,
                            modifier = Modifier.clip(RoundedCornerShape(50))
                                .background(if (sel) Yellow else Color(0xFF2C2C2E))
                                .clickable { commit(state.copy(frame = f)) }
                                .padding(horizontal = 18.dp, vertical = 10.dp),
                        )
                    }
                }
            }
        }

        // Bottom bar
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                "Delete", color = Color.White, fontSize = 14.sp,
                modifier = Modifier.clip(RoundedCornerShape(50)).background(Color(0xFF2C2C2E))
                    .clickable(enabled = !saving) { onDiscard() }
                    .padding(horizontal = 18.dp, vertical = 12.dp),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                val canUndo = undo.isNotEmpty()
                val canRedo = redo.isNotEmpty()
                Text(
                    "↶", fontSize = 24.sp, color = Color.White.copy(alpha = if (canUndo) 1f else 0.3f),
                    modifier = Modifier.clickable(enabled = canUndo) {
                        redo.add(state)
                        state = undo.removeAt(undo.lastIndex)
                    }.padding(6.dp),
                )
                Text(
                    "↷", fontSize = 24.sp, color = Color.White.copy(alpha = if (canRedo) 1f else 0.3f),
                    modifier = Modifier.clickable(enabled = canRedo) {
                        undo.add(state)
                        state = redo.removeAt(redo.lastIndex)
                    }.padding(6.dp),
                )
                Text(
                    "Share", color = Color.White, fontSize = 14.sp,
                    modifier = Modifier.clip(RoundedCornerShape(50)).background(Color(0xFF2C2C2E))
                        .clickable(enabled = !saving) {
                            saving = true
                            scope.launch {
                                val full = withContext(Dispatchers.Default) { ImageProcessor.render(source, state, caption) }
                                onSave(full, true)
                                saving = false
                            }
                        }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
            Text(
                if (saving) "Saving…" else "✓ Save", color = Color.Black, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clip(RoundedCornerShape(50)).background(Yellow)
                    .clickable(enabled = !saving) {
                        saving = true
                        scope.launch {
                            val full = withContext(Dispatchers.Default) { ImageProcessor.render(source, state, caption) }
                            onSave(full, false)
                            saving = false
                        }
                    }
                    .padding(horizontal = 20.dp, vertical = 12.dp),
            )
        }
    }
}

@Composable
private fun SliderRow(
    p: Param,
    state: EditState,
    onChange: (Param, Float) -> Unit,
    onDone: () -> Unit,
) {
    val value = p.get(state)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Slider(
            value = value,
            onValueChange = { onChange(p, it) },
            onValueChangeFinished = onDone,
            valueRange = p.range,
            colors = SliderDefaults.colors(thumbColor = Yellow, activeTrackColor = Yellow),
            modifier = Modifier.weight(1f),
        )
        Text(
            p.show(value), color = Color.White, fontSize = 12.sp,
            modifier = Modifier.width(44.dp).padding(start = 6.dp),
        )
    }
}
