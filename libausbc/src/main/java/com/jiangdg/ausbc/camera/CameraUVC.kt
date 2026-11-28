/*
 * Copyright 2017-2023 Jiangdg
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.jiangdg.ausbc.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.usb.UsbDevice
import android.provider.MediaStore
import android.view.Surface
import android.view.SurfaceView
import android.view.TextureView
import com.jiangdg.ausbc.MultiCameraClient
import com.jiangdg.ausbc.MultiCameraClient.Companion.CAPTURE_TIMES_OUT_SEC
import com.jiangdg.ausbc.MultiCameraClient.Companion.MAX_NV21_DATA
import com.jiangdg.ausbc.callback.ICameraStateCallBack
import com.jiangdg.ausbc.callback.ICaptureCallBack
import com.jiangdg.ausbc.callback.IPreviewDataCallBack
import com.jiangdg.ausbc.camera.bean.PreviewSize
import com.jiangdg.ausbc.utils.CameraUtils
import com.jiangdg.ausbc.utils.Logger
import com.jiangdg.ausbc.utils.MediaUtils
import com.jiangdg.ausbc.utils.Utils
import com.jiangdg.ausbc.widget.IAspectRatio
import com.jiangdg.uvc.IFrameCallback
import com.jiangdg.uvc.UVCCamera
import java.io.File
import java.util.concurrent.TimeUnit

/** UVC Camera
 *
 * @author Created by jiangdg on 2023/1/15
 */
class CameraUVC(ctx: Context, device: UsbDevice) : MultiCameraClient.ICamera(ctx, device) {
    private var mUvcCamera: UVCCamera? = null
    private var mMinFps = MIN_FS
    private var mMaxFps = MAX_FPS
    private val mCameraPreviewSize by lazy {
        arrayListOf<PreviewSize>()
    }

    private val frameCallBack = IFrameCallback { frame ->
        frame?.apply {
            frame.position(0)
            val data = ByteArray(capacity())
            get(data)
            mCameraRequest?.apply {
                if (data.size != previewWidth * previewHeight * 3 / 2) {
                    return@IFrameCallback
                }
                // for preview callback
                mPreviewDataCbList.forEach { cb ->
                    cb?.onPreviewData(data, previewWidth, previewHeight, IPreviewDataCallBack.DataFormat.NV21)
                }
                // for image
                if (mNV21DataQueue.size >= MAX_NV21_DATA) {
                    mNV21DataQueue.removeLast()
                }
                mNV21DataQueue.offerFirst(data)
                // for video
                // avoid preview size changed
                putVideoData(data)
            }
        }
    }

    override fun getAllPreviewSizes(aspectRatio: Double?): MutableList<PreviewSize> {
        val previewSizeList = arrayListOf<PreviewSize>()
        if (mUvcCamera?.supportedSizeList?.isNotEmpty() == true) {
            mUvcCamera?.supportedSizeList
        }  else {
            mUvcCamera?.getSupportedSizeList(UVCCamera.FRAME_FORMAT_YUYV)
        }?.let { sizeList ->
            if (mCameraPreviewSize.isEmpty()) {
                mCameraPreviewSize.clear()
                sizeList.forEach { size->
                    val width = size.width
                    val height = size.height
                    mCameraPreviewSize.add(PreviewSize(width, height))
                }
            }
            mCameraPreviewSize
        }?.onEach { size ->
            val width = size.width
            val height = size.height
            val ratio = width.toDouble() / height
            if (aspectRatio == null || aspectRatio == ratio) {
                previewSizeList.add(PreviewSize(width, height))
            }
        }
        if (Utils.debugCamera) {
            Logger.i(TAG, "aspect ratio = $aspectRatio, getAllPreviewSizes = $previewSizeList, ")
        }

        return previewSizeList
    }

