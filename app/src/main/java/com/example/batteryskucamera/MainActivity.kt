package com.example.batteryskucamera // Keep your own package name

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File
import java.util.concurrent.TimeUnit

private const val PREFS_NAME = "battery_sku_prefs"
private const val KEY_BATCHES = "batches"
private const val KEY_SUBFOLDERS = "subfolders"
private const val KEY_SELECTED_BATCH = "selected_batch"
private const val KEY_SELECTED_SUBFOLDER = "selected_subfolder"
private const val KEY_INBOUND_PREFIXES = "inbound_prefixes"
private const val KEY_OUTBOUND_PREFIXES = "outbound_prefixes"
private const val KEY_SELECTED_PREFIX = "selected_prefix"
private const val LIST_DELIMITER = "|||"

private const val OCR_BOX_WIDTH_FRACTION = 0.80f
private const val OCR_BOX_HEIGHT_FRACTION = 0.14f

private enum class FolderOcrTarget(val label: String) {
    SEARCH("Folder Search"),
    BATCH("Batch Folder"),
    SUBFOLDER("Voltage / Subfolder")
}

private data class AppPrefsState(
    val batches: List<String>,
    val subfolders: List<String>,
    val selectedBatch: String,
    val selectedSubfolder: String,
    val inboundPrefixes: List<String>,
    val outboundPrefixes: List<String>,
    val selectedPrefix: String
)

private data class RecentPhoto(
    val uri: Uri,
    val displayName: String,
    val relativePath: String
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                CameraPermissionWrapper()
            }
        }
    }
}

@Composable
fun CameraPermissionWrapper() {
    val context = LocalContext.current
    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                    PackageManager.PERMISSION_GRANTED
        )
    }

    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted -> hasPermission = granted }

    LaunchedEffect(Unit) {
        if (!hasPermission) launcher.launch(Manifest.permission.CAMERA)
    }

    if (hasPermission) {
        BatterySkuCameraScreen()
    } else {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Button(onClick = { launcher.launch(Manifest.permission.CAMERA) }) {
                Text("Grant Camera Permission")
            }
        }
    }
}

