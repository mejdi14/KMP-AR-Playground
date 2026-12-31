package com.mejdi14.kmp_ar_playground

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.core.graphics.toColorInt
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.findViewTreeLifecycleOwner
import kotlin.math.roundToInt

@Composable
internal fun FormaCollection(
    photos: StudioPhotos,
    selected: FormaProduct?,
    onSelect: (FormaProduct) -> Unit,
    onBack: () -> Unit,
) {
    val scroll = rememberScrollState()
    BoxWithConstraints(Modifier.widthIn(max = 1080.dp).fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp)) {
        val wide = maxWidth >= 488.dp && (maxWidth > maxHeight || maxWidth >= 800.dp)
        if (selected != null) {
            ProductBoard(photos, selected, wide, onSelect, onBack)
            return@BoxWithConstraints
        }
        val photoWidth = minOf(maxWidth * 0.46f, maxHeight * 0.24f)
        val gridPhoto = minOf((maxWidth - 32.dp) / 3, maxHeight * 0.42f)
        val stack = maxWidth < 264.dp || maxWidth.value / LocalDensity.current.fontScale < 220
        Column(
            Modifier.align(Alignment.TopCenter).widthIn(max = if (wide) 1080.dp else 580.dp)
                .fillMaxSize().verticalScroll(scroll),
        ) {
            CollectionHeader("Back", onBack)
            Spacer(Modifier.height(12.dp))
            if (wide) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    FormaCatalog.products.forEach { product ->
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            StudioPhoto(product, photos, Modifier.size(gridPhoto))
                            ProductAction(product, onSelect)
                        }
                    }
                }
            } else {
                FormaCatalog.products.forEachIndexed { index, product ->
                    if (index > 0) Spacer(Modifier.fillMaxWidth().height(1.dp).background(Rule))
                    if (stack) {
                        Column(Modifier.padding(vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            StudioPhoto(product, photos, Modifier.size(photoWidth))
                            ProductAction(product, onSelect)
                        }
                    } else {
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            StudioPhoto(product, photos, Modifier.size(photoWidth))
                            ProductAction(product, onSelect)
                        }
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            FormaBody("Choose a piece, then use Phone 2 to see it in 3D.")
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun CollectionHeader(label: String, onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { Wordmark() }
        Row(
            Modifier.heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onBack).padding(horizontal = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Chevron(Vermilion, back = true)
            Text(label, color = Ink, fontSize = 16.sp, lineHeight = 1.3.em, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun ProductAction(product: FormaProduct, onSelect: (FormaProduct) -> Unit) {
    Column {
        FormaTitle(product.name, 32)
        Text(product.type, color = Muted, fontSize = 16.sp, lineHeight = 1.35.em)
        Spacer(Modifier.height(10.dp))
        Box(
            Modifier.background(Ink, RoundedCornerShape(12.dp))
                .semantics { contentDescription = "View ${product.name} in 3D" }
                .clickable(role = Role.Button) { onSelect(product) }
                .sizeIn(minWidth = 48.dp, minHeight = 48.dp).padding(horizontal = 14.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "View in 3D",
                Modifier.clearAndSetSemantics { },
                color = Paper, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, lineHeight = 1.3.em,
            )
        }
    }
}

internal enum class BoardCodes(val label: String, val guidance: String) {
    Both("Two codes", "Frame both codes on Phone 2. Wait for “Screen lock ready” there before choosing No codes."),
    Single("One code", "Choose One code on Phone 2 and frame the top-left code."),
    None("No codes", "Use Screen lock on Phone 2. If tracking stops, show both codes again."),
}

@Composable
private fun ProductBoard(
    photos: StudioPhotos,
    product: FormaProduct,
    wide: Boolean,
    onSelect: (FormaProduct) -> Unit,
    onBack: () -> Unit,
) {
    if (photos[product.id] != null) KeepBoardAwake()
    var codes by rememberSaveable(product.id) { mutableStateOf(BoardCodes.Both) }
    val details = @Composable {
        ProductDetails(product, photos, onSelect, codes) { codes = it }
    }
    // The square stays outside all scroll containers. Only the controls scroll on short windows.
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val scroll = rememberScrollState()
        if (wide) {
            val side = minOf(maxHeight, maxWidth * 0.50f)
            Row(
                Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StudioPhoto(product, photos, Modifier.widthIn(max = side).aspectRatio(1f), codes)
                Column(Modifier.weight(1f).verticalScroll(scroll)) {
                    CollectionHeader("Collection", onBack)
                    details()
                }
            }
        } else {
            val side = minOf(maxWidth, maxHeight * 0.57f)
            Column(
                Modifier.align(Alignment.Center).widthIn(max = maxOf(540.dp, side)).fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                CollectionHeader("Collection", onBack)
                Spacer(Modifier.height(8.dp))
                StudioPhoto(product, photos, Modifier.widthIn(max = side).aspectRatio(1f), codes)
                Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(scroll)) {
                    details()
                }
            }
        }
    }
}

@Composable
private fun ProductDetails(
    product: FormaProduct,
    photos: StudioPhotos,
    onSelect: (FormaProduct) -> Unit,
    codes: BoardCodes,
    onCodesChange: (BoardCodes) -> Unit,
) {
    Spacer(Modifier.height(14.dp))
    FormaTitle(product.name, 38)
    Row(
        Modifier.padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Spacer(Modifier.size(13.dp).background(Color(product.colorHex.toColorInt()), CircleShape))
        FormaBody("${product.type} · ${product.finish}")
    }
    Spacer(Modifier.height(10.dp))
    BoxWithConstraints(Modifier.fillMaxWidth().selectableGroup()) {
        val compact = maxWidth.value / LocalDensity.current.fontScale < 210
        val thumbnails = maxWidth.value / LocalDensity.current.fontScale >= 300
        val option = @Composable { item: FormaProduct, modifier: Modifier ->
            val selected = item == product
            Column(
                modifier.selectable(selected, role = Role.RadioButton) { onSelect(item) },
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Spacer(Modifier.fillMaxWidth().height(2.dp).background(if (selected) Vermilion else Rule))
                Row(
                    Modifier.heightIn(min = 48.dp).padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (thumbnails) StudioPhoto(item, photos, Modifier.size(36.dp))
                    Text(
                        item.name, color = if (selected) Color(0xffb4260c) else Ink, fontSize = 16.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium, lineHeight = 1.3.em,
                    )
                }
            }
        }
        if (compact) {
            Column { FormaCatalog.products.forEach { option(it, Modifier.fillMaxWidth()) } }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FormaCatalog.products.forEach { option(it, Modifier.weight(1f)) }
            }
        }
    }
    Spacer(Modifier.height(12.dp))
    FormaOptions(BoardCodes.entries, codes, BoardCodes::label, onCodesChange)
    Spacer(Modifier.height(8.dp))
    FormaBody(codes.guidance)
    Spacer(Modifier.height(12.dp))
}

@Composable
internal fun <T> FormaOptions(
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    dark: Boolean = false,
) {
    val foreground = if (dark) Paper else Ink
    val background = if (dark) Ink else Paper
    BoxWithConstraints(
        Modifier.fillMaxWidth().selectableGroup()
            .background(if (dark) Paper.copy(alpha = 0.12f) else Parchment, RoundedCornerShape(16.dp))
            .padding(4.dp),
    ) {
        val option = @Composable { item: T, modifier: Modifier ->
            val active = item == selected
            Box(
                modifier.background(if (active) foreground else Color.Transparent, RoundedCornerShape(12.dp))
                    .selectable(active, role = Role.RadioButton) { onSelect(item) }
                    .heightIn(min = 48.dp).padding(horizontal = 4.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label(item), color = if (active) background else foreground, fontSize = 14.sp,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                    lineHeight = 1.25.em, textAlign = TextAlign.Center,
                )
            }
        }
        if (maxWidth.value / LocalDensity.current.fontScale < 180) {
            Column { options.forEach { option(it, Modifier.fillMaxWidth()) } }
        } else {
            Row { options.forEach { option(it, Modifier.weight(1f)) } }
        }
    }
}

@Composable
internal fun StudioPhoto(
    product: FormaProduct,
    photos: StudioPhotos,
    modifier: Modifier,
    codes: BoardCodes? = null,
) {
    Box(modifier.background(Parchment), contentAlignment = Alignment.Center) {
        val image = photos[product.id]
        if (image != null) {
            Image(
                image,
                codes?.let { "${product.name} ${product.type.lowercase()}. ${it.label}." },
                Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit,
            )
            if (codes == BoardCodes.Both || codes == BoardCodes.Single) {
                Canvas(Modifier.fillMaxSize()) {
                    drawMarker(product.topLeft)
                    if (codes == BoardCodes.Both) drawMarker(product.bottomRight)
                }
            }
        } else if (photos.containsKey(product.id)) {
            Text("No photo", color = Muted, fontSize = 14.sp)
        }
    }
}

private fun DrawScope.drawMarker(marker: FormaMarker) {
    // Round shared edges, never cell widths. Even a fractional grid pitch leaves no gray seams.
    fun edge(i: Int) = ((marker.origin + marker.cellSize * i) * size.width).roundToInt().toFloat()
    val start = edge(0)
    val side = edge(marker.gridSize) - start
    drawRect(Color.White, Offset(start, start), Size(side, side))
    for (row in 0 until marker.gridSize) for (column in 0 until marker.gridSize) {
        if (marker.isBlack(column, row)) {
            val x = edge(column)
            val y = edge(row)
            drawRect(Color.Black, Offset(x, y), Size(edge(column + 1) - x, edge(row + 1) - y))
        }
    }
}

@Composable
private fun KeepBoardAwake() {
    val view = LocalView.current
    DisposableEffect(view) {
        val previous = view.keepScreenOn
        val lifecycle = view.findViewTreeLifecycleOwner()?.lifecycle
        val observer = object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) { view.keepScreenOn = true }
            override fun onPause(owner: LifecycleOwner) { view.keepScreenOn = previous }
        }
        lifecycle?.addObserver(observer)
        onDispose {
            lifecycle?.removeObserver(observer)
            view.keepScreenOn = previous
        }
    }
}
