package com.qrmirror;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import org.json.JSONException;
import org.json.JSONObject;
import org.webrtc.DataChannel;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RtpParameters;
import org.webrtc.RtpReceiver;
import org.webrtc.RtpSender;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.VideoSource;
import org.webrtc.VideoTrack;
import org.webrtc.audio.JavaAudioDeviceModule;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 화면을 캡처해서 WebRTC 로 PC 브라우저에 보내고,
 * PC 에서 데이터 채널로 오는 조작 명령을 ControlService(접근성)에 넘긴다.
 */
public class MirrorService extends Service {
    static final String EXTRA_RESULT_CODE = "resultCode";
    static final String EXTRA_RESULT_DATA = "resultData";
    static final String EXTRA_PC_ID = "pcId";
    static final String EXTRA_SERVER = "server";
    static final String EXTRA_KEY = "key";
    static final String ACTION_STOP = "com.qrmirror.STOP";

    private static final String CHANNEL = "mirror";
    private static final int NOTIF_ID = 1;
    private static final int MAX_SIDE = 1280;   // 전송 해상도 긴 변 최대값
    private static final int FPS = 30;

    // ---- 액티비티에 상태 알려주기 (메인 스레드에서 호출)
    interface StatusListener { void onStatus(String text, boolean running); }
    static volatile StatusListener statusListener;
    static volatile String lastStatus = "대기 중";
    static volatile boolean running;
    private static final Handler main = new Handler(Looper.getMainLooper());

    private HandlerThread thread;
    private Handler h;

    private EglBase egl;
    private PeerConnectionFactory factory;
    private PeerConnection pc;
    private ScreenCapturer capturer;
    private SurfaceTextureHelper textureHelper;
    private VideoSource videoSource;
    private VideoTrack videoTrack;
    private DataChannel dc;
    private Signaling signaling;

    private String pcId;
    private boolean remoteSet;
    private final List<IceCandidate> pendingIce = new ArrayList<>();
    private int capW, capH;
    private Boolean lastAcc;

    static void setStatus(String text, boolean isRunning) {
        Diag.log("[상태] " + text);
        lastStatus = text;
        running = isRunning;
        main.post(() -> {
            StatusListener l = statusListener;
            if (l != null) l.onStatus(text, isRunning);
        });
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        // 화면 캡처 권한을 쓰기 전에 반드시 포그라운드 서비스가 되어 있어야 한다 (Android 10+)
        Diag.log("서비스: 포그라운드 시작");
        try {
            startForegroundCompat();
        } catch (Exception e) {
            Diag.log("포그라운드 시작 실패\n" + Diag.stack(e));
            setStatus("시작 실패: " + e.getMessage(), false);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (thread != null) {
            // 이미 미러링 중: 새 PC 로 다시 연결하려면 먼저 중지해야 함
            return START_NOT_STICKY;
        }

        int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
        Intent data = intent.getParcelableExtra(EXTRA_RESULT_DATA);
        pcId = intent.getStringExtra(EXTRA_PC_ID);
        String server = intent.getStringExtra(EXTRA_SERVER);
        String key = intent.getStringExtra(EXTRA_KEY);
        if (data == null || pcId == null) {
            stopSelf();
            return START_NOT_STICKY;
        }

        thread = new HandlerThread("mirror");
        thread.start();
        h = new Handler(thread.getLooper());
        h.post(() -> {
            try {
                startCapture(resultCode, data);
                startSignaling(server, key);
            } catch (Throwable e) {
                Diag.log("시작 실패\n" + Diag.stack(e));
                setStatus("시작 실패: " + e.getMessage(), false);
                main.post(this::stopSelf);
            }
        });
        return START_NOT_STICKY;
    }

    // ------------------------------------------------------------ 화면 캡처
    private void startCapture(int resultCode, Intent data) {
        setStatus("화면 캡처 준비 중…", true);
        Diag.log("캡처: EGL");
        egl = EglBase.create();
        Diag.log("캡처: WebRTC 초기화");
        PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(getApplicationContext())
                        .createInitializationOptions());
        factory = PeerConnectionFactory.builder()
                .setAudioDeviceModule(JavaAudioDeviceModule.builder(getApplicationContext())
                        .createAudioDeviceModule())
                .setVideoEncoderFactory(new DefaultVideoEncoderFactory(egl.getEglBaseContext(), true, true))
                .setVideoDecoderFactory(new DefaultVideoDecoderFactory(egl.getEglBaseContext()))
                .createPeerConnectionFactory();

        Diag.log("캡처: 화면 캡처 시작");
        capturer = new ScreenCapturer(resultCode, data, new MediaProjection.Callback() {
            @Override public void onStop() {
                // 사용자가 알림/시스템 UI 에서 화면 공유를 끈 경우
                main.post(MirrorService.this::stopSelf);
            }
        });
        textureHelper = SurfaceTextureHelper.create("capture", egl.getEglBaseContext());
        videoSource = factory.createVideoSource(true);
        capturer.initialize(textureHelper, getApplicationContext(), videoSource.getCapturerObserver());
        computeCaptureSize();
        capturer.startCapture(capW, capH, FPS);
        videoTrack = factory.createVideoTrack("screen", videoSource);
        Diag.log("캡처: 시작됨 " + capW + "x" + capH);
    }

