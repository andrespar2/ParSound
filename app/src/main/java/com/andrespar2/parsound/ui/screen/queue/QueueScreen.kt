package com.andrespar2.parsound.ui.screen.queue

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QueueMusic
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavController
import com.andrespar2.parsound.ui.components.AmbientBackground
import com.andrespar2.parsound.ui.components.CoverArt
import com.andrespar2.parsound.ui.components.EmptyState
import com.andrespar2.parsound.ui.components.ParSoundTopBar
import com.andrespar2.parsound.ui.components.PillButton
import com.andrespar2.parsound.ui.theme.LocalGlass
import com.andrespar2.parsound.util.songsLabel
import kotlin.math.roundToInt

@Composable
fun QueueScreen(
    navController: NavController,
    viewModel: QueueViewModel = hiltViewModel()
) {
    val queue by viewModel.queue.collectAsState()
    val current by viewModel.currentSong.collectAsState()
    val isPlaying by viewModel.isPlaying.collectAsState()
    val glass = LocalGlass.current
    val listState = rememberLazyListState()
    var confirmClear by remember { mutableStateOf(false) }
    var draggingIndex by remember { mutableStateOf<Int?>(null) }
    var dragOffset by remember { mutableFloatStateOf(0f) }

    // Auto-desplazamiento suave al arrastrar cerca de los bordes de la lista.
    LaunchedEffect(draggingIndex, dragOffset) {
        val index = draggingIndex ?: return@LaunchedEffect
        val info = listState.layoutInfo
        val item = info.visibleItemsInfo.firstOrNull { it.index == index } ?: return@LaunchedEffect
        val center = item.offset + item.size / 2f + dragOffset
        val margin = item.size * 0.75f
        when {
            center < info.viewportStartOffset + margin ->
                listState.scrollBy(-item.size / 2f)
            center > info.viewportEndOffset - margin ->
                listState.scrollBy(item.size / 2f)
        }
    }

    AmbientBackground(showArtwork = false) {
        Column(modifier = Modifier.fillMaxSize()) {
            ParSoundTopBar(
                title = "Cola de reproducción",
                subtitle = songsLabel(queue.size),
                onBack = { navController.navigateUp() },
                actions = {
                    if (queue.isNotEmpty()) {
                        TextButton(onClick = { confirmClear = true }) {
                            Text("Vaciar", color = glass.accent)
                        }
                    }
                }
            )
            if (queue.isEmpty()) {
                EmptyState(
                    icon = Icons.Default.QueueMusic,
                    title = "La cola está vacía",
                    message = "Reproduce una canción o añade temas desde el menú de opciones."
                )
                return@Column
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                PillButton(
                    if (isPlaying) "Pausar" else "Reproducir",
                    onClick = viewModel::toggle,
                    icon = Icons.Default.PlayArrow
                )
                Text(
                    "Mantén pulsado el asa para arrastrar",
                    style = MaterialTheme.typography.labelSmall,
                    color = glass.textSecondary,
                    modifier = Modifier.weight(1f),
                    maxLines = 2
                )
            }
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(bottom = 20.dp)
            ) {
                itemsIndexed(queue) { index, song ->
                    val isCurrent = current?.id == song.id
                    val isDragging = draggingIndex == index
                    Row(
                        modifier = Modifier
                            .animateItem()
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 3.dp)
                            .zIndex(if (isDragging) 1f else 0f)
                            .graphicsLayer {
                                translationY = if (isDragging) dragOffset else 0f
                                val scale = if (isDragging) 1.025f else 1f
                                scaleX = scale
                                scaleY = scale
                                alpha = if (isDragging) 0.94f else 1f
                            }
                            .clip(RoundedCornerShape(18.dp))
                            .background(
                                when {
                                    isDragging -> glass.accent.copy(alpha = 0.22f)
                                    isCurrent -> glass.accent.copy(alpha = 0.10f)
                                    else -> androidx.compose.ui.graphics.Color.Transparent
                                }
                            )
                            .clickable(enabled = draggingIndex == null) { viewModel.playAt(index) }
                            .padding(horizontal = 6.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .semantics { contentDescription = "Arrastrar para reordenar" }
                                .pointerInput(queue.size, index) {
                                    detectDragGestures(
                                        onDragStart = {
                                            draggingIndex = index
                                            dragOffset = 0f
                                        },
                                        onDragEnd = {
                                            val from = draggingIndex
                                            if (from != null) {
                                                val itemHeight = listState.layoutInfo.visibleItemsInfo
                                                    .firstOrNull { it.index == from }?.size
                                                    ?: 1
                                                val delta = (dragOffset / itemHeight).roundToInt()
                                                val to = (from + delta)
                                                    .coerceIn(0, (queue.size - 1).coerceAtLeast(0))
                                                if (to != from) viewModel.move(from, to)
                                            }
                                            draggingIndex = null
                                            dragOffset = 0f
                                        },
                                        onDragCancel = {
                                            draggingIndex = null
                                            dragOffset = 0f
                                        },
                                        onDrag = { change, dragAmount ->
                                            change.consume()
                                            dragOffset += dragAmount.y
                                        }
                                    )
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Default.DragHandle,
                                contentDescription = null,
                                tint = if (isDragging) glass.accent else glass.textSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Text(
                            "${index + 1}",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isCurrent) glass.accent else glass.textSecondary,
                            modifier = Modifier.width(24.dp)
                        )
                        CoverArt(song.artworkUri, 44.dp, cornerRadius = 12.dp)
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                song.title,
                                style = MaterialTheme.typography.titleSmall,
                                color = if (isCurrent) glass.accent else glass.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                song.artist,
                                style = MaterialTheme.typography.bodySmall,
                                color = glass.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        IconButton(
                            onClick = { if (index > 0) viewModel.move(index, index - 1) },
                            enabled = index > 0,
                            modifier = Modifier.size(30.dp)
                        ) {
                            Icon(
                                Icons.Default.ArrowUpward,
                                "Subir",
                                tint = glass.textSecondary.copy(alpha = if (index > 0) 1f else 0.3f),
                                modifier = Modifier.size(17.dp)
                            )
                        }
                        IconButton(
                            onClick = { if (index < queue.lastIndex) viewModel.move(index, index + 1) },
                            enabled = index < queue.lastIndex,
                            modifier = Modifier.size(30.dp)
                        ) {
                            Icon(
                                Icons.Default.ArrowDownward,
                                "Bajar",
                                tint = glass.textSecondary.copy(
                                    alpha = if (index < queue.lastIndex) 1f else 0.3f
                                ),
                                modifier = Modifier.size(17.dp)
                            )
                        }
                        IconButton(
                            onClick = { viewModel.remove(index) },
                            modifier = Modifier.size(30.dp)
                        ) {
                            Icon(
                                Icons.Default.Delete,
                                "Quitar de la cola",
                                tint = glass.textSecondary,
                                modifier = Modifier.size(17.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    if (confirmClear) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmClear = false },
            containerColor = glass.backgroundEnd,
            title = { Text("Vaciar la cola", color = glass.textPrimary) },
            text = {
                Text(
                    "Se quitarán todas las canciones de la cola y se detendrá la reproducción.",
                    color = glass.textSecondary
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    viewModel.clear()
                }) { Text("Vaciar", color = glass.accent) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) {
                    Text("Cancelar", color = glass.textSecondary)
                }
            }
        )
    }
}
