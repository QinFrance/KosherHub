import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.painterResource
import org.kosherhub.resources.*

fun deviceLabel(device: Device): String = when (device.id) {
    "f21-pro-plus-unisoc-t310" -> "Qin F21 Pro Plus"
    else -> device.name
}

fun deviceVariant(device: Device): String = when (device.id) {
    "f21-pro-plus-unisoc-t310" -> "Unisoc T310"
    else -> ""
}

fun deviceFormLabel(device: Device): String = deviceFormLabel(device.form)

fun deviceFormLabel(form: String): String = when (form.lowercase()) {
    "bar" -> "Bar phone"
    "flip" -> "Flip phone"
    "touch", "touchscreen" -> "Touchscreen"
    "qwerty" -> "QWERTY"
    "rugged" -> "Rugged phone"
    else -> "Phone"
}

/** The caller supplies the stage's bounds so this works in cards, featured spans, and details. */
@Composable
fun DeviceVisual(device: Device, modifier: Modifier = Modifier, featured: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val hero = featured && device.id == "f21-pro"
    val image = when {
        hero -> Res.drawable.phone_qin_featured
        device.id == "cat-s22-flip" -> Res.drawable.phone_cat_s22
        device.id == "nokia-800-tough" -> Res.drawable.phone_nokia_800
        device.id == "nokia-3210-4g" -> Res.drawable.phone_nokia_3210
        device.id == "tcl-flip-2" -> Res.drawable.phone_tcl_flip
        device.id == "tiq-mini-m5" -> Res.drawable.phone_tiq_m5
        device.id == "f21-pro" || device.id == "f21-pro-plus-unisoc-t310" -> Res.drawable.phone_qin_f21
        else -> null
    }
    val monochrome = remember { ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) }) }
    val transparentPhoto = device.id in setOf("cat-s22-flip", "nokia-800-tough", "nokia-3210-4g")
    val stageColor = if (hero) colors.primaryContainer else Color(0xFFF0F3FA)
    val circleColor = Color(0xFFDFE8FA).copy(alpha = 0.7f)
    val label = when {
        hero -> "${deviceLabel(device)} illustration"
        deviceVariant(device).isNotEmpty() -> "${deviceLabel(device)}, ${deviceVariant(device)}, representative shared exterior"
        else -> deviceLabel(device)
    }

    BoxWithConstraints(
        modifier = modifier.clip(RoundedCornerShape(if (featured) 24.dp else 20.dp)).background(stageColor),
        contentAlignment = Alignment.Center
    ) {
        if (!hero && transparentPhoto) {
            Canvas(Modifier.fillMaxSize()) {
                drawCircle(
                    color = circleColor,
                    radius = minOf(size.width, size.height) * 0.33f,
                    center = Offset(size.width * 0.5f, size.height * 0.46f)
                )
            }
        }
        if (image != null) {
            // The source hero is 3:2 with the full phone centered. Limit its frame's width
            // on wide cards so Crop trims the backdrop rather than the handset's ends.
            val imageModifier = if (hero && constraints.hasBoundedHeight) {
                Modifier.width(minOf(maxWidth, maxHeight * 1.42f)).fillMaxHeight()
            } else {
                Modifier.fillMaxSize().padding(if (featured) 12.dp else 16.dp)
            }
            Image(
                painter = painterResource(image),
                contentDescription = label,
                modifier = imageModifier,
                contentScale = if (hero) ContentScale.Crop else ContentScale.Fit,
                alignment = Alignment.Center,
                colorFilter = if (hero) null else monochrome
            )
        } else {
            val body = colors.primary
            val screen = colors.primaryContainer
            val style = device.icon.ifBlank { device.form }
            Canvas(Modifier.fillMaxSize().padding(20.dp).semantics { contentDescription = label }) {
                val height = minOf(size.height, size.width * 1.65f)
                val width = height * 0.56f
                val left = (size.width - width) / 2f
                val top = (size.height - height) / 2f
                val keypad = style in setOf("bar", "flip", "rugged")
                val radius = width * if (style == "rugged") 0.07f else 0.14f
                drawRoundRect(body, Offset(left, top), Size(width, height), CornerRadius(radius))
                drawRoundRect(screen, Offset(left + width * 0.1f, top + height * 0.10f), Size(width * 0.8f, height * if (keypad) 0.35f else 0.72f), CornerRadius(width * 0.05f))
                if (keypad) {
                    if (style == "flip") drawRect(screen.copy(alpha = 0.55f), Offset(left, top + height * 0.48f), Size(width, height * 0.025f))
                    drawCircle(screen, width * 0.07f, Offset(size.width / 2f, top + height * 0.57f))
                    repeat(4) { row -> repeat(3) { column ->
                        drawRoundRect(screen, Offset(left + width * (0.17f + column * 0.24f), top + height * (0.66f + row * 0.07f)), Size(width * 0.16f, height * 0.033f), CornerRadius(width * 0.035f))
                    } }
                } else drawCircle(screen, width * 0.045f, Offset(size.width / 2f, top + height * 0.9f))
            }
        }
    }
}