    private void computeCaptureSize() {
        DisplayMetrics dm = new DisplayMetrics();
        WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        wm.getDefaultDisplay().getRealMetrics(dm);
        int w = dm.widthPixels, hgt = dm.heightPixels;
        float scale = Math.min(1f, (float) MAX_SIDE / Math.max(w, hgt));
        capW = Math.max(2, Math.round(w * scale / 2f) * 2);
        capH = Math.max(2, Math.round(hgt * scale / 2f) * 2);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // 화면 회전 시 캡처 크기를 바꿔야 영상이 찌그러지지 않는다
        if (h != null) h.postDelayed(() -> {
            if (capturer == null) return;
            computeCaptureSize();
            capturer.changeCaptureFormat(capW, capH, FPS);
        }, 300);
    }

    // ------------------------------------------------------------ 신호 & WebRTC
    private void startSignaling(String server, String key) {
        setStatus("PC 찾는 중…", true);
        signaling = new Signaling(h, new Signaling.Listener() {
            @Override public void onOpen() {
                Diag.log("신호 서버 연결됨");
                try {
                    createPeer();
                } catch (Throwable e) {
                    Diag.log("WebRTC 연결 생성 실패\n" + Diag.stack(e));
                    setStatus("연결 실패: " + e.getMessage(), false);
                    main.post(MirrorService.this::stopSelf);
                }
            }

            @Override public void onMessage(String type, String src, JSONObject payload) {
                if (!pcId.equals(src) && !"EXPIRE".equals(type)) return;
                switch (type) {
                    case "ANSWER": onAnswer(payload); break;
                    case "CANDIDATE": onRemoteCandidate(payload); break;
                    case "LEAVE":
                        setStatus("PC에서 연결을 끊었습니다", false);
                        main.post(MirrorService.this::stopSelf);
                        break;
                    case "EXPIRE":
                        setStatus("PC를 찾지 못했습니다. PC 화면의 QR을 다시 스캔하세요.", false);
                        main.post(MirrorService.this::stopSelf);
                        break;
                }
            }

            @Override public void onError(String message) {
                Diag.log("신호 서버 오류: " + message);
                // 이미 PC와 직접 연결됐으면 신호 서버는 더 필요 없다
                if (pc != null && pc.connectionState() == PeerConnection.PeerConnectionState.CONNECTED) return;
                setStatus(message, false);
                main.post(MirrorService.this::stopSelf);
            }
        });
        signaling.connect(server, key);
    }

