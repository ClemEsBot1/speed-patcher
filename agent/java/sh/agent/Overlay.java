package sh.agent;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewConfiguration;
import android.text.InputType;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

/** Draggable speed bubble that expands into a control card. Plain Views: no AndroidX in the game. */
final class Overlay implements Application.ActivityLifecycleCallbacks {
    private static final int BG = 0xF0141519, EDGE = 0x33FFFFFF, ACCENT = 0xFFB6FF3B, DIM = 0xFF8A8F9C, TXT = 0xFFF2F4F8;
    private static final float[] PRESETS = {0.5f, 1f, 2f, 5f, 10f, 20f, 50f, 100f};
    private static final double MIN = 0.1, MAX = 1000, CUSTOM_MAX = 10000;
    private static final float[] CAPS = {0.333f, 0.1f, 1f, 0f};   // engine max game-seconds per frame; 0 = none

    private final SharedPreferences prefs;
    private double speed;
    private boolean java, turbo;
    private int capIdx, skipIdx;
    private static final int[] SKIPS = {1, 0, 2, 4, 8, 16};
    private static final String[] SKIP_LABELS = {"All", "Auto", "1/2", "1/4", "1/8", "1/16"};
    private static final android.os.Handler UI = new android.os.Handler(android.os.Looper.getMainLooper());
    private final float density;

    static void install(Application app) {
        app.registerActivityLifecycleCallbacks(new Overlay(app));
    }

    private Overlay(Application app) {
        prefs = app.getSharedPreferences("sh_agent", Context.MODE_PRIVATE);
        density = app.getResources().getDisplayMetrics().density;
        speed = prefs.getFloat("speed", 1f);
        java = prefs.getBoolean("java", false);
        turbo = prefs.getBoolean("turbo", true);
        capIdx = prefs.getInt("cap", 0);
        skipIdx = prefs.getInt("skip", 0);
        apply();
        try { Native.memInit(app.getCacheDir().getAbsolutePath()); } catch (Throwable ignored) {}
    }

    private void apply() {
        Native.setScope(java ? 1 : 0);
        Native.setTurbo(turbo ? 1 : 0);
        Native.setSkip(SKIPS[skipIdx]);
        Native.setSpeed(speed);
        prefs.edit().putFloat("speed", (float) speed).putBoolean("java", java).putBoolean("turbo", turbo).putInt("cap", capIdx).putInt("skip", skipIdx).apply();
    }

    private String bubbleText() {
        double r = real();
        return "⚡ " + fmt(speed) + (speed > 1 && Math.abs(r - speed) / speed > 0.03 ? " → " + fmt(r) : "");
    }

    private int dp(float v) { return Math.round(v * density); }
    private static String fmt(double s) { return (s < 10 ? String.format("%.2f", s) : String.format("%.1f", s)).replaceAll("\\.?0+$", "") + "x"; }

    /** Estimated game speed actually delivered. Engines clamp each frame's delta, so speed <= fps * cap. */
    private double real() {
        double fps = Native.fps();
        if (speed <= 1 || fps <= 0) return speed;
        float cap = CAPS[capIdx];
        return cap > 0 ? Math.min(speed, fps * cap) : speed;
    }
    private String realLine() {
        double fps = Native.fps();
        String cap = CAPS[capIdx] > 0 ? "cap " + fmt(CAPS[capIdx]).replace("x", "s") : "no cap";
        return (fps > 0 ? "Real ≈ " + fmt(real()) + "  ·  " + Math.round(fps) + " fps" : "Real ≈ " + fmt(speed) + "  ·  fps n/a") + "  ·  " + cap;
    }

