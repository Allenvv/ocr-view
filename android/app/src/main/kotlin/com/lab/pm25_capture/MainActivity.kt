package com.lab.pm25_capture

import android.Manifest
import android.content.Intent
import java.io.File
import android.content.pm.PackageManager
import android.os.StatFs
import android.os.SystemClock
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import org.json.JSONArray
import android.util.Log
import android.util.Size
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import android.util.Rational
import android.content.res.Configuration
import android.view.Surface
import android.view.OrientationEventListener
import androidx.core.content.ContextCompat
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import io.flutter.view.TextureRegistry
import java.util.concurrent.Executors

@ExperimentalCamera2Interop
class MainActivity : FlutterActivity() {
    private var channel: MethodChannel? = null
    private var provider: ProcessCameraProvider? = null
    private var boundCamera: Camera? = null
    private var texture: TextureRegistry.SurfaceTextureEntry? = null
    private var pending: MethodChannel.Result? = null
    private val evidence by lazy { FieldEvidence(File(filesDir,"field-evidence")) }
    private var pendingZip: Pair<String, MethodChannel.Result>? = null
    private data class RowLock(val outer:Map<*,*>, val inner:Map<String,Any>, val lock:RowPose.Lock, var misses:Int=0)
    // Only modified by the OCR worker; session/pose/viewport isolate the cache.
    private var rowGeometry: List<Long> = emptyList()
    private val nextLocate = mutableMapOf<String,Long>()
    private val searchOffset = mutableMapOf<String,Int>()
    private data class IntegerLock(val outer:Map<*,*>,val fit:IntegerRow.Fit,var inner:Map<String,Any>,var misses:Int=0)
    private val integers = mutableMapOf<String,IntegerLock>()
    private fun ledThree(roi:Map<*,*>) = roi["readMode"]=="ledThree"
    private fun autoInteger(roi:Map<*,*>) = roi["readMode"]=="autoInteger" || ledThree(roi)
    private fun fixedThree(roi:Map<*,*>) = !autoInteger(roi) && roi["screen3"]!=false
    private val rows = mutableMapOf<String,RowLock>()

