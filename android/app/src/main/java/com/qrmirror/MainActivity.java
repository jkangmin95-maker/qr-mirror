package com.qrmirror;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import com.google.zxing.client.android.Intents;
import com.google.zxing.integration.android.IntentIntegrator;
import com.google.zxing.integration.android.IntentResult;

public class MainActivity extends Activity {
    private static final int REQ_PROJECTION = 1001;

    private TextView status, accState;
    private Button scan, stop, acc;

    // 스캔한 QR 에서 꺼낸 연결 정보 (화면 공유 허락을 받는 동안 보관)
    private String pendingPcId, pendingServer, pendingKey;
    private boolean continueAfterAccessibility;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        boolean crashed = Diag.consumeCrashFlag();
        setContentView(R.layout.activity_main);
        findViewById(R.id.diag).setOnClickListener(v -> showDiag(false));
        if (crashed) showDiag(true);
        status = findViewById(R.id.status);
        accState = findViewById(R.id.accState);
        scan = findViewById(R.id.scan);
        stop = findViewById(R.id.stop);
        acc = findViewById(R.id.acc);

        scan.setOnClickListener(v -> startScan());
        stop.setOnClickListener(v -> startService(new Intent(this, MirrorService.class).setAction(MirrorService.ACTION_STOP)));
        acc.setOnClickListener(v -> openAccessibilitySettings());

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        handleLink(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleLink(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        MirrorService.statusListener = this::showStatus;
        showStatus(MirrorService.lastStatus, MirrorService.running);
        boolean on = ControlService.instance != null;
        accState.setText(on ? "켜짐 · PC에서 마우스로 조작할 수 있습니다" : "꺼짐 · 지금은 화면 보기만 됩니다");
        acc.setText(on ? "접근성 설정 열기" : "원격 조작 켜기");
        // 접근성 설정에서 돌아오면 하던 연결을 이어서 진행
        if (continueAfterAccessibility && pendingPcId != null && !MirrorService.running) {
            continueAfterAccessibility = false;
            status.postDelayed(this::requestProjection, 300);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        MirrorService.statusListener = null;
    }

    private void showDiag(boolean afterCrash) {
        String text = Diag.read();
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(11);
        tv.setTextIsSelectable(true);
        tv.setPadding(40, 20, 40, 20);
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(tv);
        sv.post(() -> sv.fullScroll(View.FOCUS_DOWN));
        new AlertDialog.Builder(this)
                .setTitle(afterCrash ? "지난번에 앱이 오류로 종료됐습니다" : "진단 정보")
                .setMessage(afterCrash ? "아래 내용을 복사해서 보내 주시면 원인을 고칠 수 있습니다." : null)
                .setView(sv)
                .setPositiveButton("복사", (d, w) -> {
                    ClipboardManager cm = getSystemService(ClipboardManager.class);
                    cm.setPrimaryClip(ClipData.newPlainText("QR 미러링 진단", text));
                    Toast.makeText(this, "복사했습니다", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("닫기", null)
                .show();
    }

    private void showStatus(String text, boolean running) {
        status.setText(text);
        stop.setVisibility(running ? View.VISIBLE : View.GONE);
        scan.setVisibility(running ? View.GONE : View.VISIBLE);
    }

    // ------------------------------------------------------------ QR
    private void startScan() {
        new IntentIntegrator(this)
                .setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
                .setPrompt("PC 화면의 QR 코드를 비춰 주세요")
                .setOrientationLocked(false)
                .setBeepEnabled(false)
                .initiateScan();
    }

    private void handleLink(Intent intent) {
        if (intent == null || intent.getData() == null) return;
        connectFromQr(intent.getData().toString());
        intent.setData(null);
    }

    private void connectFromQr(String text) {
        Diag.log("QR 읽음: " + text);
        Uri u = Uri.parse(text.trim());
        String id = "qrmirror".equals(u.getScheme()) ? u.getQueryParameter("id") : null;
        if (id == null || !id.matches("[A-Za-z0-9_-]{4,64}")) {
            Toast.makeText(this, "QR 미러링 PC 화면의 QR 코드가 아닙니다", Toast.LENGTH_LONG).show();
            return;
        }
        if (MirrorService.running) {
            Toast.makeText(this, "이미 미러링 중입니다. 먼저 중지하세요.", Toast.LENGTH_LONG).show();
            return;
        }
        String srv = u.getQueryParameter("srv");
        String key = u.getQueryParameter("key");
        pendingPcId = id;
        pendingServer = srv != null && (srv.startsWith("wss://") || srv.startsWith("ws://")) ? srv : "wss://0.peerjs.com:443/";
        pendingKey = key != null && key.matches("[A-Za-z0-9_-]{1,64}") ? key : "peerjs";

        if (ControlService.instance == null) {
            new AlertDialog.Builder(this)
                    .setTitle("PC에서 마우스로 조작할까요?")
                    .setMessage("조작하려면 접근성 권한(원격 조작)이 필요합니다. 지금은 화면 보기만 하고, 나중에 켜도 됩니다.")
                    .setPositiveButton("화면만 보기", (d, w) -> requestProjection())
                    .setNegativeButton("원격 조작 켜기", (d, w) -> {
                        continueAfterAccessibility = true;
                        openAccessibilitySettings();
                    })
                    .show();
        } else {
            requestProjection();
        }
    }

    private void requestProjection() {
        Diag.log("화면 공유 허락 요청");
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJECTION);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PROJECTION) {
            Diag.log("화면 공유 결과: " + (resultCode == RESULT_OK ? "허용" : "거부"));
            if (resultCode != RESULT_OK || data == null || pendingPcId == null) {
                showStatus("화면 공유를 허용하지 않았습니다", false);
                return;
            }
            Intent svc = new Intent(this, MirrorService.class)
                    .putExtra(MirrorService.EXTRA_RESULT_CODE, resultCode)
                    .putExtra(MirrorService.EXTRA_RESULT_DATA, data)
                    .putExtra(MirrorService.EXTRA_PC_ID, pendingPcId)
                    .putExtra(MirrorService.EXTRA_SERVER, pendingServer)
                    .putExtra(MirrorService.EXTRA_KEY, pendingKey);
            try {
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
                else startService(svc);
                Diag.log("미러링 서비스 시작 요청");
            } catch (Exception e) {
                Diag.log("서비스 시작 실패\n" + Diag.stack(e));
                showStatus("시작 실패: " + e.getMessage(), false);
                return;
            }
            showStatus("시작하는 중…", true);
            return;
        }
        IntentResult r = IntentIntegrator.parseActivityResult(requestCode, resultCode, data);
        if (r != null) {
            if (r.getContents() != null) connectFromQr(r.getContents());
            else if (data != null && data.hasExtra(Intents.Scan.MISSING_CAMERA_PERMISSION)) {
                Toast.makeText(this, "카메라 권한이 필요합니다", Toast.LENGTH_LONG).show();
            }
        }
    }

    // ------------------------------------------------------------ 접근성
    private void openAccessibilitySettings() {
        new AlertDialog.Builder(this)
                .setTitle("원격 조작 켜기")
                .setMessage("접근성 설정에서 \"설치된 앱\"(또는 \"다운로드한 앱\") › \"QR 미러링 원격 조작\"을 켜 주세요.\n\n"
                        + "회색으로 막혀 있으면: 설정 › 애플리케이션 › QR 미러링 › 오른쪽 위 ⋮ › \"제한된 설정 허용\"을 누른 뒤 다시 시도하세요.")
                .setPositiveButton("설정 열기", (d, w) -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)))
                .setNeutralButton("앱 정보 열기", (d, w) -> startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName()))))
                .setNegativeButton("취소", (d, w) -> {
                    if (continueAfterAccessibility) { continueAfterAccessibility = false; requestProjection(); }
                })
                .show();
    }
}
