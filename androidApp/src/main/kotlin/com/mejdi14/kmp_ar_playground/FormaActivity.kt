package com.mejdi14.kmp_ar_playground

import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

internal val Paper = Color(0xfffaf7ef)
internal val Ink = Color(0xff211f1a)
internal val Vermilion = Color(0xffe63716)
internal val Muted = Color(0xff645f56)
internal val Rule = Color(0xffc9bdad)
internal val Parchment = Color(0xffeae5da)

private enum class Destination { Home, Catalog, Camera }

class FormaActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bars = SystemBarStyle.light(Color.Transparent.toArgb(), Ink.toArgb())
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        setContent {
            var destination by rememberSaveable { mutableStateOf(Destination.Home) }
            var selection by rememberSaveable { mutableStateOf<String?>(null) }
            val product = selection?.let(FormaCatalog::product)
            val camera = destination == Destination.Camera
            LaunchedEffect(camera) {
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                controller.isAppearanceLightStatusBars = !camera
                controller.isAppearanceLightNavigationBars = !camera
            }

            val back = {
                if (product != null) selection = null else destination = Destination.Home
            }
            BackHandler(enabled = destination != Destination.Home, onBack = back)
            if (camera) {
                FormaViewer(this, back)
            } else {
                val photos = rememberStudioPhotos()
                Box(
                    Modifier.fillMaxSize().background(Paper).safeDrawingPadding(),
                    contentAlignment = Alignment.Center,
                ) {
                    if (destination == Destination.Home) {
                        Chooser(
                            photos,
                            onCatalog = { destination = Destination.Catalog },
                            onCamera = { destination = Destination.Camera },
                            onNightSphere = { startActivity(Intent(this@FormaActivity, MainActivity::class.java)) },
                        )
                    } else {
                        FormaCollection(photos, product, onSelect = { selection = it.id }, onBack = back)
                    }
                }
            }
        }
    }
}

internal typealias StudioPhotos = Map<String, ImageBitmap?>

@Composable
private fun rememberStudioPhotos(): StudioPhotos {
    val assets = LocalContext.current.assets
    // Keep the three square stills in memory across product changes. A photo and its markers
    // switch in the same composition, even if the user taps through the choices quickly.
    val photos by produceState<StudioPhotos>(emptyMap(), assets) {
        value = withContext(Dispatchers.IO) {
            FormaCatalog.products.associate { product ->
                val bitmap = try {
                    assets.open("forma/forma_${product.id}.jpg").use { BitmapFactory.decodeStream(it) }
                } catch (_: IOException) {
                    null
                }
                product.id to bitmap?.asImageBitmap()
            }
        }
    }
    return photos
}

@Composable
private fun Chooser(photos: StudioPhotos, onCatalog: () -> Unit, onCamera: () -> Unit, onNightSphere: () -> Unit) {
    BoxWithConstraints(Modifier.widthIn(max = 1040.dp).fillMaxSize()) {
        val wide = maxWidth >= 600.dp && (maxWidth > maxHeight || maxWidth >= 840.dp)
        val spacing = if (maxHeight < 600.dp) 12.dp else 22.dp
        val introduction = @Composable {
            Column(verticalArrangement = Arrangement.spacedBy(spacing)) {
                Wordmark(size = 48)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FormaCatalog.products.forEach {
                        StudioPhoto(it, photos, Modifier.weight(1f).aspectRatio(1f))
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FormaTitle("Choose a role", 34)
                    FormaBody("Show a product on one phone and see it in 3D through the other.")
                }
            }
        }
        val choices = @Composable {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                RoleButton("Phone 1", "Open catalog", onClick = onCatalog)
                RoleButton("Phone 2", "Start AR camera", dark = true, onClick = onCamera)
                Spacer(Modifier.padding(top = 4.dp).fillMaxWidth().height(1.dp).background(Rule))
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button, onClick = onNightSphere)
                        .padding(horizontal = 18.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Canvas(Modifier.size(26.dp)) {
                        drawCircle(Ink)
                        drawCircle(Paper, radius = size.width * 0.41f, center = center + Offset(4.dp.toPx(), -3.dp.toPx()))
                    }
                    Text("Night Sphere", Modifier.weight(1f), color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    Chevron(Ink)
                }
            }
        }
        val scroll = rememberScrollState()
        if (wide) {
            Row(
                Modifier.fillMaxSize().verticalScroll(scroll).padding(24.dp),
                horizontalArrangement = Arrangement.spacedBy(36.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f)) { introduction() }
                Box(Modifier.weight(1f)) { choices() }
            }
        } else {
            Column(
                Modifier.align(Alignment.Center).widthIn(max = 520.dp).fillMaxSize()
                    .verticalScroll(scroll).padding(horizontal = 22.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(spacing, Alignment.CenterVertically),
            ) {
                introduction()
                choices()
            }
        }
    }
}

