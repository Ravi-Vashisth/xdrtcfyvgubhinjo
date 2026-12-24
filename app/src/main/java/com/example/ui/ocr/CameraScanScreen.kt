package com.example.ui.ocr

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.view.MotionEvent
import android.view.Surface
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.FlashAuto
import androidx.compose.material.icons.rounded.FlashOff
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.SessionTraceLogger
import com.example.engine.text.OcrPageExtractor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val CROP_LEFT_FRACTION = 0.06f
private const val CROP_TOP_FRACTION = 0.10f
private const val CROP_WIDTH_FRACTION = 0.88f
private const val CROP_HEIGHT_FRACTION = 0.80f
private const val MAX_OCR_BITMAP_DIM = OcrPageExtractor.MAX_IMAGE_DIM_PX
private const val FOCUS_RING_DURATION_MS = 1_200L

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CameraScanScreen(
  onTextExtracted: (String) -> Unit,
  onNavigateBack: () -> Unit,
  modifier: Modifier = Modifier,
) {
  BackHandler(onBack = onNavigateBack)

  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current
  val coroutineScope = rememberCoroutineScope()
  val snackbarHostState = remember { SnackbarHostState() }
  val ocrExtractor = remember { OcrPageExtractor() }

  DisposableEffect(ocrExtractor) {
    onDispose { ocrExtractor.close() }
  }

  var hasCameraPermission by remember {
    mutableStateOf(
      ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
        PackageManager.PERMISSION_GRANTED,
    )
  }

  val permissionLauncher =
    rememberLauncherForActivityResult(contract = ActivityResultContracts.RequestPermission()) { granted ->
      hasCameraPermission = granted
    }

  LaunchedEffect(Unit) {
    if (!hasCameraPermission) {
      permissionLauncher.launch(Manifest.permission.CAMERA)
    }
  }

  var isProcessing by remember { mutableStateOf(false) }
  var flashMode by remember { mutableIntStateOf(ImageCapture.FLASH_MODE_OFF) }
  var selectedScript by remember { mutableStateOf(OcrPageExtractor.OcrScript.AUTO_HINDI_EN) }
  var focusPoint by remember { mutableStateOf<Offset?>(null) }

  LaunchedEffect(focusPoint) {
    if (focusPoint != null) {
      delay(FOCUS_RING_DURATION_MS)
      focusPoint = null
    }
  }

  val imageCapture = remember {
    ImageCapture.Builder()
      .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
      .setFlashMode(ImageCapture.FLASH_MODE_OFF)
      .build()
  }

  LaunchedEffect(imageCapture, flashMode) {
    imageCapture.flashMode = flashMode
  }

  val noTextMsg = stringResource(R.string.ocr_no_text_found)
  val captureFailMsg = stringResource(R.string.ocr_capture_failed)

  val view = LocalView.current
  val onSnapPage =
    remember(context, view, imageCapture, ocrExtractor, selectedScript) {
      {
        if (!isProcessing) {
          isProcessing = true
          imageCapture.targetRotation = view.display?.rotation ?: Surface.ROTATION_0
          SessionTraceLogger.ui("camera_shutter", "script" to selectedScript.name)
          imageCapture.takePicture(
            ContextCompat.getMainExecutor(context),
            object : ImageCapture.OnImageCapturedCallback() {
              override fun onCaptureSuccess(image: ImageProxy) {
                coroutineScope.launch {
                  var failureMessage: String? = null
                  val extracted =
                    try {
                      withContext(Dispatchers.Default) {
                        processCapturedImage(image, ocrExtractor, selectedScript)
                      }
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                      throw ce
                    } catch (error: Throwable) {
                      android.util.Log.e("CameraScanScreen", "Camera OCR failed", error)
                      SessionTraceLogger.error("Ocr", error, detail = "CAMERA")
                      failureMessage = OcrPageExtractor.formatOcrError(error)
                      null
                    }
                  isProcessing = false
                  if (extracted == null) {
                    snackbarHostState.showSnackbar(failureMessage ?: captureFailMsg)
                  } else if (extracted.isBlank()) {
                    snackbarHostState.showSnackbar(noTextMsg)
                  } else {
                    onTextExtracted(extracted)
                  }
                }
              }

              override fun onError(exception: ImageCaptureException) {
                isProcessing = false
                SessionTraceLogger.error("Ocr", exception, detail = "camera_capture")
                coroutineScope.launch { snackbarHostState.showSnackbar(captureFailMsg) }
              }
            },
          )
        }
      }
    }

  val requestPermission = remember(permissionLauncher) {
    { permissionLauncher.launch(Manifest.permission.CAMERA) }
  }

  Scaffold(
    modifier = modifier.fillMaxSize(),
    containerColor = MaterialTheme.colorScheme.background,
    contentWindowInsets = WindowInsets.safeDrawing,
    snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    topBar = {
      TopAppBar(
        title = {
          Text(
            text = stringResource(R.string.camera_scan_title),
            style = MaterialTheme.typography.titleLarge,
          )
        },
        navigationIcon = {
          FilledTonalIconButton(
            onClick = onNavigateBack,
            colors =
              IconButtonDefaults.filledTonalIconButtonColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
              ),
            modifier = Modifier.testTag("camera_back_button"),
          ) {
            Icon(
              imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
              contentDescription = stringResource(R.string.cd_back_to_library),
            )
          }
        },
        actions = {
          if (hasCameraPermission) {
            val (flashIcon, flashDescRes) =
              when (flashMode) {
                ImageCapture.FLASH_MODE_AUTO -> Icons.Rounded.FlashAuto to R.string.cd_flash_auto
                ImageCapture.FLASH_MODE_ON -> Icons.Rounded.FlashOn to R.string.cd_flash_on
                else -> Icons.Rounded.FlashOff to R.string.cd_flash_off
              }
            FilledTonalIconButton(
              onClick = {
                flashMode =
                  when (flashMode) {
                    ImageCapture.FLASH_MODE_OFF -> ImageCapture.FLASH_MODE_AUTO
                    ImageCapture.FLASH_MODE_AUTO -> ImageCapture.FLASH_MODE_ON
                    else -> ImageCapture.FLASH_MODE_OFF
                  }
              },
              colors =
                IconButtonDefaults.filledTonalIconButtonColors(
                  containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                ),
              modifier = Modifier.testTag("camera_flash_button"),
            ) {
              Icon(
                imageVector = flashIcon,
                contentDescription = stringResource(flashDescRes),
              )
            }
          }
        },
        colors =
          TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.background.copy(alpha = 0.85f),
          ),
      )
    },
  ) { innerPadding ->
    Box(
      modifier = Modifier.fillMaxSize().padding(innerPadding),
      contentAlignment = Alignment.Center,
    ) {
      if (!hasCameraPermission) {
        CameraPermissionRationale(
          onGrantPermission = requestPermission,
          modifier = Modifier.widthIn(max = 480.dp),
        )
      } else {
        CameraViewfinder(
          lifecycleOwner = lifecycleOwner,
          imageCapture = imageCapture,
          onTapToFocus = { tapOffset -> focusPoint = tapOffset },
          modifier = Modifier.fillMaxSize().testTag("camera_preview"),
        )

        PageFramingGuideOverlay(
          guideColor = MaterialTheme.colorScheme.primary,
          focusPoint = focusPoint,
          modifier = Modifier.fillMaxSize(),
        )

        Column(
          modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 28.dp),
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            FilterChip(
              selected = selectedScript == OcrPageExtractor.OcrScript.AUTO_HINDI_EN,
              onClick = { selectedScript = OcrPageExtractor.OcrScript.AUTO_HINDI_EN },
              enabled = !isProcessing,
              label = { Text(text = stringResource(R.string.ocr_script_auto)) },
              colors =
                FilterChipDefaults.filterChipColors(
                  containerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.88f),
                ),
              modifier = Modifier.testTag("ocr_script_auto_chip"),
            )
            FilterChip(
              selected = selectedScript == OcrPageExtractor.OcrScript.ENGLISH_ONLY,
              onClick = { selectedScript = OcrPageExtractor.OcrScript.ENGLISH_ONLY },
              enabled = !isProcessing,
              label = { Text(text = stringResource(R.string.ocr_script_english)) },
              colors =
                FilterChipDefaults.filterChipColors(
                  containerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.88f),
                ),
              modifier = Modifier.testTag("ocr_script_en_chip"),
            )
          }

          Button(
            onClick = onSnapPage,
            enabled = !isProcessing,
            shape = RoundedCornerShape(999.dp),
            modifier =
              Modifier.heightIn(min = 56.dp).testTag("snap_page_button"),
          ) {
            if (isProcessing) {
              CircularProgressIndicator(
                strokeWidth = 2.5.dp,
                color = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.size(22.dp),
              )
            } else {
              Icon(
                imageVector = Icons.Rounded.CameraAlt,
                contentDescription = null,
                modifier = Modifier.size(22.dp),
              )
            }
            Spacer(modifier = Modifier.width(10.dp))
            Text(
              text =
                stringResource(
                  if (isProcessing) R.string.ocr_scanning_button else R.string.snap_page_button,
                ),
              style = MaterialTheme.typography.labelLarge,
            )
          }
        }
      }
    }
  }
}

