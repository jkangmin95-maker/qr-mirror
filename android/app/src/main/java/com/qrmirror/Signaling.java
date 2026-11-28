package com.qrmirror;

import android.os.Handler;

import org.json.JSONException;
import org.json.JSONObject;

import java.security.SecureRandom;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

/**
 * PeerJS 신호 서버 프로토콜(웹소켓 JSON) 최소 구현.
 * WebRTC 연결을 맺을 때 offer/answer/ICE 후보를 PC 브라우저와 주고받는 데만 쓴다.
 * 모든 콜백은 생성 시 넘긴 handler 스레드에서 호출된다.
 */
class Signaling {
    interface Listener {
        void onOpen();
        void onMessage(String type, String src, JSONObject payload);
        void onError(String message);
    }

    private static final String ALPHABET = "abcdefghijkmnpqrstuvwxyz23456789";
    private static final SecureRandom RNG = new SecureRandom();

    private final OkHttpClient client = new OkHttpClient.Builder()
            .pingInterval(20, TimeUnit.SECONDS)
            .build();
    private final Handler handler;
    private final Listener listener;
    final String myId = "qrm-p-" + random(14);
    /** PeerJS 서버는 OFFER/ANSWER/CANDIDATE payload 에 type, connectionId 가 없으면 연결을 끊는다 */
    final String connectionId = "mc_" + random(12);
    private WebSocket ws;
    private boolean closed;

    private final Runnable heartbeat = new Runnable() {
        @Override public void run() {
            if (closed || ws == null) return;
            ws.send("{\"type\":\"HEARTBEAT\"}");
            handler.postDelayed(this, 5000);
        }
    };

    Signaling(Handler handler, Listener listener) {
        this.handler = handler;
        this.listener = listener;
    }

    static String random(int n) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) sb.append(ALPHABET.charAt(RNG.nextInt(ALPHABET.length())));
        return sb.toString();
    }

    /** server 예: wss://0.peerjs.com:443/ */
    void connect(String server, String key) {
        if (!server.endsWith("/")) server += "/";
        String url = server + "peerjs?key=" + key + "&id=" + myId + "&token=" + random(12) + "&version=1.5.4";
        // OkHttp 는 ws(s):// 를 http(s):// 로 받아도 되지만 둘 다 지원
        ws = client.newWebSocket(new Request.Builder().url(url).build(), new WebSocketListener() {
            @Override public void onMessage(WebSocket w, String text) {
                handler.post(() -> dispatch(text));
            }
            @Override public void onFailure(WebSocket w, Throwable t, Response r) {
                handler.post(() -> { if (!closed) listener.onError("신호 서버 연결 실패: " + t.getMessage()); });
            }
            @Override public void onClosed(WebSocket w, int code, String reason) {
                handler.post(() -> { if (!closed) listener.onError("신호 서버 연결이 끊겼습니다"); });
            }
        });
    }

    private void dispatch(String text) {
        if (closed) return;
        try {
            JSONObject m = new JSONObject(text);
            String type = m.optString("type");
            switch (type) {
                case "OPEN":
                    handler.postDelayed(heartbeat, 5000);
                    listener.onOpen();
                    break;
                case "ERROR":
                case "ID-TAKEN":
                case "INVALID-KEY":
                    JSONObject p = m.optJSONObject("payload");
                    listener.onError("신호 서버 오류: " + (p != null ? p.optString("msg") : type));
                    break;
                default:
                    listener.onMessage(type, m.optString("src", null), m.optJSONObject("payload"));
            }
        } catch (JSONException ignored) {
        }
    }

    void send(String type, String dst, JSONObject payload) {
        if (closed || ws == null) return;
        try {
            JSONObject m = new JSONObject();
            m.put("type", type);
            m.put("dst", dst);
            JSONObject p = payload != null ? payload : new JSONObject();
            if (!p.has("type")) p.put("type", "media");
            if (!p.has("connectionId")) p.put("connectionId", connectionId);
            m.put("payload", p);
            ws.send(m.toString());
        } catch (JSONException ignored) {
        }
    }

    void close(String leaveTo) {
        if (closed) return;
        if (leaveTo != null) send("LEAVE", leaveTo, null);
        closed = true;
        handler.removeCallbacks(heartbeat);
        if (ws != null) ws.close(1000, "bye");
        client.dispatcher().executorService().shutdown();
    }
}