@Composable
private fun RoleButton(phone: String, title: String, dark: Boolean = false, onClick: () -> Unit) {
    val color = if (dark) Paper else Ink
    Row(
        Modifier.fillMaxWidth().background(if (dark) Ink else Parchment, RoundedCornerShape(16.dp))
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 18.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Canvas(Modifier.size(26.dp)) {
            val stroke = 1.8.dp.toPx()
            val unit = size.width / 26f
            if (dark) {
                drawCircle(color, 5f * unit, style = Stroke(stroke))
                for (x in listOf(-1, 1)) for (y in listOf(-1, 1)) {
                    val corner = center + Offset(11f * unit * x, 10f * unit * y)
                    drawLine(color, corner, corner - Offset(6f * unit * x, 0f), stroke)
                    drawLine(color, corner, corner - Offset(0f, 6f * unit * y), stroke)
                }
            } else {
                drawRoundRect(
                    color, Offset(5f * unit, unit), Size(16f * unit, 24f * unit),
                    CornerRadius(3f * unit), Stroke(stroke),
                )
                for (y in listOf(7f, 12f, 17f)) {
                    drawLine(color, Offset(9f * unit, y * unit), Offset(17f * unit, y * unit), stroke)
                }
            }
        }
        Column(Modifier.weight(1f)) {
            Text(phone, color = color.copy(alpha = 0.8f), fontSize = 14.sp, lineHeight = 1.3.em)
            Text(title, color = color, fontSize = 19.sp, lineHeight = 1.3.em, fontWeight = FontWeight.SemiBold)
        }
        Chevron(color)
    }
}

@Composable
internal fun Chevron(color: Color, back: Boolean = false) {
    Canvas(Modifier.size(14.dp)) {
        val dx = size.width * if (back) -0.22f else 0.22f
        val end = center + Offset(dx, 0f)
        for (dy in listOf(-2 * dx, 2 * dx)) {
            drawLine(color, center + Offset(-dx, dy), end, 2.dp.toPx(), StrokeCap.Round)
        }
    }
}

@Composable
internal fun Wordmark(size: Int = 36, color: Color = Ink) {
    val word = buildAnnotatedString {
        append("Forma")
        withStyle(SpanStyle(color = Vermilion)) { append(".") }
    }
    BasicText(
        word,
        style = TextStyle(color = color, fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.065).em),
        maxLines = 1,
        autoSize = TextAutoSize.StepBased(minFontSize = 12.sp, maxFontSize = size.sp, stepSize = 1.sp),
    )
}

@Composable
internal fun FormaTitle(text: String, size: Int) {
    Text(
        text, Modifier.semantics { heading() }, color = Ink, fontSize = size.sp,
        lineHeight = 1.1.em, letterSpacing = (-0.045).em, fontWeight = FontWeight.Bold,
    )
}

@Composable
internal fun FormaBody(text: String) {
    Text(text, color = Muted, fontSize = 16.sp, lineHeight = 1.4.em)
}
