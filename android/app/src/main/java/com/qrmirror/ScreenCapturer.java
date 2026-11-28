package com.qrmirror;

import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.view.Surface;

import org.webrtc.CapturerObserver;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.ThreadUtils;
import org.webrtc.VideoCapturer;
import org.webrtc.VideoFrame;
import org.webrtc.VideoSink;

/**
 * MediaProjection 화면 캡처러.
 * org.webrtc.ScreenCapturerAndroid 는 해상도를 바꿀 때 VirtualDisplay 를 다시 만드는데,
 * Android 14 부터는 하나의 MediaProjection 으로 VirtualDisplay 를 한 번만 만들 수 있어
 * 화면 회전 시 오류가 난다. 여기서는 VirtualDisplay.resize() 로 크기만 바꾼다.
 */
class ScreenCapturer implements VideoCapturer, VideoSink {
    private static final int DPI = 400;

    private final int resultCode;
    private final Intent resultData;
    private final MediaProjection.Callback callback;

    private SurfaceTextureHelper textureHelper;
    private CapturerObserver observer;
    private MediaProjectionManager manager;
    private MediaProjection projection;
    private VirtualDisplay display;
    private Surface surface;

    ScreenCapturer(int resultCode, Intent resultData, MediaProjection.Callback callback) {
        this.resultCode = resultCode;
        this.resultData = resultData;
        this.callback = callback;
    }

    @Override
    public void initialize(SurfaceTextureHelper helper, Context context, CapturerObserver obs) {
        textureHelper = helper;
        observer = obs;
        manager = (MediaProjectionManager) context.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
    }

    @Override
    public synchronized void startCapture(int width, int height, int fps) {
        projection = manager.getMediaProjection(resultCode, resultData);
        if (projection == null) throw new IllegalStateException("화면 캡처 권한을 얻지 못했습니다");
        // Android 14+: createVirtualDisplay 전에 콜백 등록 필수
        projection.registerCallback(callback, textureHelper.getHandler());
        textureHelper.setTextureSize(width, height);
        surface = new Surface(textureHelper.getSurfaceTexture());
        display = projection.createVirtualDisplay("qrmirror", width, height, DPI,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null);
        observer.onCapturerStarted(true);
        textureHelper.startListening(this);
    }

    @Override
    public synchronized void changeCaptureFormat(int width, int height, int fps) {
        if (display == null) return;
        textureHelper.getHandler().post(() -> {
            synchronized (ScreenCapturer.this) {
                if (display == null) return;
                textureHelper.setTextureSize(width, height);
                display.resize(width, height, DPI);
            }
        });
    }

    @Override
    public synchronized void stopCapture() {
        if (textureHelper == null) return;
        ThreadUtils.invokeAtFrontUninterruptibly(textureHelper.getHandler(), () -> {
            synchronized (ScreenCapturer.this) {
                textureHelper.stopListening();
                if (observer != null) observer.onCapturerStopped();
                if (display != null) { display.release(); display = null; }
                if (surface != null) { surface.release(); surface = null; }
                if (projection != null) {
                    projection.unregisterCallback(callback);
                    projection.stop();
                    projection = null;
                }
            }
        });
    }

    @Override public void onFrame(VideoFrame frame) { observer.onFrameCaptured(frame); }
    @Override public void dispose() {}
    @Override public boolean isScreencast() { return true; }
}
