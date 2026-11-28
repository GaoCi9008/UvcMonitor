package com.example.uvcmonitor

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatDelegate
import com.example.uvcmonitor.databinding.FragmentMonitorBinding
import com.jiangdg.ausbc.MultiCameraClient
import com.jiangdg.ausbc.base.CameraFragment
import com.jiangdg.ausbc.callback.ICameraStateCallBack
import com.jiangdg.ausbc.camera.bean.PreviewSize
import com.jiangdg.ausbc.camera.bean.CameraRequest
import com.jiangdg.ausbc.render.env.RotateType
import com.jiangdg.ausbc.widget.AspectRatioTextureView
import com.jiangdg.ausbc.utils.Logger
import com.jiangdg.ausbc.utils.bus.BusKey
import com.jiangdg.ausbc.utils.bus.EventBus
import com.jiangdg.ausbc.widget.IAspectRatio
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

/** 主界面：UVC 预览 + 分辨率/比例/图像调节/截图/主题 */
class MonitorFragment : CameraFragment() {

    private lateinit var mBinding: FragmentMonitorBinding
    private var mTextureView: AspectRatioTextureView? = null

    private var mRatioMode = RATIO_ORIGIN
    private var mRotationIndex = 0
    private var mResolutionChanging = false
    private var mSwitching = false
    private var mRecoverCount = 0
    private var mActualFps = 0
    private var mLastFrameTime = 0L
    private var mRecoveryExhausted = false

    // 用户选择的目标参数，重连后需恢复，否则会被重置为默认值
    private var mDesiredWidth = DEFAULT_WIDTH
    private var mDesiredHeight = DEFAULT_HEIGHT
    private var mDesiredMinFps = DEFAULT_MIN_FPS
    private var mDesiredMaxFps = DEFAULT_MAX_FPS
    private var mAppliedFpsPair = DEFAULT_MIN_FPS to DEFAULT_MAX_FPS
    private var mNeedReapplyFps = false
    /** 防止 ERROR 回调与看门狗同时触发重连 */
    private var mRecovering = false

    private val mRotateTypes = arrayOf(
        RotateType.ANGLE_0,
        RotateType.ANGLE_90,
        RotateType.ANGLE_180,
        RotateType.ANGLE_270
    )

    override fun getRootView(inflater: LayoutInflater, container: ViewGroup?): View {
        mBinding = FragmentMonitorBinding.inflate(inflater, container, false)
        return mBinding.root
    }

    override fun getCameraView(): IAspectRatio {
        val view = AspectRatioTextureView(requireContext())
        mTextureView = view
        return view
    }

    override fun getCameraViewContainer(): ViewGroup = mBinding.cameraViewContainer

    override fun initData() {
        mBinding.captureBtn.setOnClickListener { captureScreenshot() }
        mBinding.settingsBtn.setOnClickListener { toggleSettings() }
        mBinding.rotateBtn.setOnClickListener { rotatePreview() }
        mBinding.resetBtn.setOnClickListener { resetAdjustments() }
        observeFrameRate()
        initFrameRateSpinner()
        initRatioSpinner()
        initThemeSpinner()
        initSeekBars()
        mBinding.root.postDelayed(mStreamCheck, STREAM_CHECK_INTERVAL_MS)
    }

    override fun onDestroyView() {
        mBinding.root.removeCallbacks(mStreamCheck)
        super.onDestroyView()
    }

    /** 默认以 1080p 打开，避免库默认的 640x480 低清画面；重连时沿用用户选择的分辨率 */
    override fun getCameraRequest(): CameraRequest {
        return CameraRequest.Builder()
            .setPreviewWidth(mDesiredWidth)
            .setPreviewHeight(mDesiredHeight)
            // 纯监视用途，不需要录音，避免占用麦克风
            .setAudioSource(CameraRequest.AudioSource.NONE)
            .setRenderMode(CameraRequest.RenderMode.OPENGL)
            .create()
    }

