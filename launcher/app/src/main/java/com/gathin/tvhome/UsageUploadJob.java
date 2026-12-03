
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
            String secret;
            String tvName;
            try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                url = r.readLine();
                secret = r.readLine();
                tvName = r.readLine();
                if (url == null || secret == null || tvName == null) {
                    android.util.Log.w("UsageUploadJob", "UploadSheet.txt 少於 3 行");
                    return false;
                }
                url = url.replace("\uFEFF", "").trim();
                secret = secret.trim();
                tvName = tvName.trim();
            }
            if (url.isEmpty() || secret.isEmpty() || tvName.isEmpty()) {
                android.util.Log.w("UsageUploadJob", "UploadSheet.txt 有空白欄位");
                return false;
            }
            android.util.Log.i("UsageUploadJob", "讀到 url=" + url.length() + " tv=" + tvName + " secretLen=" + secret.length());
            LocalDate today = LocalDate.parse(UsageGuard.today());
            if (!initialSyncChecked) {
                android.util.Log.i("UsageUploadJob", "查詢GAS歷史日期，TV=" + tvName);
                String lastDate = queryLastDate(url, secret, tvName);
                LocalDate startDate;
                if (lastDate == null || lastDate.isEmpty()) {
                    startDate = today.minusDays(29);
                } else {
                    startDate = LocalDate.parse(lastDate.replace('/', '-')).minusDays(1);
                }
                android.util.Log.i("UsageUploadJob", "歷史補傳：" + startDate + " ~ " + today);
                for (LocalDate day = startDate; !day.isAfter(today); day = day.plusDays(1)) send(c, url, secret, tvName, day.toString());
                initialSyncChecked = true;
                android.util.Log.i("UsageUploadJob", "歷史補傳完成，後續只上傳今天");
                return true;
            }
            android.util.Log.i("UsageUploadJob", "日常同步：" + today);
            return send(c, url, secret, tvName, today.toString());
        }
    }
    private static String queryLastDate(String url, String secret, String tvName) throws Exception {
        JSONObject body = new JSONObject().put("action", "lastDate").put("secret", secret).put("tv", tvName);
        JSONObject result = post(url, body);
        if (!result.optBoolean("ok")) throw new Exception("GAS查詢失敗：" + result.optString("err"));
        return result.optString("lastDate", "");
    }
    private static boolean send(Context c, String url, String secret, String tvName, String day) throws Exception {
        List<String[]> rows = UsageStore.of(c).dayRows(day);
        if (rows.isEmpty()) {
            android.util.Log.i("UsageUploadJob", "無資料 " + day);   // 新增
            return true;
        }
        Map<String, Long> sec = new HashMap<>();
        for (String[] r : rows) {
            String app = KNOWN.containsKey(r[0]) ? KNOWN.get(r[0]) : "其他";
            String who = UsageReport.CHILD.equals(r[1]) ? "兒" : "大";
            sec.merge(app + "/" + who, Long.parseLong(r[2]), Long::sum);
        }
        JSONObject values = new JSONObject();
        for (Map.Entry<String, Long> e : sec.entrySet()) values.put(e.getKey(), Math.round(e.getValue() / 60.0));
        JSONObject body = new JSONObject().put("action", "upload").put("secret", secret).put("date", day.replace('-', '/')).put("tv", tvName).put("values", values);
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