    override fun <T> openCameraInternal(cameraView: T) {
        if (Utils.isTargetSdkOverP(ctx) && !CameraUtils.hasCameraPermission(ctx)) {
            closeCamera()
            postStateEvent(ICameraStateCallBack.State.ERROR, "Has no CAMERA permission.")
            Logger.e(TAG,"open camera failed, need Manifest.permission.CAMERA permission when targetSdk>=28")
            return
        }
        if (mCtrlBlock == null) {
            closeCamera()
            postStateEvent(ICameraStateCallBack.State.ERROR, "Usb control block can not be null ")
            return
        }
        // 1. create a UVCCamera
        val request = mCameraRequest!!
        try {
            mUvcCamera = UVCCamera().apply {
                open(mCtrlBlock)
            }
        } catch (e: Exception) {
            closeCamera()
            postStateEvent(ICameraStateCallBack.State.ERROR, "open camera failed ${e.localizedMessage}")
            Logger.e(TAG, "open camera failed.", e)
        }

        // 2. set preview size and register preview callback
        var previewSize = getSuitableSize(request.previewWidth, request.previewHeight).apply {
            mCameraRequest!!.previewWidth = width
            mCameraRequest!!.previewHeight = height
        }
        try {
            Logger.i(TAG, "getSuitableSize: $previewSize")
            if (! isPreviewSizeSupported(previewSize)) {
                closeCamera()
                postStateEvent(ICameraStateCallBack.State.ERROR, "unsupported preview size")
                Logger.e(TAG, "open camera failed, preview size($previewSize) unsupported-> ${mUvcCamera?.supportedSizeList}")
                return
            }
            initEncodeProcessor(previewSize.width, previewSize.height)
            // if give custom minFps or maxFps or unsupported preview size
            // this method will fail
            mUvcCamera?.setPreviewSize(
                previewSize.width,
                previewSize.height,
                MIN_FS,
                MAX_FPS,
                UVCCamera.FRAME_FORMAT_MJPEG,
                UVCCamera.DEFAULT_BANDWIDTH
            )
        } catch (e: Exception) {
            try {
                previewSize = getSuitableSize(request.previewWidth, request.previewHeight).apply {
                    mCameraRequest!!.previewWidth = width
                    mCameraRequest!!.previewHeight = height
                }
                if (! isPreviewSizeSupported(previewSize)) {
                    postStateEvent(ICameraStateCallBack.State.ERROR, "unsupported preview size")
                    closeCamera()
                    Logger.e(TAG, "open camera failed, preview size($previewSize) unsupported-> ${mUvcCamera?.supportedSizeList}")
                    return
                }
                Logger.e(TAG, " setPreviewSize failed, try to use yuv format...")
                mUvcCamera?.setPreviewSize(
                    previewSize.width,
                    previewSize.height,
                    MIN_FS,
                    MAX_FPS,
                    UVCCamera.FRAME_FORMAT_YUYV,
                    UVCCamera.DEFAULT_BANDWIDTH
                )
            } catch (e: Exception) {
                closeCamera()
                postStateEvent(ICameraStateCallBack.State.ERROR, "err: ${e.localizedMessage}")
                Logger.e(TAG, " setPreviewSize failed, even using yuv format", e)
                return
            }
        }
        // if not opengl render or opengl render with preview callback
        // there should opened
        if (! isNeedGLESRender || mCameraRequest!!.isRawPreviewData || mCameraRequest!!.isCaptureRawImage) {
            mUvcCamera?.setFrameCallback(frameCallBack, UVCCamera.PIXEL_FORMAT_YUV420SP)
        }
        // 3. start preview
        when(cameraView) {
            is Surface -> {
                mUvcCamera?.setPreviewDisplay(cameraView)
            }
            is SurfaceTexture -> {
                mUvcCamera?.setPreviewTexture(cameraView)
            }
            is SurfaceView -> {
                mUvcCamera?.setPreviewDisplay(cameraView.holder)
            }
            is TextureView -> {
                mUvcCamera?.setPreviewTexture(cameraView.surfaceTexture)
            }
            else -> {
                throw IllegalStateException("Only support Surface or SurfaceTexture or SurfaceView or TextureView or GLSurfaceView--$cameraView")
            }
        }
        mUvcCamera?.autoFocus = true
        mUvcCamera?.autoWhiteBlance = true
        mUvcCamera?.startPreview()
        mUvcCamera?.updateCameraParams()
        isPreviewed = true
        postStateEvent(ICameraStateCallBack.State.OPENED)
        if (Utils.debugCamera) {
            Logger.i(TAG, " start preview, name = ${device.deviceName}, preview=$previewSize")
        }
    }

    override fun closeCameraInternal() {
        postStateEvent(ICameraStateCallBack.State.CLOSED)
        isPreviewed = false
        releaseEncodeProcessor()
        mUvcCamera?.destroy()
        mUvcCamera = null
        if (Utils.debugCamera) {
            Logger.i(TAG, " stop preview, name = ${device.deviceName}")
        }
    }