@Composable
fun BatterySkuCameraScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // Persisted folder & prefix state
    val initialPrefs = remember { loadAppState(context) }
    var batches by remember { mutableStateOf(initialPrefs.batches) }
    var subfolders by remember { mutableStateOf(initialPrefs.subfolders) }
    var selectedBatch by remember { mutableStateOf(initialPrefs.selectedBatch) }
    var selectedSubfolder by remember { mutableStateOf(initialPrefs.selectedSubfolder) }
    var inboundPrefixes by remember { mutableStateOf(initialPrefs.inboundPrefixes) }
    var outboundPrefixes by remember { mutableStateOf(initialPrefs.outboundPrefixes) }
    var selectedPrefix by remember { mutableStateOf(initialPrefs.selectedPrefix) }

    LaunchedEffect(
        batches, subfolders, selectedBatch, selectedSubfolder,
        inboundPrefixes, outboundPrefixes, selectedPrefix
    ) {
        saveAppState(
            context, batches, subfolders, selectedBatch, selectedSubfolder,
            inboundPrefixes, outboundPrefixes, selectedPrefix
        )
    }

    // SKU folder name (middle input) & dialogs
    var skuFolderName by remember { mutableStateOf("SKU_001") }
    var showFolderDialog by remember { mutableStateOf(false) }
    var showPrefixDialog by remember { mutableStateOf(false) }
    var showSettingsDialog by remember { mutableStateOf(false) }
    var showRecentDialog by remember { mutableStateOf(false) }

    // Folder dialog inputs & OCR state (hoisted so values survive closing/reopening for OCR)
    var folderOcrTarget by remember { mutableStateOf<FolderOcrTarget?>(null) }
    var folderSearchQuery by remember { mutableStateOf("") }
    var newBatchInput by remember { mutableStateOf("") }
    var newSubfolderInput by remember { mutableStateOf("") }

    // CameraX & settings state
    val previewView = remember { PreviewView(context) }
    val imageCapture = remember { ImageCapture.Builder().build() }
    var camera by remember { mutableStateOf<Camera?>(null) }
    var torchEnabled by remember { mutableStateOf(false) }
    var flashMode by remember { mutableStateOf(ImageCapture.FLASH_MODE_OFF) }
    var linearZoom by remember { mutableStateOf(0f) }
    var exposureIndex by remember { mutableStateOf(0) }

    // Recent photos
    var recentPhotos by remember { mutableStateOf(loadRecentPhotos(context)) }

    LaunchedEffect(Unit) {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
            try {
                cameraProvider.unbindAll()
                camera = cameraProvider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    imageCapture
                )
            } catch (e: Exception) {
                Toast.makeText(context, "Camera failed: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(context))
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // 1. Live Camera Preview with Tap-to-Focus
        AndroidView(
            factory = { previewView },
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(camera) {
                    detectTapGestures { offset ->
                        val cam = camera ?: return@detectTapGestures
                        val point = previewView.meteringPointFactory.createPoint(offset.x, offset.y)
                        val action = FocusMeteringAction.Builder(
                            point,
                            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
                        )
                            .setAutoCancelDuration(3, TimeUnit.SECONDS)
                            .build()
                        cam.cameraControl.startFocusAndMetering(action)
                        Toast.makeText(context, "Focusing...", Toast.LENGTH_SHORT).show()
                    }
                }
        )

        // 2. Centered OCR Target Box
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .fillMaxWidth(OCR_BOX_WIDTH_FRACTION)
                .fillMaxHeight(OCR_BOX_HEIGHT_FRACTION)
                .border(
                    width = 2.dp,
                    color = if (folderOcrTarget != null) Color.Cyan else Color.White.copy(alpha = 0.85f),
                    shape = RoundedCornerShape(8.dp)
                )
        ) {
            Text(
                text = folderOcrTarget?.let { "Align ${it.label} here" } ?: "OCR Zone",
                color = Color.White,
                fontSize = 11.sp,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }

        // 3. Top Overlay: Top Bar + Prefix Rows
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .background(Color.Black.copy(alpha = 0.72f))
                .statusBarsPadding()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            // Top Bar: [Folder Button] [SKU Folder Name] [OCR Button]
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    onClick = { showFolderDialog = true },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Column(horizontalAlignment = Alignment.Start) {
                        Text(selectedBatch, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(selectedSubfolder, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }

                OutlinedTextField(
                    value = skuFolderName,
                    onValueChange = { skuFolderName = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    placeholder = { Text("SKU Folder Name", color = Color.LightGray, fontSize = 13.sp) },
                    trailingIcon = {
                        if (skuFolderName.isNotEmpty()) {
                            IconButton(onClick = { skuFolderName = "" }) {
                                Text("✕", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Color.White,
                        unfocusedBorderColor = Color.LightGray,
                        cursorColor = Color.White
                    )
                )

                Button(
                    onClick = {
                        val cropped = previewView.bitmap?.let { cropToTargetBox(it) }
                        runOcrOnBitmap(
                            bitmap = cropped,
                            onResult = { scanned ->
                                skuFolderName = sanitizeFolderName(scanned)
                                Toast.makeText(context, "SKU Folder: $skuFolderName", Toast.LENGTH_SHORT).show()
                            },
                            onError = { msg -> Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() }
                        )
                    },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp)
                ) {
                    Text("OCR")
                }
            }

            // Row 1: Inbound Prefixes
            PrefixRow(
                label = "In:",
                prefixes = inboundPrefixes,
                selectedPrefix = selectedPrefix,
                onSelect = { selectedPrefix = it }
            )

            // Row 2: Outbound Prefixes + Edit button at the end
            PrefixRow(
                label = "Out:",
                prefixes = outboundPrefixes,
                selectedPrefix = selectedPrefix,
                onSelect = { selectedPrefix = it },
                onEditClick = { showPrefixDialog = true }
            )
        }

        // 4. Bottom Controls
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 20.dp)
        ) {
            val activeTarget = folderOcrTarget
            if (activeTarget != null) {
                Row(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .background(Color.Black.copy(alpha = 0.85f), RoundedCornerShape(12.dp))
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(onClick = {
                        val cropped = previewView.bitmap?.let { cropToTargetBox(it) }
                        runOcrOnBitmap(
                            bitmap = cropped,
                            onResult = { scanned ->
                                val clean = sanitizeFolderName(scanned)
                                when (activeTarget) {
                                    FolderOcrTarget.SEARCH -> folderSearchQuery = clean
                                    FolderOcrTarget.BATCH -> newBatchInput = clean
                                    FolderOcrTarget.SUBFOLDER -> newSubfolderInput = clean
                                }
                                folderOcrTarget = null
                                showFolderDialog = true
                            },
                            onError = { msg -> Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() }
                        )
                    }) {
                        Text("Scan ${activeTarget.label}")
                    }
                    OutlinedButton(onClick = {
                        folderOcrTarget = null
                        showFolderDialog = true
                    }) {
                        Text("Cancel", color = Color.White)
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Bottom Left: Camera Settings
                    FilledTonalButton(
                        onClick = { showSettingsDialog = true },
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp)
                    ) {
                        Text("Settings", fontSize = 13.sp)
                    }

                    // Bottom Center: Camera Icon Shutter Button
                    Button(
                        onClick = {
                            takePhoto(
                                context = context,
                                imageCapture = imageCapture,
                                batch = selectedBatch,
                                subfolder = selectedSubfolder,
                                skuFolder = skuFolderName,
                                prefix = selectedPrefix,
                                onSaved = {
                                    recentPhotos = loadRecentPhotos(context)
                                }
                            )
                        },
                        shape = CircleShape,
                        modifier = Modifier.size(76.dp),
                        contentPadding = PaddingValues(0.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color.White)
                    ) {
                        CameraShutterIcon(modifier = Modifier.size(34.dp), tint = Color.Black)
                    }

                    // Bottom Right: Recent Images Viewer
                    FilledTonalButton(
                        onClick = {
                            recentPhotos = loadRecentPhotos(context)
                            showRecentDialog = true
                        },
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp)
                    ) {
                        Text("Recent (${recentPhotos.size})", fontSize = 13.sp)
                    }
                }
            }
        }
    }

    // Dialog 1: Folder Manager with Full BatterySKUs Search & OCR
    if (showFolderDialog) {
        val existingDiskFolders = remember(showFolderDialog) {
            loadExistingBatterySkuFolders(context)
        }
        FolderManagerDialog(
            batches = batches,
            subfolders = subfolders,
            existingDiskFolders = existingDiskFolders,
            selectedBatch = selectedBatch,
            selectedSubfolder = selectedSubfolder,
            skuFolderName = skuFolderName,
            searchQuery = folderSearchQuery,
            newBatchInput = newBatchInput,
            newSubfolderInput = newSubfolderInput,
            onSearchQueryChange = { folderSearchQuery = it },
            onNewBatchInputChange = { newBatchInput = it },
            onNewSubfolderInputChange = { newSubfolderInput = it },
            onSelectBatch = { selectedBatch = it },
            onSelectSubfolder = { selectedSubfolder = it },
            onSelectFullPath = { batch, subfolder, sku ->
                if (batch.isNotEmpty()) {
                    if (batch !in batches) batches = batches + batch
                    selectedBatch = batch
                }
                if (!subfolder.isNullOrEmpty()) {
                    if (subfolder !in subfolders) subfolders = subfolders + subfolder
                    selectedSubfolder = subfolder
                }
                if (!sku.isNullOrEmpty()) {
                    skuFolderName = sku
                }
            },
            onAddBatch = { name ->
                val clean = sanitizeFolderName(name)
                if (clean.isNotEmpty()) {
                    if (clean !in batches) batches = batches + clean
                    selectedBatch = clean
                    newBatchInput = ""
                }
            },
            onAddSubfolder = { name ->
                val clean = sanitizeFolderName(name)
                if (clean.isNotEmpty()) {
                    if (clean !in subfolders) subfolders = subfolders + clean
                    selectedSubfolder = clean
                    newSubfolderInput = ""
                }
            },
            onRequestOcr = { target ->
                showFolderDialog = false
                folderOcrTarget = target
            },
            onDismiss = { showFolderDialog = false }
        )
    }

    // Dialog 2: Prefix Manager
    if (showPrefixDialog) {
        PrefixManagerDialog(
            inboundPrefixes = inboundPrefixes,
            outboundPrefixes = outboundPrefixes,
            onAddInbound = { p ->
                val clean = sanitizeFileName(p)
                if (clean.isNotEmpty() && clean !in inboundPrefixes) inboundPrefixes = inboundPrefixes + clean
            },
            onRemoveInbound = { p ->
                inboundPrefixes = inboundPrefixes - p
                if (selectedPrefix == p) {
                    selectedPrefix = (inboundPrefixes + outboundPrefixes).firstOrNull().orEmpty()
                }
            },
            onAddOutbound = { p ->
                val clean = sanitizeFileName(p)
                if (clean.isNotEmpty() && clean !in outboundPrefixes) outboundPrefixes = outboundPrefixes + clean
            },
            onRemoveOutbound = { p ->
                outboundPrefixes = outboundPrefixes - p
                if (selectedPrefix == p) {
                    selectedPrefix = (inboundPrefixes + outboundPrefixes).firstOrNull().orEmpty()
                }
            },
            onDismiss = { showPrefixDialog = false }
        )
    }

    // Dialog 3: Camera Settings
    if (showSettingsDialog) {
        val exposureRange = camera?.cameraInfo?.exposureState?.exposureCompensationRange
        CameraSettingsDialog(
            torchEnabled = torchEnabled,
            flashMode = flashMode,
            linearZoom = linearZoom,
            exposureIndex = exposureIndex,
            exposureRange = exposureRange?.let { it.lower..it.upper } ?: (0..0),
            onTorchChange = { enabled ->
                torchEnabled = enabled
                camera?.cameraControl?.enableTorch(enabled)
            },
            onFlashModeChange = { mode ->
                flashMode = mode
                imageCapture.flashMode = mode
            },
            onZoomChange = { zoom ->
                linearZoom = zoom
                camera?.cameraControl?.setLinearZoom(zoom)
            },
            onExposureChange = { ev ->
                exposureIndex = ev
                camera?.cameraControl?.setExposureCompensationIndex(ev)
            },
            onDismiss = { showSettingsDialog = false }
        )
    }

    // Dialog 4: Recent Photos Viewer & Delete
    if (showRecentDialog) {
        RecentPhotosDialog(
            photos = recentPhotos,
            onDelete = { photo ->
                try {
                    val deleted = context.contentResolver.delete(photo.uri, null, null)
                    if (deleted > 0) {
                        recentPhotos = recentPhotos.filterNot { it.uri == photo.uri }
                        Toast.makeText(context, "Deleted ${photo.displayName}", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(context, "Could not delete image", Toast.LENGTH_SHORT).show()
                    }
                } catch (e: Exception) {
                    Toast.makeText(context, "Delete error: ${e.message}", Toast.LENGTH_LONG).show()
                }
            },
            onDismiss = { showRecentDialog = false }
        )
    }
}

@Composable
private fun PrefixRow(
    label: String,
    prefixes: List<String>,
    selectedPrefix: String,
    onSelect: (String) -> Unit,
    onEditClick: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(label, color = Color.LightGray, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        LazyRow(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            items(prefixes) { prefix ->
                val isSelected = prefix == selectedPrefix
                FilterChip(
                    selected = isSelected,
                    onClick = { onSelect(prefix) },
                    label = { Text(prefix, fontSize = 11.sp) },
                    colors = FilterChipDefaults.filterChipColors(
                        labelColor = Color.White,
                        selectedContainerColor = MaterialTheme.colorScheme.primary,
                        selectedLabelColor = Color.White
                    )
                )
            }
            if (onEditClick != null) {
                item {
                    OutlinedButton(
                        onClick = onEditClick,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier.height(32.dp)
                    ) {
                        Text("+ / Edit", fontSize = 11.sp, color = Color.White)
                    }
                }
            }
        }
    }
}

@Composable
private fun CameraShutterIcon(modifier: Modifier = Modifier, tint: Color = Color.Black) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        drawRoundRect(
            color = tint,
            topLeft = Offset(w * 0.08f, h * 0.25f),
            size = Size(w * 0.84f, h * 0.62f),
            cornerRadius = CornerRadius(w * 0.12f, w * 0.12f),
            style = Stroke(width = w * 0.08f)
        )
        drawRoundRect(
            color = tint,
            topLeft = Offset(w * 0.30f, h * 0.12f),
            size = Size(w * 0.40f, h * 0.14f),
            cornerRadius = CornerRadius(w * 0.06f, w * 0.06f)
        )
        drawCircle(
            color = tint,
            radius = w * 0.17f,
            center = Offset(w * 0.50f, h * 0.56f),
            style = Stroke(width = w * 0.08f)
        )
    }
}

