
package com.gathin.tvhome;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class UsageUploadJob extends JobService {
    private static final int JOB_ID = 7001;
    private static volatile boolean initialSyncChecked = false;
    private static final Object SYNC_LOCK = new Object();
    private static final Map<String, String> KNOWN = new HashMap<>();
    static {
        KNOWN.put("com.google.android.youtube.tv", "Youtube");
        KNOWN.put("org.smarttube.stable", "Smarttube");
        KNOWN.put("com.pts.ptsplus", "公視+");
        KNOWN.put("com.supertws.dubokutv", "獨播庫");
        KNOWN.put("com.js.litv.home", "LiTV");
        KNOWN.put("org.xbmc.kodi", "Kodi");
    }
    // ===兒童欄位：試算表沒有的 app 併入「其他」，避免時間遺失=========================
    /** 試算表裡「/兒」欄位只有這幾個；其他 app 的兒童時間要併入「其他/兒」，否則 Apps Script 會直接丟掉。 */
    private static final java.util.Set<String> KIDS_COLUMNS =
            new java.util.HashSet<>(java.util.Arrays.asList("Youtube", "Smarttube", "公視+", "HDMI", "其他"));
    // ===兒童欄位：試算表沒有的 app 併入「其他」，避免時間遺失=========================
    static void schedule(Context c) {
        JobScheduler js = (JobScheduler)c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null || js.getPendingJob(JOB_ID) != null) return;
        js.schedule(new JobInfo.Builder(JOB_ID, new ComponentName(c, UsageUploadJob.class)).setPeriodic(15 * 60 * 1000L).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).build());
    }
    @Override
    public boolean onStartJob(JobParameters params) {
        android.util.Log.i("UsageUploadJob", "onStartJob 開始");
        final Context c = getApplicationContext();
        new Thread(() -> {
            boolean ok = false;
            try {
                ok = upload(c);
            } catch (Exception e) {
                android.util.Log.e("UsageUploadJob", "Upload failed", e);
            }
            android.util.Log.i("UsageUploadJob", "upload 結束 ok=" + ok);
            jobFinished(params, !ok);
        }).start();
        return true;
    }
    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }
    private static boolean upload(Context c) throws Exception {
        synchronized (SYNC_LOCK) {
            File f = new File(c.getExternalFilesDir(null), "UploadSheet.txt");
            android.util.Log.i("UsageUploadJob", "檔案=" + f.getAbsolutePath() + " exists=" + f.exists());
            if (!f.exists()) return true;
            String url;
            String tvName;
            try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                url = r.readLine();
                tvName = r.readLine();
                if (url == null || tvName == null) {
                    android.util.Log.w("UsageUploadJob", "UploadSheet.txt 少於 2 行");
                    return false;
                }
                url = url.replace("\uFEFF", "").trim();
                tvName = tvName.trim();
            }
            if (url.isEmpty() || tvName.isEmpty()) {
                android.util.Log.w("UsageUploadJob", "UploadSheet.txt 有空白欄位");
                return false;
            }
            android.util.Log.i("UsageUploadJob", "讀到 urlLen=" + url.length() + " tv=" + tvName);
            LocalDate today = LocalDate.parse(UsageGuard.today());
            if (!initialSyncChecked) {
                android.util.Log.i("UsageUploadJob", "查詢GAS歷史日期，TV=" + tvName);
                String lastDate = queryLastDate(url, tvName);
                LocalDate startDate;
                if (lastDate == null || lastDate.isEmpty()) {
                    startDate = today.minusDays(29);
                } else {
                    startDate = LocalDate.parse(lastDate.replace('/', '-')).minusDays(1);
                }
                android.util.Log.i("UsageUploadJob", "歷史補傳：" + startDate + " ~ " + today);
                // ===補傳歷史日期有失敗時不標記完成，下次排程再試=========================
                boolean allOk = true;
                for (LocalDate day = startDate; !day.isAfter(today); day = day.plusDays(1)) allOk &= send(c, url, tvName, day.toString());
                if (!allOk) {
                    android.util.Log.w("UsageUploadJob", "歷史補傳有失敗，稍後重試");
                    return false;
                }
                // ===補傳歷史日期有失敗時不標記完成，下次排程再試=========================
                initialSyncChecked = true;
                android.util.Log.i("UsageUploadJob", "歷史補傳完成，後續只上傳今天");
                return true;
            }
            android.util.Log.i("UsageUploadJob", "日常同步：" + today);
            return send(c, url, tvName, today.toString());
        }
    }
    private static String queryLastDate(String url, String tvName) throws Exception {
        JSONObject body = new JSONObject().put("action", "lastDate").put("tv", tvName);
        JSONObject result = post(url, body);
        if (!result.optBoolean("ok")) throw new Exception("GAS查詢失敗：" + result.optString("err"));
        return result.optString("lastDate", "");
    }
    private static boolean send(Context c, String url, String tvName, String day) throws Exception {
        List<String[]> rows = UsageStore.of(c).dayRows(day);
        if (rows.isEmpty()) {
            android.util.Log.i("UsageUploadJob", "無資料 " + day);
            return true;
        }
        Map<String, Long> sec = new HashMap<>();
        // ===HDMI 不計入兒童觀看時間，另列上傳 Google spreadsheets=========================
        String hdmi = UsageGuard.liveTvPackage(c);
        // ===HDMI 不計入兒童觀看時間，另列上傳 Google spreadsheets=========================
        for (String[] r : rows) {
            // ===HDMI 不計入兒童觀看時間，另列上傳 Google spreadsheets=========================
            String app = !hdmi.isEmpty() && hdmi.equals(r[0]) ? "HDMI" : KNOWN.containsKey(r[0]) ? KNOWN.get(r[0]) : "其他";
            // ===HDMI 不計入兒童觀看時間，另列上傳 Google spreadsheets=========================
            String who = UsageReport.CHILD.equals(r[1]) ? "兒" : "大";
            // ===兒童欄位：試算表沒有的 app 併入「其他」，避免時間遺失=========================
            if ("兒".equals(who) && !KIDS_COLUMNS.contains(app)) app = "其他";
            // ===兒童欄位：試算表沒有的 app 併入「其他」，避免時間遺失=========================
            sec.merge(app + "/" + who, Long.parseLong(r[2]), Long::sum);
        }
        JSONObject values = new JSONObject();
        for (Map.Entry<String, Long> e : sec.entrySet()) values.put(e.getKey(), Math.round(e.getValue() / 60.0));
        JSONObject body = new JSONObject().put("action", "upload").put("date", day.replace('-', '/')).put("tv", tvName).put("values", values);
        JSONObject result = post(url, body);
        boolean ok = result.optBoolean("ok");
        android.util.Log.i("UsageUploadJob", "上傳 " + tvName + " " + day + " 結果=" + ok);
        return ok;
    }
    private static JSONObject post(String url, JSONObject body) throws Exception {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        try {
            h.setConnectTimeout(15000);
            h.setReadTimeout(30000);
            h.setRequestMethod("POST");
            h.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            h.setDoOutput(true);
            try (OutputStream o = h.getOutputStream()) {
                o.write(body.toString().getBytes("UTF-8"));
            }
            int code = h.getResponseCode();
            InputStream stream = code >= 200 && code < 400 ? h.getInputStream() : h.getErrorStream();
            if (stream == null) throw new Exception("HTTP error: " + code);
            StringBuilder response = new StringBuilder();
            try (BufferedReader reader = new BufferedReader( new InputStreamReader(stream, "UTF-8"))) {
                String line;
                while ((line = reader.readLine()) != null) response.append(line);
            }
            if (code < 200 || code >= 400) throw new Exception("HTTP " + code + ": " + response);
            return new JSONObject(response.toString());
        } finally {
            h.disconnect();
        }
    }
}