@Composable
private fun CameraViewfinder(
  lifecycleOwner: androidx.lifecycle.LifecycleOwner,
  imageCapture: ImageCapture,
  onTapToFocus: (Offset) -> Unit,
  modifier: Modifier = Modifier,
) {
  val context = LocalContext.current
  val previewView = remember { PreviewView(context) }
  var cameraProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
  var activeCamera by remember { mutableStateOf<Camera?>(null) }

  DisposableEffect(lifecycleOwner, previewView, imageCapture) {
    val providerFuture = ProcessCameraProvider.getInstance(context)
    val executor = ContextCompat.getMainExecutor(context)

    val listener = Runnable {
      runCatching { providerFuture.get() }.onSuccess { provider ->
        cameraProvider = provider
        val preview =
          Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider }
        previewView.display?.rotation?.let { imageCapture.targetRotation = it }
        provider.unbindAll()
        activeCamera =
          provider.bindToLifecycle(
            lifecycleOwner,
            CameraSelector.DEFAULT_BACK_CAMERA,
            preview,
            imageCapture,
          )
      }
    }
    providerFuture.addListener(listener, executor)

    previewView.setOnTouchListener { view, event ->
      when (event.action) {
        MotionEvent.ACTION_DOWN -> true
        MotionEvent.ACTION_UP -> {
          view.performClick()
          val camera = activeCamera ?: return@setOnTouchListener false
          val point = previewView.meteringPointFactory.createPoint(event.x, event.y)
          val action =
            FocusMeteringAction.Builder(
                point,
                FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE,
              )
              .setAutoCancelDuration(3, TimeUnit.SECONDS)
              .build()
          runCatching { camera.cameraControl.startFocusAndMetering(action) }
          onTapToFocus(Offset(event.x, event.y))
          true
        }
        else -> false
      }
    }

    onDispose {
      previewView.setOnTouchListener(null)
      activeCamera = null
      cameraProvider?.unbindAll()
      cameraProvider = null
    }
  }

  AndroidView(
    factory = { previewView },
    modifier = modifier,
  )
}

