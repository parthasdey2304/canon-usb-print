package com.canonusbprint.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.RotateRight
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.canonusbprint.data.DitherMode
import com.canonusbprint.data.DuplexBinding
import com.canonusbprint.data.OutputLanguage
import com.canonusbprint.data.PageOrientation
import com.canonusbprint.data.PaperSize
import com.canonusbprint.data.PrintSideMode
import com.canonusbprint.data.ResolvedDuplexPlan
import com.canonusbprint.data.UsbConnectionStatus
import com.canonusbprint.data.UsbPrinterInfo
import com.canonusbprint.ui.theme.NeoBg
import com.canonusbprint.ui.theme.NeoBlack
import com.canonusbprint.ui.theme.NeoCard
import com.canonusbprint.ui.theme.NeoCyan
import com.canonusbprint.ui.theme.NeoGreen
import com.canonusbprint.ui.theme.NeoMuted
import com.canonusbprint.ui.theme.NeoRed
import com.canonusbprint.ui.theme.NeoSurfaceAlt
import com.canonusbprint.ui.theme.NeoWhite
import com.canonusbprint.ui.theme.NeoYellow

@Composable
fun MainScreen(
    state: PrintUiState,
    printer: UsbPrinterInfo,
    onSelectFile: () -> Unit,
    onExportPrn: () -> Unit,
    onRefreshUsb: () -> Unit,
    onRequestPermission: () -> Unit,
    onSideModeChange: (PrintSideMode) -> Unit,
    onOrientationChange: (PageOrientation) -> Unit,
    onCopiesChange: (Int) -> Unit,
    onPageRangeChange: (String) -> Unit,
    onFlip180Change: (Boolean) -> Unit,
    onDitherChange: (DitherMode) -> Unit,
    onOutputLanguageChange: (OutputLanguage) -> Unit,
    onPaperSizeChange: (PaperSize) -> Unit,
    onDpiChange: (Int) -> Unit,
    onPrevPair: () -> Unit,
    onNextPair: () -> Unit,
    onPrint: () -> Unit,
    onCancelPrint: () -> Unit,
    onOpenSettings: (Boolean) -> Unit,
    onDismissBanner: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(NeoBg)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ── Header ──
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                Text(
                    "CANON USB PRINT",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Black,
                    color = NeoWhite,
                )
                Text(
                    "iR3225 / iR3235 • OFFLINE • ZERO ADS",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = NeoYellow,
                )
            }
            Box(
                modifier = Modifier
                    .background(NeoSurfaceAlt)
                    .border(2.dp, NeoWhite)
                    .clickable { onOpenSettings(true) }
                    .padding(10.dp),
            ) {
                Icon(Icons.Default.Settings, contentDescription = "Settings", tint = NeoYellow)
            }
        }

        // ── 1. USB Connection Status Banner ──
        UsbStatusBanner(
            printer = printer,
            onRefresh = onRefreshUsb,
            onRequestPermission = onRequestPermission,
        )

        // Feedback / Error Banner
        state.errorMessage?.let { err ->
            NeoCard(
                modifier = Modifier.fillMaxWidth(),
                borderColor = NeoRed,
                backgroundColor = Color(0xFF2B1214),
                contentPadding = 12.dp,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(err, color = NeoWhite, fontSize = 12.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = onDismissBanner) {
                        Text("OK", color = NeoYellow, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
        state.statusBannerMessage?.let { msg ->
            NeoCard(
                modifier = Modifier.fillMaxWidth(),
                borderColor = NeoGreen,
                backgroundColor = Color(0xFF0E2318),
                contentPadding = 12.dp,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(msg, color = NeoWhite, fontSize = 12.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = onDismissBanner) {
                        Text("OK", color = NeoGreen, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // ── 2. File Picker Card ──
        NeoCard(
            modifier = Modifier.fillMaxWidth(),
            borderColor = if (state.document != null) NeoYellow else Color(0xFF4A5363),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Default.Description, contentDescription = null, tint = NeoYellow, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text(
                                state.document?.displayName ?: "No file selected",
                                fontWeight = FontWeight.ExtraBold,
                                color = NeoWhite,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                if (state.document != null) {
                                    "${state.document.sourceExtension.uppercase()} • ${state.document.pageCount} page(s) • ${state.document.firstPageWidth}×${state.document.firstPageHeight} pt"
                                } else {
                                    "PDF • Word (.doc/.docx) • PowerPoint (.ppt/.pptx)"
                                },
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                color = NeoMuted,
                            )
                        }
                    }
                }

                if (state.isConverting) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().height(6.dp),
                        color = NeoYellow,
                        trackColor = NeoSurfaceAlt,
                    )
                    Text(
                        state.conversionStatus,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = NeoYellow,
                    )
                }

                NeoButton(
                    label = if (state.document == null) "SELECT FILE (PDF / WORD / PPT)" else "CHANGE FILE",
                    bg = NeoYellow,
                    fg = NeoBlack,
                    onClick = onSelectFile,
                    enabled = !state.isConverting && !state.progress.isPrinting,
                )
            }
        }

        // ── 3. Live Duplex Preview & Binding Diagram ──
        NeoCard(
            modifier = Modifier.fillMaxWidth(),
            borderColor = if (state.settings.sideMode == PrintSideMode.DOUBLE_SIDED) NeoGreen else Color(0xFF4A5363),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("DUPLEX PREVIEW & BINDING", fontWeight = FontWeight.Black, fontSize = 13.sp, color = NeoWhite)
                    if (state.previewPair.totalPairs > 1) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = onPrevPair, modifier = Modifier.size(28.dp)) {
                                Icon(Icons.Default.ChevronLeft, contentDescription = "Previous", tint = NeoYellow)
                            }
                            Text(
                                "Sheet ${state.previewPair.pairIndex + 1}/${state.previewPair.totalPairs}",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = NeoWhite,
                            )
                            IconButton(onClick = onNextPair, modifier = Modifier.size(28.dp)) {
                                Icon(Icons.Default.ChevronRight, contentDescription = "Next", tint = NeoYellow)
                            }
                        }
                    }
                }

                DuplexFlipDiagram(
                    plan = state.duplexPlan,
                    previewPair = state.previewPair,
                    isDoubleSided = state.settings.sideMode == PrintSideMode.DOUBLE_SIDED,
                )

                // Exact PJL binding rule readout
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(NeoBg)
                        .border(1.5.dp, Color(0xFF333B48))
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                ) {
                    val bindingTxt = state.duplexPlan.pjlBindingLine ?: "SINGLE-SIDED (NO BINDING)"
                    Text(
                        "${state.duplexPlan.orientation}  •  ${state.duplexPlan.pjlDuplexLine}  •  $bindingTxt",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = if (state.duplexPlan.binding == DuplexBinding.SHORT_EDGE) NeoCyan else NeoGreen,
                    )
                }
            }
        }

        // ── 4. Print Controls ──
        NeoCard(modifier = Modifier.fillMaxWidth(), borderColor = Color(0xFF4A5363)) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("PRINT SETTINGS", fontWeight = FontWeight.Black, fontSize = 13.sp, color = NeoWhite)

                // Single-Sided / Double-Sided Toggle
                SegmentedRow(
                    options = listOf("SINGLE-SIDED", "DOUBLE-SIDED"),
                    selectedIndex = if (state.settings.sideMode == PrintSideMode.SINGLE_SIDED) 0 else 1,
                    activeColor = NeoGreen,
                    onSelect = { idx ->
                        onSideModeChange(if (idx == 0) PrintSideMode.SINGLE_SIDED else PrintSideMode.DOUBLE_SIDED)
                    },
                )

                // Orientation (Auto / Portrait / Landscape)
                Text("ORIENTATION (AUTO-SETS BINDING)", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = NeoMuted)
                SegmentedRow(
                    options = listOf("AUTO", "PORTRAIT", "LANDSCAPE"),
                    selectedIndex = when (state.settings.orientation) {
                        PageOrientation.AUTO -> 0
                        PageOrientation.PORTRAIT -> 1
                        PageOrientation.LANDSCAPE -> 2
                    },
                    activeColor = NeoYellow,
                    onSelect = { idx ->
                        onOrientationChange(
                            when (idx) {
                                1 -> PageOrientation.PORTRAIT
                                2 -> PageOrientation.LANDSCAPE
                                else -> PageOrientation.AUTO
                            }
                        )
                    },
                )

                // Dither Mode
                Text("1-BIT MONOCHROME MODE", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = NeoMuted)
                SegmentedRow(
                    options = listOf("TEXT THRESHOLD", "PHOTO DITHER"),
                    selectedIndex = if (state.settings.ditherMode == DitherMode.THRESHOLD) 0 else 1,
                    activeColor = NeoCyan,
                    onSelect = { idx ->
                        onDitherChange(if (idx == 0) DitherMode.THRESHOLD else DitherMode.FLOYD_STEINBERG)
                    },
                )

                // Copies & Page Range row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(0.45f)) {
                        Text("COPIES", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = NeoMuted)
                        Spacer(Modifier.height(4.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(NeoBg)
                                .border(2.dp, Color(0xFF4A5363))
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            IconButton(
                                onClick = { onCopiesChange(state.settings.copies - 1) },
                                modifier = Modifier.size(34.dp),
                            ) {
                                Icon(Icons.Default.Remove, contentDescription = "Less", tint = NeoWhite)
                            }
                            Text(
                                "${state.settings.copies}",
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Black,
                                fontSize = 16.sp,
                                color = NeoYellow,
                            )
                            IconButton(
                                onClick = { onCopiesChange(state.settings.copies + 1) },
                                modifier = Modifier.size(34.dp),
                            ) {
                                Icon(Icons.Default.Add, contentDescription = "More", tint = NeoWhite)
                            }
                        }
                    }

                    Column(modifier = Modifier.weight(0.55f)) {
                        Text("PAGE RANGE (blank = all)", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = NeoMuted)
                        Spacer(Modifier.height(4.dp))
                        OutlinedTextField(
                            value = state.settings.pageRangeInput,
                            onValueChange = onPageRangeChange,
                            placeholder = { Text("e.g. 1-4, 6", fontSize = 12.sp, color = NeoMuted) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = NeoYellow,
                                unfocusedBorderColor = Color(0xFF4A5363),
                                focusedTextColor = NeoWhite,
                                unfocusedTextColor = NeoWhite,
                                focusedContainerColor = NeoBg,
                                unfocusedContainerColor = NeoBg,
                            ),
                        )
                    }
                }

                // Even-Page 180° Failsafe toggle
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(if (state.settings.evenPageFlip180) Color(0xFF28220A) else NeoBg)
                        .border(1.5.dp, if (state.settings.evenPageFlip180) NeoYellow else Color(0xFF333B48))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Icon(
                            Icons.Default.RotateRight,
                            contentDescription = null,
                            tint = if (state.settings.evenPageFlip180) NeoYellow else NeoMuted,
                        )
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text(
                                "Rotate Even Pages 180° (Failsafe)",
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.5.sp,
                                color = NeoWhite,
                            )
                            Text(
                                "Guarantees upright backs if firmware ignores SHORTEDGE",
                                fontSize = 10.sp,
                                color = NeoMuted,
                            )
                        }
                    }
                    Switch(
                        checked = state.settings.evenPageFlip180,
                        onCheckedChange = onFlip180Change,
                        enabled = state.settings.sideMode == PrintSideMode.DOUBLE_SIDED,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = NeoBlack,
                            checkedTrackColor = NeoYellow,
                        ),
                    )
                }
            }
        }

        // ── 5. Progress + Prominent PRINT Button ──
        if (state.progress.isPrinting) {
            NeoCard(modifier = Modifier.fillMaxWidth(), borderColor = NeoYellow) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(state.progress.statusMessage, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = NeoYellow)
                        Text(
                            "${state.progress.bytesSent / 1024} KB",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = NeoGreen,
                        )
                    }
                    LinearProgressIndicator(
                        progress = { state.progress.fraction },
                        modifier = Modifier.fillMaxWidth().height(10.dp),
                        color = NeoYellow,
                        trackColor = NeoSurfaceAlt,
                    )
                    NeoButton(
                        label = "CANCEL PRINT JOB",
                        bg = NeoRed,
                        fg = NeoWhite,
                        onClick = onCancelPrint,
                    )
                }
            }
        } else {
            NeoButton(
                label = "PRINT TO CANON iR3225 / iR3235",
                bg = if (state.document != null && printer.status == UsbConnectionStatus.CONNECTED) NeoYellow else Color(0xFF424A59),
                fg = if (state.document != null && printer.status == UsbConnectionStatus.CONNECTED) NeoBlack else NeoMuted,
                icon = Icons.Default.Print,
                height = 56,
                enabled = state.document != null && !state.isConverting,
                onClick = onPrint,
            )
            if (state.document != null && printer.status != UsbConnectionStatus.CONNECTED) {
                Text(
                    "Tip: Tap Settings (top-right) to export a raw .PRN file to inspect PJL/PCL output offline.",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = NeoMuted,
                )
            }
        }

        Spacer(Modifier.height(10.dp))
    }

    if (state.showSettingsDialog) {
        AdvancedSettingsDialog(
            state = state,
            onDismiss = { onOpenSettings(false) },
            onOutputLanguageChange = onOutputLanguageChange,
            onPaperSizeChange = onPaperSizeChange,
            onDpiChange = onDpiChange,
            onExportPrn = {
                onOpenSettings(false)
                onExportPrn()
            },
        )
    }
}