@Composable
private fun FolderManagerDialog(
    batches: List<String>,
    subfolders: List<String>,
    existingDiskFolders: List<String>,
    selectedBatch: String,
    selectedSubfolder: String,
    skuFolderName: String,
    searchQuery: String,
    newBatchInput: String,
    newSubfolderInput: String,
    onSearchQueryChange: (String) -> Unit,
    onNewBatchInputChange: (String) -> Unit,
    onNewSubfolderInputChange: (String) -> Unit,
    onSelectBatch: (String) -> Unit,
    onSelectSubfolder: (String) -> Unit,
    onSelectFullPath: (batch: String, subfolder: String?, sku: String?) -> Unit,
    onAddBatch: (String) -> Unit,
    onAddSubfolder: (String) -> Unit,
    onRequestOcr: (FolderOcrTarget) -> Unit,
    onDismiss: () -> Unit
) {
    // Merge all folders found in Pictures/BatterySKUs/ with configured Batch/Voltage combos
    val allSearchablePaths = remember(batches, subfolders, existingDiskFolders) {
        val combined = linkedSetOf<String>()
        combined.addAll(existingDiskFolders)
        batches.forEach { b ->
            subfolders.forEach { s ->
                combined.add("$b/$s")
            }
        }
        combined.sorted()
    }

    val matchingPaths = remember(allSearchablePaths, searchQuery) {
        if (searchQuery.isBlank()) emptyList()
        else allSearchablePaths.filter { path ->
            path.contains(searchQuery.trim(), ignoreCase = true)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Select / Search Directory") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Pictures/BatterySKUs/$selectedBatch/$selectedSubfolder/${sanitizeFolderName(skuFolderName)}",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold
                )

                // Search all folders inside BatterySKUs (with clear and OCR buttons)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = onSearchQueryChange,
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        placeholder = { Text("Search BatterySKUs folders...") },
                        trailingIcon = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { onSearchQueryChange("") }) {
                                    Text("✕", fontSize = 14.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    )
                    Button(
                        onClick = { onRequestOcr(FolderOcrTarget.SEARCH) },
                        contentPadding = PaddingValues(horizontal = 8.dp)
                    ) {
                        Text("OCR")
                    }
                }

                if (searchQuery.isNotBlank()) {
                    if (matchingPaths.isEmpty()) {
                        Text("No matching folders in BatterySKUs.", style = MaterialTheme.typography.bodySmall)
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 160.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            items(matchingPaths) { path ->
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    tonalElevation = 2.dp,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            val parts = path.split("/")
                                            val batch = parts.getOrNull(0).orEmpty()
                                            val sub = parts.getOrNull(1)
                                            val sku = if (parts.size >= 3) parts.drop(2).joinToString("/") else null
                                            onSelectFullPath(batch, sub, sku)
                                            onSearchQueryChange("")
                                        }
                                ) {
                                    Text(
                                        text = path.replace("/", " / "),
                                        fontSize = 13.sp,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                                    )
                                }
                            }
                        }
                    }
                    HorizontalDivider()
                }

                // Batch Section
                Text("Batch Folder", style = MaterialTheme.typography.labelLarge)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(batches) { batch ->
                        FilterChip(
                            selected = batch == selectedBatch,
                            onClick = { onSelectBatch(batch) },
                            label = { Text(batch) }
                        )
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    OutlinedTextField(
                        value = newBatchInput,
                        onValueChange = onNewBatchInputChange,
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        placeholder = { Text("New batch") }
                    )
                    Button(
                        onClick = { onRequestOcr(FolderOcrTarget.BATCH) },
                        contentPadding = PaddingValues(horizontal = 8.dp)
                    ) { Text("OCR") }
                    Button(
                        onClick = { onAddBatch(newBatchInput) },
                        contentPadding = PaddingValues(horizontal = 10.dp)
                    ) { Text("+") }
                }

                HorizontalDivider()

                // Subfolder Section
                Text("Voltage / Subfolder", style = MaterialTheme.typography.labelLarge)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(subfolders) { sub ->
                        FilterChip(
                            selected = sub == selectedSubfolder,
                            onClick = { onSelectSubfolder(sub) },
                            label = { Text(sub) }
                        )
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    OutlinedTextField(
                        value = newSubfolderInput,
                        onValueChange = onNewSubfolderInputChange,
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        placeholder = { Text("New subfolder") }
                    )
                    Button(
                        onClick = { onRequestOcr(FolderOcrTarget.SUBFOLDER) },
                        contentPadding = PaddingValues(horizontal = 8.dp)
                    ) { Text("OCR") }
                    Button(
                        onClick = { onAddSubfolder(newSubfolderInput) },
                        contentPadding = PaddingValues(horizontal = 10.dp)
                    ) { Text("+") }
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) { Text("Done") }
        }
    )
}