@Composable
private fun PageFramingGuideOverlay(
  guideColor: Color,
  focusPoint: Offset? = null,
  modifier: Modifier = Modifier,
) {
  Canvas(modifier = modifier) {
    val left = size.width * CROP_LEFT_FRACTION
    val top = size.height * CROP_TOP_FRACTION
    val frameWidth = size.width * CROP_WIDTH_FRACTION
    val frameHeight = size.height * CROP_HEIGHT_FRACTION

    drawRect(
      color = guideColor.copy(alpha = 0.65f),
      topLeft = Offset(left, top),
      size = Size(frameWidth, frameHeight),
      style = Stroke(width = 2.dp.toPx()),
    )

    if (focusPoint != null) {
      drawCircle(
        color = guideColor.copy(alpha = 0.9f),
        radius = 28.dp.toPx(),
        center = focusPoint,
        style = Stroke(width = 2.dp.toPx()),
      )
    }
  }
}

@Composable
private fun CameraPermissionRationale(
  onGrantPermission: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Column(
    modifier = modifier.padding(32.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    Icon(
      imageVector = Icons.Rounded.CameraAlt,
      contentDescription = null,
      tint = MaterialTheme.colorScheme.primary,
      modifier = Modifier.size(48.dp),
    )
    Text(
      text = stringResource(R.string.camera_permission_title),
      style = MaterialTheme.typography.titleLarge,
      textAlign = TextAlign.Center,
    )
    Text(
      text = stringResource(R.string.camera_permission_rationale),
      style = MaterialTheme.typography.bodyLarge,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      textAlign = TextAlign.Center,
    )
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
      Button(
        onClick = onGrantPermission,
        modifier = Modifier.heightIn(min = 52.dp).testTag("grant_camera_permission_button"),
      ) {
        Text(text = stringResource(R.string.grant_camera_permission))
      }
    }
  }
}