    private void createPeer() {
        List<PeerConnection.IceServer> ice = new ArrayList<>();
        ice.add(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer());
        ice.add(PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer());
        PeerConnection.RTCConfiguration cfg = new PeerConnection.RTCConfiguration(ice);
        cfg.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        cfg.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY;

        pc = factory.createPeerConnection(cfg, new PeerConnection.Observer() {
            @Override public void onIceCandidate(IceCandidate c) { h.post(() -> sendCandidate(c)); }
            @Override public void onConnectionChange(PeerConnection.PeerConnectionState s) {
                h.post(() -> onPcState(s));
            }
            @Override public void onSignalingChange(PeerConnection.SignalingState s) {}
            @Override public void onIceConnectionChange(PeerConnection.IceConnectionState s) {}
            @Override public void onIceConnectionReceivingChange(boolean b) {}
            @Override public void onIceGatheringChange(PeerConnection.IceGatheringState s) {}
            @Override public void onIceCandidatesRemoved(IceCandidate[] cs) {}
            @Override public void onAddStream(MediaStream s) {}
            @Override public void onRemoveStream(MediaStream s) {}
            @Override public void onDataChannel(DataChannel d) {}
            @Override public void onRenegotiationNeeded() {}
            @Override public void onAddTrack(RtpReceiver r, MediaStream[] ms) {}
        });
        if (pc == null) {
            setStatus("WebRTC 초기화 실패", false);
            main.post(this::stopSelf);
            return;
        }

        RtpSender sender = pc.addTrack(videoTrack, Collections.singletonList("screen"));
        try {
            RtpParameters p = sender.getParameters();
            p.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION;
            for (RtpParameters.Encoding e : p.encodings) e.maxBitrateBps = 6_000_000;
            sender.setParameters(p);
        } catch (Exception ignored) {
        }

        DataChannel.Init init = new DataChannel.Init();
        init.ordered = true;
        dc = pc.createDataChannel("control", init);
        dc.registerObserver(new DataChannel.Observer() {
            @Override public void onBufferedAmountChange(long l) {}
            @Override public void onStateChange() {
                h.post(() -> {
                    if (dc != null && dc.state() == DataChannel.State.OPEN) {
                        lastAcc = null;
                        reportAccessibility();
                    }
                });
            }
            @Override public void onMessage(DataChannel.Buffer buffer) {
                ByteBuffer data = buffer.data;
                byte[] bytes = new byte[data.remaining()];
                data.get(bytes);
                String text = new String(bytes, StandardCharsets.UTF_8);
                main.post(() -> handleControl(text));
            }
        });

        setStatus("PC와 연결 중…", true);
        pc.createOffer(new SdpAdapter() {
            @Override public void onCreateSuccess(SessionDescription sdp) {
                h.post(() -> { if (pc == null) return; pc.setLocalDescription(new SdpAdapter() {
                    @Override public void onSetSuccess() {
                        h.post(() -> {
                            if (signaling == null) return;
                            Diag.log("연결 요청(offer) 보냄");
                            try {
                                JSONObject s = new JSONObject();
                                s.put("type", "offer");
                                s.put("sdp", sdp.description);
                                JSONObject payload = new JSONObject();
                                payload.put("sdp", s);
                                signaling.send("OFFER", pcId, payload);
                            } catch (JSONException ignored) {
                            }
                        });
                    }
                }, sdp); });
            }
            @Override public void onCreateFailure(String e) { Diag.log("offer 실패: " + e); setStatus("연결 실패: " + e, false); }
        }, new MediaConstraints());
    }

    private void onAnswer(JSONObject payload) {
        if (pc == null || payload == null) return;
        Diag.log("PC 응답(answer) 받음");
        JSONObject s = payload.optJSONObject("sdp");
        if (s == null) return;
        SessionDescription answer = new SessionDescription(SessionDescription.Type.ANSWER, s.optString("sdp"));
        pc.setRemoteDescription(new SdpAdapter() {
            @Override public void onSetSuccess() {
                h.post(() -> {
                    if (pc == null) return;
                    remoteSet = true;
                    for (IceCandidate c : pendingIce) pc.addIceCandidate(c);
                    pendingIce.clear();
                });
            }
            @Override public void onSetFailure(String e) { Diag.log("answer 적용 실패: " + e); setStatus("연결 실패: " + e, false); }
        }, answer);
    }

    private void onRemoteCandidate(JSONObject payload) {
        if (payload == null) return;
        JSONObject c = payload.optJSONObject("candidate");
        if (c == null) return;
        IceCandidate ic = new IceCandidate(c.optString("sdpMid"), c.optInt("sdpMLineIndex"), c.optString("candidate"));
        if (remoteSet && pc != null) pc.addIceCandidate(ic);
        else pendingIce.add(ic);
    }

