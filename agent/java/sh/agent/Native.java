package sh.agent;

public final class Native {
    public static native void setSpeed(double s);
    public static native void setTurbo(int on);  // shrink relative sleeps + unlock vsync when speed > 1
    public static native void setSkip(int n);    // present every Nth frame: 0 = auto, 1 = all
    public static native double fps();           // frames/s seen at eglSwapBuffers, 0 if none
    public static native void setScope(int s);   // 0 = game libs, 1 = + ART/libutils (Java time)
    // ---- memory scanner / editor (all calls except the two scan* ones are cheap; run those off the UI thread) ----
    public static native int memInit(String cacheDir);   // 0 ok; safe to call again
    public static native String memError();             // why memInit failed
    // BigDouble money (mantissa double followed by exponent integer). Second range is used when the shown amount straddles a power of ten.
    public static native int scanBig(double lo1, double hi1, long exp1, double lo2, double hi2, long exp2, boolean two);
    public static native int nextBig(int how, double lo1, double hi1, long exp1, double lo2, double hi2, long exp2, boolean two);
    public static native int keepRange(long from, long to);   // keep only results [from, to)
    public static native int writeBig(long addr, double mantissa, long exponent);
    public static native String readBig(long addr);   // "mantissa\texponent"
    public static native int scanFirst(int type, int cond, String a, String b);   // >=0 hits, 0 for snapshot; <0 error
    public static native int scanNext(int cond, String a, String b);
    public static native void scanCancel();
    public static native double scanProgress();
    public static native long resultCount();          // -2 = unknown-value snapshot taken
    public static native boolean scanTruncated();
    public static native boolean scanBusy();
    public static native boolean hasScan();
    public static native int scanType();
    public static native void scanReset();
    public static native int scanUndo();
    public static native String resultRows(long from, int n);   // "addrHex\tcurrent\tprevious\n" per row
    public static native String readValue(long addr, int type);
    public static native int writeValue(long addr, int type, String v);
    public static native int freeze(long addr, int type, String v, boolean on);
    static { System.loadLibrary("speedhack"); }
    static void init() {}
}