    private GradientDrawable shape(int fill, float radiusDp, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill); d.setCornerRadius(dp(radiusDp));
        if (stroke != 0) d.setStroke(dp(1), stroke);
        return d;
    }

    private TextView text(Context c, String s, float sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(s); t.setTextSize(sp); t.setTextColor(color);
        t.setTypeface(Typeface.DEFAULT, bold ? Typeface.BOLD : Typeface.NORMAL);
        t.setIncludeFontPadding(false);
        return t;
    }

    // ---- lifecycle: one overlay per activity ----
    @Override public void onActivityResumed(Activity a) {
        final View decor = a.getWindow().getDecorView();
        if (decor.findViewWithTag("sh_overlay") != null) return;
        try { a.addContentView(build(a), new FrameLayout.LayoutParams(-2, -2)); } catch (Throwable ignored) {}
    }
    @Override public void onActivityCreated(Activity a, Bundle b) {}
    @Override public void onActivityStarted(Activity a) {}
    @Override public void onActivityPaused(Activity a) {}
    @Override public void onActivityStopped(Activity a) {}
    @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
    @Override public void onActivityDestroyed(Activity a) {}

    // ---- UI ----
    private View build(Context c) {
        final FrameLayout root = new FrameLayout(c);
        root.setTag("sh_overlay");
        root.setTranslationX(dp(12)); root.setTranslationY(dp(72));
        root.setElevation(dp(12));

        final TextView bubble = text(c, bubbleText(), 13, ACCENT, true);
        bubble.setPadding(dp(14), dp(9), dp(14), dp(9));
        bubble.setBackground(shape(BG, 20, EDGE));
        final LinearLayout card = card(c, bubble);
        card.setVisibility(View.GONE);
        root.addView(bubble); root.addView(card);

        final TextView realTv = (TextView) card.findViewWithTag("real");
        final Runnable tick = new Runnable() {
            @Override public void run() {
                if (!root.isAttachedToWindow()) return;
                bubble.setText(bubbleText());
                realTv.setText(realLine());
                double r = real();
                realTv.setTextColor(speed > 1 && r < speed * 0.9 ? 0xFFFFB84D : DIM);
                UI.postDelayed(this, 500);
            }
        };
        root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) { UI.post(tick); }
            @Override public void onViewDetachedFromWindow(View v) { UI.removeCallbacks(tick); }
        });

        final int slop = ViewConfiguration.get(c).getScaledTouchSlop();
        View.OnTouchListener drag = new View.OnTouchListener() {
            float dx, dy, sx, sy; boolean moved;
            @Override public boolean onTouch(View v, MotionEvent e) {
                switch (e.getAction()) {
                    case MotionEvent.ACTION_DOWN: sx = e.getRawX(); sy = e.getRawY(); dx = root.getTranslationX() - sx; dy = root.getTranslationY() - sy; moved = false; return true;
                    case MotionEvent.ACTION_MOVE:
                        if (Math.abs(e.getRawX() - sx) > slop || Math.abs(e.getRawY() - sy) > slop) moved = true;
                        if (moved) { root.setTranslationX(e.getRawX() + dx); root.setTranslationY(e.getRawY() + dy); }
                        return true;
                    case MotionEvent.ACTION_UP: if (!moved) v.performClick(); return true;
                }
                return false;
            }
        };
        bubble.setOnTouchListener(drag);
        bubble.setOnClickListener(v -> { bubble.setVisibility(View.GONE); card.setVisibility(View.VISIBLE); });
        card.findViewWithTag("header").setOnTouchListener(drag);
        card.findViewWithTag("close").setOnClickListener(v -> { card.setVisibility(View.GONE); bubble.setVisibility(View.VISIBLE); });
        return root;
    }

    private LinearLayout card(Context c, final TextView bubble) {
        final LinearLayout card = new LinearLayout(c);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(14), dp(18), dp(16));
        card.setBackground(shape(BG, 24, EDGE));
        card.setLayoutParams(new FrameLayout.LayoutParams(dp(288), -2));

        LinearLayout header = new LinearLayout(c);
        header.setTag("header"); header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text(c, "GAME SPEED", 11, DIM, true);
        title.setLetterSpacing(0.12f);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        TextView close = text(c, "✕", 16, DIM, false);
        close.setTag("close"); close.setPadding(dp(10), dp(4), 0, dp(4));
        header.addView(close);
        card.addView(header);

        final TextView big = text(c, fmt(speed), 40, TXT, true);
        big.setPadding(0, dp(4), 0, dp(2));
        card.addView(big);
        final TextView realTv = text(c, realLine(), 11, DIM, false);
        realTv.setTag("real"); realTv.setPadding(0, dp(2), 0, dp(10));
        realTv.setOnClickListener(v -> { capIdx = (capIdx + 1) % CAPS.length; apply(); realTv.setText(realLine()); bubble.setText(bubbleText()); });
        card.addView(realTv);

        final SeekBar bar = new SeekBar(c);
        bar.setMax(1000);
        bar.setProgress(toProgress(speed));
        ColorStateList accent = ColorStateList.valueOf(ACCENT);
        if (Build.VERSION.SDK_INT >= 21) { bar.setProgressTintList(accent); bar.setThumbTintList(accent); bar.setProgressBackgroundTintList(ColorStateList.valueOf(0x33FFFFFF)); }
        card.addView(bar);

        final TextView[] cs = new TextView[PRESETS.length];
        final LinearLayout chips = new LinearLayout(c);
        chips.setOrientation(LinearLayout.VERTICAL);
        chips.setPadding(0, dp(12), 0, dp(4));
        LinearLayout line = null;
        for (int i = 0; i < PRESETS.length; i++) {
            if (i % 4 == 0) {
                line = new LinearLayout(c);
                LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(-1, -2);
                if (i > 0) rp.topMargin = dp(6);
                chips.addView(line, rp);
            }
            final float p = PRESETS[i];
            TextView t = text(c, fmt(p), 12, TXT, true);
            t.setGravity(Gravity.CENTER); t.setPadding(0, dp(8), 0, dp(8));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
            lp.setMargins(dp(i % 4 == 0 ? 0 : 3), 0, dp(i % 4 == 3 ? 0 : 3), 0);
            line.addView(t, lp); cs[i] = t;
            t.setOnClickListener(v -> set(p, big, bubble, bar, cs));
        }
        card.addView(chips);

        // custom speed
        LinearLayout custom = new LinearLayout(c);
        custom.setGravity(Gravity.CENTER_VERTICAL); custom.setPadding(0, dp(10), 0, 0);
        final EditText in = new EditText(c);
        in.setHint("Custom, e.g. 37.5"); in.setHintTextColor(DIM); in.setTextColor(TXT); in.setTextSize(14);
        in.setSingleLine(true); in.setImeOptions(EditorInfo.IME_ACTION_DONE);
        in.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        in.setPadding(dp(14), dp(9), dp(14), dp(9));
        in.setBackground(shape(0x1FFFFFFF, 12, 0));
        custom.addView(in, new LinearLayout.LayoutParams(0, -2, 1));
        TextView go = text(c, "SET", 12, 0xFF11120A, true);
        go.setGravity(Gravity.CENTER); go.setPadding(dp(16), dp(11), dp(16), dp(11));
        go.setBackground(shape(ACCENT, 12, 0));
        LinearLayout.LayoutParams gp = new LinearLayout.LayoutParams(-2, -2); gp.leftMargin = dp(8);
        custom.addView(go, gp);
        final Runnable commit = () -> {
            try {
                double v = Double.parseDouble(in.getText().toString().trim());
                if (v >= 0.01 && v <= CUSTOM_MAX) {
                    set(v, big, bubble, bar, cs); in.setText(""); in.clearFocus();
                    InputMethodManager imm = (InputMethodManager) c.getSystemService(Context.INPUT_METHOD_SERVICE);
                    if (imm != null) imm.hideSoftInputFromWindow(in.getWindowToken(), 0);
                } else in.setError("0.01 - " + (int) CUSTOM_MAX);
            } catch (NumberFormatException e) { in.setError("number"); }
        };
        go.setOnClickListener(v -> commit.run());
        in.setOnEditorActionListener((v, a, e) -> { commit.run(); return true; });
        card.addView(custom);

        TextView dl = text(c, "SHOWN FRAMES", 10, DIM, true);
        dl.setLetterSpacing(0.1f); dl.setPadding(0, dp(12), 0, dp(2));
        card.addView(dl);
        card.addView(text(c, "Draw fewer frames so the game loop runs faster.", 10, DIM, false));
        final LinearLayout sk = new LinearLayout(c);
        sk.setPadding(0, dp(6), 0, 0);
        final TextView[] ss = new TextView[SKIPS.length];
        for (int i = 0; i < SKIPS.length; i++) {
            final int ix = i;
            TextView t = text(c, SKIP_LABELS[i], 11, TXT, true);
            t.setGravity(Gravity.CENTER); t.setPadding(0, dp(8), 0, dp(8));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
            lp.setMargins(dp(i == 0 ? 0 : 2), 0, dp(i == SKIPS.length - 1 ? 0 : 2), 0);
            sk.addView(t, lp); ss[i] = t;
            t.setOnClickListener(v -> { skipIdx = ix; apply(); paintSkip(ss); });
        }
        paintSkip(ss);
        card.addView(sk);
        TextView money = text(c, "MONEY FINDER  ▸", 12, 0xFF11120A, true);
        money.setGravity(Gravity.CENTER); money.setPadding(0, dp(11), 0, dp(11));
        money.setBackground(shape(ACCENT, 12, 0));
        LinearLayout.LayoutParams moneyP = new LinearLayout.LayoutParams(-1, -2); moneyP.topMargin = dp(14);
        money.setOnClickListener(v -> new MoneyWizard((Activity) c).start());
        card.addView(money, moneyP);
        TextView mem = text(c, "MEMORY EDITOR  ▸", 12, ACCENT, true);
        mem.setGravity(Gravity.CENTER); mem.setPadding(0, dp(11), 0, dp(11));
        mem.setBackground(shape(0x1AB6FF3B, 12, 0x66B6FF3B));
        LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(-1, -2); mp.topMargin = dp(8);
        mem.setOnClickListener(v -> openMemory((Activity) c));
        card.addView(mem, mp);
        card.addView(toggle(c, "Turbo", "Faster sleeps, vsync off. Raises real speed.", turbo, on -> { turbo = on; apply(); }));
        LinearLayout row = new LinearLayout(c);
        row.setGravity(Gravity.CENTER_VERTICAL); row.setPadding(0, dp(10), 0, 0);
        LinearLayout labels = new LinearLayout(c); labels.setOrientation(LinearLayout.VERTICAL);
        labels.addView(text(c, "Java time", 13, TXT, true));
        labels.addView(text(c, "Experimental. For non-Unity/Unreal games.", 10, DIM, false));
        row.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
        Switch sw = new Switch(c); sw.setChecked(java);
        sw.setOnCheckedChangeListener((b, on) -> { java = on; apply(); });
        row.addView(sw);
        card.addView(row);

        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean user) { if (user) set(fromProgress(p), big, bubble, null, cs); }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        paintChips(cs);
        return card;
    }

    private void openMemory(final Activity a) {
        final MemoryPanel p = new MemoryPanel(a);
        final View[] holder = new View[1];
        holder[0] = p.build(() -> { ViewGroup g = (ViewGroup) holder[0].getParent(); if (g != null) g.removeView(holder[0]); });
        a.addContentView(holder[0], new FrameLayout.LayoutParams(-1, -1));
    }

    private interface Cb { void accept(boolean v); }

    private LinearLayout toggle(Context c, String title, String sub, boolean on, final Cb cb) {
        LinearLayout row = new LinearLayout(c);
        row.setGravity(Gravity.CENTER_VERTICAL); row.setPadding(0, dp(10), 0, 0);
        LinearLayout labels = new LinearLayout(c); labels.setOrientation(LinearLayout.VERTICAL);
        labels.addView(text(c, title, 13, TXT, true));
        labels.addView(text(c, sub, 10, DIM, false));
        row.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
        Switch sw = new Switch(c); sw.setChecked(on);
        sw.setOnCheckedChangeListener((b, v) -> cb.accept(v));
        row.addView(sw);
        return row;
    }

    // log scale MIN..MAX; custom values beyond the slider just pin the thumb to the end
    private static int toProgress(double s) {
        double f = (Math.log10(Math.max(MIN, Math.min(MAX, s))) - Math.log10(MIN)) / (Math.log10(MAX) - Math.log10(MIN));
        return (int) Math.round(f * 1000);
    }
    private static double fromProgress(int p) {
        double s = Math.pow(10, Math.log10(MIN) + p / 1000.0 * (Math.log10(MAX) - Math.log10(MIN)));
        if (Math.abs(s - 1) < 0.04) return 1;
        return s < 10 ? Math.round(s * 100) / 100.0 : Math.round(s * 10) / 10.0;
    }

    private void set(double s, TextView big, TextView bubble, SeekBar bar, TextView[] cs) {
        speed = s; apply();
        big.setText(fmt(s)); bubble.setText(bubbleText());
        if (bar != null) bar.setProgress(toProgress(s));
        paintChips(cs);
    }

    private void paintSkip(TextView[] ss) {
        for (int i = 0; i < ss.length; i++) {
            boolean on = i == skipIdx;
            ss[i].setBackground(shape(on ? ACCENT : 0x1FFFFFFF, 10, 0));
            ss[i].setTextColor(on ? 0xFF11120A : TXT);
        }
    }

    private void paintChips(TextView[] cs) {
        for (int i = 0; i < cs.length; i++) {
            boolean on = Math.abs(PRESETS[i] - speed) < 0.001;
            cs[i].setBackground(shape(on ? ACCENT : 0x1FFFFFFF, 12, 0));
            cs[i].setTextColor(on ? 0xFF11120A : TXT);
        }
    }
}
