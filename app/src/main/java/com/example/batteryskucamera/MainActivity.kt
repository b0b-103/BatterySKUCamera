package com.example.batteryskucamera // Keep your own package name

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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

private const val PREFS_NAME = "battery_sku_prefs"
private const val KEY_BATCHES = "batches"
private const val KEY_SUBFOLDERS = "subfolders"
private const val KEY_SELECTED_BATCH = "selected_batch"
private const val KEY_SELECTED_SUBFOLDER = "selected_subfolder"
private const val LIST_DELIMITER = "|||"

// Shared fractions so the on-screen target box and bitmap crop always match
private const val OCR_BOX_WIDTH_FRACTION = 0.80f
private const val OCR_BOX_HEIGHT_FRACTION = 0.15f

private enum class FolderOcrTarget(val label: String) {
    BATCH("Batch Folder"),
    SUBFOLDER("Voltage / Subfolder")
}

private data class FolderPrefsState(
    val batches: List<String>,
    val subfolders: List<String>,
    val selectedBatch: String,
    val selectedSubfolder: String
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
    ) { granted ->
        hasPermission = granted
    }

    LaunchedEffect(Unit) {
        if (!hasPermission) {
            launcher.launch(Manifest.permission.CAMERA)
        }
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

    // Load persisted folder state once on startup
    val initialPrefs = remember { loadFolderState(context) }
    var batches by remember { mutableStateOf(initialPrefs.batches) }
    var subfolders by remember { mutableStateOf(initialPrefs.subfolders) }
    var selectedBatch by remember { mutableStateOf(initialPrefs.selectedBatch) }
    var selectedSubfolder by remember { mutableStateOf(initialPrefs.selectedSubfolder) }

    // Automatically persist whenever any folder list or selection changes
    LaunchedEffect(batches, subfolders, selectedBatch, selectedSubfolder) {
        saveFolderState(
            context = context,
            batches = batches,
            subfolders = subfolders,
            selectedBatch = selectedBatch,
            selectedSubfolder = selectedSubfolder
        )
    }

    // File name & dialog state
    var fileName by remember { mutableStateOf("SKU_001") }
    var showFolderDialog by remember { mutableStateOf(false) }

    // Folder OCR state
    var folderOcrTarget by remember { mutableStateOf<FolderOcrTarget?>(null) }
    var newBatchInput by remember { mutableStateOf("") }
    var newSubfolderInput by remember { mutableStateOf("") }

    // CameraX references
    val previewView = remember { PreviewView(context) }
    val imageCapture = remember { ImageCapture.Builder().build() }

    LaunchedEffect(Unit) {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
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
        // 1. Live Camera Preview
        AndroidView(
            factory = { previewView },
            modifier = Modifier.fillMaxSize()
        )

        // 2. Centered OCR Target Box Overlay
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

        // 3. Top Bar: [Folder Button] [Editable Filename] [OCR Button]
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .background(Color.Black.copy(alpha = 0.65f))
                .statusBarsPadding()
                .padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Left: Folder Selector Button
            FilledTonalButton(
                onClick = { showFolderDialog = true },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Column(horizontalAlignment = Alignment.Start) {
                    Text(
                        text = selectedBatch,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = selectedSubfolder,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // Center: Editable Image Name
            OutlinedTextField(
                value = fileName,
                onValueChange = { fileName = it },
                modifier = Modifier.weight(1f),
                singleLine = true,
                placeholder = { Text("Image name", color = Color.LightGray) },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = Color.White,
                    unfocusedTextColor = Color.White,
                    focusedBorderColor = Color.White,
                    unfocusedBorderColor = Color.LightGray,
                    cursorColor = Color.White
                )
            )

            // Right: OCR Button for Image Name (cropped to target box)
            Button(
                onClick = {
                    val cropped = previewView.bitmap?.let { cropToTargetBox(it) }
                    runOcrOnBitmap(
                        bitmap = cropped,
                        onResult = { scanned ->
                            fileName = sanitizeFileName(scanned)
                            Toast.makeText(context, "Scanned: $fileName", Toast.LENGTH_SHORT).show()
                        },
                        onError = { msg ->
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        }
                    )
                },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp)
            ) {
                Text("OCR")
            }
        }

        // 4. Bottom Controls (Folder OCR Banner or Shutter Button)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 24.dp),
            contentAlignment = Alignment.Center
        ) {
            val activeTarget = folderOcrTarget
            if (activeTarget != null) {
                Row(
                    modifier = Modifier
                        .background(Color.Black.copy(alpha = 0.8f), MaterialTheme.shapes.medium)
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
                                if (activeTarget == FolderOcrTarget.BATCH) {
                                    newBatchInput = clean
                                } else {
                                    newSubfolderInput = clean
                                }
                                folderOcrTarget = null
                                showFolderDialog = true
                            },
                            onError = { msg ->
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            }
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
                // Shutter Button
                Button(
                    onClick = {
                        takePhoto(
                            context = context,
                            imageCapture = imageCapture,
                            batch = selectedBatch,
                            subfolder = selectedSubfolder,
                            fileName = fileName
                        )
                    },
                    shape = CircleShape,
                    modifier = Modifier.size(76.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color.White)
                ) {
                    Text("SNAP", color = Color.Black, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
            }
        }
    }

    // 5. Folder Manager Dialog
    if (showFolderDialog) {
        FolderManagerDialog(
            batches = batches,
            subfolders = subfolders,
            selectedBatch = selectedBatch,
            selectedSubfolder = selectedSubfolder,
            newBatchInput = newBatchInput,
            newSubfolderInput = newSubfolderInput,
            onNewBatchInputChange = { newBatchInput = it },
            onNewSubfolderInputChange = { newSubfolderInput = it },
            onSelectBatch = { selectedBatch = it },
            onSelectSubfolder = { selectedSubfolder = it },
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
}

@Composable
private fun FolderManagerDialog(
    batches: List<String>,
    subfolders: List<String>,
    selectedBatch: String,
    selectedSubfolder: String,
    newBatchInput: String,
    newSubfolderInput: String,
    onNewBatchInputChange: (String) -> Unit,
    onNewSubfolderInputChange: (String) -> Unit,
    onSelectBatch: (String) -> Unit,
    onSelectSubfolder: (String) -> Unit,
    onAddBatch: (String) -> Unit,
    onAddSubfolder: (String) -> Unit,
    onRequestOcr: (FolderOcrTarget) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Save Directory") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "Pictures/BatterySKUs/$selectedBatch/$selectedSubfolder",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold
                )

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

private fun loadFolderState(context: Context): FolderPrefsState {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val defaultBatches = listOf("Batch 1", "Batch 2")
    val defaultSubfolders = listOf("12 V", "12+ V", "24 V")

    val batches = prefs.getString(KEY_BATCHES, null)
        ?.split(LIST_DELIMITER)
        ?.filter { it.isNotBlank() }
        ?.ifEmpty { defaultBatches }
        ?: defaultBatches

    val subfolders = prefs.getString(KEY_SUBFOLDERS, null)
        ?.split(LIST_DELIMITER)
        ?.filter { it.isNotBlank() }
        ?.ifEmpty { defaultSubfolders }
        ?: defaultSubfolders

    val selectedBatch = prefs.getString(KEY_SELECTED_BATCH, null)
        ?.takeIf { it in batches }
        ?: batches.first()

    val selectedSubfolder = prefs.getString(KEY_SELECTED_SUBFOLDER, null)
        ?.takeIf { it in subfolders }
        ?: subfolders.first()

    return FolderPrefsState(batches, subfolders, selectedBatch, selectedSubfolder)
}

private fun saveFolderState(
    context: Context,
    batches: List<String>,
    subfolders: List<String>,
    selectedBatch: String,
    selectedSubfolder: String
) {
    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .edit()
        .putString(KEY_BATCHES, batches.joinToString(LIST_DELIMITER))
        .putString(KEY_SUBFOLDERS, subfolders.joinToString(LIST_DELIMITER))
        .putString(KEY_SELECTED_BATCH, selectedBatch)
        .putString(KEY_SELECTED_SUBFOLDER, selectedSubfolder)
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
    fileName: String
) {
    val safeName = sanitizeFileName(fileName).ifEmpty { "SKU_${System.currentTimeMillis()}" }
    val relativePath = "Pictures/BatterySKUs/$batch/$subfolder"

    val contentValues = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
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
                Toast.makeText(context, "Saved to $relativePath/$safeName.jpg", Toast.LENGTH_SHORT).show()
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
            if (text.isNotEmpty()) {
                onResult(text)
            } else {
                onError("No text detected in OCR zone")
            }
        }
        .addOnFailureListener { e ->
            onError("OCR failed: ${e.message}")
        }
}

private fun sanitizeFileName(input: String): String =
    input.trim().replace(Regex("[^a-zA-Z0-9._+-]"), "_").take(60)

private fun sanitizeFolderName(input: String): String =
    input.trim().replace(Regex("[^a-zA-Z0-9 ._+\\-]"), "").take(40)