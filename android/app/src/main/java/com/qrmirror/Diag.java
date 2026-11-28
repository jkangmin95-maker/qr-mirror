package com.qrmirror;

import android.content.Context;
import android.os.Build;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 진단 기록. 앱이 어디까지 진행했는지와 오류(스택 트레이스)를 파일에 남겨,
 * 다음 실행 때 사용자에게 보여 주고 복사할 수 있게 한다.
 */
final class Diag {
    private static final String LOG = "diag.txt";
    private static final String CRASH_FLAG = "crashed.flag";
    private static final int MAX_BYTES = 24_000;
    private static Context app;

    private Diag() {}

    static void install(Context context) {
        app = context.getApplicationContext();
        log("앱 시작 · " + Build.MANUFACTURER + " " + Build.MODEL + " · Android " + Build.VERSION.RELEASE
                + " (API " + Build.VERSION.SDK_INT + ") · v" + BuildConfig.VERSION_NAME);
        Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                log("오류로 종료 [" + t.getName() + "]\n" + stack(e));
                new File(app.getFilesDir(), CRASH_FLAG).createNewFile();
            } catch (Throwable ignored) {
            }
            if (prev != null) prev.uncaughtException(t, e);
        });
    }

    static String stack(Throwable e) {
        StringWriter sw = new StringWriter();
        e.printStackTrace(new PrintWriter(sw));
        return sw.toString();
    }

    static synchronized void log(String msg) {
        if (app == null) return;
        try {
            File f = new File(app.getFilesDir(), LOG);
            if (f.length() > MAX_BYTES) {
                byte[] all = readBytes(f);
                int keep = Math.min(all.length, MAX_BYTES / 2);
                try (FileOutputStream out = new FileOutputStream(f, false)) {
                    out.write(all, all.length - keep, keep);
                }
            }
            String line = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date()) + "  " + msg + "\n";
            try (FileOutputStream out = new FileOutputStream(f, true)) {
                out.write(line.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {
        }
    }

    static String read() {
        try {
            return new String(readBytes(new File(app.getFilesDir(), LOG)), StandardCharsets.UTF_8);
        } catch (Throwable e) {
            return "(기록 없음)";
        }
    }

    private static byte[] readBytes(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    /** 지난 실행이 오류로 끝났으면 true 를 돌려주고 표시를 지운다. */
    static boolean consumeCrashFlag() {
        File f = new File(app.getFilesDir(), CRASH_FLAG);
        return f.exists() && f.delete();
    }
}