private suspend fun processCapturedImage(
  imageProxy: ImageProxy,
  ocrExtractor: OcrPageExtractor,
  script: OcrPageExtractor.OcrScript,
): String {
  var rawBitmap: Bitmap? = null
  var rotatedBitmap: Bitmap? = null
  var croppedBitmap: Bitmap? = null

  try {
    val rotation = imageProxy.imageInfo.rotationDegrees
    rawBitmap = imageProxy.toBitmap()
    val rawInputW = rawBitmap.width
    val rawInputH = rawBitmap.height
    imageProxy.close()

    val orientedBitmap =
      if (rotation != 0) {
        val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
        Bitmap.createBitmap(rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, matrix, true)
          .also {
            rotatedBitmap = it
            rawBitmap.recycle()
            rawBitmap = null
          }
      } else {
        rawBitmap
      }

    croppedBitmap = cropAndBoundForOcr(orientedBitmap)
    if (croppedBitmap !== orientedBitmap) {
      orientedBitmap.recycle()
      if (orientedBitmap === rotatedBitmap) rotatedBitmap = null
      if (orientedBitmap === rawBitmap) rawBitmap = null
    }

    val rawText =
      ocrExtractor.extractTextFromBitmap(
        bitmap = croppedBitmap,
        rotationDegrees = 0,
        script = script,
        traceSource = "CAMERA",
        inputWidth = rawInputW,
        inputHeight = rawInputH,
        originalRotationDegrees = rotation,
      )
    return OcrPageExtractor.cleanOcrText(rawText)
  } finally {
    imageProxy.close()
    croppedBitmap?.takeIf { !it.isRecycled }?.recycle()
    rotatedBitmap?.takeIf { !it.isRecycled }?.recycle()
    rawBitmap?.takeIf { !it.isRecycled }?.recycle()
  }
}

private fun cropAndBoundForOcr(source: Bitmap): Bitmap {
  val cropX = (source.width * CROP_LEFT_FRACTION).toInt().coerceIn(0, source.width - 1)
  val cropY = (source.height * CROP_TOP_FRACTION).toInt().coerceIn(0, source.height - 1)
  val cropW = (source.width * CROP_WIDTH_FRACTION).toInt().coerceIn(1, source.width - cropX)
  val cropH = (source.height * CROP_HEIGHT_FRACTION).toInt().coerceIn(1, source.height - cropY)

  val cropped = Bitmap.createBitmap(source, cropX, cropY, cropW, cropH)
  val maxDim = maxOf(cropped.width, cropped.height)
  if (maxDim <= MAX_OCR_BITMAP_DIM) return cropped

  val scale = MAX_OCR_BITMAP_DIM.toFloat() / maxDim.toFloat()
  val targetW = (cropped.width * scale).toInt().coerceAtLeast(1)
  val targetH = (cropped.height * scale).toInt().coerceAtLeast(1)
  val scaled = Bitmap.createScaledBitmap(cropped, targetW, targetH, true)
  if (scaled !== cropped) {
    cropped.recycle()
  }
  return scaled
}