    /** 订阅真实渲染帧率，用于状态栏显示和帧率是否生效的校验 */
    private fun observeFrameRate() {
        // 用 viewLifecycleOwner，视图销毁时自动注销，避免重复订阅
        EventBus.with<Int>(BusKey.KEY_FRAME_RATE).observe(viewLifecycleOwner) { fps ->
            activity?.runOnUiThread {
                mActualFps = fps
                // 无信号时采集卡会以 ~1fps 输出超时帧，不计入"有效帧"
                if (fps >= MIN_VALID_FPS) {
                    mLastFrameTime = System.currentTimeMillis()
                    mRecoverCount = 0
                    mRecoveryExhausted = false
                }
                updateStatusText()
            }
        }
    }

    /** 持续看门狗：连接状态下长时间无帧则自动重连，避免"已连接但黑屏"需重启 App */
    private val mStreamCheck = object : Runnable {
        override fun run() {
            // 视图已销毁则彻底停止；退到后台时不自动重连，避免在其他应用上弹出 USB 授权框
            if (!isAdded || view == null) {
                return
            }
            val now = System.currentTimeMillis()
            if (isResumed && isCameraOpened() && mLastFrameTime > 0 && !mRecoveryExhausted && now - mLastFrameTime > STALL_TIMEOUT_MS) {
                if (mRecoverCount < MAX_RECOVER) {
                    Logger.w(TAG, "stream stalled for ${now - mLastFrameTime}ms, auto recover")
                    mRecoverCount++
                    recoverCamera()
                } else {
                    // 多次恢复仍无帧，通常是 HDMI 信号源无输出，停止重连避免反复伤害采集卡
                    mRecoveryExhausted = true
                    Logger.w(TAG, "stream stalled, recovery exhausted")
                    mBinding.statusText.text = getString(R.string.no_signal_hint)
                    context?.let {
                        Toast.makeText(it, R.string.no_signal_hint, Toast.LENGTH_LONG).show()
                    }
                }
            }
            mBinding.root.postDelayed(this, STREAM_CHECK_INTERVAL_MS)
        }
    }

    private fun updateStatusText() {
        // 延迟回调可能在视图销毁后执行，此时不能访问界面或 requireContext()
        if (!isAdded || view == null || mRecoveryExhausted) {
            return
        }
        if (isCameraOpened()) {
            mBinding.statusText.text = if (mActualFps > 0) {
                "${getString(R.string.status_connected)} · ${mActualFps} fps"
            } else {
                getString(R.string.status_connected)
            }
        }
    }

    // ---------------- 帧率 ----------------