    /**
     * 原地切换分辨率：不销毁设备、不重新 uvc_open，
     * 只在已打开的设备上重新协商预览尺寸。
     * 部分采集卡（如 MS2130 方案）销毁重开会导致视频流失效。
     */
    override fun updateResolutionInternal(width: Int, height: Int) {
        val camera = mUvcCamera
        val request = mCameraRequest
        if (camera == null || request == null || !isPreviewed) {
            super.updateResolutionInternal(width, height)
            return
        }
        val oldWidth = request.previewWidth
        val oldHeight = request.previewHeight
        val target = getSuitableSize(width, height) ?: PreviewSize(width, height)
        val ok = renegotiatePreview(
            camera,
            target.width, target.height,
            mMinFps, mMaxFps,
            oldWidth, oldHeight
        )
        if (!ok) {
            // 已在 renegotiatePreview 内恢复原参数，需重新启动流避免黑屏
            resumePreview(camera)
            postStateEvent(ICameraStateCallBack.State.ERROR, "unsupported resolution")
            return
        }
        request.previewWidth = target.width
        request.previewHeight = target.height
        resumePreview(camera)
        postStateEvent(ICameraStateCallBack.State.OPENED)
        Logger.i(TAG, " updateResolutionInternal success: ${request.previewWidth}x${request.previewHeight}")
    }

    /**
     * 原地切换帧率：同样不销毁设备，仅在已打开的设备上重新协商帧间隔
     */
    override fun updateFrameRateInternal(minFps: Int, maxFps: Int) {
        val camera = mUvcCamera
        val request = mCameraRequest
        if (camera == null || request == null || !isPreviewed) {
            super.updateFrameRateInternal(minFps, maxFps)
            return
        }
        val oldMin = mMinFps
        val oldMax = mMaxFps
        val ok = renegotiatePreview(
            camera,
            request.previewWidth, request.previewHeight,
            minFps, maxFps,
            request.previewWidth, request.previewHeight
        )
        if (!ok) {
            // 失败时恢复原帧率区间，并重新启动流
            renegotiatePreview(
                camera,
                request.previewWidth, request.previewHeight,
                oldMin, oldMax,
                request.previewWidth, request.previewHeight
            )
            resumePreview(camera)
            postStateEvent(ICameraStateCallBack.State.ERROR, "set frame rate failed")
            return
        }
        mMinFps = minFps
        mMaxFps = maxFps
        resumePreview(camera)
        postStateEvent(ICameraStateCallBack.State.OPENED)
        Logger.i(TAG, " updateFrameRateInternal success: $minFps~$maxFps fps")
    }

    /**
     * 重新协商预览参数（先 MJPEG 后 YUYV），失败时恢复 fallback 尺寸
     * @return 是否协商成功
     */
    private fun renegotiatePreview(
        camera: UVCCamera,
        width: Int,
        height: Int,
        minFps: Int,
        maxFps: Int,
        fallbackWidth: Int,
        fallbackHeight: Int
    ): Boolean {
        try {
            camera.stopPreview()
        } catch (e: Exception) {
            Logger.w(TAG, "stop preview failed before renegotiate", e)
        }
        try {
            camera.setPreviewSize(
                width, height,
                minFps, maxFps,
                UVCCamera.FRAME_FORMAT_MJPEG,
                UVCCamera.DEFAULT_BANDWIDTH
            )
            return true
        } catch (e: Exception) {
            Logger.w(TAG, " setPreviewSize(mjpeg) failed ${e.localizedMessage}, try yuv format...")
            try {
                camera.setPreviewSize(
                    width, height,
                    minFps, maxFps,
                    UVCCamera.FRAME_FORMAT_YUYV,
                    UVCCamera.DEFAULT_BANDWIDTH
                )
                return true
            } catch (e2: Exception) {
                Logger.e(TAG, " setPreviewSize(yuv) failed", e2)
            }
        }
        // 恢复 fallback 参数，避免黑屏
        try {
            camera.setPreviewSize(
                fallbackWidth, fallbackHeight,
                mMinFps, mMaxFps,
                UVCCamera.FRAME_FORMAT_MJPEG,
                UVCCamera.DEFAULT_BANDWIDTH
            )
        } catch (ignored: Exception) {
            try {
                camera.setPreviewSize(
                    fallbackWidth, fallbackHeight,
                    mMinFps, mMaxFps,
                    UVCCamera.FRAME_FORMAT_YUYV,
                    UVCCamera.DEFAULT_BANDWIDTH
                )
            } catch (ignored2: Exception) {
            }
        }
        return false
    }

