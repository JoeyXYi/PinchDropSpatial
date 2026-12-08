package com.pinchdrop.spatial

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class StageHint(@StringRes val key: Int)

private val Panel = Color(0xF21B222C)
private val PanelBorder = Color(0xFF3A4654)
private val ButtonFill = Color(0xFF34414F)
private val Ink = Color(0xFFF7F4EC)
private val Muted = Color(0xFFCBD2DA)
private val Gold = Color(0xFFFFCB86)
private val GoldInk = Color(0xFF242015)
private val DisabledFill = Color(0xFF252D36)
private enum class ControlPage { HOME, SCENES, PLACEMENT }

@Composable
internal fun StageControls(
    scene: SceneSpec,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    hint: StageHint,
    sceneReady: Boolean,
    loadFailed: Boolean,
    alignment: AlignmentGuide?,
    quickFallback: Boolean,
    widthMm: Int,
    placement: ScenePlacement?,
    rightHand: Boolean,
    showPermission: Boolean,
    onScene: (SceneSpec) -> Unit,
    onCommand: (StageCommand) -> Unit,
    onWidthChange: (Int) -> Unit,
    onPlacementChange: (ScenePlacement.() -> ScenePlacement) -> Unit,
    onToggleHand: () -> Unit,
    onPermission: () -> Unit,
    onRetry: () -> Unit,
    onHidePanel: () -> Unit,
    onExit: () -> Unit,
) {
    var page by remember(scene.id, expanded, alignment != null) { mutableStateOf(ControlPage.HOME) }
    if (alignment != null) {
        AlignmentCard(alignment, scene.photoAssetPath) { onCommand(StageCommand.CANCEL_ALIGNMENT) }
        return
    }
    val chinese = LocalConfiguration.current.locales[0]?.language == "zh"
    if (expanded && page == ControlPage.SCENES) {
        ScenePicker(scene, chinese, onBack = { page = ControlPage.HOME }) { entry ->
            page = ControlPage.HOME
            onScene(entry)
        }
        return
    }
    if (expanded && page == ControlPage.PLACEMENT && placement != null) {
        PlacementPanel(placement, onBack = { page = ControlPage.HOME }, onChange = onPlacementChange)
        return
    }
    val sceneRevealed = sceneReady && hint.key == R.string.reveal_done
    val title = if (chinese) scene.titleZh else scene.titleEn
    val shell = RoundedCornerShape(26.dp)
    Column(
        modifier = Modifier.width(if (expanded) 416.dp else 334.dp)
            .clip(shell)
            .background(Panel)
            .border(1.dp, PanelBorder, shell)
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (expanded) SceneThumbnail(scene.photoAssetPath, Modifier.size(54.dp))
            Column(Modifier.weight(1f)) {
                Label(stringResource(R.string.app_name), 13, Gold, weight = FontWeight.SemiBold)
                Label(title, if (expanded) 23 else 19, Ink, weight = FontWeight.SemiBold)
            }
            StageButton(
                text = stringResource(if (expanded) R.string.compact else R.string.show_controls),
                onClick = { onExpandedChange(!expanded) },
            )
        }
        if (expanded) {
            if (sceneRevealed) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StageButton(stringResource(R.string.hide_panel), Modifier.weight(1f), onClick = onHidePanel)
                    StageButton(stringResource(R.string.placement), Modifier.weight(1f), enabled = placement != null) {
                        page = ControlPage.PLACEMENT
                    }
                }
            } else {
                Label(stringResource(hint.key), 15, Muted)
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (sceneRevealed) {
                    StageButton(stringResource(R.string.hide_panel), modifier = Modifier.weight(1f), onClick = onHidePanel)
                } else {
                    Label(stringResource(hint.key), 14, Muted, modifier = Modifier.weight(1f))
                }
                if (sceneReady) StageButton(stringResource(R.string.reset)) { onCommand(StageCommand.REPLAY) }
            }
        }
        if (expanded) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StageButton(stringResource(R.string.phone_mode), Modifier.weight(1f), sceneReady, true) {
                    onCommand(StageCommand.ALIGN_PHONE)
                }
                StageButton(stringResource(R.string.virtual_mode), Modifier.weight(1f), sceneReady) {
                    onCommand(StageCommand.VIRTUAL_PHOTO)
                }
                StageButton(stringResource(R.string.preview_mode), Modifier.weight(1f), sceneReady) {
                    onCommand(StageCommand.PREVIEW)
                }
            }
            if (showPermission || loadFailed) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (showPermission) StageButton(stringResource(R.string.request_permission), onClick = onPermission)
                    if (loadFailed) StageButton(stringResource(R.string.retry), onClick = onRetry)
                }
            }
            if (quickFallback && sceneReady) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    StageButton("−", description = stringResource(R.string.smaller), enabled = widthMm > 35) {
                        onWidthChange(widthMm - 2)
                    }
                    Label(stringResource(R.string.phone_size, widthMm), 13, Muted, modifier = Modifier.weight(1f))
                    StageButton("+", description = stringResource(R.string.larger), enabled = widthMm < 200) {
                        onWidthChange(widthMm + 2)
                    }
                    StageButton(stringResource(R.string.quick_alignment)) { onCommand(StageCommand.ALIGN_CENTER) }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StageButton(stringResource(R.string.choose_scene), modifier = Modifier.weight(1f)) {
                    page = ControlPage.SCENES
                }
                StageButton(
                    stringResource(if (rightHand) R.string.switch_to_left_hand else R.string.switch_to_right_hand),
                    modifier = Modifier.weight(1f),
                    onClick = onToggleHand,
                )
                StageButton(stringResource(R.string.reset), modifier = Modifier.weight(1f), enabled = sceneReady) {
                    onCommand(StageCommand.REPLAY)
                }
                StageButton(stringResource(R.string.close), modifier = Modifier.weight(1f), onClick = onExit)
            }
        }
    }
}