@Composable
private fun PrefixManagerDialog(
    inboundPrefixes: List<String>,
    outboundPrefixes: List<String>,
    onAddInbound: (String) -> Unit,
    onRemoveInbound: (String) -> Unit,
    onAddOutbound: (String) -> Unit,
    onRemoveOutbound: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var inboundInput by remember { mutableStateOf("") }
    var outboundInput by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Manage Prefixes") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Row 1: Inbound (tap chip to remove)", style = MaterialTheme.typography.labelLarge)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(inboundPrefixes) { p ->
                        AssistChip(onClick = { onRemoveInbound(p) }, label = { Text("$p ×") })
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = inboundInput,
                        onValueChange = { inboundInput = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        placeholder = { Text("Add inbound prefix") }
                    )
                    Button(onClick = {
                        onAddInbound(inboundInput)
                        inboundInput = ""
                    }) { Text("+") }
                }

                HorizontalDivider()

                Text("Row 2: Outbound (tap chip to remove)", style = MaterialTheme.typography.labelLarge)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(outboundPrefixes) { p ->
                        AssistChip(onClick = { onRemoveOutbound(p) }, label = { Text("$p ×") })
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = outboundInput,
                        onValueChange = { outboundInput = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        placeholder = { Text("Add outbound prefix") }
                    )
                    Button(onClick = {
                        onAddOutbound(outboundInput)
                        outboundInput = ""
                    }) { Text("+") }
                }
            }
        },
        confirmButton = { Button(onClick = onDismiss) { Text("Done") } }
    )
}

