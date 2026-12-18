package com.vivid.feature.streaming.ui

import android.annotation.SuppressLint
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import com.vivid.feature.streaming.StreamingEngine
import com.vivid.feature.streaming.source.VideoSourceKind

/**
 * Hosts the composed camera/encoder preview surface. Both the streaming screen
 * and the scene editor use this host so preview attachment and touch gestures
 * stay in one place.
 */
@Composable
internal fun CameraPreviewHost(
    streamingEngine: StreamingEngine,
    activeSourceKind: VideoSourceKind,
    previewSize: IntSize,
    displayRotationDegrees: Int,
    fillViewport: Boolean = true,
) {
    // Screenshot-/UI-Tests setzen ein Standbild (die Emulator-Kamera liefert nur
    // ein farbiges Testmuster, siehe PreviewFrameOverride). Ist eines gesetzt,
    // entfaellt die komplette Kamera-Anbindung — der Play-Screenshot zeigt dann
    // eine Szene statt eines Testbilds. Produktion: null, unveraendert.
    val stillFrame = PreviewFrameOverride.frame
    if (stillFrame != null) {
        Image(
            bitmap = stillFrame.asImageBitmap(),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        return
    }
    // Every source previews the same composed GL output that reaches the encoder.
    AndroidView(
        factory = { context ->
            @SuppressLint("ClickableViewAccessibility")
            SurfaceView(context).also { view ->
                val binding = PreviewSurfaceBinding()
                view.setTag(BINDING_TAG_KEY, binding)
                streamingEngine.useSceneBackedIdlePreview = true
                streamingEngine.previewFillViewport = fillViewport
                if (activeSourceKind == VideoSourceKind.CAMERA) streamingEngine.initializeCamera()
                view.holder.addCallback(
                    object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            streamingEngine.attachFocusPreview(view)
                            val w = binding.preferredWidth(view.width)
                            val h = binding.preferredHeight(view.height)
                            val rot = (view.display?.rotation ?: Surface.ROTATION_0) * 90
                            binding.attachIfNeeded(holder.surface, w, h, rot, streamingEngine)
                        }

                        override fun surfaceChanged(
                            holder: SurfaceHolder,
                            format: Int,
                            width: Int,
                            height: Int,
                        ) {
                            val rot = (view.display?.rotation ?: Surface.ROTATION_0) * 90
                            binding.attachIfNeeded(holder.surface, width, height, rot, streamingEngine)
                        }

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            binding.clearSurface(holder.surface)
                            streamingEngine.detachFocusPreview(view)
                            streamingEngine.detachPreview(holder.surface)
                        }
                    },
                )
                // Tap-to-Focus (Tipp), Pinch-Zoom und Zoom-Reset (Doppeltipp)
                // auf der Kamera-Vorschau (RootEncoder-Kamera, nicht CameraX).
                val gestures = StreamingPreviewGestures(
                    context = context,
                    onTapToFocus = { v, e -> streamingEngine.tapToFocus(v, e) },
                    onZoomScale = { scale -> streamingEngine.zoomBy(scale) },
                    onDoubleTap = { streamingEngine.resetZoom() },
                )
                view.setOnTouchListener { target, event ->
                    streamingEngine.dispatchSceneTouch(target.width, target.height, event) ||
                        gestures.onTouch.onTouch(target, event)
                }
            }
        },
        update = { view ->
            val binding = view.getTag(BINDING_TAG_KEY) as? PreviewSurfaceBinding ?: return@AndroidView
            streamingEngine.previewFillViewport = fillViewport
            if (activeSourceKind == VideoSourceKind.CAMERA) streamingEngine.initializeCamera()
            if (previewSize.width > 0 && previewSize.height > 0) {
                binding.requestedSize = previewSize
                if (binding.lastFixedSize != previewSize) {
                    binding.lastFixedSize = previewSize
                    view.holder.setFixedSize(previewSize.width, previewSize.height)
                }
                val surface = view.holder.surface
                if (surface?.isValid == true) {
                    binding.attachIfNeeded(
                        surface,
                        previewSize.width,
                        previewSize.height,
                        displayRotationDegrees,
                        streamingEngine,
                    )
                }
            }
        },
        modifier = Modifier.fillMaxSize(),
    )
}

private const val BINDING_TAG_KEY = 0x56495644

private class PreviewSurfaceBinding {
    var requestedSize: IntSize = IntSize.Zero
    var lastFixedSize: IntSize = IntSize.Zero
    private var lastSurface: Surface? = null
    private var lastWidth: Int = 0
    private var lastHeight: Int = 0
    private var lastRotation: Int = -1

    fun preferredWidth(viewWidth: Int): Int = if (requestedSize.width > 0) requestedSize.width else viewWidth
    fun preferredHeight(viewHeight: Int): Int = if (requestedSize.height > 0) requestedSize.height else viewHeight

    fun attachIfNeeded(
        surface: Surface?,
        width: Int,
        height: Int,
        rotationDegrees: Int,
        engine: StreamingEngine,
    ) {
        if (surface == null || !surface.isValid || width <= 0 || height <= 0) return
        if (surface === lastSurface && width == lastWidth && height == lastHeight && rotationDegrees == lastRotation) {
            return
        }
        lastSurface = surface
        lastWidth = width
        lastHeight = height
        lastRotation = rotationDegrees
        engine.attachPreview(surface, width, height, rotationDegrees)
    }

    fun clearSurface(surface: Surface?) {
        if (lastSurface === surface || surface == null) {
            lastSurface = null
            lastWidth = 0
            lastHeight = 0
            lastRotation = -1
        }
    }
}
