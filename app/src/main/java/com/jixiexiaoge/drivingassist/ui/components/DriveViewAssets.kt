package com.jixiexiaoge.drivingassist.ui.components

import android.graphics.BitmapFactory
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt

@Composable
internal fun rememberDriveViewSpeedBackground(): ImageBitmap? {
    val assets = LocalContext.current.assets
    return remember(assets) {
        runCatching {
            assets.open("dashpilot/speed_bg.png").use {
                BitmapFactory.decodeStream(it)?.asImageBitmap()
            }
        }.getOrNull()
    }
}

internal fun DrawScope.drawDriveViewTexture(
    image: ImageBitmap,
    left: Float,
    top: Float,
    width: Float,
    height: Float,
) {
    if (width <= 0f || height <= 0f) return
    drawImage(
        image = image,
        dstOffset = IntOffset(left.roundToInt(), top.roundToInt()),
        dstSize = IntSize(width.roundToInt().coerceAtLeast(1), height.roundToInt().coerceAtLeast(1)),
    )
}
