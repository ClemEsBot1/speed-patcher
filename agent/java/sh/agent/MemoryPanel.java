package sh.agent;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;

/** Cheat Engine style scanner/editor: results list, scan controls, saved address list. */
final class MemoryPanel {
    private static final int BG = 0xF2101114, CARD = 0xFF1A1C22, EDGE = 0x33FFFFFF, ACCENT = 0xFFB6FF3B, DIM = 0xFF8A8F9C, TXT = 0xFFF2F4F8, BAD = 0xFFFF6B6B;
    private static final String[] TYPES = {"Byte", "2 Bytes", "4 Bytes", "8 Bytes", "Float", "Double", "All types"};
    private static final String[] SHORT = {"1B", "2B", "4B", "8B", "Float", "Dbl"};
    private static final String[] FIRST = {"Exact Value", "Bigger than...", "Smaller than...", "Value between...", "Unknown initial value"};
    private static final int[] FIRST_C = {0, 1, 2, 3, 4};
    private static final String[] NEXT = {"Exact Value", "Bigger than...", "Smaller than...", "Value between...", "Increased value", "Decreased value", "Changed value", "Unchanged value", "Increased value by...", "Decreased value by..."};
    private static final int[] NEXT_C = {0, 1, 2, 3, 7, 8, 5, 6, 9, 10};
    private static final Handler UI = new Handler(Looper.getMainLooper());

    private interface IntCb { void run(int i); }

    private static final class Entry { long addr; int type; String desc = ""; boolean frozen; }

    private final Activity act;
    private final float density;
    private final ArrayList<Entry> table = new ArrayList<>();
    private int typeIdx = 6, condIdx = 0;      // default: scan every type at once
    private boolean scanned;

    private FrameLayout root;
    private TextView found, scanBtn, typeBtn, condBtn, firstBtn, nextBtn, undoBtn, cancel;
    private EditText v1, v2;
    private ProgressBar bar;
    private ListView resList, tabList;
    private ResAdapter resAdapter;
    private TabAdapter tabAdapter;

    MemoryPanel(Activity a) { act = a; density = a.getResources().getDisplayMetrics().density; }

    // ---------- tiny view helpers ----------
    private int dp(float v) { return Math.round(v * density); }
    private GradientDrawable shape(int fill, float r, int stroke) {
        GradientDrawable d = new GradientDrawable(); d.setColor(fill); d.setCornerRadius(dp(r)); if (stroke != 0) d.setStroke(dp(1), stroke); return d;
    }
    private TextView tv(String s, float sp, int color, boolean bold, boolean mono) {
        TextView t = new TextView(act); t.setText(s); t.setTextSize(sp); t.setTextColor(color); t.setIncludeFontPadding(false);
        t.setTypeface(mono ? Typeface.MONOSPACE : Typeface.DEFAULT, bold ? Typeface.BOLD : Typeface.NORMAL); return t;
    }
    private TextView button(String s, boolean primary) {
        TextView t = tv(s, 12, primary ? 0xFF11120A : TXT, true, false);
        t.setGravity(Gravity.CENTER); t.setPadding(dp(8), dp(11), dp(8), dp(11));
        t.setBackground(shape(primary ? ACCENT : 0x26FFFFFF, 12, 0)); return t;
    }
    private TextView dropdown() {
        TextView t = tv("", 12, TXT, true, false); t.setPadding(dp(12), dp(10), dp(12), dp(10)); t.setSingleLine(true);
        t.setBackground(shape(0x1FFFFFFF, 10, EDGE)); return t;
    }
    private void menu(View anchor, String[] items, final IntCb cb) {
        PopupMenu m = new PopupMenu(act, anchor);
        for (int i = 0; i < items.length; i++) m.getMenu().add(0, i, i, items[i]);
        m.setOnMenuItemClickListener(it -> { cb.run(it.getItemId()); return true; });
        m.show();
    }
    private void toast(String s) { Toast.makeText(act, s, Toast.LENGTH_SHORT).show(); }
    private static String n(long v) { return String.format("%,d", v); }