@Composable
private fun UsbStatusBanner(
    printer: UsbPrinterInfo,
    onRefresh: () -> Unit,
    onRequestPermission: () -> Unit,
) {
    val (borderCol, bgCol, badge) = when (printer.status) {
        UsbConnectionStatus.CONNECTED -> Triple(NeoGreen, Color(0xFF0E2318), "CONNECTED")
        UsbConnectionStatus.PERMISSION_REQUIRED -> Triple(NeoYellow, Color(0xFF28220A), "PERMISSION")
        UsbConnectionStatus.ERROR -> Triple(NeoRed, Color(0xFF2B1214), "ERROR")
        UsbConnectionStatus.DISCONNECTED -> Triple(NeoRed, Color(0xFF1F1316), "DISCONNECTED")
    }
    NeoCard(
        modifier = Modifier.fillMaxWidth(),
        borderColor = borderCol,
        backgroundColor = bgCol,
        contentPadding = 12.dp,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                Icon(Icons.Default.Usb, contentDescription = null, tint = borderCol, modifier = Modifier.size(24.dp))
                Spacer(Modifier.width(10.dp))
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(badge, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Black, fontSize = 10.sp, color = borderCol)
                        Text(printer.displayName, fontWeight = FontWeight.ExtraBold, fontSize = 13.5.sp, color = NeoWhite, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Text(printer.detail, fontFamily = FontFamily.Monospace, fontSize = 9.5.sp, color = NeoMuted)
                }
            }
            if (printer.status == UsbConnectionStatus.PERMISSION_REQUIRED) {
                Box(
                    modifier = Modifier
                        .background(NeoYellow)
                        .border(2.dp, NeoBlack)
                        .clickable { onRequestPermission() }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Text("ALLOW", fontWeight = FontWeight.Black, fontSize = 11.sp, color = NeoBlack)
                }
            } else {
                IconButton(onClick = onRefresh) {
                    Icon(Icons.Default.Refresh, contentDescription = "Refresh USB", tint = NeoWhite)
                }
            }
        }
    }
}

