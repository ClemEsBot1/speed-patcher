package sh.agent;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Guided money search: type the amount the game shows ("12.45K"), the wizard works out what that looks like in memory
 * (BigDouble = mantissa + exponent, or a plain number), scans, narrows when the amount changes, then edits it.
 * Amounts above a thousand can hide decimals, so every shown value becomes a range, not an exact number.
 */
final class MoneyWizard {
    private static final int BG = 0xFF14161B, EDGE = 0x33FFFFFF, ACCENT = 0xFFB6FF3B, DIM = 0xFF8A8F9C, TXT = 0xFFF2F4F8, BAD = 0xFFFF6B6B;
    private static final String[] FORMATS = {"BigDouble (mantissa + exponent)", "Double", "Float", "Int (4 bytes)", "Long (8 bytes)"};
    private static final int[] TYPE_OF = {-1, 5, 4, 2, 3};
    private static final String[] STD = {"K", "M", "B", "T", "Qa", "Qi", "Sx", "Sp", "Oc", "No", "Dc"};
    private static Handler uiHandler;
    private static Handler ui() { if (uiHandler == null) uiHandler = new Handler(Looper.getMainLooper()); return uiHandler; }

    // ---- per-game profile (shipped inside the patched apk as assets/sh_profile.json) ----
    static final class Profile {
        String name = "Generic game", hint = "", warning = "";
        int format = 0;                      // index into FORMATS
        boolean alpha;                       // suffix scheme: K M B T aa ab ac ... (Idle Miner style) instead of K M B T Qa Qi ...
    }
    static Profile loadProfile(Activity a) {
        Profile p = new Profile();
        try (InputStream in = a.getAssets().open("sh_profile.json")) {
            ByteArrayOutputStream o = new ByteArrayOutputStream(); byte[] b = new byte[4096]; int n;
            while ((n = in.read(b)) > 0) o.write(b, 0, n);
            JSONObject j = new JSONObject(o.toString("UTF-8"));
            p.name = j.optString("name", p.name); p.hint = j.optString("hint", ""); p.warning = j.optString("warning", "");
            JSONObject m = j.optJSONObject("money");
            if (m != null) {
                String f = m.optString("format", "bigdouble");
                p.format = f.equals("double") ? 1 : f.equals("float") ? 2 : f.equals("int") ? 3 : f.equals("long") ? 4 : 0;
                p.alpha = m.optString("suffixes", "standard").equals("alpha");
            }
        } catch (Exception ignored) { }
        return p;
    }

    // ---- parsing "12.45K", "1,234,567", "3.4aa", "1.2e15" ----
    static final class Amount { BigDecimal value; int suffixExp; int scale; }

    private static int suffixExp(String s, boolean alpha) {
        if (s.isEmpty()) return 0;
        String l = s.toLowerCase();
        if (l.equals("k")) return 3; if (l.equals("m")) return 6; if (l.equals("b")) return 9; if (l.equals("t")) return 12;
        if (alpha && l.length() == 2 && Character.isLetter(l.charAt(0)) && Character.isLetter(l.charAt(1)))
            return 15 + 3 * ((l.charAt(0) - 'a') * 26 + (l.charAt(1) - 'a'));
        for (int i = 4; i < STD.length; i++) if (STD[i].equalsIgnoreCase(s)) return 3 * (i + 1);
        if (!alpha && l.length() == 2) return 15 + 3 * ((l.charAt(0) - 'a') * 26 + (l.charAt(1) - 'a'));   // unknown scheme: try the other
        throw new IllegalArgumentException("Unknown suffix \"" + s + "\"");
    }

    private static String plainNumber(String n) {
        boolean dot = n.indexOf('.') >= 0, comma = n.indexOf(',') >= 0;
        if (dot && comma) { char dec = n.lastIndexOf('.') > n.lastIndexOf(',') ? '.' : ','; return n.replace(dec == '.' ? "," : ".", "").replace(',', '.'); }
        if (comma) return n.matches("\\d{1,3}(,\\d{3})+") ? n.replace(",", "") : n.replace(',', '.');
        if (dot && n.matches("\\d{1,3}(\\.\\d{3}){2,}")) return n.replace(".", "");       // 1.234.567
        return n;
    }