    // ---------- build ----------
    View build(final Runnable onClose) {
        root = new FrameLayout(act);
        root.setBackgroundColor(0xB3000000);
        root.setClickable(true);               // swallow touches so the game underneath doesn't react
        root.setTag("sh_mem");

        LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(shape(BG, 20, EDGE));
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(-1, -1);
        cp.setMargins(dp(10), dp(10), dp(10), dp(10)); root.addView(card, cp);

        // header
        LinearLayout head = new LinearLayout(act); head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = tv("MEMORY EDITOR", 11, DIM, true, false); title.setLetterSpacing(0.12f);
        head.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        TextView close = tv("✕", 17, DIM, false, false); close.setPadding(dp(12), dp(4), 0, dp(4));
        close.setOnClickListener(v -> { stop(); onClose.run(); });
        head.addView(close); card.addView(head);

        found = tv("Found: 0", 15, TXT, true, false); found.setPadding(0, dp(6), 0, dp(4));
        bar = new ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000); bar.setVisibility(View.GONE);
        cancel = tv("CANCEL", 10, BAD, true, false); cancel.setVisibility(View.GONE);
        cancel.setOnClickListener(v -> Native.scanCancel());

        resAdapter = new ResAdapter(); tabAdapter = new TabAdapter();
        resList = new ListView(act); resList.setAdapter(resAdapter); resList.setDivider(null);
        tabList = new ListView(act); tabList.setAdapter(tabAdapter); tabList.setDivider(null);

        LinearLayout results = new LinearLayout(act); results.setOrientation(LinearLayout.VERTICAL);
        results.addView(found); results.addView(bar, new LinearLayout.LayoutParams(-1, dp(6)));
        results.addView(cancel);
        LinearLayout rh = new LinearLayout(act); rh.setPadding(dp(8), dp(6), dp(8), dp(4));
        rh.addView(tv("ADDRESS", 10, DIM, true, false), new LinearLayout.LayoutParams(0, -2, 1.1f));
        rh.addView(tv("TYPE", 10, DIM, true, false), new LinearLayout.LayoutParams(0, -2, 0.55f));
        rh.addView(tv("VALUE", 10, DIM, true, false), new LinearLayout.LayoutParams(0, -2, 1));
        rh.addView(tv("PREVIOUS", 10, DIM, true, false), new LinearLayout.LayoutParams(0, -2, 1));
        results.addView(rh);
        results.addView(resList, new LinearLayout.LayoutParams(-1, 0, 1));
        results.setBackground(shape(CARD, 14, EDGE));

        LinearLayout controls = controls();
        LinearLayout saved = new LinearLayout(act); saved.setOrientation(LinearLayout.VERTICAL);
        TextView sl = tv("ADDRESS LIST", 10, DIM, true, false); sl.setPadding(dp(8), dp(8), 0, dp(4));
        saved.addView(sl); saved.addView(tabList, new LinearLayout.LayoutParams(-1, 0, 1));
        saved.setBackground(shape(CARD, 14, EDGE));

