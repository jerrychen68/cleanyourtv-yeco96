package com.gathin.tvhome;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityEvent;

/**
 * While kids mode is on: counts the time the kids use and says so when it reaches one hour and two hours (usage_limit).
 * With allowed apps chosen it also sends any other app back to the kids' screen (KidsHomeActivity). It only sees which window came to the front. Off, it does nothing and schedules nothing.
 */
public final class UsageGuardService extends AccessibilityService {
    private static final long TICK_MS = 60_000L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean ticking;
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            ticking = false;
            check();
        }
    };

    private long lastBounce;
    // ===不攔截HDMI，保留 HDMI-CEC 自動切換=========================
    /** 螢幕亮起後，給韌體多久時間切到 HDMI 輸入，超過才強制回兒童畫面。 */
    private static final long WAKE_GRACE_MS = 4000L;
    // ===不攔截HDMI，保留 HDMI-CEC 自動切換=========================

    /** Every 30 s with a limit, every 15 s in the last three minutes of it; a minute without one. */
    private long nextTickMs() {
        if (UsageGuard.limitToday(this) <= 0) return TICK_MS;
        return UsageGuard.remainingSeconds(this) <= 180 ? 15_000L : 30_000L;
    }
    private String lastFront;
    private static UsageGuardService running;
    private android.view.View card;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        running = this;
        IntentFilter idle = new IntentFilter();
        idle.addAction(Intent.ACTION_SCREEN_OFF);
        idle.addAction(Intent.ACTION_SCREEN_ON);
        idle.addAction(Intent.ACTION_DREAMING_STARTED);
        idle.addAction(Intent.ACTION_DREAMING_STOPPED);
        registerReceiver(idleReceiver, idle);
    }

    /**
     * Under the "always" schedule the TV going idle (screen off, or the screensaver coming on) ends a grown-up's turn,
     * and when it wakes up the kids screen is what it shows. A film playing keeps the TV from idling, so it is never cut.
     */
    private final BroadcastReceiver idleReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (action == null) return;
            if (Intent.ACTION_SCREEN_OFF.equals(action) || Intent.ACTION_DREAMING_STARTED.equals(action)) {
                // ===不攔截HDMI，保留 HDMI-CEC 自動切換=========================
                handler.removeCallbacks(wakeCheck);
                if (Intent.ACTION_SCREEN_OFF.equals(action)) lastFront = null;   // 待機前的前景畫面不代表喚醒後的狀態
                // ===不攔截HDMI，保留 HDMI-CEC 自動切換=========================
                UsageGuard.returnToKids(UsageGuardService.this);
            } else if (KidsSchedule.always(UsageGuard.schedule(UsageGuardService.this)) && UsageGuard.guarding(UsageGuardService.this)) {
                // ===不攔截HDMI，保留 HDMI-CEC 自動切換=========================
                if (Intent.ACTION_SCREEN_ON.equals(action)) {
                    // HDMI 上的裝置（例如 Switch）可能透過 HDMI-CEC 喚醒電視，韌體隨後會切到該輸入：
                    // 先等一下，如果電視已經切到該輸入就不攔截。
                    handler.removeCallbacks(wakeCheck);
                    handler.postDelayed(wakeCheck, WAKE_GRACE_MS);
                } else {
                    goKids();
                }
                // ===不攔截HDMI，保留 HDMI-CEC 自動切換=========================
            }
        }
    };

    // ===不攔截HDMI，保留 HDMI-CEC 自動切換=========================
    private final Runnable wakeCheck = new Runnable() {
        @Override
        public void run() {
            if (!UsageGuard.guarding(UsageGuardService.this)) return;
            if (isHdmiInputWindow(lastFront, null)) return;
            goKids();
        }
    };

    private void goKids() {
        performGlobalAction(GLOBAL_ACTION_HOME);
        startActivity(new Intent(this, KidsHomeActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
    }

    /** 判斷是否為 HDMI 輸入畫面（含 Switch 經 HDMI-CEC 切過去的）：電視輸入 app 在前景、且時間未用完。 */
    private boolean isHdmiInputWindow(String pkg, CharSequence cls) {
        return !UsageGuard.timeUp(this) && KidsPolicy.hdmiInput(pkg, UsageGuard.liveTvPackage(this));
    }
    // ===不攔截HDMI，保留 HDMI-CEC 自動切換=========================

    /**
     * A big card on top of whatever is playing, for eight seconds, that takes no focus and no keys, so the video keeps
     * running and the remote keeps working. False when the service is not running (the caller falls back to a Toast).
     */
    static boolean card(String text) {
        UsageGuardService service = running;
        if (service == null) return false;
        service.handler.post(() -> service.showCard(text));
        return true;
    }

    private void showCard(String text) {
        android.view.WindowManager windows = (android.view.WindowManager) getSystemService(WINDOW_SERVICE);
        if (windows == null) return;
        if (card != null) {
            try {
                windows.removeView(card);
            } catch (IllegalArgumentException ignored) {
                // already gone
            }
        }
        float density = getResources().getDisplayMetrics().density;
        android.widget.TextView view = new android.widget.TextView(this);
        view.setText(text);
        view.setTextSize(30);
        view.setTextColor(0xFF101419);
        view.setGravity(android.view.Gravity.CENTER);
        view.setPadding((int) (36 * density), (int) (20 * density), (int) (36 * density), (int) (20 * density));
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(0xF2F5B945);
        bg.setCornerRadius(28 * density);
        view.setBackground(bg);
        android.view.WindowManager.LayoutParams at = new android.view.WindowManager.LayoutParams(
                android.view.WindowManager.LayoutParams.WRAP_CONTENT, android.view.WindowManager.LayoutParams.WRAP_CONTENT,
                android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                android.graphics.PixelFormat.TRANSLUCENT);
        at.gravity = android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL;
        at.y = (int) (48 * density);
        try {
            windows.addView(view, at);
        } catch (RuntimeException e) {
            return;
        }
        card = view;
        handler.postDelayed(() -> {
            if (card != view) return;
            try {
                windows.removeView(view);
            } catch (IllegalArgumentException ignored) {
                // already gone
            }
            card = null;
        }, 8000);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        CharSequence pkg = event.getPackageName();
        // Our own notice card is a window too: it must not count as the kids' screen coming to the front.
        CharSequence cls = event.getClassName();
        if (pkg != null && getPackageName().contentEquals(pkg) && (cls == null || !cls.toString().startsWith(getPackageName() + "."))) return;
        check();
        if (pkg != null) lastFront = pkg.toString();
        if (pkg == null || !UsageGuard.guarding(this)) return;
        // ===不攔截HDMI，保留 HDMI-CEC 自動切換=========================
        if (isHdmiInputWindow(pkg.toString(), cls)) return;
        // ===不攔截HDMI，保留 HDMI-CEC 自動切換=========================
        // With the time used up nothing is allowed but the kids' screen.
        java.util.Set<String> allowed = UsageGuard.timeUp(this) ? java.util.Collections.<String>emptySet() : UsageGuard.allowed(this);
        if (!KidsPolicy.bounce(true, pkg.toString(), getPackageName(), allowed, keyboards())) return;
        // One bounce per half second: some apps change windows several times as they start.
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastBounce < 500) return;
        lastBounce = now;
        startActivity(new Intent(this, KidsHomeActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
    }

    private java.util.Set<String> keyboards() {
        java.util.Set<String> out = new java.util.HashSet<>();
        android.view.inputmethod.InputMethodManager imm = getSystemService(android.view.inputmethod.InputMethodManager.class);
        if (imm != null) for (android.view.inputmethod.InputMethodInfo i : imm.getEnabledInputMethodList()) out.add(i.getPackageName());
        return out;
    }

    @Override
    public void onInterrupt() { }

    private void check() {
        boolean was = UsageGuard.guarding(this);
        UsageGuard.applySchedule(this);
        if (was && !UsageGuard.guarding(this)) {   // the window ended: the kids' screen gives way to the normal Home
            startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        }
        if (!UsageGuard.isActive(this)) return;
        UsageTracker.update(this, UsageReport.CHILD);
        UsageGuard.checkNotice(this);
        if (UsageGuard.timeUp(this) && !getPackageName().equals(lastFront)) {   // time ran out inside an app: send it out
            // Home first: an accessibility service may always press it, while Android can refuse a start from the background.
            performGlobalAction(GLOBAL_ACTION_HOME);
            startActivity(new Intent(this, KidsHomeActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
        }
        if (!ticking) {
            ticking = true;
            handler.postDelayed(tick, nextTickMs());
        }
    }

    @Override
    public void onDestroy() {
        if (running == this) running = null;
        try {
            unregisterReceiver(idleReceiver);
        } catch (IllegalArgumentException ignored) {
            // never registered
        }
        handler.removeCallbacks(tick);
        // ===不攔截HDMI，保留 HDMI-CEC 自動切換=========================
        handler.removeCallbacks(wakeCheck);
        // ===不攔截HDMI，保留 HDMI-CEC 自動切換=========================
        super.onDestroy();
    }
}
