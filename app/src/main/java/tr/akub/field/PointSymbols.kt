package tr.akub.field

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.core.graphics.PathParser

// Same 24-unit paths as desktop mapPolicy.ts. Colors come from the existing Kind contract.
internal val pointPaths = mapOf(
    Kind.BASE to "M2 20 L14 3 M10 3 L22 20 L2 20 M8 20 L12 13 L16 20",
    Kind.CLUE to "M2 6 L5 14 L22 14 M6 10 L11 10 L14 8 L20 10 M7 14 L17 19 M17 14 L7 19 M5 19 L7 19 M17 19 L19 19 M7 6 L7 6.5",
    Kind.HAZARD to "M12 3 L22 21 L2 21 Z M12 9 L12 14 M12 17 L12 17.2",
    Kind.OTHER to "M12 2 A10 10 0 1 1 11.99 2 Z M12 7 L12 7.2 M10 11 L12 11 L12 17 M10 17 L14 17",
)

internal fun Kind.pointBitmap(size: Int): Bitmap {
    val bitmap = Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    canvas.scale(size/30f, size/30f)
    paint.color = -1
    canvas.drawCircle(15f,15f,15f,paint)
    paint.color = color.toInt()
    canvas.drawCircle(15f,15f,14f,paint)
    canvas.translate(3f,3f)
    paint.apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2.3f
        color = 0xff08131e.toInt()
    }
    canvas.drawPath(requireNotNull(PathParser.createPathFromPathData(pointPaths.getValue(this))), paint)
    return bitmap
}

@Composable
internal fun PointIcon(kind: Kind) {
    if (kind in pointPaths) Image(remember(kind) { kind.pointBitmap(90).asImageBitmap() },
        kind.label, Modifier.size(26.dp))
}
