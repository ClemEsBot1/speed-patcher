package sh.agent;

public final class Native {
    public static native void setSpeed(double s);
    public static native void setTurbo(int on);  // shrink relative sleeps + unlock vsync when speed > 1
    public static native void setSkip(int n);    // present every Nth frame: 0 = auto, 1 = all
    public static native double fps();           // frames/s seen at eglSwapBuffers, 0 if none
    public static native void setScope(int s);   // 0 = game libs, 1 = + ART/libutils (Java time)
    static { System.loadLibrary("speedhack"); }
    static void init() {}
}
