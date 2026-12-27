package com.liveassistant.app;

// Stat dung chung cho overlay (tok/s, dang generate) + listener nhan token tu engine LiteRT-LM.
// Ten giu nguyen de khong phai sua nhieu file — engine llama.cpp (JNI, thu muc cpp/) da bo.
public class LlamaBridge {

    public interface TokenListener {
        void onToken(String delta);
        void onDone();
    }

    private static volatile TokenListener listener;
    private static volatile boolean generating = false;
    public static volatile double lastTps = 0; // tok/s (token that, tu LiteRtBridge)

    public static void setListener(TokenListener l) {
        listener = l;
    }

    public static boolean isGenerating() {
        return generating;
    }

    public static void markGenerating(boolean g) {
        generating = g;
    }

    public static void resetTps() {
        lastTps = 0;
    }
}