@Composable
private fun CameraSettingsDialog(
    torchEnabled: Boolean,
    flashMode: Int,
    linearZoom: Float,
    exposureIndex: Int,
    exposureRange: IntRange,
    onTorchChange: (Boolean) -> Unit,
    onFlashModeChange: (Int) -> Unit,
    onZoomChange: (Float) -> Unit,
    onExposureChange: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Camera Settings") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Torch (Flashlight)")
                    Switch(checked = torchEnabled, onCheckedChange = onTorchChange)
                }

                Text("Capture Flash Mode", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        ImageCapture.FLASH_MODE_OFF to "Off",
                        ImageCapture.FLASH_MODE_AUTO to "Auto",
                        ImageCapture.FLASH_MODE_ON to "On"
                    ).forEach { (mode, label) ->
                        FilterChip(
                            selected = flashMode == mode,
                            onClick = { onFlashModeChange(mode) },
                            label = { Text(label) }
                        )
                    }
                }

                Text("Zoom: ${(linearZoom * 100).toInt()}%", style = MaterialTheme.typography.labelLarge)
                Slider(value = linearZoom, onValueChange = onZoomChange, valueRange = 0f..1f)

                if (exposureRange.first < exposureRange.last) {
                    Text("Exposure: $exposureIndex", style = MaterialTheme.typography.labelLarge)
                    Slider(
                        value = exposureIndex.toFloat(),
                        onValueChange = { onExposureChange(it.toInt()) },
                        valueRange = exposureRange.first.toFloat()..exposureRange.last.toFloat()
                    )
                }
            }
        },
        confirmButton = { Button(onClick = onDismiss) { Text("Done") } }
    )
}