@Composable
private fun PlacementPanel(
    placement: ScenePlacement,
    onBack: () -> Unit,
    onChange: (ScenePlacement.() -> ScenePlacement) -> Unit,
) {
    val shell = RoundedCornerShape(26.dp)
    Column(
        modifier = Modifier.width(416.dp).clip(shell).background(Panel)
            .border(1.dp, PanelBorder, shell).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Label(stringResource(R.string.placement), 23, Ink, Modifier.weight(1f), FontWeight.SemiBold)
            StageButton(stringResource(R.string.placement_back), onClick = onBack)
        }
        PlacementRow(
            label = stringResource(R.string.scene_distance, placement.distanceCm),
            value = placement.distanceCm,
            range = MIN_DISTANCE_CM..MAX_DISTANCE_CM,
            step = 10,
            decrease = R.string.move_scene_nearer,
            increase = R.string.move_scene_farther,
        ) { change -> onChange { copy(distanceCm = distanceCm + change) } }
        PlacementRow(
            label = stringResource(R.string.scene_height, placement.heightCm),
            value = placement.heightCm,
            range = MIN_HEIGHT_CM..MAX_HEIGHT_CM,
            step = 15,
            decrease = R.string.move_scene_lower,
            increase = R.string.move_scene_higher,
        ) { change -> onChange { copy(heightCm = heightCm + change) } }
        StageButton(
            stringResource(R.string.default_placement),
            enabled = placement != DEFAULT_SCENE_PLACEMENT,
        ) { onChange { DEFAULT_SCENE_PLACEMENT } }
    }
}

@Composable
private fun PlacementRow(
    label: String,
    value: Int,
    range: IntRange,
    step: Int,
    @StringRes decrease: Int,
    @StringRes increase: Int,
    onStep: (Int) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        StageButton("−", description = stringResource(decrease), enabled = value > range.first) {
            onStep(-step)
        }
        Label(label, 16, Ink, Modifier.weight(1f), FontWeight.Medium)
        StageButton("+", description = stringResource(increase), enabled = value < range.last) {
            onStep(step)
        }
    }
}