    /**
     * 重新挂载预览目标并启动视频流
     */
    private fun resumePreview(camera: UVCCamera, retryCount: Int = 0) {
        val request = mCameraRequest ?: return
        if (isNeedGLESRender) {
            // 切换分辨率后必须同步渲染缓冲尺寸，否则生产者无法写入新尺寸帧
            mRenderManager?.setRenderSize(request.previewWidth, request.previewHeight)
            mRenderManager?.getCameraSurfaceTexture()?.let { camera.setPreviewTexture(it) }
        } else {
            when (val view = mCameraView) {
                is Surface -> camera.setPreviewDisplay(view)
                is SurfaceTexture -> camera.setPreviewTexture(view)
                is SurfaceView -> camera.setPreviewDisplay(view.holder)
                is TextureView -> view.surfaceTexture?.let { camera.setPreviewTexture(it) }
                is IAspectRatio -> view.getSurface()?.let { camera.setPreviewDisplay(it) }
            }
        }
        camera.startPreview()
        camera.updateCameraParams()
        scheduleStreamWatchdog(retryCount)
    }

    /**
     * 切参数后检测帧心跳：长时间无帧则重试一次，仍失败则上报错误由上层恢复
     */
    private fun scheduleStreamWatchdog(retryCount: Int) {
        val handler = mCameraHandler ?: return
        if (!isNeedGLESRender) {
            return
        }
        val startAt = android.os.SystemClock.elapsedRealtime()
        handler.postDelayed({
            if (!isPreviewed) {
                return@postDelayed
            }
            val last = mRenderManager?.lastFrameTimestamp ?: 0L
            if (last >= startAt) {
                Logger.i(TAG, "watchdog: frames resumed, retryCount = $retryCount")
                return@postDelayed
            }
            if (retryCount < 1) {
                Logger.w(TAG, "watchdog: no frame after switching, retry start preview")
                try {
                    mUvcCamera?.stopPreview()
                } catch (ignored: Exception) {
                }
                mUvcCamera?.let { resumePreview(it, retryCount + 1) }
            } else {
                Logger.e(TAG, "watchdog: still no frame, report error")
                postStateEvent(ICameraStateCallBack.State.ERROR, "no frame after switching")
            }
        }, WATCHDOG_DELAY_MS)
    }

    override fun captureImageInternal(savePath: String?, callback: ICaptureCallBack) {
        mSaveImageExecutor.submit {
            if (! CameraUtils.hasStoragePermission(ctx)) {
                mMainHandler.post {
                    callback.onError("have no storage permission")
                }
                Logger.e(TAG,"open camera failed, have no storage permission")
                return@submit
            }
            if (! isPreviewed) {
                mMainHandler.post {
                    callback.onError("camera not previewing")
                }
                Logger.i(TAG, "captureImageInternal failed, camera not previewing")
                return@submit
            }
            val data = mNV21DataQueue.pollFirst(CAPTURE_TIMES_OUT_SEC, TimeUnit.SECONDS)
            if (data == null) {
                mMainHandler.post {
                    callback.onError("Times out")
                }
                Logger.i(TAG, "captureImageInternal failed, times out.")
                return@submit
            }
            mMainHandler.post {
                callback.onBegin()
            }
            val date = mDateFormat.format(System.currentTimeMillis())
            val title = savePath ?: "IMG_AUSBC_$date"
            val displayName = savePath ?: "$title.jpg"
            val path = savePath ?: "$mCameraDir/$displayName"
            val location = Utils.getGpsLocation(ctx)
            val width = mCameraRequest!!.previewWidth
            val height = mCameraRequest!!.previewHeight
            val ret = MediaUtils.saveYuv2Jpeg(path, data, width, height)
            if (! ret) {
                val file = File(path)
                if (file.exists()) {
                    file.delete()
                }
                mMainHandler.post {
                    callback.onError("save yuv to jpeg failed.")
                }
                Logger.w(TAG, "save yuv to jpeg failed.")
                return@submit
            }
            val values = ContentValues()
            values.put(MediaStore.Images.ImageColumns.TITLE, title)
            values.put(MediaStore.Images.ImageColumns.DISPLAY_NAME, displayName)
            values.put(MediaStore.Images.ImageColumns.DATA, path)
            values.put(MediaStore.Images.ImageColumns.DATE_TAKEN, date)
            values.put(MediaStore.Images.ImageColumns.LONGITUDE, location?.longitude)
            values.put(MediaStore.Images.ImageColumns.LATITUDE, location?.latitude)
            ctx.contentResolver?.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            mMainHandler.post {
                callback.onComplete(path)
            }
            if (Utils.debugCamera) { Logger.i(TAG, "captureImageInternal save path = $path") }
        }
    }

    /**
     * Is mic supported
     *
     * @return true camera support mic
     */
    fun isMicSupported() = CameraUtils.isCameraContainsMic(this.device)