@Composable
private fun RecentPhotosDialog(
    photos: List<RecentPhoto>,
    onDelete: (RecentPhoto) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var selectedIndex by remember(photos.size) { mutableStateOf(0) }
    val currentPhoto = photos.getOrNull(selectedIndex.coerceIn(0, (photos.size - 1).coerceAtLeast(0)))

    val currentBitmap = remember(currentPhoto?.uri) {
        currentPhoto?.uri?.let { loadScaledBitmap(context, it) }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Recent Images (${photos.size})") },
        text = {
            if (currentPhoto == null) {
                Text("No recent images found in Pictures/BatterySKUs.")
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(260.dp)
                            .background(Color.Black, RoundedCornerShape(8.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        if (currentBitmap != null) {
                            Image(
                                bitmap = currentBitmap.asImageBitmap(),
                                contentDescription = currentPhoto.displayName,
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Fit
                            )
                        } else {
                            Text("Loading...", color = Color.White)
                        }
                    }

                    Text(currentPhoto.displayName, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    Text(currentPhoto.relativePath, fontSize = 11.sp, color = Color.Gray)

                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        itemsIndexed(photos) { index, photo ->
                            val isSelected = index == selectedIndex
                            Box(
                                modifier = Modifier
                                    .border(
                                        width = if (isSelected) 2.dp else 1.dp,
                                        color = if (isSelected) MaterialTheme.colorScheme.primary else Color.Gray,
                                        shape = RoundedCornerShape(6.dp)
                                    )
                                    .clickable { selectedIndex = index }
                                    .padding(horizontal = 8.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    text = "${index + 1}. ${photo.displayName.take(12)}",
                                    fontSize = 11.sp
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) { Text("Close") }
        },
        dismissButton = {
            if (currentPhoto != null) {
                Button(
                    onClick = { onDelete(currentPhoto) },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Delete")
                }
            }
        }
    )
}

private fun loadExistingBatterySkuFolders(context: Context): List<String> {
    val found = linkedSetOf<String>()
    val rootPrefix = "Pictures/BatterySKUs/"

    // 1. Scan MediaStore for all folders containing images under Pictures/BatterySKUs/
    val projection = arrayOf(MediaStore.Images.Media.RELATIVE_PATH)
    val selection = "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?"
    val selectionArgs = arrayOf("$rootPrefix%")

    context.contentResolver.query(
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
        projection,
        selection,
        selectionArgs,
        null
    )?.use { cursor ->
        val pathCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.RELATIVE_PATH)
        while (cursor.moveToNext()) {
            val fullPath = cursor.getString(pathCol) ?: continue
            val relative = fullPath.removePrefix(rootPrefix).trim('/')
            if (relative.isNotEmpty()) {
                found.add(relative)
                val parts = relative.split("/")
                if (parts.size >= 2) {
                    found.add("${parts[0]}/${parts[1]}")
                }
            }
        }
    }

    // 2. Scan the Pictures/BatterySKUs directory directly for empty or existing subfolders
    val rootDir = File(
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
        "BatterySKUs"
    )
    if (rootDir.exists() && rootDir.isDirectory) {
        rootDir.walkTopDown()
            .filter { it.isDirectory && it != rootDir }
            .forEach { dir ->
                val relative = dir.relativeTo(rootDir).path.replace("\\", "/").trim('/')
                if (relative.isNotEmpty()) {
                    found.add(relative)
                }
            }
    }

    return found.sorted()
}

private fun loadRecentPhotos(context: Context): List<RecentPhoto> {
    val result = mutableListOf<RecentPhoto>()
    val projection = arrayOf(
        MediaStore.Images.Media._ID,
        MediaStore.Images.Media.DISPLAY_NAME,
        MediaStore.Images.Media.RELATIVE_PATH
    )
    val selection = "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?"
    val selectionArgs = arrayOf("Pictures/BatterySKUs/%")
    val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC"

    context.contentResolver.query(
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
        projection,
        selection,
        selectionArgs,
        sortOrder
    )?.use { cursor ->
        val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
        val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
        val pathCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.RELATIVE_PATH)
        while (cursor.moveToNext() && result.size < 30) {
            val id = cursor.getLong(idCol)
            val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
            result.add(
                RecentPhoto(
                    uri = uri,
                    displayName = cursor.getString(nameCol) ?: "Unknown",
                    relativePath = cursor.getString(pathCol) ?: ""
                )
            )
        }
    }
    return result
}

private fun loadScaledBitmap(context: Context, uri: Uri): Bitmap? {
    return try {
        val options = BitmapFactory.Options().apply { inSampleSize = 4 }
        context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, options)
        }
    } catch (_: Exception) {
        null
    }
}

private fun loadAppState(context: Context): AppPrefsState {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val defaultBatches = listOf("Batch 1", "Batch 2")
    val defaultSubfolders = listOf("12 V", "12+ V", "24 V")
    val defaultInbound = listOf("1Ohms-cVolts", "2Cells", "3BMSIn")
    val defaultOutbound = listOf("4OhmsOut", "5Terminal", "6BMS_Out", "7NewSKU", "8Box")

    fun loadList(key: String, fallback: List<String>): List<String> =
        prefs.getString(key, null)
            ?.split(LIST_DELIMITER)
            ?.filter { it.isNotBlank() }
            ?.ifEmpty { fallback }
            ?: fallback

    val batches = loadList(KEY_BATCHES, defaultBatches)
    val subfolders = loadList(KEY_SUBFOLDERS, defaultSubfolders)
    val inbound = loadList(KEY_INBOUND_PREFIXES, defaultInbound)
    val outbound = loadList(KEY_OUTBOUND_PREFIXES, defaultOutbound)
    val allPrefixes = inbound + outbound

    val selectedBatch = prefs.getString(KEY_SELECTED_BATCH, null)?.takeIf { it in batches } ?: batches.first()
    val selectedSubfolder = prefs.getString(KEY_SELECTED_SUBFOLDER, null)?.takeIf { it in subfolders } ?: subfolders.first()
    val selectedPrefix = prefs.getString(KEY_SELECTED_PREFIX, null)?.takeIf { it in allPrefixes } ?: allPrefixes.first()

    return AppPrefsState(batches, subfolders, selectedBatch, selectedSubfolder, inbound, outbound, selectedPrefix)
}

private fun saveAppState(
    context: Context,
    batches: List<String>,
    subfolders: List<String>,
    selectedBatch: String,
    selectedSubfolder: String,
    inboundPrefixes: List<String>,
    outboundPrefixes: List<String>,
    selectedPrefix: String
) {
    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .edit()
        .putString(KEY_BATCHES, batches.joinToString(LIST_DELIMITER))
        .putString(KEY_SUBFOLDERS, subfolders.joinToString(LIST_DELIMITER))
        .putString(KEY_SELECTED_BATCH, selectedBatch)
        .putString(KEY_SELECTED_SUBFOLDER, selectedSubfolder)
        .putString(KEY_INBOUND_PREFIXES, inboundPrefixes.joinToString(LIST_DELIMITER))
        .putString(KEY_OUTBOUND_PREFIXES, outboundPrefixes.joinToString(LIST_DELIMITER))
        .putString(KEY_SELECTED_PREFIX, selectedPrefix)
        .apply()
}

private fun cropToTargetBox(source: Bitmap): Bitmap {
    val cropWidth = (source.width * OCR_BOX_WIDTH_FRACTION).toInt().coerceIn(1, source.width)
    val cropHeight = (source.height * OCR_BOX_HEIGHT_FRACTION).toInt().coerceIn(1, source.height)
    val left = ((source.width - cropWidth) / 2).coerceAtLeast(0)
    val top = ((source.height - cropHeight) / 2).coerceAtLeast(0)
    return Bitmap.createBitmap(source, left, top, cropWidth, cropHeight)
}

private fun takePhoto(
    context: Context,
    imageCapture: ImageCapture,
    batch: String,
    subfolder: String,
    skuFolder: String,
    prefix: String,
    onSaved: () -> Unit
) {
    val safeSku = sanitizeFolderName(skuFolder).ifEmpty { "SKU_${System.currentTimeMillis()}" }
    val safePrefix = sanitizeFileName(prefix)
    val imageName = if (safePrefix.isNotEmpty()) "${safePrefix}_${safeSku}" else safeSku
    val relativePath = "Pictures/BatterySKUs/$batch/$subfolder/$safeSku"

    val contentValues = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, imageName)
        put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
        put(MediaStore.Images.Media.RELATIVE_PATH, relativePath)
    }

    val outputOptions = ImageCapture.OutputFileOptions.Builder(
        context.contentResolver,
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
        contentValues
    ).build()

    imageCapture.takePicture(
        outputOptions,
        ContextCompat.getMainExecutor(context),
        object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                Toast.makeText(context, "Saved: $imageName.jpg", Toast.LENGTH_SHORT).show()
                onSaved()
            }

            override fun onError(exc: ImageCaptureException) {
                Toast.makeText(context, "Save failed: ${exc.message}", Toast.LENGTH_LONG).show()
            }
        }
    )
}

private fun runOcrOnBitmap(
    bitmap: Bitmap?,
    onResult: (String) -> Unit,
    onError: (String) -> Unit
) {
    if (bitmap == null) {
        onError("Camera frame not ready")
        return
    }
    val image = InputImage.fromBitmap(bitmap, 0)
    val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    recognizer.process(image)
        .addOnSuccessListener { visionText ->
            val text = visionText.text.trim().replace("\n", " ")
            if (text.isNotEmpty()) onResult(text)
            else onError("No text detected in OCR zone")
        }
        .addOnFailureListener { e -> onError("OCR failed: ${e.message}") }
}

private fun sanitizeFileName(input: String): String =
    input.trim().replace(Regex("[^a-zA-Z0-9._+-]"), "_").take(60)

private fun sanitizeFolderName(input: String): String =
    input.trim().replace(Regex("[^a-zA-Z0-9 ._+\\-]"), "").take(40)