    private fun initFrameRateSpinner() {
        val options = listOf(
            Triple(getString(R.string.frame_rate_auto), 10, 60),
            Triple(getString(R.string.frame_rate_fixed, 60), 60, 60),
            Triple(getString(R.string.frame_rate_fixed, 50), 50, 50),
            Triple(getString(R.string.frame_rate_fixed, 30), 30, 30),
            Triple(getString(R.string.frame_rate_fixed, 25), 25, 25),
            Triple(getString(R.string.frame_rate_fixed, 15), 15, 15)
        )
        val adapter = ArrayAdapter(
            requireContext(),
            R.layout.item_spinner_dark,
            options.map { it.first }
        )
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        mBinding.frameRateSpinner.adapter = adapter
        mBinding.frameRateSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val opt = options[position]
                val pair = opt.second to opt.third
                // 与当前目标一致（含初始化回调）则忽略
                if (pair == (mDesiredMinFps to mDesiredMaxFps)) {
                    return
                }
                // 未连接时只记录选择，待相机打开后由 onCameraState 自动应用
                mDesiredMinFps = opt.second
                mDesiredMaxFps = opt.third
                if (!isCameraOpened()) {
                    mNeedReapplyFps = true
                    return
                }
                if (pair == mAppliedFpsPair) {
                    return
                }
                mAppliedFpsPair = pair
                val requested = if (opt.second == opt.third) opt.second else 0
                mSwitching = true
                mBinding.statusText.text = getString(R.string.switching_frame_rate)
                updateFrameRate(opt.second, opt.third)
                // 校验帧率是否被采集卡采纳（部分采集卡忽略帧间隔，始终输出信号源帧率）
                mBinding.root.postDelayed({
                    val ctx = context ?: return@postDelayed
                    val fps = mActualFps
                    if (requested > 0 && fps > 0 && abs(fps - requested) > 6) {
                        Toast.makeText(
                            ctx,
                            getString(R.string.frame_rate_unsupported, requested, fps),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }, 6000)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    override fun onCameraState(
        self: MultiCameraClient.ICamera,
        code: ICameraStateCallBack.State,
        msg: String?
    ) {
        activity?.runOnUiThread {
            // 视图已销毁时（退出/重建）不再触碰界面
            if (!isAdded || view == null) {
                return@runOnUiThread
            }
            when (code) {
                ICameraStateCallBack.State.OPENED -> {
                    mLastFrameTime = System.currentTimeMillis()
                    mRecovering = false
                    if (mSwitching) {
                        mSwitching = false
                        mBinding.statusText.text = getString(R.string.syncing_preview)
                        // 采集卡切换参数后 HDMI 需重新锁定，延迟恢复"已连接"
                        mBinding.root.postDelayed({ updateStatusText() }, 3000)
                    } else {
                        updateStatusText()
                    }
                    // 自动重连后恢复用户选择的帧率（分辨率已在 getCameraRequest 中沿用）
                    if (mNeedReapplyFps) {
                        mNeedReapplyFps = false
                        if (mDesiredMinFps != DEFAULT_MIN_FPS || mDesiredMaxFps != DEFAULT_MAX_FPS) {
                            mBinding.root.postDelayed({
                                if (isCameraOpened()) {
                                    mAppliedFpsPair = mDesiredMinFps to mDesiredMaxFps
                                    updateFrameRate(mDesiredMinFps, mDesiredMaxFps)
                                }
                            }, 2000)
                        }
                    }
                    loadResolutions()
                    mBinding.root.postDelayed({ applyRatio() }, 300)
                }
                ICameraStateCallBack.State.CLOSED -> {
                    // 拔插/重建后相机会以默认帧率重开，需恢复用户选择的帧率
                    mNeedReapplyFps = true
                    mActualFps = 0
                    mLastFrameTime = 0L
                    mBinding.statusText.text = getString(R.string.status_disconnected)
                }
                ICameraStateCallBack.State.ERROR -> {
                    mSwitching = false
                    mBinding.statusText.text = getString(R.string.status_disconnected)
                    // 切换参数后迟迟无帧：走 USB 权限重连自动恢复，最多 2 次
                    if (msg?.contains("no frame") == true && mRecoverCount < MAX_RECOVER) {
                        mRecoverCount++
                        recoverCamera()
                    } else if (msg?.contains("no frame") == true) {
                        // 多次恢复仍无帧，多半是信号源没有输出
                        mRecoveryExhausted = true
                        mBinding.statusText.text = getString(R.string.no_signal_hint)
                        context?.let {
                            Toast.makeText(it, R.string.no_signal_hint, Toast.LENGTH_LONG).show()
                        }
                    } else {
                        context?.let {
                            Toast.makeText(it, "${getString(R.string.camera_error)}: $msg", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }
    }

    // ---------------- 分辨率 ----------------

    /**
     * 画面恢复：关闭当前相机后重新走 USB 权限流程重新打开（等同插拔重连）
     */
    private fun recoverCamera() {
        if (mRecovering) {
            return
        }
        val camera = getCurrentCamera()
        val dev = camera?.device
        if (camera == null || dev == null) {
            return
        }
        mRecovering = true
        mNeedReapplyFps = true
        mBinding.statusText.text = getString(R.string.recovering_preview)
        try {
            camera.closeCamera()
        } catch (e: Exception) {
            Logger.w(TAG, "close camera failed when recovering", e)
        }
        mBinding.root.postDelayed({
            // 已销毁或切到后台时放弃本次恢复，回到前台后由看门狗重新触发
            if (!isAdded || view == null || !isResumed) {
                mRecovering = false
                return@postDelayed
            }
            try {
                requestPermission(dev)
            } catch (e: Exception) {
                Logger.w(TAG, "request permission failed when recovering", e)
            }
        }, 1200)
    }

    private fun loadResolutions() {
        if (!isAdded || view == null) return
        val sizes = getAllPreviewSizes() ?: return
        if (sizes.isEmpty()) return
        val labels = sizes.map { "${it.width} x ${it.height}" }
        val adapter = ArrayAdapter(requireContext(), R.layout.item_spinner_dark, labels)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        mResolutionChanging = true
        mBinding.resolutionSpinner.adapter = adapter
        val current = getCurrentPreviewSize()
        if (current != null) {
            val index = sizes.indexOfFirst { it.width == current.width && it.height == current.height }
            if (index >= 0) mBinding.resolutionSpinner.setSelection(index)
        }
        mBinding.resolutionSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (mResolutionChanging) {
                    mResolutionChanging = false
                    return
                }
                val size = sizes[position]
                val current = getCurrentPreviewSize()
                if (current != null && current.width == size.width && current.height == size.height) {
                    return
                }
                mDesiredWidth = size.width
                mDesiredHeight = size.height
                mSwitching = true
                mBinding.statusText.text = getString(R.string.switching_resolution)
                updateResolution(size.width, size.height)
                mBinding.root.postDelayed({ applyRatio() }, 500)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        mResolutionChanging = false
    }

    // ---------------- 画面比例 ----------------

    private fun initRatioSpinner() {
        val labels = listOf(
            getString(R.string.ratio_origin),
            getString(R.string.ratio_cover),
            getString(R.string.ratio_stretch)
        )
        val adapter = ArrayAdapter(requireContext(), R.layout.item_spinner_dark, labels)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        mBinding.ratioSpinner.adapter = adapter
        mBinding.ratioSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                mRatioMode = position
                applyRatio()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun applyRatio() {
        val view = mTextureView ?: return
        val container = mBinding.cameraViewContainer
        val size: PreviewSize? = getCurrentPreviewSize()
        container.post {
            val cw = container.width.toFloat()
            val ch = container.height.toFloat()
            if (cw <= 0 || ch <= 0) return@post
            when (mRatioMode) {
                RATIO_ORIGIN -> {
                    view.scaleX = 1f
                    view.scaleY = 1f
                    if (size != null && size.height > 0) {
                        view.setAspectRatio(size.width, size.height)
                    }
                }
                RATIO_STRETCH -> {
                    view.scaleX = 1f
                    view.scaleY = 1f
                    view.setAspectRatio(cw.toInt(), ch.toInt())
                }
                RATIO_COVER -> {
                    if (size != null && size.height > 0) {
                        val r = size.width.toFloat() / size.height
                        view.setAspectRatio(size.width, size.height)
                        val scale = if (r > cw / ch) ch * r / cw else cw / (ch * r)
                        view.scaleX = scale
                        view.scaleY = scale
                    }
                }
            }
        }
    }

    // ---------------- 旋转 ----------------

    private fun rotatePreview() {
        mRotationIndex = (mRotationIndex + 1) % mRotateTypes.size
        setRotateType(mRotateTypes[mRotationIndex])
    }

    // ---------------- 图像调节 ----------------

    private fun initSeekBars() {
        bindSeek(mBinding.brightnessSeek) { setBrightness(it) }
        bindSeek(mBinding.contrastSeek) { setContrast(it) }
        bindSeek(mBinding.saturationSeek) { setSaturation(it) }
        bindSeek(mBinding.hueSeek) { setHue(it) }
    }

    private fun bindSeek(seek: SeekBar, apply: (Int) -> Unit) {
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {}
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                seekBar?.let { apply(it.progress) }
            }
        })
    }

    private fun resetAdjustments() {
        resetBrightness()
        resetContrast()
        resetSaturation()
        resetHue()
        mBinding.brightnessSeek.progress = 50
        mBinding.contrastSeek.progress = 50
        mBinding.saturationSeek.progress = 50
        mBinding.hueSeek.progress = 50
    }

    // ---------------- 设置面板 ----------------

    private fun toggleSettings() {
        val visible = mBinding.settingsPanel.visibility == View.VISIBLE
        mBinding.settingsPanel.visibility = if (visible) View.GONE else View.VISIBLE
        mBinding.settingsBtn.setText(if (visible) R.string.btn_settings else R.string.btn_close)
    }

    // ---------------- 主题 ----------------

    private fun initThemeSpinner() {
        val labels = listOf(
            getString(R.string.theme_system),
            getString(R.string.theme_light),
            getString(R.string.theme_dark)
        )
        val adapter = ArrayAdapter(requireContext(), R.layout.item_spinner_dark, labels)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        mBinding.themeSpinner.adapter = adapter
        val sp = requireContext().getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        val saved = sp.getInt(MainActivity.KEY_NIGHT_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        mBinding.themeSpinner.setSelection(
            when (saved) {
                AppCompatDelegate.MODE_NIGHT_NO -> 1
                AppCompatDelegate.MODE_NIGHT_YES -> 2
                else -> 0
            }
        )
        mBinding.themeSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val mode = when (position) {
                    1 -> AppCompatDelegate.MODE_NIGHT_NO
                    2 -> AppCompatDelegate.MODE_NIGHT_YES
                    else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                }
                sp.edit().putInt(MainActivity.KEY_NIGHT_MODE, mode).apply()
                if (AppCompatDelegate.getDefaultNightMode() != mode) {
                    AppCompatDelegate.setDefaultNightMode(mode)
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    // ---------------- 截图 ----------------

    private fun captureScreenshot() {
        val ctx = context ?: return
        val view = mTextureView
        if (view == null || !isCameraOpened()) {
            Toast.makeText(ctx, R.string.capture_not_preview, Toast.LENGTH_SHORT).show()
            return
        }
        val bitmap: Bitmap = view.bitmap ?: run {
            Toast.makeText(ctx, R.string.capture_failed, Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val name = "UVC_${System.currentTimeMillis()}.jpg"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                saveToMediaStore(bitmap, name)
            } else {
                saveToAppDir(bitmap, name)
            }
            Toast.makeText(ctx, R.string.capture_saved, Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            e.printStackTrace()
            Toast.makeText(ctx, R.string.capture_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun saveToMediaStore(bitmap: Bitmap, name: String) {
        val resolver = requireContext().contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/UvcMonitor")
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("insert failed")
        resolver.openOutputStream(uri)?.use { out ->
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)) {
                throw IllegalStateException("compress failed")
            }
        } ?: throw IllegalStateException("open stream failed")
    }

    private fun saveToAppDir(bitmap: Bitmap, name: String) {
        val dir = requireContext().getExternalFilesDir(Environment.DIRECTORY_PICTURES)
            ?: throw IllegalStateException("no dir")
        if (!dir.exists()) dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out ->
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)) {
                throw IllegalStateException("compress failed")
            }
        }
    }

    companion object {
        private const val TAG = "MonitorFragment"
        private const val RATIO_ORIGIN = 0
        private const val RATIO_COVER = 1
        private const val RATIO_STRETCH = 2
        private const val MAX_RECOVER = 2
        private const val STREAM_CHECK_INTERVAL_MS = 5000L
        private const val STALL_TIMEOUT_MS = 10000L
        private const val MIN_VALID_FPS = 5
        private const val DEFAULT_WIDTH = 1920
        private const val DEFAULT_HEIGHT = 1080
        private const val DEFAULT_MIN_FPS = 10
        private const val DEFAULT_MAX_FPS = 60
    }
}