    private void sendCandidate(IceCandidate c) {
        if (signaling == null) return;
        try {
            JSONObject cand = new JSONObject();
            cand.put("candidate", c.sdp);
            cand.put("sdpMid", c.sdpMid);
            cand.put("sdpMLineIndex", c.sdpMLineIndex);
            JSONObject payload = new JSONObject();
            payload.put("candidate", cand);
            signaling.send("CANDIDATE", pcId, payload);
        } catch (JSONException ignored) {
        }
    }

    private void onPcState(PeerConnection.PeerConnectionState s) {
        Diag.log("연결 상태: " + s);
        switch (s) {
            case CONNECTED:
                setStatus("PC에 미러링 중", true);
                h.postDelayed(accPoll, 2000);
                break;
            case DISCONNECTED:
                setStatus("연결이 불안정합니다…", true);
                break;
            case FAILED:
                setStatus("연결 실패: PC와 같은 Wi-Fi인지 확인하세요", false);
                main.post(this::stopSelf);
                break;
            default:
        }
    }

    // ------------------------------------------------------------ 원격 조작
    private void handleControl(String text) {
        try {
            JSONObject m = new JSONObject(text);
            ControlService svc = ControlService.instance;
            if (svc == null) {
                if (h != null) h.post(() -> { lastAcc = null; reportAccessibility(); });
                return;
            }
            svc.handle(m);
        } catch (JSONException ignored) {
        }
    }

    /** 접근성(원격 조작) 켜짐 여부를 PC 에 알려 안내 배너를 띄우거나 숨긴다. */
    private void reportAccessibility() {
        boolean on = ControlService.instance != null;
        if (lastAcc != null && lastAcc == on) return;
        if (dc == null || dc.state() != DataChannel.State.OPEN) return;
        lastAcc = on;
        String msg = "{\"t\":\"acc\",\"on\":" + on + "}";
        dc.send(new DataChannel.Buffer(ByteBuffer.wrap(msg.getBytes(StandardCharsets.UTF_8)), false));
    }

    private final Runnable accPoll = new Runnable() {
        @Override public void run() {
            reportAccessibility();
            if (h != null && pc != null) h.postDelayed(this, 2000);
        }
    };

    // ------------------------------------------------------------ 알림 / 정리
    private void startForegroundCompat() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "화면 미러링", NotificationManager.IMPORTANCE_LOW));
        }
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, MirrorService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent open = PendingIntent.getActivity(this, 2,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        Notification n = b.setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("PC로 화면 미러링 중")
                .setContentText("탭하면 앱을 엽니다")
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "중지", stop).build())
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    @Override
    public void onDestroy() {
        if (h != null) {
            h.removeCallbacksAndMessages(null);
            h.post(this::release);
            thread.quitSafely();
        }
        if (running) setStatus("미러링을 중지했습니다", false);
        else setStatus(lastStatus, false);
        super.onDestroy();
    }

    private void release() {
        Diag.log("서비스 정리");
        if (signaling != null) { signaling.close(pcId); signaling = null; }
        if (capturer != null) {
            try { capturer.stopCapture(); } catch (Exception ignored) {}
            capturer.dispose();
            capturer = null;
        }
        if (dc != null) { dc.unregisterObserver(); dc.dispose(); dc = null; }
        if (pc != null) { pc.dispose(); pc = null; }
        if (videoTrack != null) { videoTrack.dispose(); videoTrack = null; }
        if (videoSource != null) { videoSource.dispose(); videoSource = null; }
        if (textureHelper != null) { textureHelper.dispose(); textureHelper = null; }
        if (factory != null) { factory.dispose(); factory = null; }
        if (egl != null) { egl.release(); egl = null; }
    }

    /** SdpObserver 기본 구현 */
    private static class SdpAdapter implements SdpObserver {
        @Override public void onCreateSuccess(SessionDescription sdp) {}
        @Override public void onSetSuccess() {}
        @Override public void onCreateFailure(String e) {}
        @Override public void onSetFailure(String e) {}
    }
}