@Composable
private fun DuplexFlipDiagram(
    plan: ResolvedDuplexPlan,
    previewPair: PreviewPair,
    isDoubleSided: Boolean,
) {
    val isShortEdge = plan.binding == DuplexBinding.SHORT_EDGE
    val ratio = if (plan.orientation == com.canonusbprint.data.ResolvedOrientation.LANDSCAPE) 1.41f else 0.71f

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // FRONT (Page 1)
        Column(modifier = Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.88f)
                    .aspectRatio(ratio)
                    .background(NeoWhite)
                    .border(2.dp, NeoYellow),
                contentAlignment = Alignment.Center,
            ) {
                if (previewPair.frontBitmap != null) {
                    Image(
                        bitmap = previewPair.frontBitmap.asImageBitmap(),
                        contentDescription = "Front Page",
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit,
                    )
                } else {
                    Text("PAGE 1\nUPRIGHT ↑", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 11.sp, color = NeoBlack)
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                "FRONT (P.${previewPair.frontPageNumber ?: 1})",
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                color = NeoYellow,
            )
        }

        // Flip Edge Arrow Diagram
        if (isDoubleSided) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(62.dp)) {
                Canvas(modifier = Modifier.size(54.dp)) {
                    val accent = if (isShortEdge) NeoCyan else NeoGreen
                    val dash = PathEffect.dashPathEffect(floatArrayOf(6f, 5f))
                    // Binding axis dashed line
                    if (isShortEdge) {
                        // Top horizontal binding edge (short edge for landscape calendar/book flip)
                        drawLine(
                            color = accent,
                            start = Offset(size.width * 0.1f, size.height * 0.25f),
                            end = Offset(size.width * 0.9f, size.height * 0.25f),
                            strokeWidth = 4f,
                            pathEffect = dash,
                        )
                    } else {
                        // Vertical left binding edge (long edge book flip)
                        drawLine(
                            color = accent,
                            start = Offset(size.width * 0.5f, size.height * 0.08f),
                            end = Offset(size.width * 0.5f, size.height * 0.92f),
                            strokeWidth = 4f,
                            pathEffect = dash,
                        )
                    }
                    // Curved flip arrow indicator
                    drawRoundRect(
                        color = NeoWhite,
                        topLeft = Offset(size.width * 0.2f, size.height * 0.35f),
                        size = Size(size.width * 0.6f, size.height * 0.35f),
                        cornerRadius = CornerRadius(4f, 4f),
                        style = Stroke(width = 2.5f),
                    )
                    val arrow = Path().apply {
                        moveTo(size.width * 0.32f, size.height * 0.52f)
                        lineTo(size.width * 0.68f, size.height * 0.52f)
                        lineTo(size.width * 0.56f, size.height * 0.42f)
                        moveTo(size.width * 0.68f, size.height * 0.52f)
                        lineTo(size.width * 0.56f, size.height * 0.62f)
                    }
                    drawPath(arrow, color = accent, style = Stroke(width = 3.5f))
                }
                Text(
                    if (isShortEdge) "SHORT\nEDGE" else "LONG\nEDGE",
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Black,
                    fontSize = 9.sp,
                    color = if (isShortEdge) NeoCyan else NeoGreen,
                )
            }

            // BACK (Page 2)
            Column(modifier = Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.88f)
                        .aspectRatio(ratio)
                        .background(NeoWhite)
                        .border(2.dp, if (previewPair.backRotated180) NeoYellow else NeoGreen),
                    contentAlignment = Alignment.Center,
                ) {
                    if (previewPair.backBitmap != null) {
                        Image(
                            bitmap = previewPair.backBitmap.asImageBitmap(),
                            contentDescription = "Back Page",
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit,
                        )
                    } else {
                        Text(
                            if (previewPair.backRotated180) "PAGE 2\n180° FLIP" else "PAGE 2\nUPRIGHT ↑",
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 11.sp,
                            color = NeoBlack,
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "BACK (P.${previewPair.backPageNumber ?: 2})${if (previewPair.backRotated180) " • 180°" else ""}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = if (previewPair.backRotated180) NeoYellow else NeoGreen,
                )
            }
        }
    }
}

