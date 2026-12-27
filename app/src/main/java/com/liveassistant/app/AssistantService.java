package com.liveassistant.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.util.Log;
import android.os.PowerManager;
import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class AssistantService extends Service implements RecognitionListener, LlamaBridge.TokenListener {

    private static final String TAG = "LiveAsst";
    public static volatile boolean serviceRunning = false; // de MainActivity dong bo nut
    public static volatile boolean modelLoaded = false;
    public static volatile String modelName = ""; // ten model dang chay (cho stat overlay)
    public static volatile int camFps = 0;          // fps camera thoi gian thuc cho stat
    public static volatile String liveState = "—";  // trang thai service cho stat
    public static volatile int frameCount = 0; public static volatile long fpsT0 = 0;

    private static final String SYS_PROMPT =
            "Bạn là trợ lý AI tiếng Việt. Trả lời ngắn gọn, chính xác, không dùng markdown: tối đa 3 câu, riêng câu hỏi"
            + " hướng dẫn cách làm thì liệt kê tối đa 5 bước. Bạn không biết ngày giờ hiện tại và không có tin tức,"
            + " giá cả, kết quả mới hay cách làm: những câu hỏi đó phải gọi công cụ trước khi trả lời, không tự đoán;"
            + " kiến thức chung ổn định (địa lý, lịch sử, định nghĩa) thì trả lời luôn, không cần tra. Trả lời theo"
            + " dữ liệu công cụ trả về, ưu tiên số liệu có ngày mới nhất, nêu tên trang web lấy số liệu (ví dụ"
            + " thanhnien.vn), không ghi đường link; nếu công cụ"
            + " báo lỗi thì nói là chưa tra được. Khi ghi năm, ngày tháng hay số liệu, chép đúng từng chữ số trong"
            + " dữ liệu công cụ.";

    private SpeechRecognizer recognizer;
    private TextToSpeech tts;
    private volatile boolean ttsReady = false;
    private volatile boolean running = false;      // vong STT co chay khong
    private volatile boolean busy = false;         // dang generate
    private TokenClient llama;
    private volatile boolean visionReady = false;
    private volatile boolean llamaReady = false;

    // Camera: chay preview lien tuc, giu khung hinh moi nhat de chot khi duoc hoi
    public static volatile byte[][] latestYuv; // [0]=Y, [1]=U, [2]=V (con padding hang goc cua camera)
    public static volatile int imgW = 0, imgH = 0;
    private static volatile int[] yuvStrides;    // {yRowStride, uRowStride, uPixelStride, vRowStride, vPixelStride}
    private static volatile long lastFrameAt = 0;
    private final StringBuilder genBuf = new StringBuilder();
    private final StringBuilder fullAnswer = new StringBuilder(); // toan bo cau tra loi (ca phan da flush sang TTS) de luu lich su
    private volatile boolean thinking = false;
    private volatile int spokenCount = 0;
    private volatile boolean interrupted = false;   // barge-in: user ngat giua cho
    private volatile boolean bargeInProgress = false;// da trigger barge-in, tranh loop ngat lien tuc
    private String lastQuestion = ""; // cau hoi dang xu ly (cho log lich su)
    private static volatile boolean benchText = false; // dang chay bench bang chu: bo qua mic
    // cau hoi mac dinh cho voice test (hardcode de khong mat dau khi gui qua adb)
    private static final String VOICE_TEST_Q = "Thời tiết hôm nay thế nào, cho mình biết nhiệt độ và độ ẩm nhé?";

    // VieNeu v3 Nano: cac cau "random" de do giong doc (so, don vi, ten rieng, tieng Anh, cau dai, nhieu dau cau)
    private static final String[] VIENEU_CHECK_TEXTS = {
            "Hôm nay là thứ Bảy, ngày 26 tháng 12 năm 2026, bây giờ là 23 giờ 45 phút.",
            "Giá vàng thế giới hôm nay là 3636,80 đô la một ounce.",
            "Nhiệt độ ngoài trời là 11°C, độ ẩm 49%, gió 9 km/h.",
            "Bạn có biết cách nấu phở bò truyền thống không?",
            "Để làm bánh flan, bạn cần 3 quả trứng, 400 ml sữa và 60 gam đường.",
            "Công ty Apple vừa ra mắt iPhone mới với giá 999 đô la.",
            "Chào bạn! Hôm nay bạn có khỏe không?",
            "Tôi không biết chắc, nhưng có lẽ câu trả lời nằm ở trang web đầu tiên.",
            "Số điện thoại của tôi là 0912 345 678.",
            "Mình đang ở Hà Nội, quận Hoàn Kiếm, gần hồ Hoàn Kiếm.",
            "Tiếng Việt có sáu thanh điệu và rất nhiều từ vay mượn từ tiếng Pháp.",
            "Xin lỗi, mình chưa xử lý được câu này. Bạn hỏi lại nhé.",
            "Trời mưa từ sáng sớm, đường phố ngập nước, xe cộ đi lại rất khó khăn.",
            "Một hai ba bốn năm sáu bảy tám chín mười."
    };

    private Thread bargeThread;                     // giam sat mic khi TTS phat
    private final ExecutorService exec = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    // keep screen on khi app dang chay (ngan man hinh tat khi dang nghe/noi)
    private PowerManager.WakeLock wakeLock;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        // khoi tao TTS on-device VieNeu v3 Nano + ASR sherpa o background, song song voi viec nap model
        new Thread(() -> {
            // ASR nap tu day thay vi tren main thread khi bat dau nghe (khong bang UI)
            File asrDir = new File(getExternalFilesDir(null), "asr-vietnote");
            if (asrDir.exists()) SherpaAsr.init(asrDir.getAbsolutePath());
            // TTS: chi khoi tao khi da co du model + tu dien sea-g2p
            File vnDir = new File(getExternalFilesDir(null), "tts-vieneu-nano");
            if (vnDir.exists() && new File(vnDir, "sea_g2p.bin").exists())
                VieneuNano.init(vnDir.getAbsolutePath(), new File(vnDir, "sea_g2p.bin").getAbsolutePath(), 2, this);
        }).start();
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel("live", "Live Assistant", NotificationManager.IMPORTANCE_LOW);
        nm.createNotificationChannel(ch);
        tts = new TextToSpeech(this, status -> {
            ttsReady = (status == TextToSpeech.SUCCESS);
            if (ttsReady) {
                // USAGE_ASSISTANT: kenh audio tro ly, tranh underrun dau cau
                tts.setAudioAttributes(new android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build());
                int r = tts.setLanguage(new Locale("vi", "VN"));
                if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.setLanguage(Locale.getDefault());
                }
                // chon giong Viet tot nhat: uu tien network (tu nhien hon embedded), roi quality cao nhat
                android.speech.tts.Voice best = null;
                for (android.speech.tts.Voice v : tts.getVoices()) {
                    if (!v.getLocale().getLanguage().equals("vi")) continue;
                    if (best == null) { best = v; continue; }
                    boolean vNet = v.isNetworkConnectionRequired();
                    boolean bNet = best.isNetworkConnectionRequired();
                    if (vNet != bNet) { if (vNet) best = v; continue; }
                    if (v.getQuality() > best.getQuality()) best = v;
                }
                if (best != null) {
                    tts.setVoice(best);
                    Log.d(TAG, "TTS voice: " + best.getName() + " quality=" + best.getQuality() + " net=" + best.isNetworkConnectionRequired());
                }
                tts.setSpeechRate(1.0f);
            }
        });
        LlamaBridge.setListener(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getBooleanExtra("bench", false)) {
            // bench: khong co "q" → cau hoi mac dinh; co "q" → chay nguyen pipeline (STT-text → LLM → TTS → drain)
            String q = intent.getStringExtra("q");
            benchText = true; // bench chi hoi bang chu: khong nghe mic (tieng noi/xung quanh se chiem luot hoi)
            if (q == null) runBench();
            else if (!busy) processQuestion(q);
            return START_STICKY;
        }
        if (intent != null && intent.getBooleanExtra("vieneucheck", false)) {
            // bench VieNeu v3 Nano: tong hop -> ASR nghe lai (khong qua loa)
            benchText = true;
            final int steps = intent.getIntExtra("steps", 8);
            final float cfg = intent.getFloatExtra("cfg", 3.0f);
            final float sway = intent.getFloatExtra("sway", -1f);
            final float speed = intent.getFloatExtra("speed", 1.0f);
            stopSherpaListen(); // mic con mo se bon frame phong vao stream ASR nghe lai -> sai phep do
            new Thread(() -> {
                long until = System.currentTimeMillis() + 3000;
                while (sherpaThread != null && System.currentTimeMillis() < until) {
                    try { Thread.sleep(50); } catch (InterruptedException e) { return; }
                }
                long wait2 = System.currentTimeMillis() + 90000;
                while (!VieneuNano.ready && System.currentTimeMillis() < wait2) {
                    try { Thread.sleep(200); } catch (InterruptedException e) { return; }
                }
                Log.d(TAG, "vieneucheck start: nano=" + VieneuNano.ready + " steps=" + steps + " cfg=" + cfg + " sway=" + sway + " speed=" + speed);
                for (String text : VIENEU_CHECK_TEXTS) VieneuNano.roundTrip(text, steps, cfg, sway, speed);
                Log.d(TAG, "vieneucheck done");
            }).start();
            return START_STICKY;
        }
        if (intent != null && intent.getBooleanExtra("voicetest", false)) {
            // voice test: phat cau hoi qua loa -> mic -> ASR -> LLM -> TTS, ghi am cau tra loi ra WAV
            final String q = intent.getStringExtra("q") != null ? intent.getStringExtra("q") : VOICE_TEST_Q;
            final String out = new File(getExternalFilesDir(null), "voicetest.wav").getAbsolutePath();
            new Thread(() -> {
                try {
                    long until = System.currentTimeMillis() + 60000;
                    while (!sherpaOn && System.currentTimeMillis() < until) Thread.sleep(200);
                    if (!sherpaOn) { Log.d(TAG, "voicetest: mic chua nghe"); return; }
                    VieneuNano.startRecord();
                    Log.d(TAG, "voicetest: phat cau hoi '" + q + "'");
                    VieneuNano.playRaw(q);
                    boolean spoke = false;
                    int idle = 0;
                    long t0 = System.currentTimeMillis();
                    while (System.currentTimeMillis() - t0 < 150000 && idle < 3) {
                        Thread.sleep(400);
                        if (busy || VieneuNano.isBusy()) { spoke = true; idle = 0; }
                        else if (spoke) idle++;
                    }
                    VieneuNano.stopRecord();
                    long bytes = VieneuNano.dumpWav(out);
                    stopSherpaListen();
                    long u2 = System.currentTimeMillis() + 3000;
                    while (sherpaThread != null && System.currentTimeMillis() < u2) Thread.sleep(50);
                    String heard = VieneuNano.transcribeRecorded();
                    Log.d(TAG, "voicetest done: q='" + q + "' wav=" + out + " bytes=" + bytes + " heard='" + heard + "'");
                } catch (Exception e) {
                    Log.w(TAG, "voicetest err " + e);
                }
            }).start();
            return START_STICKY;
        }
        if (intent != null && intent.getBooleanExtra("stop", false)) {
            // bench: mo phong barge-in (dung giua luot sinh hoac giua luot chay tool) de thu dung roi hoi tiep
            interrupted = true;
            synchronized (genBuf) { genBuf.setLength(0); }
            if (llama != null) llama.stop();
            tts.stop();          // giong duong barge-in that: dung luon TTS, khong doc het phan con lai
            VieneuNano.stop();
            Log.d(TAG, "bench: stop");
            return START_STICKY;
        }
        if (intent != null && intent.getBooleanExtra("vision", false)) {
            runVisionTest();
            return START_STICKY;
        }
        if (intent != null && intent.getBooleanExtra("unload", false)) {
            new Thread(this::doUnload).start();
            return START_STICKY;
        }
        if (intent != null && intent.getStringExtra("model") != null) {
            // doi model: unload model cu (neu co) roi nap model vua chon
            benchText = false; // chon model trong ung dung: tro ve che do nghe thuong
            final String name = intent.getStringExtra("model");
            getSharedPreferences("cfg", MODE_PRIVATE).edit().putString("model", name).apply();
            liveState = "Đang đổi model…";
            exec.execute(() -> {
                if (llama != null) doUnload();
                running = true;      // doUnload tat running — doi model khong lam mat trang thai "dang nghe"
                acquireWakeLock();   // doUnload da tha wake lock
                ensureForeground("Đang lắng nghe…");
                loadModel();
            });
            return START_STICKY;
        }

        // BAT DAU: dam bao foreground + nap model neu chua co + nghe
        benchText = false; // nguoi dung bam BAT DAU: thoat che do bench (chi hoi bang chu, khong nghe mic)
        acquireWakeLock(); // ngan man hinh tat khi dang su dung app
        ensureForeground("Đang lắng nghe…");
        running = true;
        serviceRunning = true;
        if (!llamaReady && llama == null) {
            exec.execute(this::loadModel);
        } else if (llamaReady) {
            main.post(this::startListening);
        }
        return START_STICKY;
    }

    private void ensureForeground(String text) {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, "live")
                    .setContentTitle("Live Assistant")
                    .setContentText(text)
                    .setOngoing(true)
                    .setSmallIcon(android.R.drawable.ic_btn_speak_now);
        } else {
            b = new Notification.Builder(this).setContentTitle("Live Assistant");
        }
        Notification n = b.build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } else {
            startForeground(1, n);
        }
    }

    private void loadModel() {
        if (llama != null || llamaReady) return; // 2 lenh start lien tiep khong nap model 2 lan (2.6GB x 2)
        long t0 = System.currentTimeMillis();
        // uu tien model da chon trong picker; khong co thi gemma litertlm -> litertlm khac
        String saved = getSharedPreferences("cfg", MODE_PRIVATE).getString("model", null);
        File chosen = (saved != null) ? new File(getExternalFilesDir(null), saved) : null;
        if (chosen != null && !chosen.exists()) chosen = null;
        if (chosen != null && !chosen.getName().endsWith(".litertlm")) {
            Log.e(TAG, "Chi chay duoc file .litertlm: " + chosen.getName());
            speak("Chỉ chạy được file dot litertlm. Hãy chọn model khác.");
            return;
        }

        File litert = chosen;
        if (litert == null) {
            File[] lfs = getExternalFilesDir(null).listFiles((d, name) -> name.endsWith(".litertlm"));
            if (lfs != null) {
                for (File lf : lfs) if (lf.getName().startsWith("gemma-4-E2B")) { litert = lf; break; }
                if (litert == null && lfs.length > 0) litert = lfs[0];
            }
        }
        if (litert != null) {
            LiteRtBridge lite = new LiteRtBridge(this);
            lite.setListener(this);
            boolean ok = lite.init(litert.getAbsolutePath(), 8192); // tang context window toi da de du cho vision + lich su hoi thoai dai dai
            Log.d(TAG, "model load(litertlm GPU)=" + ok + " trong " + (System.currentTimeMillis() - t0) + "ms");
            if (ok) {
                llama = lite;
                llamaReady = true;
                LlamaBridge.resetTps(); // reset stat toc do khi nap model moi
                modelLoaded = true;
                visionReady = lite.supportsVision(); // gemma litertlm co vision (metadata llmSupportImage=true)
                modelName = litert.getName().replace(".litertlm", "");
                speak("Đã sẵn sàng.");
                waitTtsDrain(); // cho TTS xong moi bat STT, tranh sherpa calib nhien am TTS -> bi vo ngon sau khi tat TTS
                main.post(this::startListening);
            } else {
                speak("Không tải được model.");
            }
        } else {
            Log.e(TAG, "Khong tim thay model .litertlm");
            speak("Không tìm thấy model.");
        }
    }

    // ---- Frame camera: MainActivity (CameraX) day frame toi day de vision dung ----

    // CameraX ImageAnalysis goi moi frame; chi copy ~5 frame/s (chi can frame moi nhat), dem fps moi frame
    public static void acceptCameraFrame(android.media.Image img) {
        try {
            android.media.Image.Plane[] pl = img.getPlanes();
            int w = img.getWidth(), h = img.getHeight();
            long now = System.currentTimeMillis();
            frameCount++;
            if (fpsT0 == 0) fpsT0 = now;
            else if (now - fpsT0 >= 1000) { camFps = (int) (frameCount * 1000L / (now - fpsT0)); frameCount = 0; fpsT0 = now; }
            boolean first = lastFrameAt == 0;
            if (now - lastFrameAt < 200) return;
            lastFrameAt = now;
            byte[][] bufs = new byte[3][];
            int[] st = new int[5];
            for (int i = 0; i < 3; i++) {
                ByteBuffer b = pl[i].getBuffer();
                byte[] out = new byte[b.remaining()];
                b.get(out);
                bufs[i] = out;
                if (i == 0) st[0] = pl[0].getRowStride();
                else { st[1 + (i - 1) * 2] = pl[i].getRowStride(); st[2 + (i - 1) * 2] = pl[i].getPixelStride(); }
            }
            imgW = w; imgH = h;
            yuvStrides = st;
            latestYuv = bufs;
            if (first) Log.d("LiveAsst", "camera frame " + w + "x" + h + " yRs=" + st[0] + " uRs=" + st[1] + " uPs=" + st[2] + " vRs=" + st[3] + " vPs=" + st[4]);
        } catch (Exception e) {
            Log.w(TAG, "frame err " + e);
        }
    }
    // Ghep YUV planes -> NV21 -> JPEG file. True neu co frame moi.
    private boolean saveLatestFrameJpeg(File out) {
        byte[][] bufs = latestYuv;
        int[] st = yuvStrides;
        if (bufs == null || st == null || imgW == 0) return false;
        int w = imgW, h = imgH;
        byte[] nv21 = new byte[w * h + w * (h / 2)];
        // Y: bo padding hang (rowStride cua camera thuong > width)
        for (int row = 0; row < h; row++) System.arraycopy(bufs[0], row * st[0], nv21, row * w, w);
        // VU interleave cho NV21 — doc theo rowStride/pixelStride that su cua tung plane
        // (semi-planar: uPs = vPs = 2; planar: uPs = vPs = 1)
        ByteBuffer ub = ByteBuffer.wrap(bufs[1]);
        ByteBuffer vb = ByteBuffer.wrap(bufs[2]);
        int off = w * h;
        for (int row = 0; row < h / 2; row++) {
            for (int col = 0; col < w / 2; col++) {
                nv21[off + row * w + col * 2] = vb.get(row * st[3] + col * st[4]);
                nv21[off + row * w + col * 2 + 1] = ub.get(row * st[1] + col * st[2]);
            }
        }
        try (FileOutputStream fos = new FileOutputStream(out)) {
            android.graphics.YuvImage yi = new android.graphics.YuvImage(nv21, android.graphics.ImageFormat.NV21, w, h, null);
            yi.compressToJpeg(new android.graphics.Rect(0, 0, w, h), 85, fos);
            return out.length() > 1000;
        } catch (Exception e) {
            Log.e(TAG, "jpeg fail " + e);
            return false;
        }
    }

    // Unload model. KHONG xoa file nao o day: cache GPU (.litertlm_<hash>_..., *_mldrift_*.bin) giu lai de
    // lan nap sau nhanh — cache chi bi xoa khi xoa model (MainActivity). Truoc day khoi nay xoa ca model qwen*.
    private void doUnload() {
        Log.d(TAG, "doUnload: starting...");
        destroyRecognizer();
        running = false;
        busy = false;

        // Dừng tất cả audio streams
        stopSherpaListen();
        if (VieneuNano.ready) VieneuNano.stop();
        if (tts != null) {
            try { tts.stop(); } catch (Exception ignored) {}
        }

        // Dừng và đóng model
        if (llama != null) {
            llama.stop();
            long t0 = System.currentTimeMillis();
            while (LlamaBridge.isGenerating() && System.currentTimeMillis() - t0 < 3000) {
                try { Thread.sleep(100); } catch (InterruptedException ignored) { }
            }
            long t1 = System.currentTimeMillis();
            llama.close();
            Log.d(TAG, "engine close " + (System.currentTimeMillis() - t1) + "ms");
            llama = null;
        }
        
        // Xóa frame camera mới nhất
        try {
            File frameFile = new File(getCacheDir(), "frame.jpg");
            if (frameFile.exists()) frameFile.delete();
        } catch (Exception ignored) {}
        
        llamaReady = false;
        modelLoaded = false;
        visionReady = false;
        releaseWakeLock();
        Log.d(TAG, "model unloaded");
        ensureForeground("Model đã unload — bấm BẮT ĐẦU để nạp lại");
    }

    // Reset trang thai 1 luot hoi/dap moi (buffer sinh + bo dem cau tra loi)
    private void resetTurn() {
        synchronized (genBuf) { genBuf.setLength(0); fullAnswer.setLength(0); }
        thinking = false;
        spokenCount = 0;
        interrupted = false;
    }

    private void runBench() {
        if (!llamaReady) { Log.d(TAG, "bench: model chua san sang"); return; }
        if (busy) { Log.d(TAG, "bench: dang ban"); return; }
        busy = true;
        destroyRecognizer();
        exec.execute(() -> {
            resetTurn();
            liveState = "Đang nghĩ…";
            llama.sendPrompt(SYS_PROMPT, "Bạn là ai? Hãy giới thiệu ngắn gọn.");
        });
    }

    private void runVisionTest() {
        if (!llamaReady || !visionReady) { Log.d(TAG, "vision test: chua san sang"); return; }
        if (busy) { Log.d(TAG, "vision test: dang ban"); return; }
        File f = new File(getCacheDir(), "frame.jpg");
        if (!saveLatestFrameJpeg(f)) { Log.e(TAG, "vision test: khong co frame camera"); return; }
        busy = true;
        destroyRecognizer();
        exec.execute(() -> {
            resetTurn();
            liveState = "Đang nghĩ…";
            llama.askVision(SYS_PROMPT, "Mô tả ngắn gọn những gì bạn nhìn thấy.", f.getAbsolutePath());
        });
    }

    @Override
    public void onDestroy() {
        running = false;
        serviceRunning = false;
        destroyRecognizer();
        stopSherpaListen();
        if (VieneuNano.ready) VieneuNano.stop(); // dong AudioTrack + xoa hang doi, khong de noi tiep khi service da chet
        LlamaBridge.setListener(null);
        if (llama != null) {
            llama.stop();
            long t1 = System.currentTimeMillis();
            llama.close();
            Log.d(TAG, "engine close " + (System.currentTimeMillis() - t1) + "ms");
            llama = null;
        }
        llamaReady = false;
        modelLoaded = false;
        visionReady = false;
        if (tts != null) {
            tts.stop();
            tts.shutdown();
            tts = null;
        }
        exec.shutdown();
        releaseWakeLock();
        super.onDestroy();
    }

    private void acquireWakeLock() {
        if (wakeLock == null) {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LiveAssistant:WakeLock");
        }
        if (!wakeLock.isHeld()) wakeLock.acquire();
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
    }

    private void startListening() {
        if (!running || busy || !llamaReady || benchText) return;
        liveState = "Đang nghe…";
        lastPartial = ""; partialStableAt = 0L;
        // uu tien sherpa streaming on-device (nhanh nhat); loi thi lui ve SpeechRecognizer (Google server)
        if (!SherpaAsr.ready && !sherpaFailed) {
            File asrDir = new File(getExternalFilesDir(null), "asr-vietnote");
            sherpaFailed = !SherpaAsr.init(asrDir.getAbsolutePath());
            Log.d(TAG, "sherpa init=" + !sherpaFailed + " (lazy, sau khi model nap xong)");
        }
        if (SherpaAsr.ready) {
            startSherpaListen();
            return;
        }
        // Google server ASR hieu tieng Viet tot nhat (can mang) — chi dung khi sherpa-on-device loi
        if (recognizer == null) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this);
            recognizer.setRecognitionListener(this);
        }
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN");
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        // endpointer nhanh theo cach Gemini Live lam: khong cho im lang qua lau moi ket luan
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 800L);
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 400L);
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 700L);
        recognizer.startListening(i);
    }

    private void destroyRecognizer() {
        if (recognizer != null) {
            recognizer.destroy();
            recognizer = null;
        }
    }

    // Man hinh HDMI co the keo audio/mic sang thiet bi ngoai -> ep mic dung mic trong may
    private AudioDeviceInfo builtinMic() {
        try {
            android.media.AudioManager am = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
            if (am == null) return null;
            for (AudioDeviceInfo d : am.getDevices(android.media.AudioManager.GET_DEVICES_INPUTS)) {
                if (d.getType() == AudioDeviceInfo.TYPE_BUILTIN_MIC) return d;
            }
        } catch (Exception ignored) { }
        return null;
    }

    // ---- Sherpa streaming on-device ASR: partials realtime, submit khi on dinh ----
    private Thread sherpaThread;
    private boolean sherpaFailed = false;
    private volatile boolean sherpaOn = false;

    private void stopSherpaListen() {
        sherpaOn = false;
    }

    private void startSherpaListen() {
        if (sherpaThread != null) return;
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "sherpa listen: khong co quyen RECORD_AUDIO");
            return;
        }
        sherpaOn = true;
        Log.d(TAG, "sherpa listen start");
        sherpaThread = new Thread(() -> {
            AudioRecord rec = null;
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO); // tranh hut frame khi Gemma/TTS tranh CPU
                final int sr = 16000;
                int min = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, sr,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, sr * 2 * 4));
                AudioDeviceInfo micDev = builtinMic();
                if (micDev != null) rec.setPreferredDevice(micDev);
                rec.startRecording();
                short[] buf = new short[1600]; // 100ms
                float noiseBase = -1f;
                int calib = 4, speechSeen = 0;
                String lastP = "";
                long stableAt = 0L;
                long speechLastAt = 0L;
                float rmsMax = 0f;
                boolean dirty = false; // stream dang chua text/tieng noi chua gui: xoa khi im lang dai
                while (sherpaOn && running && !busy) {
                    int n = rec.read(buf, 0, buf.length);
                    if (n <= 0) continue;
                    double sum = 0;
                    for (int i = 0; i < n; i++) sum += (double) buf[i] * buf[i];
                    float rms = (float) Math.sqrt(sum / n);
                    // 4 frame dau tinh muc nhieu nen; van nap ASR de khong mat phan dau neu nguoi dung noi ngay sau khi bat mic
                    if (calib > 0) { calib--; noiseBase = Math.max(noiseBase, rms); }
                    else if (rms > Math.max(1200f, noiseBase * 3f)) { speechSeen++; speechLastAt = System.currentTimeMillis(); rmsMax = Math.max(rmsMax, rms); }
                    float[] fl = new float[n];
                    for (int i = 0; i < n; i++) fl[i] = buf[i] / 32768f;
                    String p = SherpaAsr.feed(fl);
                    if (p == null) p = "";
                    long now = System.currentTimeMillis();
                    if (!p.equals(lastP)) {
                        lastP = p;
                        stableAt = now;
                        if (!p.isEmpty()) dirty = true;
                        Log.d(TAG, "sherpa partial: '" + p + "' rms=" + (int) rms);
                        continue;
                    }
                    // submit: partial on dinh 700ms + da co giong noi + du dai.
                    // Khong gioi han "cach tieng noi cuoi <= 1.5s": chu cuoi cua ASR phat ra cham hoac mot tieng dong
                    // nho trong luc im se lam het thoi gian -> cau hoi khong bao gio duoc gui (hoi ma khong thay phan hoi).
                    // Gui khi chu on dinh 700ms VA da im tieng >= 500ms (nguoi dung con noi tiep thi cho them).
                    // Do bang voicetest: gui chi theo "chu ngung doi 700ms" cat mat chu cuoi ("... độ ẩm | nhé") vi ASR
                    // phat chu cham hon tieng noi. Tran 1800ms de nhieu nen khong lam cau hoi khong bao gio duoc gui.
                    if (!p.isEmpty() && p.length() >= 2 && speechSeen >= 2 && now - stableAt >= 700
                            && (now - speechLastAt >= 500 || now - stableAt >= 1800)) {
                        Log.d(TAG, "sherpa partial-final: " + p + " rmsMax=" + (int) rmsMax);
                        SherpaAsr.reset();
                        processQuestion(p); // processQuestion tu dat busy
                        return; // ket thuc thread — onDone se goi startListening lai
                    }
                    // im lang >3s ma van con chu chua gui (nhieu gay ra, hoac tieng noi duoi nguong): xoa de khong dinh vao cau hoi sau
                    if (dirty && now - speechLastAt > 3000) {
                        Log.d(TAG, "sherpa bo text chua gui: '" + p + "' rmsMax=" + (int) rmsMax + " seen=" + speechSeen);
                        SherpaAsr.reset();
                        dirty = false;
                        speechSeen = 0;
                        rmsMax = 0f;
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "sherpa listen err " + e);
            } finally {
                try { if (rec != null) { rec.stop(); rec.release(); } } catch (Exception ignored) { }
                sherpaThread = null;
                Log.d(TAG, "sherpa listen stop");
            }
        });
        sherpaThread.start();
    }

    // ---- RecognitionListener (main thread) ----

    @Override public void onReadyForSpeech(Bundle params) { }

    @Override public void onBeginningOfSpeech() { }

    @Override public void onRmsChanged(float rmsdB) { }

    @Override public void onBufferReceived(byte[] buffer) { }

    @Override public void onEndOfSpeech() { }

    // partial-final: cau noi on dinh 400ms la xu ly ngay, khong cho im lang 700ms + mang
    private String lastPartial = "";
    private long partialStableAt = 0L;
    private static final long PARTIAL_STABLE_MS = 400;

    @Override public void onPartialResults(Bundle partialResults) {
        ArrayList<String> list = partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (list == null || list.isEmpty()) return;
        String p = list.get(0).trim();
        long now = System.currentTimeMillis();
        if (!p.equals(lastPartial)) {
            lastPartial = p;
            partialStableAt = now;
            return;
        }
        if (running && !busy && !p.isEmpty() && p.length() >= 3
                && now - partialStableAt >= PARTIAL_STABLE_MS) {
            Log.d(TAG, "STT partial-final (on dinh 400ms): " + p);
            processQuestion(p);
        }
    }

    @Override public void onEvent(int eventType, Bundle params) { }

    @Override
    public void onError(int error) {
        if (!running || busy) return;
        main.postDelayed(this::startListening, 800);
    }

    @Override
    public void onResults(Bundle results) {
        if (busy) return; // partial-final da xu ly roi
        ArrayList<String> list = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (list == null || list.isEmpty() || list.get(0).trim().isEmpty()) {
            if (running) startListening();
            return;
        }
        processQuestion(list.get(0).trim());
    }

    // nhan cau hoi tu STT (main thread hoac thread sherpa); tool router co goi mang (timeout 8s) nen
    // phan xu ly phai chay o exec, khong o main thread (ANR)
    private void processQuestion(String question) {
        if (busy) return;
        Log.d(TAG, "STT heard: " + question);
        busy = true;
        lastQuestion = question;
        destroyRecognizer();
        exec.execute(() -> handleQuestion(question));
    }

    // chay tren exec. Ngay gio / thoi tiet / chi duong / bao thuc / tra web khong bat theo tu khoa nua:
    // model tu goi tool (AssistantTools) qua LiteRT-LM.
    private void handleQuestion(String question) {
        String q = question.toLowerCase(Locale.ROOT);
        // "ảnh" chi tinh khi la tu rieng (khong bat nham "ánh", "chánh", "lánh"...)
        boolean visual = q.contains("thấy") || q.contains("nhìn") || q.contains("camera")
                || q.startsWith("ảnh") || q.contains(" ảnh") || q.contains("đây là") || q.contains("màu")
                || q.contains("ai đây") || q.contains("trước mặt") || q.contains("kia là");
        boolean useVision = visual && visionReady;
        resetTurn();
        liveState = "Đang nghĩ…";
        if (useVision) {
            File f = new File(getCacheDir(), "frame.jpg");
            if (saveLatestFrameJpeg(f)) {
                Log.d(TAG, "vision query voi frame " + f.length() + "B");
                llama.askVision(SYS_PROMPT, question, f.getAbsolutePath());
                return;
            }
            Log.w(TAG, "khong co frame camera - fallback text");
        }
        // Conversation cua LiteRT-LM da giu lich su + KV cache → chi gui cau hoi moi.
        // (gom lich su vao prompt lam prefill tang dan tung luot: TTFT 0.5s len 1.3s o luot thu 2)
        llama.sendPrompt(SYS_PROMPT, question);
    }

    // ---- LlamaBridge.TokenListener (native thread) ----

    @Override
    public void onToken(String delta) {
        if (delta == null || delta.isEmpty() || interrupted) return;
        int idx = 0;
        synchronized (genBuf) {
            while (idx < delta.length()) {
                if (thinking) {
                    int end = delta.indexOf("</" + "think" + ">", idx);
                    if (end < 0) { idx = delta.length(); break; }
                    thinking = false;
                    idx = end + 8;
                } else {
                    int start = delta.indexOf("<" + "think" + ">", idx);
                    if (start < 0) {
                        genBuf.append(delta, idx, delta.length());
                        break;
                    }
                    if (start > idx) genBuf.append(delta, idx, start);
                    thinking = true;
                    idx = start + 7;
                }
            }
        }
        // ---- Pipeline Gemma -> TTS: flush tung cau tieng Viet ----
        tryFlushSentence();
    }

    // ---- Pipeline LLM -> TTS: flush theo cau/menh de tieng Viet, chia nho neu qua dai ----
    // Nano khong stream: ca menh de duoc tong hop xong moi phat (RTF ~0.65 khi chay rieng) -> menh de dau cat ngan de co tieng som.
    // Do duoc (vieneucheck): giu manh ~40 ky tu noi (cat o dau phay), manh dau cat som hon.
    // Do dai manh tinh theo loi noi (spokenLength) vi "12°C" doc thanh "muoi hai do xe".
    private static final int MIN_FIRST_CLAUSE_CHARS = 12; // menh de ngan nhat duoc doc
    private static final int MIN_REMAINING_CLAUSE_CHARS = 20;
    private static final int MAX_BUFFER_LEN = 300;
    private static final int FIRST_SOFT_SPLIT_CHARS = 30;
    private static final int NEXT_SOFT_SPLIT_CHARS = 40;

    private static final Set<String> VIETNAMESE_ABBREVIATIONS = Set.of(
            "thg", "tp", "p", "gs", "ts", "kt", "ths", "tt", "đt", "dl", "tl",
            "tb", "vs", "vt", "etc", "v.v", "tháng", "năm", "giờ", "phút", "giây"
    );

    private void tryFlushSentence() {
        synchronized (genBuf) {
            String s = genBuf.toString();
            if (s.isEmpty()) return;

            if (s.length() > MAX_BUFFER_LEN) {
                int lastSpace = s.lastIndexOf(' ');
                if (lastSpace > 0 && lastSpace >= MIN_FIRST_CLAUSE_CHARS) {
                    flushUpTo(lastSpace);
                }
                return;
            }

            int cut = findSentenceCut(s);
            if (cut > 0 && cut < s.length() && cut >= MIN_FIRST_CLAUSE_CHARS) {
                flushUpTo(cut);
                return;
            }

            int clauseCut = findClauseCut(s);
            if (clauseCut > 0 && clauseCut < s.length() && clauseCut >= MIN_FIRST_CLAUSE_CHARS) {
                flushUpTo(clauseCut);
                return;
            }
            softSplit(s);
        }
    }

    // Cau keo dai khong co dau cau: cat o ranh gioi tu de co tieng som.
    // KHONG them dau phay: cat giua cum tu ("lịch âm | dương") + dau phay lam TTS doc sai chu (do bang voicetest).
    private void softSplit(String s) {
        int limit = spokenCount == 0 ? FIRST_SOFT_SPLIT_CHARS : NEXT_SOFT_SPLIT_CHARS;
        int sp = s.lastIndexOf(' ', s.length() - MIN_REMAINING_CLAUSE_CHARS);
        if (spokenLength(s, 0, s.length()) < limit + MIN_REMAINING_CLAUSE_CHARS || sp < MIN_FIRST_CLAUSE_CHARS) return;
        flushUpTo(sp);
    }
    private void flushUpTo(int endIndex) {
        String sentence = genBuf.substring(0, endIndex);
        String rest = genBuf.substring(endIndex);
        boolean hadSpace = !rest.isEmpty() && Character.isWhitespace(rest.charAt(0));
        while (!rest.isEmpty() && Character.isWhitespace(rest.charAt(0))) rest = rest.substring(1);
        genBuf.setLength(0);
        genBuf.append(rest);
        fullAnswer.append(sentence); // giu toan bo cau tra loi (phan da noi) de luu lich su hoi thoai
        if (hadSpace) fullAnswer.append(' ');
        spokenCount++;
        speak(sentence);
    }

    /** Tim vi tri cat cau tieng Viet (sau dau cau ket thuc). Tra ve -1 neu chua den luc cat. */
    private int findSentenceCut(String s) {
        for (int i = 0; i < s.length(); i++) if (isSentenceEnd(s, i)) return i + 1;
        return -1;
    }

    private boolean isSentenceEnd(String s, int i) {
        char c = s.charAt(i);
        if (c != '.' && c != '!' && c != '?' && c != '\u2026' && c != ';') return false;
        if (c == '.' && i > 0 && i + 1 < s.length()) {
            char prev = s.charAt(i - 1);
            char next = s.charAt(i + 1);
            if (Character.isDigit(prev) && Character.isDigit(next)) return false; // "3.637"
        }
        boolean hasSpaceAfter = (i + 1 >= s.length()) || Character.isWhitespace(s.charAt(i + 1));
        if (!hasSpaceAfter) return false;
        if (c == '.' && i + 1 < s.length()) {
            int wordStart = i - 1;
            while (wordStart >= 0 && !Character.isWhitespace(s.charAt(wordStart))) wordStart--;
            String word = s.substring(wordStart + 1, i).toLowerCase(Locale.ROOT);
            if (VIETNAMESE_ABBREVIATIONS.contains(word)) return false;
        }
        if (i + 1 >= s.length()) return true;
        int j = i + 1;
        while (j < s.length() && Character.isWhitespace(s.charAt(j))) j++;
        return j < s.length() && Character.isUpperCase(s.charAt(j));
    }

    /** Tim vi tri cat mnemonic (tai dau phay, dau cham, dau hai cham, dau ngat). Tra ve -1 neu chua den luc cat. */
    private int findClauseCut(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean isCjkDelimiter = c == '\uFF0C' || c == '\uFF1B' || c == '\uFF1A' || c == '\u3001';
            boolean isAsciiDelimiter = (c == ',' || c == ';' || c == ':' || c == '\u2014' || c == '\u2013')
                    && i + 1 < s.length()
                    && (Character.isWhitespace(s.charAt(i + 1)) || (c == '\u2014' && Character.isLetter(s.charAt(i + 1))));
            if (!isCjkDelimiter && !isAsciiDelimiter) continue;
            int splitEnd = i + 1;
            int currentLen = spokenLength(s, 0, splitEnd);
            int minCurrent = spokenCount == 0 ? MIN_FIRST_CLAUSE_CHARS : NEXT_SOFT_SPLIT_CHARS;
            int nextStart = splitEnd;
            while (nextStart < s.length() && Character.isWhitespace(s.charAt(nextStart))) nextStart++;
            int remainingLen = spokenLength(s, nextStart, s.length());
            if (currentLen >= minCurrent && remainingLen >= MIN_REMAINING_CLAUSE_CHARS) {
                return splitEnd;
            }
        }
        return -1;
    }

    /** Do dai loi noi (sau khi doc so/don vi ra chu): "12°C" = 4 ky tu nhung doc thanh "mười hai độ xê" = 16.
     *  Cat theo do dai nay de cac manh co thoi gian tong hop tuong duong nhau (do bang ttscheck). */
    private int spokenLength(String text, int startIndex, int endIndexExclusive) {
        return VieneuNano.normalize(text.substring(startIndex, endIndexExclusive)).length();
    }

    @Override
    public void onDone() {
        try {
            finishTurn();
        } finally { // exception trong callback khong duoc de busy kẹt vinh vien (app treo, phai khoi dong lai)
            busy = false;
            interrupted = false;
            bargeInProgress = false; // cho phep barge-in lan sau
            if (running) main.post(this::startListening);
        }
    }

    private void finishTurn() {
        String s;
        synchronized (genBuf) {
            s = genBuf.toString();
            genBuf.setLength(0);
            fullAnswer.append(s); // phan duoi chua duoc flush
        }
        if (!s.isEmpty()) speak(s);
        String ans;
        synchronized (genBuf) { ans = fullAnswer.toString(); fullAnswer.setLength(0); }
        if (interrupted) {
            Log.d(TAG, "generation interrupted - bo qua phan con lai");
        } else if (ans.isEmpty()) {
            if (spokenCount == 0) speak("Xin lỗi, mình chưa xử lý được câu này. Bạn hỏi lại nhé.");
        } else {
            String cleanAns = ans.replace("*", "").replace("#", "").trim();
            Log.d(TAG, "generation done: q='" + lastQuestion + "' a='" + cleanAns + "'");
        }
        waitTtsDrain();
        if (llama != null) llama.afterTurn(); // benchmark chi doc duoc khi engine da het sinh (sau khi TTS phat xong)
    }

    private void speak(String s) {
        String clean = WebLookup.noLinks(WebLookup.fixNumbers(s.replace("*", "").replace("#", "").trim()));
        if (clean.isEmpty()) return;
        // uu tien VieNeu Nano on-device (offline, khong quota); chua nap duoc thi lui ve Google TTS
        if (VieneuNano.ready) {
            liveState = "Đang nói…";
            Log.d(TAG, "TTS speak (vieneu): " + clean);
            VieneuNano.speak(clean);
            startBargeInMonitor();
            return;
        }
        if (!ttsReady) return;
        liveState = "Đang nói…";
        Log.d(TAG, "TTS speak: " + clean);
        tts.speak(clean, TextToSpeech.QUEUE_ADD, null, "utt" + System.nanoTime());
        startBargeInMonitor();
    }

    private void waitTtsDrain() {
        long t0 = System.currentTimeMillis();
        long drainDeadline = Math.min(BARGE_IN_DEADLINE_MS, 30000); // Timeout tối đa 30s
        try {
            while (running && System.currentTimeMillis() - t0 < drainDeadline) {
                boolean googleSpeaking = tts != null && tts.isSpeaking();
                boolean sherpaSpeaking = VieneuNano.ready && VieneuNano.isBusy();
                if (!googleSpeaking && !sherpaSpeaking) {
                    Log.d(TAG, "TTS drain complete (tts=" + googleSpeaking + ", sherpa=" + sherpaSpeaking + ", elapsed=" + (System.currentTimeMillis() - t0) + "ms)");
                    break;
                }
                Thread.sleep(100);
            }
            if (System.currentTimeMillis() - t0 >= drainDeadline) {
                Log.w(TAG, "TTS drain timeout - force stop");
            }
            Thread.sleep(150);
            stopSherpaListen(); // dung STT cu de khoi tao lai sau TTS, neu khong se calib lai nhien am TTS va vo ngon
            Thread bt = bargeThread; // cho thread giam sat nhong mic truoc khi STT bat dau
            if (bt != null) bt.join(500);
            Thread st = sherpaThread;
            if (st != null) { try { st.join(500); } catch (InterruptedException ignored) {} }
        } catch (InterruptedException ignored) {
        }
    }

    // ---- Barge-in (hoc tu Gemini Live): khi TTS dang phat, giam sat mic;
    // AEC triet am TTS tu loa; RMS vuot nguong keo dai ~300ms -> ngat TTS + model ----
    
    // Cac tham so barge-in (can calib tren may that)
    private static final int BARGE_IN_DEAD_FRAMES = 40;      // 2.4s dead-time (40 frames * 60ms)
    private static final int BARGE_IN_SPEECH_FRAMES = 7;      // ~420ms lien tuc de trigger
    private static final int BARGE_IN_RMS_MIN = 9500;         // nguong RMS toi thieu
    private static final int BARGE_IN_DEADLINE_MS = 60000;    // timeout cho TTS drain
    
    private boolean isTtsActive() {
        return (VieneuNano.ready && VieneuNano.isBusy()) || (tts != null && tts.isSpeaking());
    }

    // Am thanh TTS that su dang ra loa (khac luc Nano con dang tong hop)
    private boolean isTtsAudible() {
        return (VieneuNano.ready && VieneuNano.playing) || (!VieneuNano.ready && tts != null && tts.isSpeaking());
    }

    private void startBargeInMonitor() {
        if (bargeThread != null || (!VieneuNano.ready && !ttsReady)) return;
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "barge-in monitor: khong co quyen RECORD_AUDIO");
            return;
        }
        bargeThread = new Thread(() -> {
            AudioRecord rec = null;
            try {
                final int sr = 16000;
                int min = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, sr,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, sr)); // ~0.5s
                AudioDeviceInfo micDev = builtinMic();
                if (micDev != null) rec.setPreferredDevice(micDev);
                boolean aecOk = false;
                if (android.media.audiofx.AcousticEchoCanceler.isAvailable()) {
                    android.media.audiofx.AcousticEchoCanceler a = android.media.audiofx.AcousticEchoCanceler.create(rec.getAudioSessionId());
                    aecOk = a.setEnabled(true) == android.media.audiofx.AudioEffect.SUCCESS;
                }
                rec.startRecording();
                short[] buf = new short[960]; // 60ms @16k
                float echoBase = -1f;        // do nen echo cua TTS trong ~1s dau
                int calibFrames = 16, speechRun = 0, logTick = 0, frames = 0;
                boolean audioStarted = false;
                long startTime = System.currentTimeMillis();
                Log.d(TAG, "barge-in monitor start aec=" + aecOk + " maxDeadline=" + BARGE_IN_DEADLINE_MS + "ms");
                while (isTtsActive() && !Thread.currentThread().isInterrupted()) {
                    if (bargeInProgress) break; // da trigger barge-in, thoat ngay tranh loop
                    
                    // Deadlock prevention: timeout overall
                    if (System.currentTimeMillis() - startTime > BARGE_IN_DEADLINE_MS) {
                        Log.d(TAG, "barge-in timeout - TTS drain dead, force stop");
                        break;
                    }
                    
                    int n = rec.read(buf, 0, buf.length);
                    if (n <= 0) continue;
                    boolean audible = isTtsAudible();
                    if (!audioStarted) {
                        if (!audible) continue; // dang generate, chua ra loa -> chua do echo
                        audioStarted = true;
                        Log.d(TAG, "barge-in audio started");
                    }
                    frames++;
                    double sum = 0;
                    for (int i = 0; i < n; i++) sum += (double) buf[i] * buf[i];
                    float rms = (float) Math.sqrt(sum / n);
                    if (calibFrames > 0) {
                        // chi calib khi loa that su dang phat -> do dung echo loa ngoai
                        if (!audible) continue;
                        calibFrames--;
                        echoBase = Math.max(echoBase, rms);
                        if (calibFrames == 0) Log.d(TAG, "barge-in calib echo=" + (int) echoBase);
                        continue;
                    }
                    // Adaptive threshold: bo qua echo va noise, chi trigger voi speech thuc su
                    float thr = Math.min(Math.max(9000f, echoBase * 6f), 15000f);
                    // dead-time dau: tranh transient khi loa vua bat dau (tang tu 1.5s)
                    if (frames < BARGE_IN_DEAD_FRAMES) continue;
                    // chi trigger neu RMS tuyet doi cao (giong noi thuc su vao mic), khong chi bo echo
                    if (rms > thr && rms > BARGE_IN_RMS_MIN) {
                        if (++speechRun >= BARGE_IN_SPEECH_FRAMES) { // ~420ms lien tuc
                            Log.d(TAG, "BARGE-IN! rms=" + (int) rms + " thr=" + (int) thr + " frames=" + frames);
                            liveState = "⚡ BARGE-IN";
                            interrupted = true;
                            bargeInProgress = true; // danh dau da barge-in, tranh loop ngat lien tuc
                            synchronized (genBuf) { genBuf.setLength(0); }
                            if (llama != null) llama.stop();
                            tts.stop();
                            VieneuNano.stop();
                            break;
                        }
                    } else speechRun = 0;
                }
            } catch (Exception e) {
                Log.w(TAG, "barge-in err " + e);
            } finally {
                try { if (rec != null) { rec.stop(); rec.release(); } } catch (Exception ignored) { }
                bargeThread = null;
                Log.d(TAG, "barge-in monitor stop");
            }
        });
        bargeThread.start();
    }
}