    static Amount parse(String text, boolean alpha) {
        String t = text.trim().replace(" ", "");
        Amount a = new Amount();
        Matcher sci = Pattern.compile("^([0-9.,]+)[eE]([+-]?[0-9]+)$").matcher(t);
        Matcher suf = Pattern.compile("^([0-9.,]+)([A-Za-z]{0,2})$").matcher(t);
        String num;
        if (sci.matches()) { num = sci.group(1); a.suffixExp = Integer.parseInt(sci.group(2)); }
        else if (suf.matches()) { num = suf.group(1); a.suffixExp = suffixExp(suf.group(2), alpha); }
        else throw new IllegalArgumentException("Type the amount as the game shows it, e.g. 12.45K");
        a.value = new BigDecimal(plainNumber(num));
        if (a.value.signum() <= 0) throw new IllegalArgumentException("Amount must be above zero");
        a.scale = Math.max(0, a.value.scale());
        return a;
    }

    /** value range the game could really hold behind the shown text (it may be rounded or cut off). */
    private static BigDecimal[] bounds(Amount a) {
        BigDecimal unit = BigDecimal.ONE.scaleByPowerOfTen(-a.scale);
        BigDecimal lo = a.value.subtract(unit.divide(BigDecimal.valueOf(2))), hi = a.value.add(unit);
        return new BigDecimal[]{lo.max(BigDecimal.ZERO), hi};
    }

    /** normalised exponent of the shown value: number of the first digit, plus the suffix. */
    private static long exponentOf(Amount a) { return a.suffixExp + (a.value.precision() - a.value.scale() - 1); }

    private static double mant(BigDecimal x, long exp, int suffixExp) { return x.scaleByPowerOfTen((int) (suffixExp - exp)).doubleValue(); }

    private static double[] bigRanges(Amount a) {       // lo1,hi1,exp1, lo2,hi2,exp2, two
        BigDecimal[] b = bounds(a); long e = exponentOf(a);
        double lo = mant(b[0], e, a.suffixExp), hi = mant(b[1], e, a.suffixExp);
        if (lo < 1) return new double[]{1, hi, e, lo * 10, 10, e - 1, 1};        // 1.00K may sit at 0.998 x 10^3 -> 9.98 x 10^2
        if (hi >= 10) return new double[]{lo, 10, e, 1, hi / 10, e + 1, 1};
        return new double[]{lo, hi, e, 0, 0, 0, 0};
    }

    // ---- UI helpers ----
    private final Activity act; private final float density; private final Profile profile; private int fmt;

    private final android.content.SharedPreferences prefs;

