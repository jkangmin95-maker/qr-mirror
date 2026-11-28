package com.qrmirror;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.graphics.Path;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * PC 에서 온 마우스 조작을 실제 터치 제스처로 실행하는 접근성 서비스.
 * 좌표는 0~1 로 정규화되어 오며, 현재 화면 크기(회전 반영)에 맞춰 변환한다.
 * handle() 은 메인 스레드에서 호출된다.
 */
public class ControlService extends AccessibilityService {
    static volatile ControlService instance;

    private static final int MAX_POINTS = 300;
    private static final float TAP_SLOP_PX = 18f;
    private static final long LONG_PRESS_MS = 450;

    private final List<float[]> points = new ArrayList<>();
    private long downTime;
    private boolean down;

    @Override protected void onServiceConnected() { instance = this; }
    @Override public void onAccessibilityEvent(AccessibilityEvent event) {}
    @Override public void onInterrupt() {}
    @Override public void onDestroy() { instance = null; super.onDestroy(); }
    @Override public boolean onUnbind(android.content.Intent intent) { instance = null; return super.onUnbind(intent); }

    void handle(JSONObject m) {
        switch (m.optString("t")) {
            case "down":
                points.clear();
                points.add(toPx(m));
                downTime = SystemClock.uptimeMillis();
                down = true;
                break;
            case "move":
                if (!down) return;
                if (points.size() >= MAX_POINTS) points.remove(points.size() / 2); // 너무 길면 중간을 솎아냄
                points.add(toPx(m));
                break;
            case "up":
                if (!down) return;
                down = false;
                points.add(toPx(m));
                performStroke(SystemClock.uptimeMillis() - downTime);
                break;
            case "scroll":
                scroll(toPx(m), m.optDouble("d", 1));
                break;
            case "key":
                key(m.optString("k"));
                break;
            case "text":
                typeText(m.optString("s"));
                break;
        }
    }

    // ------------------------------------------------------------ 좌표
    private DisplayMetrics screen() {
        DisplayMetrics dm = new DisplayMetrics();
        ((WindowManager) getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay().getRealMetrics(dm);
        return dm;
    }

    private float[] toPx(JSONObject m) {
        DisplayMetrics dm = screen();
        float x = (float) clamp(m.optDouble("x", 0.5)) * (dm.widthPixels - 1);
        float y = (float) clamp(m.optDouble("y", 0.5)) * (dm.heightPixels - 1);
        return new float[]{x, y};
    }

    private static double clamp(double v) { return Math.max(0, Math.min(1, v)); }

    // ------------------------------------------------------------ 제스처
    private void performStroke(long elapsed) {
        if (points.isEmpty()) return;
        float[] first = points.get(0);
        float maxDist = 0;
        for (float[] p : points) maxDist = Math.max(maxDist, (float) Math.hypot(p[0] - first[0], p[1] - first[1]));

        Path path = new Path();
        path.moveTo(first[0], first[1]);
        long duration;
        if (maxDist < TAP_SLOP_PX) {
            // 탭 또는 길게 누르기
            duration = elapsed >= LONG_PRESS_MS ? Math.min(elapsed, 3000) : 60;
        } else {
            // 드래그/스와이프: 마우스로 움직인 경로를 그대로 재생
            for (int i = 1; i < points.size(); i++) path.lineTo(points.get(i)[0], points.get(i)[1]);
            duration = Math.max(80, Math.min(elapsed, 5000));
        }
        points.clear();
        dispatch(path, duration);
    }

    private void scroll(float[] at, double amount) {
        DisplayMetrics dm = screen();
        float dist = (float) (Math.max(-3, Math.min(3, amount)) * dm.heightPixels * 0.18);
        float startY = at[1];
        float endY = Math.max(1, Math.min(dm.heightPixels - 2, startY - dist)); // 휠 아래 = 손가락 위로
        if (Math.abs(endY - startY) < 10) return;
        Path path = new Path();
        path.moveTo(at[0], startY);
        path.lineTo(at[0], endY);
        dispatch(path, 180);
    }

    private void dispatch(Path path, long duration) {
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, duration))
                .build();
        dispatchGesture(g, null, null);
    }

    // ------------------------------------------------------------ 버튼 / 글자
    private void key(String k) {
        switch (k) {
            case "back": performGlobalAction(GLOBAL_ACTION_BACK); break;
            case "home": performGlobalAction(GLOBAL_ACTION_HOME); break;
            case "recents": performGlobalAction(GLOBAL_ACTION_RECENTS); break;
            case "notifications": performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS); break;
            case "backspace": editText(null, true); break;
            case "enter": pressEnter(); break;
        }
    }

    private void typeText(String s) {
        if (s != null && !s.isEmpty()) editText(s, false);
    }

    /** 현재 포커스된 입력칸 끝에 글자를 붙이거나(append) 마지막 글자를 지운다. */
    private void editText(String append, boolean backspace) {
        AccessibilityNodeInfo node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (node == null || !node.isEditable()) return;
        CharSequence cur = node.getText();
        if (cur == null || (Build.VERSION.SDK_INT >= 26 && node.isShowingHintText())) cur = "";
        String next;
        if (backspace) {
            if (cur.length() == 0) return;
            // 이모지 같은 서로게이트 쌍은 두 글자를 함께 지운다
            int cut = cur.length() >= 2 && Character.isLowSurrogate(cur.charAt(cur.length() - 1)) ? 2 : 1;
            next = cur.subSequence(0, cur.length() - cut).toString();
        } else {
            next = cur + append;
        }
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, next);
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        // 커서를 끝으로
        Bundle sel = new Bundle();
        sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, next.length());
        sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, next.length());
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel);
    }

    private void pressEnter() {
        AccessibilityNodeInfo node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (node == null) return;
        if (Build.VERSION.SDK_INT >= 30) {
            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
        }
    }
}
