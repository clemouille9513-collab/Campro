package com.pixelpro.camera

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.view.OrientationEventListener
import android.view.Surface
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import com.pixelpro.camera.databinding.ActivityMainBinding
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

@OptIn(ExperimentalCamera2Interop::class)
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var horizon: HorizonSensor
    private val bgExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    private var provider: ProcessCameraProvider? = null
    private var extensions: ExtensionsManager? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var recordStartNs = 0L

    private var photoMode = true
    private var horizonOn = false
    private var hdrOn = false
    private var highRes = false
    private val styles: List<Style?> = listOf(Style.ECLATANT, Style.NATUREL, Style.DETAIL_MAX, null)
    private var styleIndex = 0

    private var orientationListener: OrientationEventListener? = null

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result[Manifest.permission.CAMERA] == true) startCamera()
            else Toast.makeText(this, "Permission caméra requise", Toast.LENGTH_LONG).show()
        }

    private val uiTick = object : Runnable {
        override fun run() {
            updateHorizonPreview()
            binding.previewView.postOnAnimation(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        horizon = HorizonSensor(this)

        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                val rot = when (o) {
                    in 45..134 -> Surface.ROTATION_270
                    in 135..224 -> Surface.ROTATION_180
                    in 225..314 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                imageCapture?.targetRotation = rot
                videoCapture?.targetRotation = rot
            }
        }

        binding.btnHorizon.setOnClickListener {
            horizonOn = !horizonOn
            binding.btnHorizon.text = "Horizon: " + if (horizonOn) "ON" else "OFF"
            if (!horizonOn) resetPreviewTransform()
        }
        binding.btnStyle.setOnClickListener {
            styleIndex = (styleIndex + 1) % styles.size
            binding.btnStyle.text = "Style: " + (styles[styleIndex]?.name ?: "Original")
        }
        binding.btnHdr.setOnClickListener {
            hdrOn = !hdrOn
            binding.btnHdr.text = "HDR: " + if (hdrOn) "ON" else "OFF"
            bindUseCases()
        }
        binding.btnRes.setOnClickListener {
            highRes = !highRes
            binding.btnRes.text = "50MP: " + if (highRes) "ON" else "OFF"
            bindUseCases()
        }
        binding.btnMode.setOnClickListener {
            if (recording != null) return@setOnClickListener
            photoMode = !photoMode
            binding.btnMode.text = "Mode: " + if (photoMode) "Photo" else "Vidéo"
            bindUseCases()
        }
        binding.btnShutter.setOnClickListener {
            if (photoMode) takePhoto() else toggleRecording()
        }
        binding.btnZoom05.setOnClickListener { setZoom(0.5f) }
        binding.btnZoom1.setOnClickListener { setZoom(1f) }
        binding.btnZoom2.setOnClickListener { setZoom(2f) }
        binding.btnZoom5.setOnClickListener { setZoom(5f) }

        val needed = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (needed.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) {
            startCamera()
        } else {
            permissionLauncher.launch(needed)
        }
    }

    override fun onResume() {
        super.onResume()
        horizon.start()
        orientationListener?.enable()
        binding.previewView.postOnAnimation(uiTick)
    }

    override fun onPause() {
        super.onPause()
        binding.previewView.removeCallbacks(uiTick)
        orientationListener?.disable()
        horizon.stop()
    }

    // ---------------------------------------------------------------------------------------------
    // Caméra
    // ---------------------------------------------------------------------------------------------

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            provider = future.get()
            val extFuture = ExtensionsManager.getInstanceAsync(this, provider!!)
            extFuture.addListener({
                extensions = extFuture.get()
                bindUseCases()
            }, ContextCompat.getMainExecutor(this))
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindUseCases() {
        val p = provider ?: return
        p.unbindAll()
        var selector = CameraSelector.DEFAULT_BACK_CAMERA
        var hdrActive = false
        if (hdrOn && photoMode) {
            val ext = extensions
            if (ext != null && ext.isExtensionAvailable(selector, ExtensionMode.HDR)) {
                selector = ext.getExtensionEnabledCameraSelector(selector, ExtensionMode.HDR)
                hdrActive = true
            } else {
                status("HDR matériel indisponible")
            }
        }

        val preview = Preview.Builder().build().also {
            it.setSurfaceProvider(binding.previewView.surfaceProvider)
        }

        try {
            if (photoMode) {
                val ic = buildImageCapture(highResolution = highRes && !hdrActive)
                imageCapture = ic
                videoCapture = null
                camera = p.bindToLifecycle(this, selector, preview, ic)
            } else {
                val recorder = Recorder.Builder()
                    .setQualitySelector(
                        QualitySelector.fromOrderedList(
                            listOf(Quality.UHD, Quality.FHD, Quality.HD),
                            FallbackStrategy.lowerQualityOrHigherThan(Quality.HD)
                        )
                    )
                    .build()
                val vc = VideoCapture.withOutput(recorder)
                videoCapture = vc
                imageCapture = null
                camera = p.bindToLifecycle(this, selector, preview, vc)
            }
        } catch (e: Exception) {
            status("Erreur caméra : ${e.message}")
        }
    }

    private fun buildImageCapture(highResolution: Boolean): ImageCapture {
        val builder = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setJpegQuality(100)
        if (highResolution) {
            builder.setResolutionSelector(
                ResolutionSelector.Builder()
                    .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                    .setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
                    .build()
            )
        }
        // Qualité maximale du pipeline ISP : netteté, réduction du bruit, tonemap, aberrations.
        Camera2Interop.Extender(builder)
            .setCaptureRequestOption(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
            .setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            .setCaptureRequestOption(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_HIGH_QUALITY)
            .setCaptureRequestOption(
                CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE,
                CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY
            )
            .setCaptureRequestOption(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY)
        return builder.build()
    }

    private fun setZoom(ratio: Float) {
        val cam = camera ?: return
        val zs = cam.cameraInfo.zoomState.value ?: return
        cam.cameraControl.setZoomRatio(ratio.coerceIn(zs.minZoomRatio, zs.maxZoomRatio))
    }

    // ---------------------------------------------------------------------------------------------
    // Photo
    // ---------------------------------------------------------------------------------------------

    private fun takePhoto() {
        val ic = imageCapture ?: return
        val hz: Float? = if (horizonOn && horizon.valid) horizon.residualDeg else null
        val style = styles[styleIndex]
        val tmp = File(cacheDir, "cap_${System.currentTimeMillis()}.jpg")
        status("Capture…", autoHide = false)

        ic.takePicture(
            ImageCapture.OutputFileOptions.Builder(tmp).build(),
            bgExecutor,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    try {
                        val name = "PIXELPRO_${System.currentTimeMillis()}.jpg"
                        if (style == null && hz == null) {
                            saveToMediaStore(tmp, name, "image/jpeg",
                                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "Pictures/PixelPro")
                        } else {
                            runOnUiThread { status("Traitement…", autoHide = false) }
                            val bmp = ImageProcessor.process(tmp, style, hz)
                            val outFile = File(cacheDir, "proc_${System.currentTimeMillis()}.jpg")
                            FileOutputStream(outFile).use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 97, it) }
                            bmp.recycle()
                            copyExif(tmp, outFile)
                            saveToMediaStore(outFile, name, "image/jpeg",
                                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "Pictures/PixelPro")
                            outFile.delete()
                        }
                        runOnUiThread { status("Photo enregistrée ✔") }
                    } catch (e: Throwable) {
                        runOnUiThread { status("Erreur traitement : ${e.message}") }
                    } finally {
                        tmp.delete()
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    runOnUiThread { status("Erreur capture : ${exception.message}") }
                }
            }
        )
    }

    private fun copyExif(from: File, to: File) {
        try {
            val src = ExifInterface(from.absolutePath)
            val dst = ExifInterface(to.absolutePath)
            val tags = listOf(
                ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_DATETIME,
                ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_EXPOSURE_TIME,
                ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
                ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
                ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF,
                ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_LONGITUDE_REF,
                ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF,
                ExifInterface.TAG_GPS_DATESTAMP, ExifInterface.TAG_GPS_TIMESTAMP
            )
            for (t in tags) src.getAttribute(t)?.let { dst.setAttribute(t, it) }
            dst.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            dst.saveAttributes()
        } catch (_: Exception) {
            // Les métadonnées sont un bonus : on ignore les erreurs.
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Vidéo
    // ---------------------------------------------------------------------------------------------

    private fun toggleRecording() {
        val active = recording
        if (active != null) {
            active.stop()
            return
        }
        val vc = videoCapture ?: return
        val raw = File(cacheDir, "vid_${System.currentTimeMillis()}.mp4")
        var pending = vc.output.prepareRecording(this, FileOutputOptions.Builder(raw).build())
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            pending = pending.withAudioEnabled()
        }
        val lockHorizon = horizonOn
        if (lockHorizon) horizon.startLogging()
        recordStartNs = SystemClock.elapsedRealtimeNanos()

        recording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    recordStartNs = SystemClock.elapsedRealtimeNanos()
                    binding.btnShutter.text = "■"
                    status("Enregistrement…", autoHide = false)
                }
                is VideoRecordEvent.Finalize -> {
                    recording = null
                    binding.btnShutter.text = "●"
                    val samples = if (lockHorizon) horizon.stopLogging() else emptyList()
                    if (event.hasError()) {
                        status("Erreur vidéo (code ${event.error})")
                        raw.delete()
                    } else {
                        finishVideo(raw, lockHorizon, samples)
                    }
                }
                else -> Unit
            }
        }
    }

    private fun finishVideo(raw: File, lockHorizon: Boolean, samples: List<HorizonSensor.Sample>) {
        val name = "PIXELPRO_${System.currentTimeMillis()}.mp4"
        if (!lockHorizon || samples.isEmpty()) {
            bgExecutor.execute {
                saveToMediaStore(raw, name, "video/mp4", MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "Movies/PixelPro")
                raw.delete()
                runOnUiThread { status("Vidéo enregistrée ✔") }
            }
            return
        }
        status("Redressement de l'horizon…", autoHide = false)
        val out = File(cacheDir, "lvl_${System.currentTimeMillis()}.mp4")
        try {
            HorizonVideoProcessor.export(this, raw, out, samples, recordStartNs) { ok, err ->
                if (ok) {
                    bgExecutor.execute {
                        saveToMediaStore(out, name, "video/mp4", MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "Movies/PixelPro")
                        out.delete(); raw.delete()
                        runOnUiThread { status("Vidéo (horizon verrouillé) enregistrée ✔") }
                    }
                } else {
                    // En cas d'échec on garde la vidéo originale.
                    bgExecutor.execute {
                        saveToMediaStore(raw, name, "video/mp4", MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "Movies/PixelPro")
                        raw.delete()
                        runOnUiThread { status("Horizon impossible ($err) — vidéo originale gardée") }
                    }
                }
            }
        } catch (e: Throwable) {
            bgExecutor.execute {
                saveToMediaStore(raw, name, "video/mp4", MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "Movies/PixelPro")
                raw.delete()
                runOnUiThread { status("Horizon impossible (${e.message}) — vidéo originale gardée") }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Aperçu horizon + utilitaires
    // ---------------------------------------------------------------------------------------------

    private fun updateHorizonPreview() {
        val pv = binding.previewView
        if (!horizonOn || !horizon.valid || pv.width == 0) {
            if (pv.rotation != 0f) resetPreviewTransform()
            return
        }
        val r = horizon.residualDeg
        val s = ImageProcessor.inscribedScale(pv.width, pv.height, r)
        pv.rotation = -r
        pv.scaleX = 1f / s
        pv.scaleY = 1f / s
    }

    private fun resetPreviewTransform() {
        val pv = binding.previewView
        pv.rotation = 0f
        pv.scaleX = 1f
        pv.scaleY = 1f
    }

    private fun status(msg: String, autoHide: Boolean = true) {
        val tv = binding.statusText
        tv.text = msg
        tv.visibility = View.VISIBLE
        tv.removeCallbacks(hideStatus)
        if (autoHide) tv.postDelayed(hideStatus, 3000)
    }

    private val hideStatus = Runnable { binding.statusText.visibility = View.GONE }

    private fun saveToMediaStore(src: File, name: String, mime: String, collection: Uri, relativePath: String) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(collection, values) ?: return
        contentResolver.openOutputStream(uri)?.use { out ->
            src.inputStream().use { it.copyTo(out) }
        }
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        contentResolver.update(uri, values, null, null)
    }

    override fun onDestroy() {
        super.onDestroy()
        bgExecutor.shutdown()
    }
}