        boolean land = act.getResources().getDisplayMetrics().widthPixels > act.getResources().getDisplayMetrics().heightPixels;
        LinearLayout body = new LinearLayout(act);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(-1, 0, 1); bp.topMargin = dp(8);
        if (land) {                                   // left: results | right: controls over saved list
            body.setOrientation(LinearLayout.HORIZONTAL);
            body.addView(results, new LinearLayout.LayoutParams(0, -1, 1));
            LinearLayout right = new LinearLayout(act); right.setOrientation(LinearLayout.VERTICAL);
            right.addView(controls); LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-1, 0, 1); sp.topMargin = dp(8);
            right.addView(saved, sp);
            LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(0, -1, 1); rp.leftMargin = dp(8);
            body.addView(right, rp);
        } else {
            body.setOrientation(LinearLayout.VERTICAL);
            body.addView(results, new LinearLayout.LayoutParams(-1, 0, 1.2f));
            LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(-1, -2); cl.topMargin = dp(8); body.addView(controls, cl);
            LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-1, 0, 1); sp.topMargin = dp(8); body.addView(saved, sp);
        }
        card.addView(body, bp);

        if (Native.memInit(act.getCacheDir().getAbsolutePath()) != 0) toast("Memory access unavailable: " + Native.memError());
        syncState();
        root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) { UI.post(tick); }
            @Override public void onViewDetachedFromWindow(View v) { UI.removeCallbacks(tick); }
        });
        return root;
    }

    private LinearLayout controls() {
        LinearLayout c = new LinearLayout(act); c.setOrientation(LinearLayout.VERTICAL);
        LinearLayout r1 = new LinearLayout(act);
        condBtn = dropdown(); typeBtn = dropdown();
        LinearLayout.LayoutParams a = new LinearLayout.LayoutParams(0, -2, 1.25f), b = new LinearLayout.LayoutParams(0, -2, 1); b.leftMargin = dp(6);
        r1.addView(condBtn, a); r1.addView(typeBtn, b); c.addView(r1);
        condBtn.setOnClickListener(v -> menu(v, scanned ? NEXT : FIRST, i -> { condIdx = i; syncState(); }));
        typeBtn.setOnClickListener(v -> { if (!scanned) menu(v, TYPES, i -> { typeIdx = i; syncState(); }); });

        LinearLayout r2 = new LinearLayout(act); r2.setPadding(0, dp(6), 0, dp(6));
        v1 = input("Value"); v2 = input("and"); v2.setVisibility(View.GONE);
        r2.addView(v1, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams v2p = new LinearLayout.LayoutParams(0, -2, 1); v2p.leftMargin = dp(6); r2.addView(v2, v2p);
        c.addView(r2);

        LinearLayout r3 = new LinearLayout(act);
        firstBtn = button("FIRST SCAN", true); nextBtn = button("NEXT SCAN", false); undoBtn = button("UNDO", false);
        r3.addView(firstBtn, new LinearLayout.LayoutParams(0, -2, 1.2f));
        LinearLayout.LayoutParams m = new LinearLayout.LayoutParams(0, -2, 1); m.leftMargin = dp(6); r3.addView(nextBtn, m);
        LinearLayout.LayoutParams u = new LinearLayout.LayoutParams(0, -2, 0.8f); u.leftMargin = dp(6); r3.addView(undoBtn, u);
        c.addView(r3);
        firstBtn.setOnClickListener(v -> onFirst());
        nextBtn.setOnClickListener(v -> onNext());
        undoBtn.setOnClickListener(v -> { int r = Native.scanUndo(); if (r < 0) toast("Nothing to undo"); syncState(); });
        return c;
    }

    private EditText input(String hint) {
        EditText e = new EditText(act); e.setHint(hint); e.setHintTextColor(DIM); e.setTextColor(TXT); e.setTextSize(14); e.setSingleLine(true);
        e.setTypeface(Typeface.MONOSPACE); e.setPadding(dp(12), dp(9), dp(12), dp(9)); e.setBackground(shape(0x1FFFFFFF, 10, EDGE));
        e.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED | InputType.TYPE_NUMBER_FLAG_DECIMAL); return e;
    }

    // ---------- state ----------
    private int condCode() { return scanned ? NEXT_C[Math.min(condIdx, NEXT_C.length - 1)] : FIRST_C[Math.min(condIdx, FIRST_C.length - 1)]; }

    private void syncState() {
        boolean busy = Native.scanBusy();
        scanned = Native.hasScan();
        if (scanned) typeIdx = Native.scanType();
        String[] opts = scanned ? NEXT : FIRST;
        if (condIdx >= opts.length) condIdx = 0;
        condBtn.setText(opts[condIdx] + "  ▾"); typeBtn.setText(TYPES[typeIdx] + (scanned ? "" : "  ▾"));
        typeBtn.setAlpha(scanned ? 0.5f : 1f);
        int c = condCode();
        boolean needs = c == 0 || c == 1 || c == 2 || c == 3 || c == 9 || c == 10;
        v1.setVisibility(needs ? View.VISIBLE : View.GONE); v2.setVisibility(c == 3 ? View.VISIBLE : View.GONE);
        firstBtn.setText(scanned ? "NEW SCAN" : "FIRST SCAN");
        nextBtn.setAlpha(scanned && !busy ? 1f : 0.4f); undoBtn.setAlpha(scanned && !busy ? 1f : 0.4f);
        long cnt = Native.resultCount();
        found.setText(busy ? "Scanning…" : cnt == -2 ? "Snapshot saved. Change the value in game, then Next Scan." : !scanned ? "Found: 0"
                : "Found: " + n(cnt) + (Native.scanTruncated() ? "+  (stopped early: device is low on memory)" : ""));
        resAdapter.refresh(); tabAdapter.notifyDataSetChanged();
    }

    private final Runnable tick = new Runnable() {
        int beat;
        @Override public void run() {
            if (root == null || !root.isAttachedToWindow()) return;
            boolean busy = Native.scanBusy();
            bar.setVisibility(busy ? View.VISIBLE : View.GONE); cancel.setVisibility(busy ? View.VISIBLE : View.GONE);
            if (busy) bar.setProgress((int) (Native.scanProgress() * 1000));
            else if (++beat % 5 == 0) { resAdapter.refresh(); tabAdapter.notifyDataSetChanged(); }   // live values ~every 0.8 s
            UI.postDelayed(this, 160);
        }
    };

    private void stop() { UI.removeCallbacks(tick); }

    // ---------- scanning ----------
    private void onFirst() {
        if (Native.scanBusy()) return;
        if (scanned) { Native.scanReset(); condIdx = 0; syncState(); return; }
        runScan(true);
    }
    private void onNext() { if (scanned && !Native.scanBusy()) runScan(false); }

    private void runScan(final boolean first) {
        final int c = condCode(), t = typeIdx; final String a = v1.getText().toString().trim(), b = v2.getText().toString().trim();
        boolean needs = c <= 3 || c == 9 || c == 10;
        if (needs && a.isEmpty() || c == 3 && b.isEmpty()) { toast("Enter a value"); return; }
        found.setText("Scanning…"); bar.setVisibility(View.VISIBLE);
        new Thread(() -> {
            final int r = first ? Native.scanFirst(t, c, a, b) : Native.scanNext(c, a, b);
            UI.post(() -> {
                if (r == -2) toast("Too much memory for an unknown-value scan. Use an exact value first.");
                else if (r == -4) toast("That value does not fit the chosen type");
                else if (r == -8) toast("Unknown initial value needs a specific type, not All types");
                else if (r == -5) toast("Cancelled");
                else if (r == -3) toast(Native.scanBusy() ? "A scan is already running" : "Memory editor not ready: " + Native.memError() + (Native.hasScan() ? "" : ". Try NEW SCAN."));
                else if (r < 0) toast("Scan failed (" + r + ")");
                condIdx = 0; syncState();
            });
        }, "sh-scan").start();
    }

    // ---------- editing ----------
    private void addEntry(long addr, int type) {
        for (Entry e : table) if (e.addr == addr) { toast("Already in the list"); return; }
        Entry e = new Entry(); e.addr = addr; e.type = type; table.add(e); tabAdapter.notifyDataSetChanged(); toast("Added " + Long.toHexString(addr));
    }

    private void editValue(final Entry e) {
        final EditText in = input("New value"); in.setText(Native.readValue(e.addr, e.type)); in.selectAll();
        new AlertDialog.Builder(act).setTitle("Change value").setView(in)
            .setPositiveButton("Set", (d, w) -> {
                String v = in.getText().toString().trim();
                if (Native.writeValue(e.addr, e.type, v) != 0) toast("Write failed");
                else if (e.frozen) Native.freeze(e.addr, e.type, v, true);
                tabAdapter.notifyDataSetChanged(); resAdapter.refresh();
            })
            .setNeutralButton("Remove", (d, w) -> { if (e.frozen) Native.freeze(e.addr, e.type, "", false); table.remove(e); tabAdapter.notifyDataSetChanged(); })
            .setNegativeButton("Cancel", null).show();
    }

    private void rename(final Entry e) {
        final EditText in = new EditText(act); in.setText(e.desc); in.setSingleLine(true);
        new AlertDialog.Builder(act).setTitle("Description").setView(in)
            .setPositiveButton("OK", (d, w) -> { e.desc = in.getText().toString().trim(); tabAdapter.notifyDataSetChanged(); })
            .setNegativeButton("Cancel", null).show();
    }

    // ---------- adapters ----------
    private final class ResAdapter extends BaseAdapter {
        private final java.util.HashMap<Integer, String[][]> pages = new java.util.HashMap<>();
        void refresh() { pages.clear(); notifyDataSetChanged(); }
        @Override public int getCount() { long c = Native.resultCount(); return c < 0 || Native.scanBusy() ? 0 : (int) Math.min(c, Integer.MAX_VALUE); }
        @Override public Object getItem(int i) { return null; }
        @Override public long getItemId(int i) { return i; }
        private String[] row(int i) {
            int page = i / 100; String[][] rows = pages.get(page);
            if (rows == null) {
                String[] lines = Native.resultRows((long) page * 100, 100).split("\n");
                rows = new String[lines.length][];
                for (int k = 0; k < lines.length; k++) rows[k] = lines[k].split("\t");   // addr, current, previous, type
                pages.put(page, rows);
            }
            int k = i % 100; return k < rows.length && rows[k].length == 4 ? rows[k] : new String[]{"?", "?", "?", "2"};
        }
        @Override public View getView(final int i, View cv, ViewGroup p) {
            LinearLayout r = cv instanceof LinearLayout ? (LinearLayout) cv : null;
            if (r == null) {
                r = new LinearLayout(act); r.setPadding(dp(8), dp(9), dp(8), dp(9));
                r.addView(tv("", 12, ACCENT, false, true), new LinearLayout.LayoutParams(0, -2, 1.1f));
                r.addView(tv("", 11, DIM, true, false), new LinearLayout.LayoutParams(0, -2, 0.55f));
                r.addView(tv("", 12, TXT, true, true), new LinearLayout.LayoutParams(0, -2, 1));
                r.addView(tv("", 12, DIM, false, true), new LinearLayout.LayoutParams(0, -2, 1));
            }
            String[] d = row(i);
            int ty = 2; try { ty = Integer.parseInt(d[3]); } catch (Exception ignored) {}
            ((TextView) r.getChildAt(0)).setText(d[0]); ((TextView) r.getChildAt(1)).setText(SHORT[Math.max(0, Math.min(5, ty))]);
            ((TextView) r.getChildAt(2)).setText(d[1]); ((TextView) r.getChildAt(3)).setText(d[2]);
            r.setBackgroundColor(i % 2 == 0 ? 0x0DFFFFFF : 0);
            r.setOnClickListener(v -> { try { String[] rw = row(i); addEntry(Long.parseUnsignedLong(rw[0], 16), Integer.parseInt(rw[3])); } catch (Exception ignored) {} });
            return r;
        }
    }

    private final class TabAdapter extends BaseAdapter {
        @Override public int getCount() { return table.size(); }
        @Override public Object getItem(int i) { return table.get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public View getView(int i, View cv, ViewGroup p) {
            final Entry e = table.get(i);
            LinearLayout r = new LinearLayout(act); r.setGravity(Gravity.CENTER_VERTICAL); r.setPadding(dp(8), dp(8), dp(8), dp(8));
            TextView snow = tv("❄", 16, e.frozen ? ACCENT : DIM, false, false); snow.setPadding(0, 0, dp(12), 0);
            snow.setOnClickListener(v -> {
                if (!e.frozen) { if (Native.freeze(e.addr, e.type, Native.readValue(e.addr, e.type), true) == 0) e.frozen = true; else toast("Freeze failed"); }
                else { Native.freeze(e.addr, e.type, "", false); e.frozen = false; }
                tabAdapter.notifyDataSetChanged();
            });
            LinearLayout mid = new LinearLayout(act); mid.setOrientation(LinearLayout.VERTICAL);
            TextView desc = tv(e.desc.isEmpty() ? "No description" : e.desc, 12, e.desc.isEmpty() ? DIM : TXT, true, false); desc.setSingleLine(true);
            desc.setOnClickListener(v -> rename(e));
            mid.addView(desc);
            mid.addView(tv(Long.toHexString(e.addr) + "  ·  " + TYPES[e.type], 10, DIM, false, true));
            TextView val = tv(Native.readValue(e.addr, e.type), 14, e.frozen ? ACCENT : TXT, true, true);
            val.setPadding(dp(10), dp(4), dp(4), dp(4)); val.setOnClickListener(v -> editValue(e));
            r.addView(snow); r.addView(mid, new LinearLayout.LayoutParams(0, -2, 1)); r.addView(val);
            return r;
        }
    }
}