    @Deprecated("Android document picker callback")
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if (requestCode != 4518) return
        val (key,result)=pendingZip ?: return
        val uri=data?.data
        if (resultCode != RESULT_OK || uri == null) { pendingZip=null; result.success(false); return }
        evidence.export(key,{ contentResolver.openOutputStream(uri,"w") }) { error ->
            runOnUiThread {
                pendingZip=null
                if (error == null) result.success(true) else result.error("zip_failed",error.message,null)
            }
        }
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val analysisWorker = Executors.newSingleThreadExecutor { task ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            task.run()
        }, "pm25-preview")
    }
    private val handler by lazy { android.os.Handler(mainLooper) }
    @Volatile private var af: Int? = null
    @Volatile private var ae: Int? = null
    private data class Shutter(val exposureNs: Long, val iso: Int)
    private data class LockedCapture(val timestamp: Long, val shutter: Shutter, val aeMode: Int?) {
        val manual get() = aeMode == CaptureResult.CONTROL_AE_MODE_OFF
    }
    private data class ShutterLimits(val steps: List<Long>, val minIso: Int, val maxIso: Int)
    private var shutterLimits: ShutterLimits? = null
    @Volatile private var sensorExposure: LockedCapture? = null
    @Volatile private var manualShutter: Long? = null
    private var automaticExposure: Shutter? = null
    @Volatile private var heldFocus: Pair<Double, Double>? = null
    @Volatile private var reportedLockedCapture: LockedCapture? = null
    @Volatile private var verifiedShutter: Shutter? = null
    @Volatile private var tuned = false
    private var tuning = false
    private var tuneGeneration = 0
    private val locked get() = tuned && verifiedShutter != null && verifiedShutter == reportedLockedCapture?.shutter &&
        af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED &&
        (if (manualShutter != null) reportedLockedCapture?.manual == true else ae == CaptureResult.CONTROL_AE_STATE_LOCKED)
    private val profiles by lazy {
        runCatching { JSONArray(assets.open("accepted-profiles.json").bufferedReader().use { it.readText() }) }.getOrElse { JSONArray() }
    }
    private fun capacities(): Map<String, Int> {
        val frame = latest ?: return emptyMap()
        val current = if (modelAvailable) model ?: return emptyMap() else return emptyMap()
        val cameraId = activeLens?.key ?: return emptyMap()
        val capacities = mutableMapOf<String, Int>()
        for (i in 0 until profiles.length()) {
            val item = profiles.optJSONObject(i) ?: continue
            if (item.optString("fingerprint") != android.os.Build.FINGERPRINT ||
                item.optString("cameraId") != cameraId || item.optString("modelSha256") != current.sha256 ||
                item.optString("runtimeVersion") != "1.22.0" ||
                item.optString("ocrPipeline") != SCREEN_PIPELINE ||
                item.optInt("width") != frame.uprightWidth || item.optInt("height") != frame.uprightHeight) continue
            val period = item.optInt("periodMs")
            val count = item.optInt("roiCount")
            if (period in listOf(1000, 2000, 5000) && count in 1..8) capacities["$period:$count"] = count
        }
        return capacities
    }
    private fun storageReady() = runCatching { StatFs(filesDir.absolutePath).availableBytes >= 100L * 1024 * 1024 }.getOrDefault(false)
    private fun freshFrame() = frameMs > 0 && SystemClock.elapsedRealtime() - frameMs < 1500

    // The Camera2 callback can run independently from the ImageAnalysis executor.
    private val frameExposure = java.util.LinkedHashMap<Long, Map<String, Any?>>()
    private var lastSampleSensorNs = Long.MIN_VALUE
    @Volatile private var zoomBarrierNs = 0L
    @Volatile private var zoomInFlight = false
    @Volatile private var pose: Int? = null
    @Volatile private var canonicalRotation = Surface.ROTATION_0
    @Volatile private var poseEpoch = 0L
    @Volatile private var poseChangedNs = 0L
    private val orientationListener by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(degrees: Int) {
                if (degrees == ORIENTATION_UNKNOWN) return
                val quadrant = ((degrees + 45) / 90) % 4
                val distance = (degrees - quadrant * 90 + 360) % 360
                if (pose != null && distance in 31..329) return
                val next = when (quadrant) {
                    1 -> Surface.ROTATION_270
                    2 -> Surface.ROTATION_180
                    3 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                if (next != pose) {
                    pose = next
                    poseChangedNs = SystemClock.elapsedRealtimeNanos()
                    poseEpoch++
                }
            }
        }
    }
    override fun onResume() {
        super.onResume()
        // A translucent dialog / document picker does not change the viewport.
        // Require a new frame, but keep the last orientation and the camera controls.
        poseChangedNs = SystemClock.elapsedRealtimeNanos()
        if (orientationListener.canDetectOrientation()) orientationListener.enable()
    }
    override fun onPause() {
        orientationListener.disable()
        super.onPause()
    }

    @Volatile private var frameMs = 0L
    @Volatile private var previewFps = 0.0
    private var fixed30Requested = false
    @Volatile private var fixed30Reported = false
    private var lenses = listOf<OpticalLens>()
    private val unavailableLenses = mutableSetOf<String>()
    private var activeLens: OpticalLens? = null
    private var adjustingCamera = false
    private var captureFrozen = false
    @Volatile private var antiBanding: Int? = null
    private var antiBandingModes: List<Int> = emptyList()
    private var requestedAntiBanding: Int? = null
    private var raster: PreviewRaster? = null
    private var analysisUseCase: ImageAnalysis? = null
    private var detail = "尚未打开后置相机"
    @Volatile private var generation = 0
    @Volatile private var latest: LumaFrame? = null
    @Volatile private var modelLoading = false
    @Volatile private var modelProblem: String? = null
    @Volatile private var model: RecModel? = null
    @Volatile private var modelInitializationMs: Long? = null
    private val modelAvailable get() = model != null
    private var probeRunning = false

    // The home screen and historical records do not need to initialize native OCR.
    private fun loadModelForCapture() {
        if (modelLoading || modelAvailable) return
        modelProblem = null
        modelLoading = true
        worker.execute {
            val started = SystemClock.elapsedRealtime()
            try {
                val loaded = RecModel(assets)
                modelInitializationMs = SystemClock.elapsedRealtime() - started
                model = loaded
            } catch (e: Exception) {
                reportModelLoadFailure(e)
            } catch (e: LinkageError) {
                reportModelLoadFailure(e)
            } finally {
                modelLoading = false
            }
        }
    }

    private fun reportModelLoadFailure(error: Throwable) {
        Log.e("PM25-REC", "Bundled offline model initialization failed", error)
        modelProblem = "${error.javaClass.simpleName}：${error.message ?: "初始化失败"}"
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        channel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "pm25_capture/camera")
        channel?.setMethodCallHandler { call, result ->
            when (call.method) {
                "open" -> {
                    if (pending != null) result.error("busy", "相机正在打开", null)
                    else {
                        pending = result
                        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                            requestPermissions(arrayOf(Manifest.permission.CAMERA), 41)
                        } else openCamera(flutterEngine.renderer)
                    }
                }
                "state" -> result.success(report())
                "switchLens" -> {
                    val key = call.argument<String>("id")
                    val lens = lenses.firstOrNull { it.key == key && key !in unavailableLenses }
                    when {
                        pending != null || tuning || adjustingCamera || zoomInFlight || captureFrozen || locked -> result.error("busy", "采集或调整期间不能切换镜头", null)
                        lens == null || boundCamera == null -> result.error("lens_unavailable", "该光学镜头不可用", null)
                        activeLens?.key == key -> result.success(report())
                        else -> {
                            val previous = activeLens
                            Log.i("PM25Camera", "${android.os.Build.MODEL}: ${previous?.key} -> ${lens.key}, before: $detail")
                            closeCamera()
                            pending = result
                            openCamera(flutterEngine.renderer, lens, previous)
                        }
                    }
                }
                "zoom" -> zoomCamera(call.arguments as? Map<*, *>, result)
                "focusAt" -> adjustCamera(call.arguments as? Map<*, *>, false, result)
                "shutter" -> adjustShutter(call.arguments as? Map<*, *>, result)
                "exposure" -> adjustCamera(call.arguments as? Map<*, *>, true, result)
                "antiBanding" -> adjustCamera(call.arguments as? Map<*, *>, false, result, antiBandingOnly=true)
                "tune" -> tune(call.arguments as? Map<*, *>, result)
                "prepareRows" -> prepareRows(call.arguments as? Map<*,*>,result)
                "evidenceDir" -> runCatching { evidence.directory(call.arguments as String).absolutePath }
                    .onSuccess { result.success(it) }.onFailure { result.error("evidence_dir",it.message,null) }
                "evidenceDelete" -> runCatching { evidence.delete(call.arguments as String); true }
                    .onSuccess { result.success(it) }.onFailure { result.error("evidence_delete",it.message,null) }
                "evidenceExport" -> {
                    if (pendingZip != null) result.error("zip_busy","已在导出",null) else {
                        runCatching {
                            val key=call.argument<String>("key")!!
                            evidence.directory(key)
                            pendingZip=key to result
                            @Suppress("DEPRECATION")
                            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE); type="application/zip"
                                putExtra(Intent.EXTRA_TITLE,call.argument<String>("name") ?: "PM25-field.zip")
                            },4518)
                        }.onFailure { pendingZip=null; result.error("zip_picker",it.message,null) }
                    }
                }
                "qualitySample" -> qualitySample(call.arguments as? Map<*, *>, result)
                "probe" -> {
                    val roi = call.arguments as? Map<*,*>
                    val frame = latest
                    if (!modelAvailable || roi == null || frame == null || !recentForOcr(frame))
                        result.error("probe_unavailable", modelProblem ?: "没有可供识别的新鲜帧或模型", null)
                    else if (probeRunning) result.error("busy", "识别测试运行中", null)
                    else {
                        probeRunning = true
                        val turns = currentOcrTurns()
                        worker.execute {
                            val reading = model?.recognize(frame, roi, turns)
                            runOnUiThread { probeRunning = false; result.success(reading) }
                        }
                    }
                }
                "sample" -> sample(call.arguments as? Map<*, *>, result)
                "close" -> { closeCamera(); result.success(null) }
                else -> result.notImplemented()
            }
        }
    }

    private fun report(): Map<String, Any?> {
        val storage = storageReady()
        val capacities = capacities()
        // The texture and ROI coordinates stay in the fixed portrait view.
        // The physical orientation only corrects the OCR raster.
        val cameraInfo = boundCamera?.cameraInfo
        val turns = currentOcrTurns()
        val frame = latest
        val canonicalWidth = frame?.uprightWidth ?: 9
        val canonicalHeight = frame?.uprightHeight ?: 16
        val exchange = frame != null && (frame.rotation / 90 % 2 != 0)
        val exposure = boundCamera?.cameraInfo?.exposureState
        val zoom = cameraInfo?.zoomState?.value
        return mapOf("zoomRatio" to zoom?.zoomRatio, "minZoom" to zoom?.minZoomRatio, "maxZoom" to zoom?.maxZoomRatio,
            "textureId" to if (frame != null) texture?.id() else null,
            "width" to canonicalWidth, "height" to canonicalHeight,
            "turns" to 0, "ocrTurns" to turns, "analysisGeometry" to frame?.let { geometry(generation,poseEpoch,it,turns).joinToString(":") }, "bufferTurns" to 0, "viewportSchemaVersion" to 2,
            "analysisOutputWidth" to frame?.let { if (exchange) it.sourceHeight else it.sourceWidth },
            "analysisOutputHeight" to frame?.let { if (exchange) it.sourceWidth else it.sourceHeight },
            "previewWidth" to frame?.let { canonicalWidth },
            "previewHeight" to frame?.let { canonicalHeight },
            "previewFps" to previewFps, "antiBanding" to antiBanding,
            "antiBandingModes" to antiBandingModes, "requestedAntiBanding" to requestedAntiBanding,
            "fixed30Requested" to fixed30Requested, "fixed30Reported" to fixed30Reported,
            "lensId" to activeLens?.key,
            "viewportVersion" to poseEpoch, "displayTurns" to 0, "newFrameConfirmed" to (latest?.let(::confirmedFrame)==true),
            "lenses" to lenses.filterNot { it.key in unavailableLenses }.map { mapOf("id" to it.key, "mm" to it.equivalent) },
            "adjustSupported" to (boundCamera != null && freshFrame()),
            "aeLockSupported" to (cameraInfo?.let { Camera2CameraInfo.from(it).getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) } == true),
            "exposureMin" to exposure?.takeIf { it.isExposureCompensationSupported }?.exposureCompensationRange?.lower,
            "exposureMax" to exposure?.takeIf { it.isExposureCompensationSupported }?.exposureCompensationRange?.upper,
            "exposureIndex" to exposure?.exposureCompensationIndex,
            "exposureStep" to exposure?.exposureCompensationStep?.toDouble(),
            "modelAvailable" to modelAvailable, "modelLoading" to modelLoading, "modelProblem" to modelProblem, "modelInitializationMs" to modelInitializationMs,
            "ocrPipeline" to SCREEN_PIPELINE, "modelVersion" to model?.version, "modelSha256" to model?.sha256, "dictionarySha256" to model?.dictionarySha256, "runtimeVersion" to "1.22.0",
            "sessionId" to generation, "afState" to af, "aeState" to ae, "locked" to locked,
            "lockedExposureNs" to verifiedShutter?.takeIf { locked }?.exposureNs,
            "lockedIso" to verifiedShutter?.takeIf { locked }?.iso,
            "shutterStepsNs" to shutterLimits?.steps?.takeIf { sensorExposure?.aeMode!=null }, "manualShutterNs" to manualShutter,
            "appliedShutterNs" to sensorExposure?.takeIf { it.manual==(manualShutter!=null) }?.shutter?.exposureNs,
            "focusHoldX" to heldFocus?.first, "focusHoldY" to heldFocus?.second,
            "focusHeld" to (heldFocus!=null && af==CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED),
            "cameraId" to activeLens?.key,
            "fingerprint" to android.os.Build.FINGERPRINT, "analysisWidth" to latest?.uprightWidth, "analysisHeight" to latest?.uprightHeight,
            "platform" to "Android CameraX", "device" to android.os.Build.MODEL,
            "framesReady" to (freshFrame() && frame?.let(::confirmedFrame) == true),
            "storageReady" to storage, "validated" to capacities.isNotEmpty(), "ready" to locked, "profiles" to capacities,
            "periods" to capacities.keys.map { it.substringBefore(':').toInt() }.distinct(), "tuneSupported" to (boundCamera != null), "probeSupported" to modelAvailable, "message" to detail)
    }

    private fun finishOpen() { pending?.success(report()); pending = null }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != 41 || pending == null) return
        val renderer = flutterEngine?.renderer
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED && renderer != null) openCamera(renderer)
        else { detail = "相机权限未授权"; finishOpen() }
    }

    private fun openCamera(registry: TextureRegistry, lens: OpticalLens? = null, rollback: OpticalLens? = null, warning: String? = null) {
        loadModelForCapture()
        val token = ++generation
        val future = ProcessCameraProvider.getInstance(this)
        val main = ContextCompat.getMainExecutor(this)
        future.addListener({
            if (generation != token || pending == null) return@addListener
            try {
                val cameras = future.get().also { provider = it }
                val default = CameraSelector.DEFAULT_BACK_CAMERA
                require(cameras.hasCamera(default)) { "未找到后置相机" }
                val defaultId = Camera2CameraInfo.from(cameras.getCameraInfo(default)).cameraId
                if (lens == null) {
                    unavailableLenses.clear()
                    lenses = rearLenses(this, cameras, defaultId)
                }
                val target = lens ?: requireNotNull(lenses.firstOrNull { it.key == defaultId })
                val selector = if (lens == null) default else target.selector()
                activeLens = target
                // A single analysis image owns RGB preview, OCR and metering coordinates.
                val entry = registry.createSurfaceTexture().also { texture = it }
                val renderer = PreviewRaster(entry).also { raster = it }
                val display = displayRotation()
                val sideways = display == Surface.ROTATION_90 || display == Surface.ROTATION_270
                val naturalLandscape = (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) != sideways
                val ratio = Rational(9, 16)
                val rotation = if (naturalLandscape) Surface.ROTATION_90 else Surface.ROTATION_0
                canonicalRotation = rotation
                val cameraInfo = cameras.getCameraInfo(selector)
                val resolution = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(ResolutionStrategy(Size(1920, 1080), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                    .build()
                val builder = ImageAnalysis.Builder().setResolutionSelector(resolution).setTargetRotation(rotation)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                val interop = Camera2Interop.Extender(builder)
                val controls = Camera2CameraInfo.from(cameraInfo)
                if (target.physical != null && android.os.Build.VERSION.SDK_INT >= 28) {
                    interop.setPhysicalCameraId(target.physical)
                }
                val fixed30 = android.util.Range(30, 30)
                val streamCharacteristics = if (target.physical == null) null else
                    (getSystemService(CAMERA_SERVICE) as android.hardware.camera2.CameraManager).getCameraCharacteristics(target.physical)
                val realtimeSensor = (streamCharacteristics?.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
                    ?: controls.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)) ==
                    CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
                val modes = streamCharacteristics?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    ?: controls.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                fixed30Requested = modes?.contains(fixed30) == true
                if (fixed30Requested) interop.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fixed30)
                val sensor = streamCharacteristics ?: runCatching {
                    (getSystemService(CAMERA_SERVICE) as android.hardware.camera2.CameraManager)
                        .getCameraCharacteristics(controls.cameraId)
                }.getOrNull()
                val durations = sensor?.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                val sensitivities = sensor?.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
                val manual = sensor?.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                    ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)==true
                shutterLimits = if(manual && durations!=null && sensitivities!=null) {
                    val steps=listOf(2.0,3.0,4.0,5.0,6.25,7.5,8.33,10.0,12.5,15.0,16.67,20.0,25.0,30.0)
                        .map { (it*1_000_000).toLong() }.filter { durations.contains(it) }
                    if(steps.size>=2) ShutterLimits(steps,sensitivities.lower,sensitivities.upper) else null
                } else null
                val physicalConfirmed = java.util.concurrent.atomic.AtomicBoolean(target.physical == null)
                val logicalModes=controls.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES)
                val physicalModes=streamCharacteristics?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES)
                antiBandingModes=logicalModes?.filter { mode -> physicalModes==null || mode in physicalModes }.orEmpty()
                requestedAntiBanding=CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO.takeIf { it in antiBandingModes }
                requestedAntiBanding?.let { interop.setCaptureRequestOption(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,it) }
                interop.setSessionCaptureCallback(object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                        if (generation != token) return
                        @Suppress("DEPRECATION")
                        val metadata = if (target.physical != null && android.os.Build.VERSION.SDK_INT >= 28) {
                            (result.physicalCameraResults[target.physical] ?: return).also { physicalConfirmed.set(true) }
                        } else result
                        metadata.get(CaptureResult.SENSOR_TIMESTAMP)?.let { time ->
                            synchronized(frameExposure) {
                                if (generation != token) return
                                frameExposure[time] = mapOf(
                                    "exposureNs" to metadata.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                                    "iso" to metadata.get(CaptureResult.SENSOR_SENSITIVITY),
                                    "aeMode" to metadata.get(CaptureResult.CONTROL_AE_MODE),
                                    "requestedShutterNs" to manualShutter,
                                    "exposureIndex" to metadata.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION),
                                    "requestedAntiBanding" to request.get(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE),
                                    "antiBanding" to metadata.get(CaptureResult.CONTROL_AE_ANTIBANDING_MODE))
                                if (frameExposure.size > 45) frameExposure.remove(frameExposure.keys.first())
                            }
                        }
                        fixed30Reported = request.get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE) == fixed30
                        antiBanding = metadata.get(CaptureResult.CONTROL_AE_ANTIBANDING_MODE)
                        af = metadata.get(CaptureResult.CONTROL_AF_STATE)
                        ae = metadata.get(CaptureResult.CONTROL_AE_STATE)
                        val time=metadata.get(CaptureResult.SENSOR_TIMESTAMP)
                        val exposure=metadata.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                        val iso=metadata.get(CaptureResult.SENSOR_SENSITIVITY)
                        val aeMode=metadata.get(CaptureResult.CONTROL_AE_MODE)
                        val observed=if(time!=null && exposure!=null && exposure>0 && iso!=null && iso>0)
                            LockedCapture(time,Shutter(exposure,iso),aeMode) else null
                        sensorExposure=observed
                        val requestShutter=manualShutter
                        reportedLockedCapture=observed?.takeIf {
                            af==CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED &&
                                (if (requestShutter!=null) it.manual && matchesShutter(it.shutter,requestShutter) else
                                    !it.manual && ae==CaptureResult.CONTROL_AE_STATE_LOCKED)
                        }
                        if (tuned && !locked) tuned = false
                    }
                })
                val analysis = builder.build().also { analysisUseCase = it }
                var fpsStart = 0L
                var painted = 0
                var previewFailed = false
                var firstFrame = true
                analysis.setAnalyzer(analysisWorker) { proxy ->
                    try {
                        val received = SystemClock.elapsedRealtimeNanos()
                        if (generation == token && !previewFailed && physicalConfirmed.get()) {
                            val frame = LumaFrame.from(proxy, System.currentTimeMillis(), received, realtimeSensor)
                            renderer.draw(frame)
                            if (generation == token) {
                                val barrier = zoomBarrierNs
                                if (!zoomInFlight && frame.receivedNs > barrier &&
                                    (!realtimeSensor || frame.sensorTimeNs > barrier)) latest = frame
                                val done = SystemClock.elapsedRealtime()
                                frameMs = done
                                if (fpsStart == 0L) fpsStart = done
                                else {
                                    painted++
                                    if (done - fpsStart >= 1000L) {
                                        previewFps = painted * 1000.0 / (done - fpsStart)
                                        painted = 0
                                        fpsStart = done
                                    }
                                }
                                if (firstFrame) {
                                    firstFrame = false
                                    if (rollback != null || warning != null) main.execute {
                                        if (generation == token) {
                                            if (warning != null) detail = "$warning；已恢复原镜头"
                                            Log.i("PM25Camera", "${android.os.Build.MODEL}: ${target.key} frame confirmed; $detail")
                                            finishOpen()
                                        }
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        previewFailed = true
                        if (generation == token) main.execute {
                            if (generation == token) detail = "相机画面处理失败：${e.message}"
                        }
                    } finally { proxy.close() }
                }
                val viewPort = ViewPort.Builder(ratio, rotation).setScaleType(ViewPort.FILL_CENTER).build()
                val group = UseCaseGroup.Builder().setViewPort(viewPort).addUseCase(analysis).build()
                val camera = cameras.bindToLifecycle(this,selector,group)
                boundCamera = camera
                camera.cameraInfo.cameraState.observe(this) { state ->
                    if (generation == token && state.error != null) detail = "CameraX 相机错误：${state.error?.code}"
                    else if (generation == token && state.type == CameraState.Type.OPEN && warning == null) detail = "后置相机已连接"
                }
                detail = warning ?: "后置相机已连接"
                if (rollback == null && warning == null) finishOpen()
                else handler.postDelayed({
                    if (generation == token && pending != null && rollback == null) {
                        detail = "$warning；恢复失败：未收到可确认的画面，请重连相机"
                        Log.w("PM25Camera", "${android.os.Build.MODEL}: ${target.key}: $detail")
                        closeCamera(resetDetail = false)
                    } else if (generation == token && pending != null && rollback != null) {
                        val cause = detail.takeUnless { it == "后置相机已连接" } ?: "未收到可确认的画面"
                        Log.w("PM25Camera", "${android.os.Build.MODEL}: ${target.key}: $cause; restoring ${rollback.key}")
                        unavailableLenses.add(target.key)
                        val reply = pending
                        pending = null
                        closeCamera()
                        pending = reply
                        openCamera(registry, rollback, warning = "新镜头不可用：$cause")
                    }
                }, 4500)
            } catch (e: Exception) {
                detail = "相机启动失败：${e.message}"
                if (rollback != null && lens != null) {
                    Log.w("PM25Camera", "${android.os.Build.MODEL}: ${lens.key} failed, restoring ${rollback.key}", e)
                    unavailableLenses.add(lens.key)
                    val reply = pending
                    pending = null
                    closeCamera()
                    pending = reply
                    openCamera(registry, rollback, warning = "新镜头启动失败：${e.message}")
                } else {
                    if (warning != null) detail = "$warning；恢复原镜头失败：${e.message}，请重连相机"
                    Log.w("PM25Camera", "${android.os.Build.MODEL}: $detail", e)
                    closeCamera(resetDetail = false)
                }
            }
        },main)
    }

    @Suppress("DEPRECATION")
    private fun meteringAction(u: Double, v: Double, hold: Boolean, focusOnly: Boolean=false): FocusMeteringAction {
        require(u in 0.0..1.0 && v in 0.0..1.0) { "对焦点越界" }
        val frame = requireNotNull(latest) { "相机还没有可用图像" }
        val point = SurfaceOrientedMeteringPointFactory(1f, 1f, requireNotNull(analysisUseCase))
            .createPoint(frame.fullFrameX(u, v).toFloat(), frame.fullFrameY(u, v).toFloat())
        return FocusMeteringAction.Builder(point, if(focusOnly) FocusMeteringAction.FLAG_AF else FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .apply { if (hold) disableAutoCancel() }.build()
    }

    private fun matchesShutter(shutter:Shutter, requested:Long) =
        kotlin.math.abs(shutter.exposureNs-requested)<=maxOf(150_000L,requested/25)

    /** Camera preview applies a real shutter, not an EV adjustment or an OCR post-filter. */
    private fun adjustShutter(args:Map<*,*>?,result:MethodChannel.Result) {
        val camera=boundCamera
        val limits=shutterLimits
        val before=sensorExposure
        if(camera==null || limits==null || before==null || args?.get("sessionId")!=generation || !freshFrame()) {
            result.error("shutter_unavailable","此镜头尚未就绪或不支持手动快门",null); return
        }
        if(captureFrozen || tuning || adjustingCamera || zoomInFlight || probeRunning) {
            result.error("busy","请等待相机完成当前操作",null); return
        }
        val requested=(args["exposureNs"] as? Number)?.toLong()
        if(requested!=null && requested !in limits.steps) { result.error("shutter_range","快门档位无效",null); return }
        val token=generation
        val executor=ContextCompat.getMainExecutor(this)
        val control=Camera2CameraControl.from(camera.cameraControl)
        val previous=manualShutter
        // Keep one brightness reference throughout the sweep; ISO cannot walk at each step.
        val reference=automaticExposure ?: before.shutter
        fun request(ns:Long?) = control.setCaptureRequestOptions(CaptureRequestOptions.Builder()
            .apply { requestedAntiBanding?.let { setCaptureRequestOption(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,it) } }
            .setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK,false)
            .setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE,
                if(ns==null) CaptureRequest.CONTROL_AE_MODE_ON else CaptureRequest.CONTROL_AE_MODE_OFF)
            .apply { if(ns!=null) {
                setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME,ns)
                setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY,
                    (reference.exposureNs*reference.iso.toDouble()/ns).toInt().coerceIn(limits.minIso,limits.maxIso))
            } }.build())
        adjustingCamera=true
        tuned=false
        verifiedShutter=null
        fun apply(ns:Long?, done:(Boolean)->Unit) {
            val prior=sensorExposure?.timestamp ?: before.timestamp
            val future=runCatching { request(ns) }.getOrElse { done(false); return }
            future.addListener({
                if(token!=generation) result.error("camera_lost","相机会话已改变",null)
                else if(runCatching { future.get() }.isFailure) done(false)
                else {
                    val end=SystemClock.elapsedRealtime()+700
                    handler.post(object:Runnable {
                        override fun run() {
                            val now=sensorExposure
                            when {
                                token!=generation -> result.error("camera_lost","相机会话已改变",null)
                                now!=null && now.timestamp>prior &&
                                    (if(ns==null) now.aeMode==CaptureResult.CONTROL_AE_MODE_ON
                                     else now.manual && matchesShutter(now.shutter,ns)) -> done(true)
                                SystemClock.elapsedRealtime()>=end -> done(false)
                                else -> handler.postDelayed(this,25)
                            }
                        }
                    })
                }
            },executor)
        }
        apply(requested) { applied ->
            if(applied) {
                manualShutter=requested
                automaticExposure=if(requested==null) null else reference
                adjustingCamera=false
                result.success(report())
            } else apply(previous) { restored ->
                adjustingCamera=false
                if(!restored) closeCamera()
                result.error("shutter_failed",if(restored) "镜头未回报所选快门，已恢复原设置"
                    else "快门与回退均未获镜头确认；相机已关闭，请重新连接",null)
            }
        }
    }

    private fun adjustCamera(args: Map<*, *>?, exposureOnly: Boolean, result: MethodChannel.Result, antiBandingOnly:Boolean=false) {
        val camera = boundCamera
        if (camera == null || !freshFrame()) { result.error("not_ready", "相机未就绪", null); return }
        if (captureFrozen || tuning) { result.error("busy", "采集或锁定期间不能调整相机", null); return }
        if (adjustingCamera || zoomInFlight || probeRunning) { result.error("busy", "相机正在调整，请稍候", null); return }
        val token = generation
        val executor = ContextCompat.getMainExecutor(this)
        fun finish(message: String?) {
            if (token != generation) { result.error("camera_lost", "相机会话已改变", null); return }
            adjustingCamera = false
            if (message == null) result.success(report()) else result.error("camera_adjustment", message, null)
        }
        try {
            val index = if (exposureOnly) (args?.get("index") as? Int) else null
            val mode = if (antiBandingOnly) (args?.get("mode") as? Int) else null
            if(manualShutter!=null && (exposureOnly || antiBandingOnly)) {
                result.error("manual_shutter","请先恢复自动快门再调整曝光补偿或防条带",null); return
            }
            val point=if(exposureOnly || antiBandingOnly) null else
                (args?.get("u") as Number).toDouble() to (args["v"] as Number).toDouble()
            val action=point?.let { (u,v) -> meteringAction(u,v,true,focusOnly=true) }
            if (exposureOnly) {
                val state = camera.cameraInfo.exposureState
                require(state.isExposureCompensationSupported) { "此相机不支持曝光补偿" }
                require(index != null && state.exposureCompensationRange.contains(index)) { "曝光档位越界" }
            } else if (antiBandingOnly) {
                require(mode in antiBandingModes) { "当前镜头不支持该防条带模式" }
            } else require(camera.cameraInfo.isFocusMeteringSupported(requireNotNull(action))) { "此相机不支持点按对焦" }
            val wasTuned = ae==CaptureResult.CONTROL_AE_STATE_LOCKED && manualShutter==null
            tuned = false
            if(point!=null) heldFocus=null
            adjustingCamera = true
            val apply = {
                if (token != generation) finish("相机会话已改变")
                else if (exposureOnly) {
                    val future = camera.cameraControl.setExposureCompensationIndex(requireNotNull(index))
                    future.addListener({ finish(runCatching { future.get() }.exceptionOrNull()?.let { "曝光补偿未生效：${it.cause?.message ?: it.message}" }) }, executor)
                } else if (antiBandingOnly) {
                    val future=Camera2CameraControl.from(camera.cameraControl).addCaptureRequestOptions(
                        CaptureRequestOptions.Builder().setCaptureRequestOption(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,requireNotNull(mode)).build())
                    future.addListener({
                        val error=runCatching { future.get() }.exceptionOrNull()
                        if (token==generation && error==null) requestedAntiBanding=mode
                        finish(error?.let { "防条带模式未应用：${it.cause?.message ?: it.message}" })
                    },executor)
                } else {
                    val future = camera.cameraControl.startFocusAndMetering(requireNotNull(action))
                    future.addListener({
                        val success=runCatching { future.get().isFocusSuccessful }.getOrDefault(false)
                        if(token==generation && success) heldFocus=point
                        finish(if(success) null else "未确认对焦，请对准仪器后重试")
                    }, executor)
                }
            }
            if (wasTuned) {
                val future = Camera2CameraControl.from(camera.cameraControl).addCaptureRequestOptions(
                    CaptureRequestOptions.Builder().setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, false).build())
                future.addListener({ if (runCatching { future.get() }.isSuccess) apply() else finish("无法解除曝光锁定") }, executor)
            } else apply()
        } catch (e: Exception) { finish(e.message ?: "相机调整失败") }
    }

    private fun tune(roi: Map<*, *>?, result: MethodChannel.Result) {
        val camera = boundCamera
        if (camera == null || roi == null) { result.error("not_ready", "相机未就绪", null); return }
        try {
            if (tuning || adjustingCamera || zoomInFlight || captureFrozen) { result.error("busy", "相机正在调整或采集中", null); return }
            tuned = false
            verifiedShutter = null
            val info = Camera2CameraInfo.from(camera.cameraInfo)
            val manual=manualShutter!=null
            val selectedFocus=heldFocus
            var retainFocus=selectedFocus!=null && af==CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
            if (!manual && info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) != true) {
                detail = "相机不支持 AE 锁定"; result.success(report()); return
            }
            val action = meteringAction(
                selectedFocus?.first ?: ((roi["l"] as Number).toDouble() + (roi["r"] as Number).toDouble()) / 2,
                selectedFocus?.second ?: ((roi["t"] as Number).toDouble() + (roi["b"] as Number).toDouble()) / 2,
                true,focusOnly=manual || selectedFocus!=null)
            if (!retainFocus && !camera.cameraInfo.isFocusMeteringSupported(action)) {
                detail = "该相机不支持 ROI 点调焦/测光，真实采集仍禁用"
                result.success(report()); return
            }
            val token = generation
            val attempt = ++tuneGeneration
            val control = Camera2CameraControl.from(camera.cameraControl)
            val executor = ContextCompat.getMainExecutor(this)
            fun setAeLock(value: Boolean) = control.addCaptureRequestOptions(
                CaptureRequestOptions.Builder().setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, value).build())
            tuning = true
            val end = SystemClock.elapsedRealtime() + ((roi["timeoutMs"] as? Number)?.toLong() ?: 2000).coerceIn(1000, 5000)
            fun finish(success: Boolean, message: String) {
                if (token == generation && attempt == tuneGeneration) {
                    tuning = false
                    tuned = success
                    detail = message
                    if (!success) {
                        if(!manual) setAeLock(false)
                        if(selectedFocus==null) camera.cameraControl.cancelFocusAndMetering()
                    }
                }
                result.success(report())
            }
            var focusResult: androidx.camera.core.FocusMeteringResult? = null
            var focusFinished = false
            val requestTimestamp=sensorExposure?.timestamp ?: Long.MIN_VALUE
            var lockRequested = false
            var lastTimestamp = Long.MIN_VALUE
            var consecutive = 0
            var previous: Shutter? = null
            val verify = object : Runnable {
                override fun run() {
                    if (token != generation || attempt != tuneGeneration) { result.error("camera_lost", "相机会话已改变", null); return }
                    if(lockRequested) {
                        val capture=reportedLockedCapture
                        if(capture==null) { consecutive=0; previous=null }
                        else if(capture.timestamp>lastTimestamp && capture.timestamp>requestTimestamp) {
                            lastTimestamp=capture.timestamp
                            consecutive=if(capture.shutter==previous) consecutive+1 else 1
                            previous=capture.shutter
                            if(consecutive>=3) {
                                verifiedShutter=capture.shutter
                                finish(true, "${if(manual) "AF/手动曝光" else "AF/AE"} 已锁定；快门 ${capture.shutter.exposureNs/1_000_000.0} ms，ISO ${capture.shutter.iso}")
                                return
                            }
                        }
                    }
                    if (SystemClock.elapsedRealtime() >= end || (focusFinished && focusResult?.isFocusSuccessful != true)) {
                        finish(false, "未确认 AF/AE、快门和 ISO 稳定锁定，请重试"); return
                    }
                    if (!lockRequested && (retainFocus || focusResult?.isFocusSuccessful == true) &&
                        af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED &&
                        (manual || ae in listOf(CaptureResult.CONTROL_AE_STATE_CONVERGED,CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED))) {
                        lockRequested = true
                        lastTimestamp=reportedLockedCapture?.timestamp ?: Long.MIN_VALUE
                        if(!manual) setAeLock(true)
                    }
                    handler.postDelayed(this, 40)
                }
            }
            fun focusIfNeeded() {
                if(retainFocus && af==CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED) return
                retainFocus=false
                runCatching { camera.cameraControl.startFocusAndMetering(action) }.onSuccess { focus ->
                    focus.addListener({ focusResult=runCatching { focus.get() }.getOrNull(); focusFinished=true },executor)
                }.onFailure { focusFinished=true }
            }
            if(manual) focusIfNeeded() else {
                val unlock=setAeLock(false)
                unlock.addListener({
                    if(token==generation && attempt==tuneGeneration && tuning) {
                        runCatching { unlock.get() }.onSuccess { focusIfNeeded() }.onFailure { focusFinished=true }
                    }
                },executor)
            }
            handler.post(verify)
        } catch (e: Exception) { tuning = false; result.error("tune_failed", e.message, null) }
    }

    @Suppress("DEPRECATION")
    private fun displayRotation(): Int = windowManager.defaultDisplay.rotation

    private fun currentOcrTurns(): Int {
        val cameraInfo = boundCamera?.cameraInfo ?: return 0
        return Math.floorMod(cameraInfo.getSensorRotationDegrees(pose ?: canonicalRotation) -
            cameraInfo.getSensorRotationDegrees(canonicalRotation), 360) / 90
    }

    private fun recentForOcr(frame: LumaFrame): Boolean {
        val now = SystemClock.elapsedRealtimeNanos()
        return now - frame.receivedNs in 0L..500_000_000L &&
            (!frame.realtimeSensor || now - frame.sensorTimeNs in 0L..500_000_000L)
    }

    private fun diagnostics(frame: LumaFrame, turns: Int, sampledAt: Long): Map<String, Any?> {
        val exposure = synchronized(frameExposure) { frameExposure[frame.sensorTimeNs] } ?: emptyMap()
        return exposure + mapOf(
            "frameArrivalAgeMs" to (sampledAt - frame.receivedNs) / 1_000_000,
            "sensorAgeMs" to if (frame.realtimeSensor) (sampledAt - frame.sensorTimeNs) / 1_000_000 else null,
            "sensorTimestampNs" to frame.sensorTimeNs.toString(),
            "displayTurns" to 0, "ocrTurns" to turns, "analysisRotationDegrees" to frame.rotation, "canonicalWidth" to frame.uprightWidth, "canonicalHeight" to frame.uprightHeight)
    }

    private fun confirmedFrame(frame:LumaFrame):Boolean {
        val barrier=maxOf(zoomBarrierNs,poseChangedNs)
        return !zoomInFlight && recentForOcr(frame) && frame.receivedNs>=barrier &&
            (!frame.realtimeSensor || frame.sensorTimeNs>=barrier)
    }

    private fun viewportState():Map<String,Any?> = mapOf(
        "sessionId" to generation,"lensId" to activeLens?.key,"viewportVersion" to poseEpoch,
        "zoomRatio" to boundCamera?.cameraInfo?.zoomState?.value?.zoomRatio,
        "newFrameConfirmed" to (latest?.let(::confirmedFrame)==true),"displayTurns" to 0, "ocrTurns" to currentOcrTurns())

    private fun qualitySample(roi: Map<*, *>?, result: MethodChannel.Result) {
        val frame = latest
        val rec = model
        val before = viewportState()
        if (roi == null || roi["sessionId"] != generation || frame == null || rec == null || !confirmedFrame(frame) ||
            probeRunning || captureFrozen || tuning || adjustingCamera) {
            result.error("quality_sample_unavailable", "请等待当前操作结束并确认相机、ROI 和模型已就绪", null); return
        }
        val token = generation
        val turns = currentOcrTurns()
        val info = diagnostics(frame, turns, SystemClock.elapsedRealtimeNanos()) + mapOf(
            "deviceModel" to android.os.Build.MODEL, "lensId" to activeLens?.key,
            "zoomRatio" to boundCamera?.cameraInfo?.zoomState?.value?.zoomRatio, "locked" to locked)
        probeRunning = true
        worker.execute {
            val sample = runCatching {
                val pose=if(fixedThree(roi)) RowPose.locate(frame.screenPixels(roi,turns,160)) else null
                val integer=if(autoInteger(roi)) IntegerRow.probe(frame.screenPixels(roi,turns,160,exact=true),ledThree(roi)) else null
                val straight=integer?.crop() ?: pose?.let { it.image.crop(it.hit.box) }
                val quad=integer?.quad() ?: pose?.let { it.pose.quad(it.hit.box,it.image) }
                fun evaluate(enhanced: Boolean, corrected:ScreenPixels?=null): Map<String, Any> {
                    val start = SystemClock.elapsedRealtimeNanos()
                    val cpu = SystemClock.currentThreadTimeMillis()
                    val reading = rec.recognize(frame, roi, turns, enhanced, rectified=corrected)
                    return reading + mapOf("elapsedUs" to (SystemClock.elapsedRealtimeNanos() - start) / 1000,
                        "workerCpuMs" to SystemClock.currentThreadTimeMillis() - cpu)
                }
                val direct = evaluate(false)
                val reading = if(straight==null) direct else evaluate(false,if(ledThree(roi)) LedRow.recRaster(straight) else straight)
                val enhanced = evaluate(true)
                val png = frame.diagnosticCrop(roi, turns)
                reading + mapOf("image" to png, "frame" to info, "timestampMs" to frame.timestamp,
                    "outerOcr" to direct,"locationState" to if(quad!=null) "single_frame_probe" else "no_pose",
                    "angleDegrees" to (integer?.pose?.angle ?: pose?.pose?.angle),"sourceQuad" to quad?.let { innerRegion(roi,turns,it)["quad"] },
                    "bandBalance" to enhanced, "modelInitializationMs" to modelInitializationMs,
                    "modelSha256" to rec.sha256, "runtimeVersion" to "1.22.0")
            }
            runOnUiThread {
                probeRunning = false
                if (token != generation) result.error("camera_lost", "采集样本时相机会话已结束", null)
                else if (before["viewportVersion"] != poseEpoch || turns != currentOcrTurns())
                    result.error("viewport_changed", "截图期间视口发生变化，请重新截取", null)
                else sample.onSuccess { result.success(it + mapOf("viewportBefore" to before,"viewportAfter" to viewportState())) }.onFailure { result.error("quality_sample_failed", it.message, null) }
            }
        }
    }

    private fun zoomCamera(args: Map<*, *>?, result: MethodChannel.Result) {
        val camera = boundCamera
        val state = camera?.cameraInfo?.zoomState?.value
        val requested = (args?.get("ratio") as? Number)?.toFloat()
        if (camera == null || state == null || requested == null || !requested.isFinite() ||
            args?.get("sessionId") != generation || state.maxZoomRatio <= state.minZoomRatio) {
            result.error("zoom_unavailable", "当前相机不支持变焦或会话已失效", null); return
        }
        if (captureFrozen || locked || tuning || adjustingCamera || zoomInFlight || probeRunning) {
            result.error("zoom_busy", "调优或采集锁定期间不可变焦", null); return
        }
        val target = requested.coerceIn(state.minZoomRatio, state.maxZoomRatio)
        if (kotlin.math.abs(target - state.zoomRatio) < .005f) { result.success(report()); return }
        val token = generation
        val executor = ContextCompat.getMainExecutor(this)
        zoomInFlight = true
        latest = null
        val future = camera.cameraControl.setZoomRatio(target)
        fun finish() {
            zoomBarrierNs = SystemClock.elapsedRealtimeNanos()
            poseEpoch++
            zoomInFlight = false
        }
        future.addListener({
            if (generation != token) result.error("camera_lost", "变焦时相机会话已关闭", null)
            else runCatching { future.get() }.onSuccess {
                if(heldFocus!=null) {
                    heldFocus=null // The preview coordinate system changed; ask the user to pick again.
                    camera.cameraControl.cancelFocusAndMetering()
                }
                finish()
                result.success(report())
            }.onFailure { error ->
                Log.w("PM25Camera", "${android.os.Build.MODEL}: ${activeLens?.key} ${state.zoomRatio}x -> ${target}x", error)
                val restore = camera.cameraControl.setZoomRatio(state.zoomRatio)
                restore.addListener({
                    if (generation != token) result.error("camera_lost", "恢复时相机会话已关闭", null)
                    else {
                        val restored = runCatching { restore.get() }.isSuccess
                        finish()
                        Log.i("PM25Camera", "${android.os.Build.MODEL}: ${activeLens?.key} zoom recovery=$restored")
                        if (!restored) closeCamera()
                        result.error("zoom_failed", "变焦失败：${error.cause?.message ?: error.message}；${if (restored) "已恢复原倍率" else "恢复失败，请重连相机"}", null)
                    }
                }, executor)
            }
        }, executor)
    }

    private fun geometry(token:Int,epoch:Long,frame:LumaFrame,turns:Int) =
        listOf(token.toLong(),epoch,frame.width.toLong(),frame.height.toLong(),frame.left.toLong(),frame.top.toLong(),
            frame.sourceWidth.toLong(),frame.sourceHeight.toLong(),frame.rotation.toLong(),turns.toLong())

    private fun locateRows(frames:List<LumaFrame>,rois:List<Map<*,*>>,turns:Int,deadline:Long) {
        if (frames.size<2) return
        // Retry independently and rotate the order so a slow ROI cannot starve the others.
        val ordered=rois.sortedBy { nextLocate[it["deviceId"] as String] ?: 0L }
        for (outer in ordered) {
            val now=SystemClock.elapsedRealtime()
            if (now>=deadline) break
            val id=outer["deviceId"] as String
            val auto=autoInteger(outer)
            if ((!auto && !fixedThree(outer)) || rows[id]?.outer == outer || integers[id]?.outer == outer || now<(nextLocate[id] ?: 0)) continue
            rows.remove(id); integers.remove(id)
            nextLocate[id]=now+900
            val images=frames.map { it.screenPixels(outer,turns,160,exact=auto) }
            if(auto) {
                val angles=if(ledThree(outer)) LedRow.angles else IntegerRow.angles
                val offset=searchOffset[id] ?: 0
                val order=angles.drop(offset)+angles.take(offset)
                val within={ SystemClock.elapsedRealtime()<deadline }
                val fit=if(ledThree(outer)) IntegerRow.confirmLed(images,order,within) else IntegerRow.confirm(images,order,within)
                if(fit==null) {
                    searchOffset[id]=(offset+6)%angles.size
                    continue
                }
                searchOffset.remove(id)
                integers[id]=IntegerLock(outer,fit,innerRegion(outer,turns,fit.quad()))
                continue
            }
            val offset=searchOffset[id] ?: 0
            val angles=RowPose.angles.drop(offset)+RowPose.angles.take(offset)
            val lock=RowPose.confirm(images,angles) { SystemClock.elapsedRealtime()<deadline }
            if(lock==null) {
                searchOffset[id]=(offset+2)%angles.size
                continue
            }
            searchOffset.remove(id)
            rows[id]=RowLock(outer,innerRegion(outer,turns,lock.pose.quad(lock.box,images.first())),lock)
        }
    }

    private fun prepareRows(args:Map<*,*>?,result:MethodChannel.Result) {
        val first=latest
        val token=generation
        val epoch=poseEpoch
        val turns=currentOcrTurns()
        val barrier=maxOf(poseChangedNs,zoomBarrierNs,SystemClock.elapsedRealtimeNanos())
        val preview=args?.get("preview")==true
        val rois=(args?.get("rois") as? List<*>)?.mapNotNull { it as? Map<*,*> }.orEmpty()
        if (first==null || !confirmedFrame(first) || args?.get("sessionId")!=token || (!preview && !locked) ||
            captureFrozen || tuning || adjustingCamera || zoomInFlight || probeRunning || rois.size !in 1..8 || rois.any { it["deviceId"] !is String }) {
            result.error("prepare_unavailable","相机未就绪或正在调整，无法确认数字行",null); return
        }
        probeRunning=true
        worker.execute {
            val key=geometry(token,epoch,first,turns)
            if(rowGeometry!=key || args?.get("refresh")==true) { rows.clear(); integers.clear() }
            rowGeometry=key
            nextLocate.clear(); searchOffset.clear()
            val current=rois.associateBy { it["deviceId"] }
            rows.entries.removeAll { current[it.key]!=it.value.outer }
            integers.entries.removeAll { current[it.key]!=it.value.outer }
            val frames=mutableListOf<LumaFrame>()
            val end=SystemClock.elapsedRealtime()+500
            while (frames.size<3 && generation==token && poseEpoch==epoch && SystemClock.elapsedRealtime()<end) {
                val next=latest
                if (next!=null && next.receivedNs>=barrier && (!next.realtimeSensor || next.sensorTimeNs>=barrier) &&
                    recentForOcr(next) && geometry(token,epoch,next,turns)==key &&
                    (frames.isEmpty() || next.sensorTimeNs-frames.last().sensorTimeNs>=(if(frames.size==1) 23_000_000L else 42_000_000L))) frames.add(next)
                else SystemClock.sleep(5)
            }
            val locateEnd=SystemClock.elapsedRealtime()+1500
            if(!preview) {
                rows.clear() // The legacy fixed-three lock retains its original post-tune confirmation.
                integers.entries.removeAll { (_,lock) ->
                    // Recheck a preview reference on post-tune frames. Full search is only for missing anchors.
                    frames.count { frame ->
                        IntegerRow.follow(frame.screenPixels(lock.outer,turns,160,exact=true),lock.fit) {
                            SystemClock.elapsedRealtime()<locateEnd
                        }!=null
                    }<2
                }
            }
            locateRows(frames,rois,turns,locateEnd)
            val inner=rows.values.map { it.inner }+integers.values.map { it.inner }
            runOnUiThread {
                probeRunning=false
                if (token!=generation || epoch!=poseEpoch || turns!=currentOcrTurns() || latest?.let { geometry(token,epoch,it,turns) }!=key || (!preview && !locked)) result.error("prepare_changed","定位期间相机、方向或锁定发生变化",null)
                else result.success(mapOf("innerRois" to inner,"innerTurns" to turns,"innerGeometry" to key.joinToString(":")))
            }
        }
    }

    private fun sample(args: Map<*, *>?, result: MethodChannel.Result) {
        val token = generation
        val frame = latest
        if (args?.get("sessionId") != token || !freshFrame() || frame == null) {
            result.error("camera_lost", "相机会话或帧已失效", null); return
        }
        if (!locked) { result.error("lock_lost", "AF/AE 锁定已失效", null); return }
        captureFrozen = true
        if (!storageReady()) { result.error("storage_low", "本地存储空间不足", null); return }
        val rec = if (modelAvailable) model else null
        if (rec == null) { result.error("model_lost", modelProblem ?: "REC 未加载", null); return }
        val rois = (args["rois"] as? List<*>)?.map { it as? Map<*, *> }
        val budget = (args["budgetMs"] as? Number)?.toLong() ?: 0
        if (rois == null || rois.size !in 1..8 || rois.any { it?.get("deviceId") !is String } || budget !in 1..4000) {
            result.error("invalid_sample", "ROI 或采样预算无效", null); return
        }
        if (probeRunning) { result.error("busy", "REC 正在运行", null); return }
        if (!confirmedFrame(frame) || frame.sensorTimeNs <= lastSampleSensorNs) {
            result.error("stale_frame", "拒绝旧帧或重复帧", null); return
        }
        lastSampleSensorNs = frame.sensorTimeNs
        val snapshot = args["saveSnapshot"] == true
        val low = (args["low"] as? Number)?.toDouble() ?: .60
        probeRunning = true
        val deadline = SystemClock.elapsedRealtime() + budget
        val turns = currentOcrTurns()
        val epoch = poseEpoch
        worker.execute {
            val readings = mutableListOf<Map<String, Any>>()
            val validRois=rois.filterNotNull()
            val key=geometry(token,epoch,frame,turns)
            if (rowGeometry!=key) { rows.clear(); integers.clear(); nextLocate.clear(); searchOffset.clear(); rowGeometry=key }
            val screenOnly=validRois.all { fixedThree(it) }
            val frames=mutableListOf(frame)
            val frameCutoff=minOf(deadline,SystemClock.elapsedRealtime()+if(screenOnly) 120 else 220)
            for (gapMs in if(screenOnly) listOf(23L,42L) else listOf(47L,73L)) {
                val previous=frames.last()
                var found:LumaFrame?=null
                while (generation==token && poseEpoch==epoch && SystemClock.elapsedRealtime()<frameCutoff) {
                    val next=latest
                    if (next!=null && next.sensorTimeNs-previous.sensorTimeNs>=gapMs*1_000_000 &&
                        next.sensorTimeNs-frame.sensorTimeNs<=250_000_000 && geometry(token,epoch,next,turns)==key && confirmedFrame(next)) {
                        found=next; break
                    }
                    SystemClock.sleep(4)
                }
                if(found==null) break
                frames.add(found)
            }
            val current=validRois.associateBy { it["deviceId"] as String }
            for (id in (rows.keys+integers.keys+nextLocate.keys).toSet()) if (id !in current ||
                (rows[id]?.let { it.outer!=current[id] } == true) || (integers[id]?.let { it.outer!=current[id] } == true)) {
                rows.remove(id); integers.remove(id); nextLocate.remove(id); searchOffset.remove(id)
            }
            // On change or an unlocated ROI, retry only until the shared budget allows.
            locateRows(frames,validRois,turns,minOf(deadline,SystemClock.elapsedRealtime()+55))
            val roundTime=frames[frames.size/2].timestamp
            val evidenceKey=(args["evidenceKey"] as? String)?.takeIf { Regex("[0-9a-f]{32}").matches(it) }
            val slot=(args["scheduledAtMs"] as? Number)?.toLong()
            for ((roiIndex,region) in validRois.withIndex()) {
                if (generation!=token || poseEpoch!=epoch) break
                val id=region["deviceId"] as String
                val remainingRois=validRois.size-roiIndex
                val workLeft=(deadline-SystemClock.elapsedRealtime()-35).coerceAtLeast(0)
                val roiEnd=SystemClock.elapsedRealtime()+workLeft/remainingRois
                val strict=fixedThree(region)
                val auto=autoInteger(region)
                val led=ledThree(region)
                val row=rows[id]?.takeIf { it.outer==region }
                val integer=integers[id]?.takeIf { it.outer==region }
                val inner=when { strict -> row?.inner; auto -> integer?.inner; else -> region }
                val cropRegions=arrayOfNulls<Map<String,Any>>(frames.size)
                val glyphCounts=IntArray(frames.size)
                val cropAngles=arrayOfNulls<Int>(frames.size)
                val rowFits=arrayOfNulls<IntegerRow.Fit>(frames.size)
                val rowLocators=arrayOfNulls<String>(frames.size)
                val rectified=arrayOfNulls<ScreenPixels>(frames.size)
                val sourceQuad=arrayOfNulls<Any>(frames.size)
                val frameReject=arrayOfNulls<String>(frames.size)
                val inputPng=arrayOfNulls<ScreenPixels>(frames.size)
                val frameInfo=frames.map { diagnostics(it,turns,SystemClock.elapsedRealtimeNanos()) + ("frameAtMs" to it.timestamp) }
                val candidate=MutableList<Map<String,Any>>(frames.size) { mapOf("text" to "", "confidence" to 0.0, "skipped" to true) }
                val frameMillis=LongArray(frames.size)
                var segmentTexts:List<String?> = emptyList()
                var pick=-1
                var finalText=""
                var reason:String?=null
                var held=false
                if (inner==null) reason=if(strict) "未在多个新帧确认完整三位数字行，将限频重试" else "未在多个新帧确认数字行，将限频重试"
                else if (workLeft<25) reason="本 ROI 采样预算不足，未执行推理"
                else {
                    val shapes=if(strict && row!=null) frames.mapIndexed { index,source ->
                        val lock=row.lock
                        val straight=lock.pose.rectify(source.screenPixels(region,turns,160))
                        val hit=lock.observe(straight)
                        val p=straight.crop(lock.box)
                        sourceQuad[index]=lock.pose.quad(lock.box,straight).let { innerRegion(region,turns,it)["quad"] }
                        rectified[index]=p
                        if(hit==null) frameReject[index]="locked_crop_incomplete_or_shifted"
                        hit?.let { p to lock.pose.relativeHit(it,lock.box) }
                    } else emptyList()
                    if(integer!=null) {
                        val withinBudget={ SystemClock.elapsedRealtime()<roiEnd }
                        val pixels=frames.map { it.screenPixels(region,turns,160,exact=true) }
                        val fits=IntegerRow.trackRound(pixels,integer.fit,withinBudget)
                        for((i,tracked) in fits.withIndex()) {
                            val fit=tracked.fit
                            if(fit==null) { frameReject[i]="integer_row_incomplete_or_shifted"; continue }
                            rowFits[i]=fit
                            rowLocators[i]=when {
                                tracked.recovered -> "segmented_recovery"
                                led -> "segmented_three"
                                else -> "connected_ink"
                            }
                            cropAngles[i]=fit.pose.angle
                            val cropRegion=innerRegion(region,turns,fit.quad())
                            cropRegions[i]=cropRegion
                            sourceQuad[i]=cropRegion["quad"]
                            rectified[i]=fit.crop()
                            glyphCounts[i]=fit.digits
                        }
                        if(!led) for((i,fit) in rowFits.withIndex()) {
                            if(fit!=null && rowFits.any { it!=null && IntegerRow.looksTruncated(fit,it) }) {
                                frameReject[i]="suspected_leading_digit_dropout"
                            }
                        }
                        integer.misses=if(rectified.all { it==null }) integer.misses+1 else 0
                        if(integer.misses>=2) {
                            integers.remove(id)
                            searchOffset[id]=(if(led) LedRow.angles else IntegerRow.angles).indexOf(integer.fit.pose.angle).coerceAtLeast(0)
                        }
                    }
                    if (strict && row!=null) {
                        row.misses=if(shapes.all { it==null }) row.misses+1 else 0
                        if(row.misses>=2) {
                            rows.remove(id)
                            // Retain the retry timer; try the last valid angle first.
                            searchOffset[id]=RowPose.angles.indexOf(row.lock.pose.angle).coerceAtLeast(0)
                        }
                    }
                    val signal=shapes.map { fit -> fit?.let { (pix,hit)-> hit.digits.indices.map { DigitRow.oneOrSeven(pix.w,pix.h,pix.rgb,hit,it) } } }
                    val segments=shapes.map { fit -> fit?.let { (pix,hit) -> DigitRow.decodeSegments(pix.w,pix.h,pix.rgb,hit) } }
                    segmentTexts=segments
                    val order=if(strict) frames.indices.filter { shapes[it]!=null }.sortedWith(compareByDescending<Int> { segments[it]!=null }.thenByDescending { shapes[it]!!.second.score }) else if(auto) frames.indices.filter { rectified[it]!=null }.sortedBy { frameReject[it]!=null } else frames.indices.toList()
                    for (i in order) {
                        val left=roiEnd-SystemClock.elapsedRealtime()
                        if (left < 20 || (candidate.count { it["skipped"]!=true } >= 2 && left < 55)) break
                        val tick=SystemClock.elapsedRealtimeNanos()
                        val tap:((ScreenPixels)->Unit)?=if(evidenceKey!=null && slot!=null) ({ inputPng[i]=it }) else null
                        val raw=rec.recognize(frames[i],cropRegions[i] ?: inner,turns,evidence=tap,rectified=if(led) rectified[i]?.let(LedRow::recRaster) else rectified[i])
                        frameMillis[i]=(SystemClock.elapsedRealtimeNanos()-tick)/1_000_000
                        candidate[i]=raw
                        if(!strict) continue
                        val text=raw["text"] as String
                        val resolved=if ((raw["confidence"] as Number).toDouble() >= low &&
                            (raw["error"] == null || text.contains(' '))) {
                            FieldReadDecision.resolve(text,segments[i],signal[i],segments.filterIndexed { index,_ -> index!=i }.filterNotNull())
                        } else null
                        if(resolved==null) {
                            frameReject[i]=if(Regex("[0-9]{2}").matches(text)) "two_digits_not_admitted" else "ocr_or_segment_evidence_insufficient"
                            if(pick<0) { held=true; reason="三位整数、笔画或帧间证据不足，需复核" }
                            continue
                        }
                        if(pick<0) { pick=i; finalText=resolved; reason=null }
                        else if(resolved!=finalText) { frameReject[pick]="conflicting_full_frames"; frameReject[i]="conflicting_full_frames"; pick=-1; held=true; reason="同周期完整帧读数不一致"; break }
                        // One complete frame for high-quality reads; inspect another when there's an OCR/segment conflict or a weak read.
                        if ((raw["confidence"] as Number).toDouble()>=.85 &&
                            (segments[i]==resolved || (resolved==text && shapes.count { it!=null }==1))) break
                        if(candidate.count { it["skipped"]!=true }>=2) break
                    }
                    if (strict && pick<0 && reason==null) { held=true; reason="当前周期没有拍到完整数字行" }
                    if(!strict) {
                        val decoded=ScreenReadConsensus.decide(candidate.mapIndexed { i,row ->
                            val text=row["text"] as String
                            val shapeOk=!auto || IntegerRow.accepts(text,glyphCounts[i])
                            if(!shapeOk && row["skipped"]!=true && frameReject[i]==null) frameReject[i]="ocr_digit_count_mismatch"
                            ScreenReadConsensus.Candidate(text,(row["confidence"] as Number).toDouble(),
                                row["error"]==null && row["skipped"]!=true && shapeOk && frameReject[i]==null)
                        },low)
                        pick=decoded.winner; reason=decoded.reason
                        if(pick>=0) {
                            finalText=candidate[pick]["text"] as String
                            cropRegions[pick]?.let { if(integer!=null) integer.inner=it }
                        } else if(auto) {
                            held=true
                            if(rectified.all { it==null }) reason="当前周期没有拍到完整数字行"
                            else if(frameReject.any { it=="suspected_leading_digit_dropout" }) {
                                reason="部分帧疑似缺失首位，完整帧读数未达成一致"
                            }
                        }
                    }
                }
                val selectedInner=if(auto) cropRegions.getOrNull(pick) else inner
                val location=when { inner==null -> "unlocated"; strict -> "locked"; auto -> "integer_row"; else -> "outer_only" }
                val attempts=frames.indices.map { i ->
                    val info=frameInfo[i]+mapOf("index" to i,"adopted" to (i==pick),"ocrMs" to frameMillis[i],
                        "text" to candidate[i]["text"],"confidence" to candidate[i]["confidence"],
                        "segmentText" to segmentTexts.getOrNull(i),
                        "angleDegrees" to (row?.lock?.pose?.angle ?: cropAngles[i]),"rowLocator" to rowLocators[i],"glyphCount" to glyphCounts[i].takeIf { it>0 },"sourceQuad" to sourceQuad[i],"transform" to (row?.lock?.pose?.kind ?: cropAngles[i]?.let { if(it==0) "identity" else "rotation" }),
                        "rejectReason" to (frameReject[i] ?: when {
                            inner==null -> "pose_not_confirmed"
                            candidate[i]["skipped"]==true -> "not_selected_for_inference_or_budget"
                            pick<0 -> reason
                            else -> null
                        }),
                        "stage" to when { inner==null -> "locate"; candidate[i]["skipped"]==true -> "not_inferred"; else -> "recognize" },
                        "error" to candidate[i]["error"],"inferenceSkipped" to (candidate[i]["skipped"]==true))
                    if(evidenceKey!=null && slot!=null) {
                        val modelImage=inputPng[i]
                        val ref=evidence.queue(evidenceKey,slot,roiIndex+1,i,info+mapOf("device" to id,"scheduledAtMs" to slot,
                            "outerRoi" to region,"innerRoi" to (cropRegions[i] ?: selectedInner),"locationState" to location,
                            "finalText" to finalText,"finalReason" to reason,"outerImageTurns" to 0)) {
                            val source=frames[i]; source.screenPixels(region,0,maxOf(source.uprightWidth,source.uprightHeight),exact=true).let { Triple(it,rectified[i],modelImage) }
                        }
                        info+ref+(if(rectified[i]!=null && ref.containsKey("outerImage"))
                            mapOf("rectifiedImage" to (ref["outerImage"] as String).replace("-outer.png","-rectified.png")) else emptyMap())+(if(modelImage!=null && ref.containsKey("outerImage"))
                            mapOf("modelImage" to (ref["outerImage"] as String).replace("-outer.png","-model.png")) else emptyMap())
                    } else info
                }
                val base= mapOf("deviceId" to id,"text" to if(pick>=0) finalText else if(auto && !led) "" else
                    (candidate.firstOrNull { it["skipped"]!=true }?.get("text") as? String ?: ""),
                    "confidence" to if(pick>=0) candidate[pick].getValue("confidence") else 0.0,
                    "diagnostics" to mapOf("ocrPipeline" to SCREEN_PIPELINE,"outerRoi" to region,"innerRoi" to selectedInner,
                        "locationState" to location,
                        "holdForReview" to (held && pick<0),"candidates" to attempts,"selectedIndex" to pick))
                val reading=if(pick<0) base+("error" to (reason ?: "采样预算不足")) else base
                readings.add(if(snapshot && pick<0) reading+(frame.snapshot(region,turns)?.let { mapOf("snapshot" to it) } ?: emptyMap()) else reading)
            }
            val innerRows=rows.values.map { it.inner }+integers.values.map { it.inner }
            runOnUiThread {
                probeRunning = false
                if (generation == token) lastSampleSensorNs = frames.last().sensorTimeNs
                when {
                    generation != token || !freshFrame() -> result.error("camera_lost", "相机会话已失效", null)
                    poseEpoch != epoch || turns != currentOcrTurns() || latest?.let { geometry(token,epoch,it,turns) }!=key -> result.error("orientation_changed", "采样期间分析方向或裁切变化，丢弃本轮", null)
                    !locked -> result.error("lock_lost", "采样期间 AF/AE 锁定失效", null)
                    readings.size != rois.size -> result.error("sample_incomplete", "采样未完成", null)
                    else -> result.success(mapOf("timestampMs" to roundTime, "readings" to readings,"innerRois" to innerRows,"innerTurns" to turns,"innerGeometry" to key.joinToString(":")))
                }
            }
        }
    }

    private fun closeCamera(resetDetail: Boolean = true) {
        generation++
        tuneGeneration++
        tuned = false
        tuning = false
        adjustingCamera = false
        captureFrozen = false
        lastSampleSensorNs = Long.MIN_VALUE
        verifiedShutter = null
        reportedLockedCapture = null
        sensorExposure = null
        shutterLimits = null
        manualShutter = null
        automaticExposure = null
        heldFocus = null
        synchronized(frameExposure) { frameExposure.clear() }
        zoomBarrierNs = 0L
        zoomInFlight = false
        previewFps = 0.0
        fixed30Requested = false
        fixed30Reported = false
        activeLens = null
        antiBanding = null
        antiBandingModes = emptyList()
        requestedAntiBanding = null
        af = null
        ae = null
        provider?.unbindAll()
        boundCamera = null
        val oldRaster = raster
        raster = null
        // Abandon the consumer before queueing cleanup so a producer waiting
        // in eglSwapBuffers can return even after Flutter stops painting it.
        texture?.release()
        texture = null
        if (oldRaster != null) analysisWorker.execute { oldRaster.close() }
        analysisUseCase = null
        frameMs = 0
        latest = null
        if (resetDetail) detail = "相机已关闭"
        finishOpen()
    }

    override fun cleanUpFlutterEngine(flutterEngine: FlutterEngine) {
        closeCamera()
        channel?.setMethodCallHandler(null)
        super.cleanUpFlutterEngine(flutterEngine)
    }
    override fun onDestroy() {
        closeCamera()
        worker.execute { model?.close(); model = null }
        analysisWorker.shutdown()
        worker.shutdown()
        evidence.close()
        super.onDestroy()
    }
}