@Composable
private fun SegmentedRow(
    options: List<String>,
    selectedIndex: Int,
    activeColor: Color,
    onSelect: (Int) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .border(2.dp, Color(0xFF4A5363))
            .background(NeoBg),
    ) {
        options.forEachIndexed { idx, label ->
            val selected = idx == selectedIndex
            Box(
                modifier = Modifier
                    .weight(1f)
                    .background(if (selected) activeColor else Color.Transparent)
                    .clickable { onSelect(idx) }
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Black,
                    fontSize = 10.5.sp,
                    color = if (selected) NeoBlack else NeoWhite,
                )
            }
        }
    }
}

@Composable
private fun NeoButton(
    label: String,
    bg: Color,
    fg: Color,
    onClick: () -> Unit,
    enabled: Boolean = true,
    height: Int = 46,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(end = 4.dp, bottom = 4.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(height.dp)
                .background(NeoBlack)
                .padding(top = 4.dp, start = 4.dp),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(height.dp)
                .background(if (enabled) bg else Color(0xFF343B48))
                .border(2.dp, NeoBlack)
                .clickable(enabled = enabled) { onClick() },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, tint = if (enabled) fg else NeoMuted, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
            }
            Text(
                label,
                fontWeight = FontWeight.Black,
                fontSize = 13.5.sp,
                color = if (enabled) fg else NeoMuted,
            )
        }
    }
}

