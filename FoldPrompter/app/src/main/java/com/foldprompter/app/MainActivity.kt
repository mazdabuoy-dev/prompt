package com.foldprompter.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.CountDownTimer
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.Choreographer
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.window.area.WindowAreaCapability
import androidx.window.area.WindowAreaController
import androidx.window.area.WindowAreaInfo
import androidx.window.area.WindowAreaSession
import androidx.window.area.WindowAreaSessionCallback
import androidx.window.core.ExperimentalWindowApi
import com.foldprompter.app.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalWindowApi::class)
class MainActivity : AppCompatActivity(), WindowAreaSessionCallback {

    companion object {
        private const val TAG = "FoldPrompter"
        private const val PREFS_NAME = "fold_prompter_prefs"
        private const val KEY_SCRIPT = "script_text"
        private const val KEY_FONT_SIZE = "font_size"
        private const val KEY_SCROLL_SPEED = "scroll_speed"
        private const val KEY_COUNTDOWN_SEC = "countdown_sec"
        private const val KEY_USE_4K = "use_4k"
        private const val KEY_IN_PROMPTER = "in_prompter_mode"
        private const val KEY_FRAMING_PEEK = "framing_peek"

        private val REQUIRED_PERMISSIONS = arrayOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        )
    }

    private lateinit var binding: ActivityMainBinding
    private val prefs by lazy { getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    // Jetpack WindowManager Rear Display Mode (Samsung Galaxy Z Fold Cover Screen while unfolded)
    private lateinit var windowAreaController: WindowAreaController
    private var windowAreaSession: WindowAreaSession? = null
    private var windowAreaInfo: WindowAreaInfo? = null
    private var capabilityStatus: WindowAreaCapability.Status =
        WindowAreaCapability.Status.WINDOW_AREA_STATUS_UNSUPPORTED
    private val rearDisplayOperation =
        WindowAreaCapability.Operation.OPERATION_TRANSFER_ACTIVITY_TO_AREA

    // CameraX Back Camera Recording
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var isCameraBound = false

    // Prompter State
    private var fontSizeSp = 30
    private var scrollSpeedPxPerSec = 55
    private var countdownSeconds = 3
    private var use4K = false
    private var isPrompterVisible = false
    private var isFramingPeekEnabled = false
    private var isScrolling = false
    private var exactScrollY = 0f
    private var lastFrameNanos = 0L
    private var countdownTimer: CountDownTimer? = null

    private val choreographer = Choreographer.getInstance()
    private val scrollFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!isScrolling) return
            if (lastFrameNanos != 0L) {
                val deltaSec = (frameTimeNanos - lastFrameNanos) / 1_000_000_000f
                exactScrollY += scrollSpeedPxPerSec * deltaSec
                val child = binding.prompterScrollView.getChildAt(0)
                val maxScroll = (child?.height ?: 0) - binding.prompterScrollView.height
                if (maxScroll > 0 && exactScrollY >= maxScroll) {
                    exactScrollY = maxScroll.toFloat()
                    binding.prompterScrollView.scrollTo(0, exactScrollY.toInt())
                    stopScrolling()
                    return
                }
                binding.prompterScrollView.scrollTo(0, exactScrollY.toInt())
            }
            lastFrameNanos = frameTimeNanos
            choreographer.postFrameCallback(this)
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = results.values.all { it }
        if (granted) {
            if (isPrompterVisible) {
                startBackCamera()
            }
        } else {
            Toast.makeText(
                this,
                "Camera & Microphone permissions are required to record auditions.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        loadSavedSettings()
        setupEditorUi()
        setupPrompterUi()
        setupRearDisplayObserver()

        if (!hasAllPermissions()) {
            permissionLauncher.launch(REQUIRED_PERMISSIONS)
        }

        // Restore prompter mode automatically after display transfer onto Cover Screen
        if (isPrompterVisible) {
            enterPrompterMode()
        } else {
            enterEditorMode()
        }
    }

    private fun loadSavedSettings() {
        val savedScript = prefs.getString(KEY_SCRIPT, null) ?: getString(R.string.default_script)
        fontSizeSp = prefs.getInt(KEY_FONT_SIZE, 30).coerceIn(18, 58)
        scrollSpeedPxPerSec = prefs.getInt(KEY_SCROLL_SPEED, 55).coerceIn(10, 190)
        countdownSeconds = prefs.getInt(KEY_COUNTDOWN_SEC, 3)
        use4K = prefs.getBoolean(KEY_USE_4K, false)
        isPrompterVisible = prefs.getBoolean(KEY_IN_PROMPTER, false)
        isFramingPeekEnabled = prefs.getBoolean(KEY_FRAMING_PEEK, false)

        binding.etScript.setText(savedScript)
        binding.seekFontSize.progress = fontSizeSp - 18
        binding.seekSpeed.progress = scrollSpeedPxPerSec - 10
        binding.seekLiveSize.progress = fontSizeSp - 18
        binding.seekLiveSpeed.progress = scrollSpeedPxPerSec - 10
        refreshSettingLabels()
    }

    private fun saveSettings() {
        prefs.edit()
            .putString(KEY_SCRIPT, binding.etScript.text.toString())
            .putInt(KEY_FONT_SIZE, fontSizeSp)
            .putInt(KEY_SCROLL_SPEED, scrollSpeedPxPerSec)
            .putInt(KEY_COUNTDOWN_SEC, countdownSeconds)
            .putBoolean(KEY_USE_4K, use4K)
            .putBoolean(KEY_IN_PROMPTER, isPrompterVisible)
            .putBoolean(KEY_FRAMING_PEEK, isFramingPeekEnabled)
            .apply()
    }

    private fun refreshSettingLabels() {
        binding.tvFontSizeVal.text = "${fontSizeSp} sp"
        binding.tvSpeedVal.text = "${scrollSpeedPxPerSec} px/s"
        binding.tvLiveSizeLabel.text = "Font Size: ${fontSizeSp} sp"
        binding.tvLiveSpeedLabel.text = "Scroll Speed: ${scrollSpeedPxPerSec} px/s"
        binding.btnCountdownToggle.text = "Timer: ${countdownSeconds}s"
        binding.btnQualityToggle.text = if (use4K) "Video: 4K UHD" else "Video: 1080p"
        binding.tvPrompterText.textSize = fontSizeSp.toFloat()
    }

    private fun setupEditorUi() {
        binding.etScript.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                prefs.edit().putString(KEY_SCRIPT, s?.toString().orEmpty()).apply()
            }
        })

        binding.btnPaste.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
            if (!clipText.isNullOrBlank()) {
                binding.etScript.setText(clipText)
                Toast.makeText(this, "Dialogue pasted!", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Clipboard is empty.", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnClear.setOnClickListener {
            binding.etScript.setText("")
        }

        binding.seekFontSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                fontSizeSp = progress + 18
                binding.seekLiveSize.progress = progress
                refreshSettingLabels()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = saveSettings()
        })

        binding.seekSpeed.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                scrollSpeedPxPerSec = progress + 10
                binding.seekLiveSpeed.progress = progress
                refreshSettingLabels()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = saveSettings()
        })

        binding.btnCountdownToggle.setOnClickListener {
            countdownSeconds = when (countdownSeconds) {
                0 -> 3
                3 -> 5
                else -> 0
            }
            refreshSettingLabels()
            saveSettings()
        }

        binding.btnQualityToggle.setOnClickListener {
            use4K = !use4K
            refreshSettingLabels()
            saveSettings()
        }

        binding.btnSendToCover.setOnClickListener {
            if (!hasAllPermissions()) {
                permissionLauncher.launch(REQUIRED_PERMISSIONS)
                return@setOnClickListener
            }
            isPrompterVisible = true
            saveSettings()
            activateCoverScreenMode()
        }

        binding.btnOpenPrompterHere.setOnClickListener {
            if (!hasAllPermissions()) {
                permissionLauncher.launch(REQUIRED_PERMISSIONS)
                return@setOnClickListener
            }
            isPrompterVisible = true
            saveSettings()
            enterPrompterMode()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupPrompterUi() {
        binding.btnBackToEdit.setOnClickListener {
            stopRecordingIfActive()
            stopScrolling()
            cancelCountdown()
            isPrompterVisible = false
            saveSettings()

            // If we are currently on the Cover Screen via Rear Display Mode, exit back to main screen
            if (capabilityStatus == WindowAreaCapability.Status.WINDOW_AREA_STATUS_ACTIVE) {
                if (windowAreaSession == null) {
                    windowAreaSession = windowAreaInfo?.getActiveSession(rearDisplayOperation)
                }
                windowAreaSession?.close()
            }
            enterEditorMode()
        }

        binding.btnToggleFraming.setOnClickListener {
            isFramingPeekEnabled = !isFramingPeekEnabled
            applyFramingBackdrop()
            saveSettings()
        }

        binding.btnToggleLiveControls.setOnClickListener {
            val isOpen = binding.liveSettingsPanel.visibility == View.VISIBLE
            binding.liveSettingsPanel.visibility = if (isOpen) View.GONE else View.VISIBLE
        }

        binding.seekLiveSpeed.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                scrollSpeedPxPerSec = progress + 10
                binding.seekSpeed.progress = progress
                refreshSettingLabels()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = saveSettings()
        })

        binding.seekLiveSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                fontSizeSp = progress + 18
                binding.seekFontSize.progress = progress
                refreshSettingLabels()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = saveSettings()
        })

        binding.btnRewind.setOnClickListener {
            exactScrollY = 0f
            binding.prompterScrollView.scrollTo(0, 0)
        }

        binding.btnPlayPauseScroll.setOnClickListener {
            if (isScrolling) stopScrolling() else startScrolling()
        }

        binding.btnRecordContainer.setOnClickListener {
            toggleRecordingAction()
        }

        // Tap anywhere on the dialogue text to pause/resume scrolling; drag manually to scrub
        var downX = 0f
        var downY = 0f
        var downTime = 0L
        binding.prompterScrollView.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    downTime = System.currentTimeMillis()
                }
                MotionEvent.ACTION_MOVE -> {
                    exactScrollY = binding.prompterScrollView.scrollY.toFloat()
                }
                MotionEvent.ACTION_UP -> {
                    exactScrollY = binding.prompterScrollView.scrollY.toFloat()
                    val dt = System.currentTimeMillis() - downTime
                    val moved = kotlin.math.hypot(
                        (event.x - downX).toDouble(),
                        (event.y - downY).toDouble()
                    )
                    if (dt < 240 && moved < 22) {
                        if (isScrolling) stopScrolling() else startScrolling()
                    }
                }
            }
            false
        }
    }

    private fun setupRearDisplayObserver() {
        windowAreaController = WindowAreaController.getOrCreate()
        lifecycleScope.launch(Dispatchers.Main) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                windowAreaController.windowAreaInfos
                    .map { infos ->
                        infos.firstOrNull { it.type == WindowAreaInfo.Type.TYPE_REAR_FACING }
                    }
                    .onEach { info -> windowAreaInfo = info }
                    .map {
                        it?.getCapability(rearDisplayOperation)?.status
                            ?: WindowAreaCapability.Status.WINDOW_AREA_STATUS_UNSUPPORTED
                    }
                    .distinctUntilChanged()
                    .collect { status ->
                        capabilityStatus = status
                        updateFoldStatusUi()
                    }
            }
        }
    }

    private fun updateFoldStatusUi() {
        when (capabilityStatus) {
            WindowAreaCapability.Status.WINDOW_AREA_STATUS_AVAILABLE -> {
                binding.tvFoldStatus.text =
                    "Fold 8 unfolded & ready! Tap SEND TO COVER SCREEN to read lines right beside the rear camera."
                binding.btnSendToCover.text = "SEND TO COVER SCREEN (FOLD 8)"
                binding.btnSendToCover.isEnabled = true
            }
            WindowAreaCapability.Status.WINDOW_AREA_STATUS_ACTIVE -> {
                binding.tvFoldStatus.text = "Active on Cover Screen (Rear Display Mode)."
                binding.btnSendToCover.text = "COVER SCREEN ACTIVE"
                if (!isPrompterVisible) {
                    isPrompterVisible = true
                    enterPrompterMode()
                }
            }
            WindowAreaCapability.Status.WINDOW_AREA_STATUS_UNAVAILABLE -> {
                binding.tvFoldStatus.text =
                    "Device looks folded right now. Unfold your Fold 8 to enable Cover Screen mode, or tap Test below."
                binding.btnSendToCover.text = "UNFOLD TO SEND TO COVER SCREEN"
                binding.btnSendToCover.isEnabled = true
            }
            else -> {
                binding.tvFoldStatus.text =
                    "Rear Display Mode not reported on this device/posture. You can still record with the rear camera using Test below."
                binding.btnSendToCover.text = "SEND TO COVER SCREEN (FOLD 8)"
                binding.btnSendToCover.isEnabled = true
            }
        }
    }

    private fun activateCoverScreenMode() {
        when (capabilityStatus) {
            WindowAreaCapability.Status.WINDOW_AREA_STATUS_ACTIVE -> {
                enterPrompterMode()
            }
            WindowAreaCapability.Status.WINDOW_AREA_STATUS_AVAILABLE -> {
                val token = windowAreaInfo?.token
                if (token != null) {
                    windowAreaController.transferActivityToWindowArea(
                        token = token,
                        activity = this,
                        executor = ContextCompat.getMainExecutor(this),
                        windowAreaSessionCallback = this
                    )
                } else {
                    enterPrompterMode()
                }
            }
            else -> {
                Toast.makeText(
                    this,
                    "Unfold the Z Fold 8 first to project to the Cover Screen. Opening prompter here instead.",
                    Toast.LENGTH_LONG
                ).show()
                enterPrompterMode()
            }
        }
    }

    override fun onSessionStarted(session: WindowAreaSession) {
        windowAreaSession = session
        isPrompterVisible = true
        saveSettings()
        enterPrompterMode()
    }

    override fun onSessionEnded(t: Throwable?) {
        windowAreaSession = null
        if (t != null) {
            Log.e(TAG, "Rear display session ended with error: ${t.message}", t)
        }
    }

    private fun enterEditorMode() {
        stopBackCamera()
        binding.prompterContainer.visibility = View.GONE
        binding.editorContainer.visibility = View.VISIBLE
        binding.liveSettingsPanel.visibility = View.GONE
    }

    private fun enterPrompterMode() {
        val text = binding.etScript.text.toString().ifBlank { getString(R.string.default_script) }
        binding.tvPrompterText.text = text
        binding.tvPrompterText.textSize = fontSizeSp.toFloat()

        binding.editorContainer.visibility = View.GONE
        binding.prompterContainer.visibility = View.VISIBLE
        applyFramingBackdrop()

        if (hasAllPermissions()) {
            startBackCamera()
        } else {
            permissionLauncher.launch(REQUIRED_PERMISSIONS)
        }
    }

    private fun applyFramingBackdrop() {
        if (isFramingPeekEnabled) {
            // Semi-transparent backdrop so actor can check framing behind the dialogues
            binding.prompterBackdrop.alpha = 0.50f
            binding.btnToggleFraming.text = "Frame: ON"
        } else {
            // Pure black AMOLED screen: dialogues ONLY on the cover display
            binding.prompterBackdrop.alpha = 1.0f
            binding.btnToggleFraming.text = "Frame: OFF"
        }
    }

    private fun startBackCamera() {
        if (isCameraBound) return
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                cameraProvider = provider

                val preview = Preview.Builder().build().also {
                    it.surfaceProvider = binding.cameraPreviewView.surfaceProvider
                }

                val targetQuality = if (use4K) Quality.UHD else Quality.FHD
                val qualitySelector = QualitySelector.from(
                    targetQuality,
                    FallbackStrategy.lowerQualityOrHigherThan(Quality.FHD)
                )

                val recorder = Recorder.Builder()
                    .setQualitySelector(qualitySelector)
                    .build()

                videoCapture = VideoCapture.withOutput(recorder)

                provider.unbindAll()
                provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    videoCapture
                )
                isCameraBound = true
            } catch (exc: Exception) {
                Log.e(TAG, "Failed to bind back camera", exc)
                Toast.makeText(
                    this,
                    "Camera error: ${exc.localizedMessage}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun stopBackCamera() {
        cameraProvider?.unbindAll()
        isCameraBound = false
    }

    private fun toggleRecordingAction() {
        if (countdownTimer != null) {
            cancelCountdown()
            return
        }
        if (activeRecording != null) {
            stopRecordingIfActive()
            stopScrolling()
            return
        }
        if (!hasAllPermissions()) {
            permissionLauncher.launch(REQUIRED_PERMISSIONS)
            return
        }
        if (countdownSeconds > 0) {
            startCountdownThenRecord()
        } else {
            beginVideoRecordingAndScroll()
        }
    }

    private fun startCountdownThenRecord() {
        binding.liveSettingsPanel.visibility = View.GONE
        binding.tvCountdownOverlay.visibility = View.VISIBLE
        countdownTimer = object : CountDownTimer(countdownSeconds * 1000L, 250L) {
            override fun onTick(millisUntilFinished: Long) {
                val sec = ((millisUntilFinished + 999) / 1000).toInt().coerceAtLeast(1)
                binding.tvCountdownOverlay.text = sec.toString()
            }

            override fun onFinish() {
                countdownTimer = null
                binding.tvCountdownOverlay.visibility = View.GONE
                beginVideoRecordingAndScroll()
            }
        }.start()
    }

    private fun cancelCountdown() {
        countdownTimer?.cancel()
        countdownTimer = null
        binding.tvCountdownOverlay.visibility = View.GONE
    }

    @SuppressLint("MissingPermission")
    private fun beginVideoRecordingAndScroll() {
        val capture = videoCapture
        if (capture == null) {
            Toast.makeText(this, "Back camera is still warming up...", Toast.LENGTH_SHORT).show()
            startBackCamera()
            return
        }

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
            .format(System.currentTimeMillis())
        val contentValues = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "Audition_$timestamp")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/FoldPrompter")
        }

        val mediaStoreOutput = MediaStoreOutputOptions.Builder(
            contentResolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        ).setContentValues(contentValues).build()

        val pendingRecording = capture.output
            .prepareRecording(this, mediaStoreOutput)
            .apply {
                if (ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED
                ) {
                    withAudioEnabled()
                }
            }

        activeRecording = pendingRecording.start(ContextCompat.getMainExecutor(this)) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    binding.recordButtonVisual.setBackgroundResource(R.drawable.bg_stop_button)
                    binding.tvRecTimer.setTextColor(getColor(R.color.accent_red))
                    binding.tvRecTimer.text = "REC 00:00"
                    startScrolling()
                }
                is VideoRecordEvent.Status -> {
                    val totalSec = TimeUnit.NANOSECONDS.toSeconds(
                        event.recordingStats.recordedDurationNanos
                    )
                    val mins = totalSec / 60
                    val secs = totalSec % 60
                    binding.tvRecTimer.text = String.format(Locale.US, "REC %02d:%02d", mins, secs)
                }
                is VideoRecordEvent.Finalize -> {
                    binding.recordButtonVisual.setBackgroundResource(R.drawable.bg_record_button)
                    binding.tvRecTimer.setTextColor(getColor(R.color.text_secondary))
                    binding.tvRecTimer.text = "READY"
                    activeRecording = null
                    stopScrolling()

                    if (!event.hasError()) {
                        Toast.makeText(
                            this,
                            "Audition saved to Gallery (Movies/FoldPrompter)",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        Log.e(TAG, "Video recording error: ${event.error}")
                        Toast.makeText(
                            this,
                            "Recording stopped with error (${event.error})",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    private fun stopRecordingIfActive() {
        activeRecording?.stop()
        activeRecording = null
    }

    private fun startScrolling() {
        if (isScrolling) return
        exactScrollY = binding.prompterScrollView.scrollY.toFloat()
        lastFrameNanos = 0L
        isScrolling = true
        binding.btnPlayPauseScroll.text = "Pause"
        choreographer.postFrameCallback(scrollFrameCallback)
    }

    private fun stopScrolling() {
        isScrolling = false
        lastFrameNanos = 0L
        choreographer.removeFrameCallback(scrollFrameCallback)
        binding.btnPlayPauseScroll.text = "Scroll"
    }

    // Volume keys / Bluetooth shutter remote trigger Record/Stop hands-free in Prompter Mode
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (isPrompterVisible &&
            (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
        ) {
            toggleRecordingAction()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun hasAllPermissions(): Boolean = REQUIRED_PERMISSIONS.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    override fun onPause() {
        super.onPause()
        stopScrolling()
        cancelCountdown()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopRecordingIfActive()
        stopScrolling()
        cancelCountdown()
    }
}
