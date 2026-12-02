package com.pinchdrop.spatial

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.foundation.dsl.Form
import com.pico.spatial.ui.foundation.dsl.SpatialAppScope
import com.pico.spatial.ui.foundation.dsl.WindowContainer
import com.pico.spatial.ui.foundation.dsl.WindowContainerSize
import com.pico.spatial.ui.foundation.dsl.WorldScale
import com.pico.spatial.ui.platform.resize.CaptionBarType
import com.pico.spatial.ui.platform.resize.ContainerResizeType

internal const val CONTROLS_WINDOW_ID = "pinchdrop.settings"
internal const val CONTROLS_WINDOW_TAG = "pinchdrop.settings.active"

internal enum class ControlFootprint(val widthDp: Int, val heightDp: Int) {
    EXPANDED(448, 420),
    COMPACT(364, 168),
    ALIGNMENT(342, 192),
    MINIMIZED(136, 76),
}

/** The Stage owns the controls' state while a PICO window hosts their composition. */
internal class ControlWindow {
    var content by mutableStateOf<(@Composable () -> Unit)?>(null)
    var footprint by mutableStateOf(ControlFootprint.EXPANDED)
    var attached by mutableStateOf(false)
        private set
    var visible by mutableStateOf(false)
        private set

    @Composable
    fun ObserveVisibility() {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        DisposableEffect(lifecycle) {
            attached = true
            val observer = LifecycleEventObserver { _, _ ->
                visible = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            }
            visible = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            lifecycle.addObserver(observer)
            onDispose {
                lifecycle.removeObserver(observer)
                visible = false
                attached = false
            }
        }
    }
}

internal fun SpatialAppScope.registerControlWindow(controls: ControlWindow) {
    WindowContainer(
        CONTROLS_WINDOW_ID,
        form = Form.Planar,
        properties = {
            defaultSize = WindowContainerSize(width = ControlFootprint.EXPANDED.widthDp.dp, height = ControlFootprint.EXPANDED.heightDp.dp)
            worldScale = WorldScale.Fixed
            enableMaterialBackground = false
            resizeType = ContainerResizeType.ContentSize
            defaultCaptionBarType = CaptionBarType.Default
        },
    ) {
        controls.ObserveVisibility()
        PicoTheme {
            val footprint = controls.footprint
            Box(
                // ContentSize propagates the first child's constraints to the compositor window.
                modifier = Modifier.windowConstraints(width = footprint.widthDp.dp, height = footprint.heightDp.dp)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(12.dp),
                contentAlignment = if (footprint == ControlFootprint.MINIMIZED) Alignment.Center else Alignment.TopCenter,
            ) {
                controls.content?.invoke()
            }
        }
    }
}