@Composable
private fun AdvancedSettingsDialog(
    state: PrintUiState,
    onDismiss: () -> Unit,
    onOutputLanguageChange: (OutputLanguage) -> Unit,
    onPaperSizeChange: (PaperSize) -> Unit,
    onDpiChange: (Int) -> Unit,
    onExportPrn: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = NeoSurfaceAlt,
        title = {
            Text("ADVANCED PRINTER SETTINGS", fontWeight = FontWeight.Black, color = NeoYellow, fontSize = 15.sp)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("OUTPUT LANGUAGE (PDL)", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = NeoMuted)
                OutputLanguage.entries.forEach { lang ->
                    val sel = state.settings.outputLanguage == lang
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(if (sel) NeoYellow else NeoBg)
                            .border(2.dp, if (sel) NeoBlack else Color(0xFF4A5363))
                            .clickable { onOutputLanguageChange(lang) }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        Text(lang.label, fontWeight = FontWeight.Bold, fontSize = 12.sp, color = if (sel) NeoBlack else NeoWhite)
                    }
                }

                Text("PAPER SIZE", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = NeoMuted)
                SegmentedRow(
                    options = listOf("A4", "LETTER"),
                    selectedIndex = if (state.settings.paperSize == PaperSize.A4) 0 else 1,
                    activeColor = NeoGreen,
                    onSelect = { idx -> onPaperSizeChange(if (idx == 0) PaperSize.A4 else PaperSize.LETTER) },
                )

                Text("RASTER RESOLUTION", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = NeoMuted)
                SegmentedRow(
                    options = listOf("150 DPI", "200 DPI", "300 DPI"),
                    selectedIndex = when (state.settings.dpi) {
                        150 -> 0
                        200 -> 1
                        else -> 2
                    },
                    activeColor = NeoCyan,
                    onSelect = { idx -> onDpiChange(listOf(150, 200, 300)[idx]) },
                )

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(NeoBg)
                        .border(1.5.dp, Color(0xFF333B48))
                        .padding(8.dp),
                ) {
                    val pjl = buildString {
                        appendLine("@PJL SET COPIES=${state.settings.copies}")
                        appendLine(state.duplexPlan.pjlDuplexLine)
                        state.duplexPlan.pjlBindingLine?.let { appendLine(it) }
                        appendLine("@PJL SET RESOLUTION=${state.settings.dpi}")
                        append("@PJL ENTER LANGUAGE=${state.settings.outputLanguage.pjlLanguage}")
                    }
                    Text(pjl, fontFamily = FontFamily.Monospace, fontSize = 9.5.sp, color = NeoGreen)
                }

                NeoButton(
                    label = "EXPORT .PRN TEST FILE",
                    bg = NeoCyan,
                    fg = NeoBlack,
                    height = 40,
                    enabled = state.document != null,
                    onClick = onExportPrn,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("DONE", color = NeoYellow, fontWeight = FontWeight.Black)
            }
        },
    )
}
