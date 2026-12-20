package com.canonusbprint

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.canonusbprint.ui.MainScreen
import com.canonusbprint.ui.PrintViewModel
import com.canonusbprint.ui.theme.CanonUsbPrintTheme

class MainActivity : ComponentActivity() {

    private val viewModel: PrintViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            CanonUsbPrintTheme {
                val state by viewModel.uiState.collectAsState()
                val printer by viewModel.printerInfo.collectAsState()

                val openDocLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument(),
                ) { uri ->
                    uri?.let { viewModel.onFileSelected(it) }
                }

                val exportPrnLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.CreateDocument("application/octet-stream"),
                ) { uri ->
                    uri?.let { viewModel.exportTestPrn(it) }
                }

                MainScreen(
                    state = state,
                    printer = printer,
                    onSelectFile = {
                        openDocLauncher.launch(
                            arrayOf(
                                "application/pdf",
                                "application/msword",
                                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                                "application/vnd.ms-powerpoint",
                                "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                            )
                        )
                    },
                    onExportPrn = {
                        val base = state.document?.displayName?.substringBeforeLast('.') ?: "canon_test"
                        exportPrnLauncher.launch("$base.prn")
                    },
                    onRefreshUsb = viewModel::refreshPrinters,
                    onRequestPermission = viewModel::requestUsbPermission,
                    onSideModeChange = viewModel::setSideMode,
                    onOrientationChange = viewModel::setOrientation,
                    onCopiesChange = viewModel::setCopies,
                    onPageRangeChange = viewModel::setPageRange,
                    onFlip180Change = viewModel::setEvenPageFlip180,
                    onDitherChange = viewModel::setDitherMode,
                    onOutputLanguageChange = viewModel::setOutputLanguage,
                    onPaperSizeChange = viewModel::setPaperSize,
                    onDpiChange = viewModel::setDpi,
                    onPrevPair = viewModel::previousPreviewPair,
                    onNextPair = viewModel::nextPreviewPair,
                    onPrint = viewModel::startPrint,
                    onCancelPrint = viewModel::cancelPrint,
                    onOpenSettings = viewModel::setShowSettings,
                    onDismissBanner = viewModel::dismissMessages,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        viewModel.refreshPrinters()
    }
}