@Composable
private fun ScenePicker(
    current: SceneSpec,
    chinese: Boolean,
    onBack: () -> Unit,
    onChoose: (SceneSpec) -> Unit,
) {
    val shell = RoundedCornerShape(26.dp)
    Column(
        modifier = Modifier.width(416.dp).clip(shell).background(Panel)
            .border(1.dp, PanelBorder, shell).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Label(stringResource(R.string.choose_scene), 23, Ink, Modifier.weight(1f), FontWeight.SemiBold)
            StageButton(stringResource(R.string.scene_picker_back), onClick = onBack)
        }
        for (entry in SceneCatalog.entries) {
            val isCurrent = entry == current
            val foreground = if (isCurrent) GoldInk else Ink
            Button(
                onClick = { onChoose(entry) },
                modifier = Modifier.fillMaxWidth().semantics { selected = isCurrent },
                size = ButtonDefaults.buttonSize(minWidth = 0.dp, minHeight = 60.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isCurrent) Gold else ButtonFill,
                    contentColor = foreground,
                ),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                shape = RoundedCornerShape(13.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    SceneThumbnail(entry.photoAssetPath, modifier = Modifier.size(46.dp))
                    Label(
                        if (chinese) entry.titleZh else entry.titleEn,
                        16,
                        foreground,
                        Modifier.weight(1f),
                        weight = FontWeight.SemiBold,
                    )
                    if (isCurrent) {
                        Label(
                            stringResource(R.string.scene_picker_current),
                            12,
                            foreground,
                            Modifier.clearAndSetSemantics { },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AlignmentCard(guide: AlignmentGuide, photoAssetPath: String, onCancel: () -> Unit) {
    val shell = RoundedCornerShape(24.dp)
    val instruction = when (guide.target) {
        AlignmentPoint.BOTTOM_LEFT -> R.string.align_bottom_left
        AlignmentPoint.BOTTOM_RIGHT -> R.string.align_bottom_right
        AlignmentPoint.TOP_RIGHT -> R.string.align_top_right
        AlignmentPoint.CENTER -> R.string.align_center
    }
    Column(
        Modifier.width(314.dp).clip(shell).background(Panel).border(1.dp, PanelBorder, shell)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            AlignmentDiagram(guide.target, photoAssetPath)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Label(stringResource(R.string.align_step, guide.completed + 1, guide.total), 12, Gold, weight = FontWeight.Medium)
                Label(stringResource(instruction), 18, Ink, weight = FontWeight.SemiBold)
                Label(stringResource(R.string.align_keep_still), 13, Muted)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            repeat(guide.total) { field ->
                val radius = RoundedCornerShape(4.dp)
                val progress = when {
                    field < guide.completed -> 1f
                    field == guide.completed -> guide.holdProgress / 100f
                    else -> 0f
                }
                Box(Modifier.weight(1f).height(5.dp).clip(radius).background(ButtonFill)) {
                    if (progress > 0f) Box(Modifier.fillMaxWidth(progress).height(5.dp).background(Gold))
                }
            }
        }
        StageButton(stringResource(R.string.cancel), onClick = onCancel)
    }
}

@Composable
private fun AlignmentDiagram(point: AlignmentPoint, photoAssetPath: String) {
    val outline = RoundedCornerShape(8.dp)
    val photo = rememberSceneThumbnail(photoAssetPath)
    val aspect = photo?.let { it.width.toFloat() / it.height } ?: 1f
    val anchor = when (point) {
        AlignmentPoint.BOTTOM_LEFT -> Alignment.BottomStart
        AlignmentPoint.BOTTOM_RIGHT -> Alignment.BottomEnd
        AlignmentPoint.TOP_RIGHT -> Alignment.TopEnd
        AlignmentPoint.CENTER -> Alignment.Center
    }
    Box(
        Modifier.size(43.dp, 59.dp).clip(outline).background(GoldInk).border(1.dp, PanelBorder, outline).padding(4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(aspect).background(ButtonFill)) {
            photo?.let { Image(it.asImageBitmap(), null, Modifier.matchParentSize(), contentScale = ContentScale.Fit) }
            Box(Modifier.align(anchor).size(8.dp).background(Gold, CircleShape).border(1.dp, GoldInk, CircleShape))
        }
    }
}

@Composable
internal fun ReopenControlsButton(onClick: () -> Unit) {
    StageButton(stringResource(R.string.show_controls), emphasis = true, onClick = onClick)
}

@Composable
private fun SceneThumbnail(assetPath: String, modifier: Modifier = Modifier) {
    val bitmap = rememberSceneThumbnail(assetPath)
    Box(modifier.clip(RoundedCornerShape(12.dp)).background(ButtonFill)) {
        bitmap?.let { Image(it.asImageBitmap(), null, Modifier.matchParentSize(), contentScale = ContentScale.Crop) }
    }
}

@Composable
private fun rememberSceneThumbnail(assetPath: String): Bitmap? {
    val assets = LocalContext.current.assets
    val bitmap by produceState<Bitmap?>(null, assetPath) {
        value = null
        value = withContext(Dispatchers.IO) {
            runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                assets.open(assetPath).use { BitmapFactory.decodeStream(it, null, bounds) }
                var sampling = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / sampling > 384) sampling *= 2
                val options = BitmapFactory.Options().apply { inSampleSize = sampling }
                assets.open(assetPath).use { BitmapFactory.decodeStream(it, null, options) }
            }.getOrNull()
        }
    }
    return bitmap
}

@Composable
private fun StageButton(
    text: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    emphasis: Boolean = false,
    description: String? = null,
    onClick: () -> Unit,
) {
    val softRectangle = RoundedCornerShape(13.dp)
    val fill = when {
        !enabled -> DisabledFill
        emphasis -> Gold
        else -> ButtonFill
    }
    val foreground = if (enabled && emphasis) GoldInk else if (enabled) Ink else Muted
    val accessible = if (description == null) modifier else modifier.semantics { contentDescription = description }
    Button(
        onClick = onClick,
        modifier = accessible.heightIn(min = 44.dp),
        enabled = enabled,
        size = ButtonDefaults.buttonSize(minWidth = 0.dp, minHeight = 44.dp),
        colors = ButtonDefaults.buttonColors(containerColor = fill, contentColor = foreground),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
        shape = softRectangle,
    ) {
        Label(text, 13, foreground, weight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun Label(
    text: String,
    size: Int,
    color: Color,
    modifier: Modifier = Modifier,
    weight: FontWeight = FontWeight.Normal,
    maxLines: Int = Int.MAX_VALUE,
) {
    Text(
        text = text,
        modifier = modifier,
        color = color,
        fontSize = size.sp,
        lineHeight = (size + 5).sp,
        fontWeight = weight,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}