    /**
     * Send camera command
     *
     * This method cannot be verified, please use it with caution
     */
    fun sendCameraCommand(command: Int) {
        mCameraHandler?.post {
            mUvcCamera?.sendCommand(command)
        }
    }

    /**
     * Set auto focus
     *
     * @param enable true enable auto focus
     */
    fun setAutoFocus(enable: Boolean) {
        mUvcCamera?.autoFocus = enable
    }

    /**
     * Get auto focus
     *
     * @return true enable auto focus
     */
    fun getAutoFocus() = mUvcCamera?.autoFocus

    /**
     * Reset auto focus
     */
    fun resetAutoFocus() {
        mUvcCamera?.resetFocus()
    }

    /**
     * Set auto white balance
     *
     * @param autoWhiteBalance true enable auto white balance
     */
    fun setAutoWhiteBalance(autoWhiteBalance: Boolean) {
        mUvcCamera?.autoWhiteBlance = autoWhiteBalance
    }

    /**
     * Get auto white balance
     *
     * @return true enable auto white balance
     */
    fun getAutoWhiteBalance() = mUvcCamera?.autoWhiteBlance

    /**
     * Set zoom
     *
     * @param zoom zoom value, 0 means reset
     */
    fun setZoom(zoom: Int) {
        mUvcCamera?.zoom = zoom
    }

    /**
     * Get zoom
     */
    fun getZoom() = mUvcCamera?.zoom

    /**
     * Reset zoom
     */
    fun resetZoom() {
        mUvcCamera?.resetZoom()
    }

    /**
     * Set gain
     *
     * @param gain gain value, 0 means reset
     */
    fun setGain(gain: Int) {
        mUvcCamera?.gain = gain
    }

    /**
     * Get gain
     */
    fun getGain() = mUvcCamera?.gain

    /**
     * Reset gain
     */
    fun resetGain() {
        mUvcCamera?.resetGain()
    }

    /**
     * Set gamma
     *
     * @param gamma gamma value, 0 means reset
     */
    fun setGamma(gamma: Int) {
        mUvcCamera?.gamma = gamma
    }

    /**
     * Get gamma
     */
    fun getGamma() = mUvcCamera?.gamma

    /**
     * Reset gamma
     */
    fun resetGamma() {
        mUvcCamera?.resetGamma()
    }

    /**
     * Set brightness
     *
     * @param brightness brightness value, 0 means reset
     */
    fun setBrightness(brightness: Int) {
        mUvcCamera?.brightness = brightness
    }

    /**
     * Get brightness
     */
    fun getBrightness() = mUvcCamera?.brightness

    /**
     * Reset brightnes
     */
    fun resetBrightness() {
        mUvcCamera?.resetBrightness()
    }

    /**
     * Set contrast
     *
     * @param contrast contrast value, 0 means reset
     */
    fun setContrast(contrast: Int) {
        mUvcCamera?.contrast = contrast
    }

    /**
     * Get contrast
     */
    fun getContrast() = mUvcCamera?.contrast

    /**
     * Reset contrast
     */
    fun resetContrast() {
        mUvcCamera?.resetContrast()
    }

    /**
     * Set sharpness
     *
     * @param sharpness sharpness value, 0 means reset
     */
    fun setSharpness(sharpness: Int) {
        mUvcCamera?.sharpness = sharpness
    }

    /**
     * Get sharpness
     */
    fun getSharpness() = mUvcCamera?.sharpness

    /**
     * Reset sharpness
     */
    fun resetSharpness() {
        mUvcCamera?.resetSharpness()
    }

    /**
     * Set saturation
     *
     * @param saturation saturation value, 0 means reset
     */
    fun setSaturation(saturation: Int) {
        mUvcCamera?.saturation = saturation
    }

    /**
     * Get saturation
     */
    fun getSaturation() = mUvcCamera?.saturation

    /**
     * Reset saturation
     */
    fun resetSaturation() {
        mUvcCamera?.resetSaturation()
    }

    /**
     * Set hue
     *
     * @param hue hue value, 0 means reset
     */
    fun setHue(hue: Int) {
        mUvcCamera?.hue = hue
    }

    /**
     * Get hue
     */
    fun getHue() = mUvcCamera?.hue

    /**
     * Reset saturation
     */
    fun resetHue() {
        mUvcCamera?.resetHue()
    }

    companion object {
        private const val TAG = "CameraUVC"
        private const val MIN_FS = 10
        private const val MAX_FPS = 60
        /** 无帧检测延时：给采集卡预留 HDMI 重新锁定时间（约 5 秒） */
        private const val WATCHDOG_DELAY_MS = 7000L
    }
}