    MoneyWizard(Activity a) { act = a; prefs = a.getSharedPreferences("sh_money", 0); density = a.getResources().getDisplayMetrics().density; profile = loadProfile(a); fmt = prefs.getInt("fmt", profile.format); }
    private int dp(float v) { return Math.round(v * density); }
    private GradientDrawable shape(int fill, float r, int stroke) { GradientDrawable d = new GradientDrawable(); d.setColor(fill); d.setCornerRadius(dp(r)); if (stroke != 0) d.setStroke(dp(1), stroke); return d; }
    private TextView tv(String s, float sp, int c, boolean bold) { TextView t = new TextView(act); t.setText(s); t.setTextSize(sp); t.setTextColor(c); t.setTypeface(Typeface.DEFAULT, bold ? Typeface.BOLD : Typeface.NORMAL); return t; }
    private TextView btn(String s, boolean primary) {
        TextView t = tv(s, 13, primary ? 0xFF11120A : TXT, true); t.setGravity(Gravity.CENTER); t.setPadding(dp(10), dp(12), dp(10), dp(12));
        t.setBackground(shape(primary ? ACCENT : 0x26FFFFFF, 12, 0)); return t;
    }
    private EditText field(String hint) {
        EditText e = new EditText(act); e.setHint(hint); e.setHintTextColor(DIM); e.setTextColor(TXT); e.setTextSize(16); e.setSingleLine(true);
        e.setPadding(dp(14), dp(11), dp(14), dp(11)); e.setBackground(shape(0x1FFFFFFF, 10, EDGE));
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS); return e;
    }
    private void toast(String s) { Toast.makeText(act, s, Toast.LENGTH_LONG).show(); }
    private LinearLayout col() { LinearLayout c = new LinearLayout(act); c.setOrientation(LinearLayout.VERTICAL); return c; }
    private Dialog show(LinearLayout body) {
        body.setPadding(dp(20), dp(18), dp(20), dp(18)); body.setBackground(shape(BG, 22, EDGE));
        Dialog d = new Dialog(act); d.requestWindowFeature(Window.FEATURE_NO_TITLE); d.setContentView(body);
        d.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        d.getWindow().setLayout(Math.min(dp(380), (int) (act.getResources().getDisplayMetrics().widthPixels * 0.92f)), -2);
        d.setCanceledOnTouchOutside(true); d.show(); return d;
    }
    private LinearLayout row(View... v) {
        LinearLayout r = new LinearLayout(act); r.setPadding(0, dp(16), 0, 0);
        for (int i = 0; i < v.length; i++) { LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, -2, 1); if (i > 0) p.leftMargin = dp(8); r.addView(v[i], p); }
        return r;
    }

    // ---- flow ----
    void start() {
        Native.memInit(act.getCacheDir().getAbsolutePath());
        long left = Native.resultCount();
        if (prefs.getBoolean("active", false) && Native.hasScan() && left > 0 && left < 2147483647L) { resume((int) left); return; }
        prefs.edit().putBoolean("active", false).apply();
        final LinearLayout c = col();
        c.addView(tv("MONEY FINDER", 11, DIM, true));
        TextView title = tv(profile.name, 20, TXT, true); title.setPadding(0, dp(4), 0, dp(4)); c.addView(title);
        if (!profile.hint.isEmpty()) c.addView(tv(profile.hint, 12, DIM, false));
        if (!profile.warning.isEmpty()) { TextView w = tv(profile.warning, 11, 0xFFFFB84D, false); w.setPadding(dp(10), dp(8), dp(10), dp(8)); w.setBackground(shape(0x1AFFB84D, 10, 0));
            LinearLayout.LayoutParams wp = new LinearLayout.LayoutParams(-1, -2); wp.topMargin = dp(8); c.addView(w, wp); }
        TextView step = tv("Type the amount the game shows right now, exactly as shown (e.g. 12.45K or 3.4aa).", 13, TXT, false);
        step.setPadding(0, dp(12), 0, dp(8)); c.addView(step);
        final EditText amount = field("12.45K"); c.addView(amount);
        final TextView format = tv(FORMATS[fmt] + "  ▾", 12, TXT, true);
        format.setPadding(dp(14), dp(11), dp(14), dp(11)); format.setBackground(shape(0x1FFFFFFF, 10, EDGE));
        LinearLayout.LayoutParams fp = new LinearLayout.LayoutParams(-1, -2); fp.topMargin = dp(8); c.addView(format, fp);
        format.setOnClickListener(v -> { PopupMenu m = new PopupMenu(act, v); for (int i = 0; i < FORMATS.length; i++) m.getMenu().add(0, i, i, FORMATS[i]);
            m.setOnMenuItemClickListener(it -> { fmt = it.getItemId(); format.setText(FORMATS[fmt] + "  ▾"); return true; }); m.show(); });
        TextView go = btn("FIND", true), cancel = btn("Cancel", false);
        c.addView(row(cancel, go));
        final Dialog d = show(c);
        cancel.setOnClickListener(v -> d.dismiss());
        go.setOnClickListener(v -> {
            try { Amount a = parse(amount.getText().toString(), profile.alpha); d.dismiss(); scan(a, true); }
            catch (Exception e) { toast(e.getMessage()); }
        });
    }

    /** Closing the window must not lose the search: the candidates live in the game's memory, this just remembers where we were. */
    private void resume(final int count) {
        LinearLayout c = col(); c.addView(tv("SEARCH IN PROGRESS", 11, ACCENT, true));
        TextView t = tv(String.format("%,d candidates saved (%s). Carry on where you left off.", count, FORMATS[fmt]), 14, TXT, false);
        t.setPadding(0, dp(6), 0, 0); c.addView(t);
        TextView resume = btn("RESUME", true), fresh = btn("Start over", false); c.addView(row(fresh, resume));
        final Dialog d = show(c);
        resume.setOnClickListener(v -> { d.dismiss(); after(count); });
        fresh.setOnClickListener(v -> { d.dismiss(); Native.scanReset(); prefs.edit().putBoolean("active", false).apply(); start(); });
    }

    private void quick(final int how, final int count) {       // how: 1 went up, 2 went down, 3 same, 4 changed
        narrowing = true;
        final Dialog wait = busy("Narrowing…");
        new Thread(() -> {
            int r = fmt == 0 ? Native.nextBig(how, 0, 0, 0, 0, 0, 0, false) : Native.scanNext(how == 1 ? 7 : how == 2 ? 8 : how == 3 ? 6 : 5, null, null);
            final int res = r; UI_post(() -> { wait.dismiss(); after(res); });
        }, "sh-money").start();
    }
    private static void UI_post(Runnable r) { ui().post(r); }

    private boolean narrowing;      // true while the last action was a narrowing step (not the first scan)

    private void scan(final Amount a, final boolean first) {
        narrowing = !first;
        final Dialog wait = busy(first ? "Scanning memory…" : "Narrowing…");
        new Thread(() -> {
            int r;
            if (fmt == 0) { double[] g = bigRanges(a); r = first ? Native.scanBig(g[0], g[1], (long) g[2], g[3], g[4], (long) g[5], g[6] > 0)
                                                               : Native.nextBig(0, g[0], g[1], (long) g[2], g[3], g[4], (long) g[5], g[6] > 0); }
            else {
                BigDecimal[] b = bounds(a); BigDecimal lo = b[0].scaleByPowerOfTen(a.suffixExp), hi = b[1].scaleByPowerOfTen(a.suffixExp);
                if (fmt >= 3) { lo = lo.setScale(0, RoundingMode.CEILING); hi = hi.setScale(0, RoundingMode.FLOOR); }
                r = first ? Native.scanFirst(TYPE_OF[fmt], 3, lo.toPlainString(), hi.toPlainString()) : Native.scanNext(3, lo.toPlainString(), hi.toPlainString());
            }
            final int res = r;
            ui().post(() -> { wait.dismiss(); after(res); });
        }, "sh-money").start();
    }

    private Dialog busy(String msg) {
        LinearLayout c = col(); c.addView(tv(msg, 15, TXT, true));
        final TextView sub = tv("", 12, DIM, false); sub.setPadding(0, dp(6), 0, 0); c.addView(sub);
        TextView stop = btn("Cancel", false); LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-1, -2); sp.topMargin = dp(14); c.addView(stop, sp);
        final Dialog d = show(c); d.setCancelable(false);
        stop.setOnClickListener(v -> Native.scanCancel());
        ui().post(new Runnable() { @Override public void run() { if (!d.isShowing()) return; sub.setText((int) (Native.scanProgress() * 100) + "%"); ui().postDelayed(this, 200); } });
        return d;
    }

    private void after(int r) {
        if (r == -5) return;
        if (r < 0) { toast("Scan failed (" + r + "): " + Native.memError()); return; }
        prefs.edit().putBoolean("active", r > 0).putInt("fmt", fmt).apply();
        if (r == 0 && narrowing) {                                    // never lose the list because of one wrong answer
            if (fmt != 0) Native.scanUndo();
            long left = Native.resultCount(); prefs.edit().putBoolean("active", left > 0).apply();
            message("No match", "Nothing matched that, so your candidate list was kept. Make sure your money really changed, or try another choice.", false);
            return;
        }
        if (r == 0) { message("Nothing found", "No value matched. Check the amount is exactly what the game shows, wait until it stops changing while you type it, or try another format (Double, Float, Int, Long).", true); return; }
        if (r <= 8) { choose(r); return; }
        narrow(r);
    }

    private void message(String title, String body, boolean retry) {
        LinearLayout c = col(); c.addView(tv(title, 18, TXT, true));
        TextView t = tv(body, 13, DIM, false); t.setPadding(0, dp(8), 0, 0); c.addView(t);
        TextView ok = btn(retry ? "TRY AGAIN" : "OK", true); c.addView(row(ok));
        final Dialog d = show(c); ok.setOnClickListener(v -> { d.dismiss(); if (retry) { Native.scanReset(); start(); } });
    }

    private void narrow(final int count) {
        LinearLayout c = col(); c.addView(tv(String.format("%,d candidates", count), 18, TXT, true));
        TextView t = tv("Your search is saved. You can close this window, play until your money changes, then open MONEY FINDER again. Tap what happened, or type the new amount.", 13, DIM, false);
        t.setPadding(0, dp(8), 0, dp(10)); c.addView(t);
        TextView up = btn("▲ Went up", false), down = btn("▼ Went down", false), same = btn("＝ Same", false), chg = btn("≠ Changed", false);
        c.addView(row(up, down)); c.addView(row(same, chg));
        TextView or = tv("or type the new amount", 11, DIM, false); or.setPadding(0, dp(14), 0, dp(6)); c.addView(or);
        final EditText amount = field("new amount"); c.addView(amount);
        TextView close = btn("Close", false), next = btn("NARROW", true); c.addView(row(close, next));
        if (count > 1 && count <= 4000) {
            TextView why = tv("Stuck at the same number? Many copies of your cash exist (screen labels, caches) and they all change together, so narrowing can't tell them apart.", 11, DIM, false);
            why.setPadding(0, dp(16), 0, dp(4)); c.addView(why);
            TextView all = btn("SET ALL " + count, false), half = btn("TEST HALF", false); c.addView(row(all, half));
            all.setOnClickListener(v -> setAll(count));
            half.setOnClickListener(v -> bisect(count));
        }
        final Dialog d = show(c); d.setCanceledOnTouchOutside(true);
        up.setOnClickListener(v -> { d.dismiss(); quick(1, count); });
        down.setOnClickListener(v -> { d.dismiss(); quick(2, count); });
        same.setOnClickListener(v -> { d.dismiss(); quick(3, count); });
        chg.setOnClickListener(v -> { d.dismiss(); quick(4, count); });
        close.setOnClickListener(v -> d.dismiss());
        next.setOnClickListener(v -> { try { Amount a = parse(amount.getText().toString(), profile.alpha); d.dismiss(); scan(a, false); } catch (Exception e) { toast(e.getMessage()); } });
    }

    private long[] addresses(int max) {
        long[] out = new long[Math.min(max, 4096)]; int n = 0;
        for (int from = 0; n < out.length; from += 100) {
            String rows = Native.resultRows(from, 100); if (rows.isEmpty()) break;
            for (String ln : rows.split("\n")) { String[] f = ln.split("\t"); if (f.length >= 4 && n < out.length) out[n++] = Long.parseUnsignedLong(f[0], 16); }
        }
        return java.util.Arrays.copyOf(out, n);
    }

    /** write amount to one candidate */
    private boolean put(long addr, String amountText, boolean freeze) {
        Amount a = parse(amountText, profile.alpha);
        if (fmt == 0) {
            long e = exponentOf(a); double m = mant(a.value, e, a.suffixExp);
            if (Native.writeBig(addr, m, e) != 0) return false;
            if (freeze) { Native.freeze(addr, 5, Double.toString(m), true); Native.freeze(addr + 8, 3, Long.toString(e), true); }
            return true;
        }
        BigDecimal v = a.value.scaleByPowerOfTen(a.suffixExp); if (fmt >= 3) v = v.setScale(0, RoundingMode.HALF_UP);
        if (Native.writeValue(addr, TYPE_OF[fmt], v.toPlainString()) != 0) return false;
        if (freeze) Native.freeze(addr, TYPE_OF[fmt], v.toPlainString(), true);
        return true;
    }

    /** the game reads one real copy; writing the same amount into every candidate hits it whichever it is */
    private void setAll(final int count) {
        LinearLayout c = col(); c.addView(tv("SET ALL " + count, 11, ACCENT, true));
        TextView t = tv("Writes the amount into every candidate. Copies the game only displays are overwritten again; the real one sticks.", 13, TXT, false);
        t.setPadding(0, dp(6), 0, dp(8)); c.addView(t);
        final EditText amount = field("500B"); c.addView(amount);
        TextView close = btn("Close", false), set = btn("SET ALL", true), frz = btn("+ FREEZE", false); c.addView(row(close, frz, set));
        final Dialog d = show(c);
        close.setOnClickListener(v -> d.dismiss());
        View.OnClickListener go = v -> {
            boolean freeze = v == frz;
            try {
                long[] ad = addresses(4096); int ok = 0;
                boolean canFreeze = freeze && ad.length * (fmt == 0 ? 2 : 1) <= 250;
                if (freeze && !canFreeze) toast("Too many candidates to freeze (limit 250 slots). Setting only.");
                for (long x : ad) if (put(x, amount.getText().toString(), canFreeze)) ok++;
                toast("Set in " + ok + " places. Check the game.");
                d.dismiss();
            } catch (Exception e) { toast(e.getMessage()); }
        };
        set.setOnClickListener(go); frz.setOnClickListener(go);
    }

    /** binary search: scribble a test value into half the candidates; if the game's number moves, the real copy is in that half */
    private void bisect(final int count) {
        final long[] ad = addresses(4096); if (ad.length < 2) { after(ad.length); return; }
        final int half = ad.length / 2; final String[] orig = new String[half];
        for (int i = 0; i < half; i++) orig[i] = fmt == 0 ? Native.readBig(ad[i]) : Native.readValue(ad[i], TYPE_OF[fmt]);
        for (int i = 0; i < half; i++) {
            if (fmt == 0) { String[] me = orig[i].split("\t"); try { double cur = Double.parseDouble(me[0]); Native.writeBig(ad[i], cur < 5 ? 8.88 : 2.22, Long.parseLong(me[1])); } catch (Exception ignored) { } }   // always a different mantissa than now
            else Native.writeValue(ad[i], TYPE_OF[fmt], orig[i].equals("77777") ? "55555" : "77777");
        }
        LinearLayout c = col(); c.addView(tv("TEST HALF", 11, ACCENT, true));
        TextView t = tv("Wrote a different test amount (same power of ten) into " + half + " of " + ad.length + " candidates. Look at your money in the game. Did it change?", 14, TXT, false);
        t.setPadding(0, dp(6), 0, dp(4)); c.addView(t);
        TextView peek = tv("Tap Hide to see the game for 4 seconds.", 11, DIM, false); c.addView(peek);
        TextView hide = btn("Hide 4s", false), no = btn("NO change", false), yes = btn("YES changed", true);
        c.addView(row(hide)); c.addView(row(no, yes));
        final Dialog d = show(c); d.setCancelable(false); d.setCanceledOnTouchOutside(false);
        hide.setOnClickListener(v -> { d.hide(); ui().postDelayed(d::show, 4000); });
        yes.setOnClickListener(v -> { d.dismiss(); Native.keepRange(0, half); finishBisect(); });
        no.setOnClickListener(v -> {
            for (int i = 0; i < half; i++) {                                    // put the originals back
                if (fmt == 0) { String[] me = orig[i].split("\t"); try { Native.writeBig(ad[i], Double.parseDouble(me[0]), Long.parseLong(me[1])); } catch (Exception ignored) { } }
                else Native.writeValue(ad[i], TYPE_OF[fmt], orig[i]);
            }
            d.dismiss(); Native.keepRange(half, ad.length); finishBisect();
        });
    }

    private void finishBisect() {
        int left = (int) Native.resultCount(); prefs.edit().putBoolean("active", left > 0).apply();
        if (left == 1) { choose(1); return; }
        if (left > 1) narrowOrChoose(left);
    }
    private void narrowOrChoose(int left) { if (left <= 8) choose(left); else narrow(left); }

    private void choose(int count) {
        String[] lines = Native.resultRows(0, 8).split("\n");
        if (count == 1) { edit(lines[0].split("\t")); return; }
        LinearLayout c = col(); c.addView(tv(count + " candidates left", 18, TXT, true));
        TextView t = tv("Pick one, or narrow again after your money changes. Wrong ones simply won't change the number in game.", 12, DIM, false);
        t.setPadding(0, dp(8), 0, dp(6)); c.addView(t);
        final Dialog[] dd = new Dialog[1];
        for (final String ln : lines) {
            final String[] f = ln.split("\t"); if (f.length < 4) continue;
            TextView it = tv("0x" + f[0] + "   " + show(Long.parseUnsignedLong(f[0], 16), f[1]), 13, TXT, false);
            it.setPadding(dp(12), dp(11), dp(12), dp(11)); it.setBackground(shape(0x1FFFFFFF, 10, 0));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2); lp.topMargin = dp(6); c.addView(it, lp);
            it.setOnClickListener(v -> { dd[0].dismiss(); edit(f); });
        }
        TextView close = btn("Close", false), more = btn("NARROW AGAIN", true); c.addView(row(close, more));
        TextView all = btn("SET ALL " + count, false), half = btn("TEST HALF", false); c.addView(row(all, half));
        all.setOnClickListener(v -> { dd[0].dismiss(); setAll(count); });
        half.setOnClickListener(v -> { dd[0].dismiss(); bisect(count); });
        dd[0] = show(c); dd[0].setCanceledOnTouchOutside(true);
        close.setOnClickListener(v -> dd[0].dismiss());
        more.setOnClickListener(v -> { dd[0].dismiss(); narrow(count); });
    }

    private String show(long addr, String cur) {
        if (fmt != 0) return cur;
        String[] me = Native.readBig(addr).split("\t");
        return me.length == 2 ? me[0] + " × 10^" + me[1] : cur;
    }

    private void edit(final String[] row) {
        final long addr = Long.parseUnsignedLong(row[0], 16);
        LinearLayout c = col(); c.addView(tv("FOUND IT", 11, ACCENT, true));
        TextView at = tv("0x" + row[0], 20, TXT, true); at.setTypeface(Typeface.MONOSPACE, Typeface.BOLD); at.setPadding(0, dp(4), 0, dp(2)); c.addView(at);
        c.addView(tv("Now: " + show(addr, row[1]), 13, DIM, false));
        TextView t = tv("Set it to (e.g. 500B, 2.5T, 1e30). If the number in game doesn't change, go back and pick another candidate.", 13, TXT, false);
        t.setPadding(0, dp(12), 0, dp(8)); c.addView(t);
        final EditText amount = field("500B"); c.addView(amount);
        TextView set = btn("SET", true), freeze = btn("SET + FREEZE", false), close = btn("Close", false);
        c.addView(row(close, freeze, set));
        final Dialog d = show(c);
        close.setOnClickListener(v -> d.dismiss());
        set.setOnClickListener(v -> apply(addr, amount.getText().toString(), false, d));
        freeze.setOnClickListener(v -> apply(addr, amount.getText().toString(), true, d));
    }

    private void apply(long addr, String text, boolean freeze, Dialog d) {
        try {
            Amount a = parse(text, profile.alpha);
            if (fmt == 0) {
                long e = exponentOf(a); double m = mant(a.value, e, a.suffixExp);
                if (Native.writeBig(addr, m, e) != 0) { toast("Write failed"); return; }
                if (freeze) { Native.freeze(addr, 5, Double.toString(m), true); Native.freeze(addr + 8, 3, Long.toString(e), true); }
            } else {
                BigDecimal v = a.value.scaleByPowerOfTen(a.suffixExp); if (fmt >= 3) v = v.setScale(0, RoundingMode.HALF_UP);
                if (Native.writeValue(addr, TYPE_OF[fmt], v.toPlainString()) != 0) { toast("Write failed"); return; }
                if (freeze) Native.freeze(addr, TYPE_OF[fmt], v.toPlainString(), true);
            }
            toast(freeze ? "Set and frozen" : "Set. Check the game.");
            d.dismiss();
        } catch (Exception e) { toast(e.getMessage()); }
    }
}
