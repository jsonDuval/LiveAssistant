package com.liveassistant.app;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Bundle;
import java.io.File;
import java.io.FileReader;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

public class MainActivity extends Activity implements androidx.lifecycle.LifecycleOwner {

    private TextView status;
    private TextView statsView;
    private androidx.camera.view.PreviewView camView;
    private Button toggle;
    private final java.util.concurrent.ExecutorService camExec = java.util.concurrent.Executors.newSingleThreadExecutor();
    private androidx.camera.lifecycle.ProcessCameraProvider camProvider;

    // LifecycleOwner nho cho CameraX: song cung Activity
    private final androidx.lifecycle.LifecycleRegistry lifeReg =
            new androidx.lifecycle.LifecycleRegistry(this);
    @Override public androidx.lifecycle.Lifecycle getLifecycle() { return lifeReg; }

    // Bind CameraX nhu Gemini: Preview (man hinh) + ImageAnalysis (frame cho vision),
    // chon camera sau co FOV rong nhat = ultra-wide
    private void bindCamera() {
        android.util.Log.d("LiveAsst", "bindCamera go, provider=" + (camProvider != null));
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        androidx.camera.core.CameraSelector ultraWide = new androidx.camera.core.CameraSelector.Builder()
                .addCameraFilter(infos -> {
                    java.util.List<androidx.camera.core.CameraInfo> best = new java.util.ArrayList<>();
                    float bestFov = -1;
                    for (androidx.camera.core.CameraInfo info : infos) {
                        try {
                            androidx.camera.camera2.interop.Camera2CameraInfo c2 =
                                    androidx.camera.camera2.interop.Camera2CameraInfo.from(info);
                            if (c2.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.LENS_FACING)
                                    != android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK) continue;
                            float[] fl = c2.getCameraCharacteristic(
                                    android.hardware.camera2.CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                            android.util.SizeF ps = c2.getCameraCharacteristic(
                                    android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
                            float fov = (fl != null && fl.length > 0 && ps != null)
                                    ? (float) (2 * Math.toDegrees(Math.atan(ps.getWidth() / 2f / fl[0]))) : -1;
                            if (fov > bestFov) { bestFov = fov; best.clear(); best.add(info); }
                        } catch (Exception ignored) { }
                    }
                    return best.isEmpty() ? infos : best;
                }).build();
        try {
            camProvider.unbindAll();
            android.util.Log.d("LiveAsst", "bindCamera: bind use cases...");
            androidx.camera.core.Preview preview = new androidx.camera.core.Preview.Builder().build();
            preview.setSurfaceProvider(camView.getSurfaceProvider());
            androidx.camera.core.ImageAnalysis analysis =
                    new androidx.camera.core.ImageAnalysis.Builder()
                            .setTargetResolution(new android.util.Size(640, 480))
                            .setBackpressureStrategy(androidx.camera.core.ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .setOutputImageFormat(androidx.camera.core.ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                            .build();
            analysis.setAnalyzer(camExec, img -> {
                android.media.Image frame = img.getImage();
                if (frame != null) AssistantService.acceptCameraFrame(frame);
                img.close();
            });
            camProvider.bindToLifecycle(this, ultraWide, preview, analysis);
            android.util.Log.d("LiveAsst", "bindCamera: OK");
        } catch (Exception e) {
            android.util.Log.e("LiveAsst", "bindCamera FAIL", e);
            status.setText("Camera lỗi: " + e);
        }
    }
    private final android.os.Handler uiSync = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable uiSyncLoop = new Runnable() {
        @Override public void run() {
            refreshUi();
            uiSync.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Layout kieu Gemini Live: camera fullscreen lam nen (CameraX PreviewView), stat goc trai, nut option noi o day
        android.widget.FrameLayout root = new android.widget.FrameLayout(this);

        // 1) camera fullscreen: PreviewView (FILL_CENTER) — khong bao gio meo, khong can matrix tay
        camView = new androidx.camera.view.PreviewView(this);
        camView.setScaleType(androidx.camera.view.PreviewView.ScaleType.FILL_CENTER);
        root.addView(camView, new android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT));

        // 2) stat overlay goc trai
        statsView = new TextView(this);
        statsView.setTextSize(11);
        statsView.setTypeface(android.graphics.Typeface.MONOSPACE);
        statsView.setTextColor(0xFFFFFFFF);
        statsView.setBackgroundColor(0x99000000);
        statsView.setPadding(14, 10, 14, 10);
        android.widget.FrameLayout.LayoutParams sp = new android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        int m16 = (int) (16 * getResources().getDisplayMetrics().density);
        sp.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
        sp.setMargins(m16, m16, 0, 0);
        root.addView(statsView, sp);

        // 3) status o giua-duoi, tren cum nut
        status = new TextView(this);
        status.setTextSize(14);
        status.setTextColor(0xFFFFFFFF);
        status.setBackgroundColor(0x88000000);
        status.setPadding(16, 8, 16, 8);
        android.widget.FrameLayout.LayoutParams stp = new android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        stp.gravity = android.view.Gravity.BOTTOM | android.view.Gravity.CENTER_HORIZONTAL;
        stp.bottomMargin = m16 * 8;
        root.addView(status, stp);

        // 4) cum nut o day: BẮT ĐẦU/DỪNG to + 4 nut nho ngang
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        android.widget.FrameLayout.LayoutParams bp = new android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        bp.gravity = android.view.Gravity.BOTTOM;
        bp.setMargins(m16, 0, m16, m16);
        root.addView(bottom, bp);

        toggle = new Button(this);
        toggle.setOnClickListener(v -> toggle());
        bottom.addView(toggle);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        bottom.addView(row, rowLp);

        Button choose = new Button(this);
        choose.setText("CHỌN MODEL");
        choose.setOnClickListener(v -> chooseModel());
        row.addView(choose, new LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        lifeReg.setCurrentState(androidx.lifecycle.Lifecycle.State.CREATED);

        setContentView(root);

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA,
                    Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        refreshUi();

        // khoi tao CameraX — chon ultra-wide trong bindCamera()
        androidx.camera.lifecycle.ProcessCameraProvider.getInstance(this).addListener(() -> {
            try {
                camProvider = androidx.camera.lifecycle.ProcessCameraProvider.getInstance(this).get();
                android.util.Log.d("LiveAsst", "camProvider ready, state=" + lifeReg.getCurrentState());
                if (lifeReg.getCurrentState().isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) bindCamera();
            } catch (Exception e) {
                status.setText("Camera lỗi: " + e);
            }
        }, androidx.core.content.ContextCompat.getMainExecutor(this));
    }

    @Override
    protected void onResume() {
        super.onResume();
        lifeReg.setCurrentState(androidx.lifecycle.Lifecycle.State.RESUMED);
        if (camProvider != null) bindCamera();
        // onPause da huy loop; khoi dong lai o day (removeCallbacks de khong bao gio chay 2 loop)
        uiSync.removeCallbacks(uiSyncLoop);
        uiSync.post(uiSyncLoop);
        refreshUi();
    }

    @Override
    protected void onPause() {
        super.onPause();
        lifeReg.setCurrentState(androidx.lifecycle.Lifecycle.State.CREATED);
        uiSync.removeCallbacks(uiSyncLoop);
    }

    @Override
    protected void onDestroy() {
        lifeReg.setCurrentState(androidx.lifecycle.Lifecycle.State.DESTROYED);
        camExec.shutdown();
        super.onDestroy();
    }

    private void refreshUi() {
        statsView.setText(buildStats());
        if (AssistantService.serviceRunning && AssistantService.modelLoaded) {
            toggle.setText("DỪNG");
            status.setText("🔴 ĐANG CHẠY — hãy nói!\n(Nói xong ~3s là nghe câu trả lời)");
        } else if (AssistantService.serviceRunning) {
            toggle.setText("BẮT ĐẦU (nạp lại model)");
            status.setText("Service sống, model đã unload. Bấm để nạp lại.");
        } else {
            toggle.setText("BẮT ĐẦU");
            status.setText("Đã dừng. Bấm BẮT ĐẦU để nghe.");
        }
    }

    private void toggle() {
        if (AssistantService.serviceRunning && AssistantService.modelLoaded) {
            stopService(new Intent(this, AssistantService.class));
            AssistantService.serviceRunning = false;
            AssistantService.modelLoaded = false;
            refreshUi();
        } else {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS}, 1);
                return;
            }
            startForegroundService(new Intent(this, AssistantService.class));
            AssistantService.serviceRunning = true;
            refreshUi();
        }
    }

    private java.util.List<java.io.File> scanModels() {
        java.util.List<java.io.File> out = new java.util.ArrayList<>();
        File appDir = getExternalFilesDir(null);
        File[] local = appDir.listFiles((d, n) ->
                (n.endsWith(".litertlm") || n.endsWith(".gguf")) && !n.startsWith("mmproj"));
        if (local != null) for (File f : local) out.add(f);
        // model da tai san (import): Download + thu muc cua app Gallery
        File[] roots = {
                new File("/storage/emulated/0/Download"),
                new File("/storage/emulated/0/Android/data/com.google.ai.edge.gallery/files")
        };
        for (File root : roots) {
            if (root == null || !root.isDirectory()) continue;
            File[] level1 = root.listFiles();
            if (level1 == null) continue;
            for (File f : level1) {
                if ((f.getName().endsWith(".litertlm") || f.getName().endsWith(".gguf")) && !f.getName().startsWith("mmproj")) {
                    if (!out.contains(f)) out.add(f);
                    continue;
                }
                File[] level2 = f.isDirectory() ? f.listFiles() : null;
                if (level2 == null) continue;
                for (File g : level2) {
                    if ((g.getName().endsWith(".litertlm") || g.getName().endsWith(".gguf")) && !g.getName().startsWith("mmproj")) {
                        if (!out.contains(g)) out.add(g);
                        continue;
                    }
                    if (!g.isDirectory()) continue;
                    File[] level3 = g.listFiles();
                    if (level3 == null) continue;
                    for (File h : level3) {
                        if ((h.getName().endsWith(".litertlm") || h.getName().endsWith(".gguf")) && !h.getName().startsWith("mmproj") && !out.contains(h)) out.add(h);
                    }
                }
            }
        }
        return out;
    }

    private void chooseModel() {
        java.util.List<java.io.File> all = scanModels();
        if (all.isEmpty()) { status.setText("Không tìm thấy model nào trên máy."); return; }
        String saved = getSharedPreferences("cfg", MODE_PRIVATE).getString("model", null);
        File appDir = getExternalFilesDir(null);
        String[] labels = new String[all.size()];
        for (int i = 0; i < all.size(); i++) {
            File f = all.get(i);
            String mark = f.getName().equals(saved) ? "  ✓" : "";
            String where = f.getAbsolutePath().startsWith(appDir.getAbsolutePath()) ? "" : "  (import)";
            labels[i] = f.getName() + mark + where;
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle("Chọn model")
                .setItems(labels, (d, which) -> {
                    File target = all.get(which);
                    if (target.getAbsolutePath().startsWith(appDir.getAbsolutePath())) {
                        applyModel(target.getName());
                    } else {
                        status.setText("Đang import " + target.getName() + "…");
                        new Thread(() -> {
                            File dst = new File(appDir, target.getName());
                            copyFile(target, dst);
                            runOnUiThread(() -> applyModel(dst.getName()));
                        }).start();
                    }
                })
                .setNeutralButton("Xoá model…", (d, w) -> showDeleteDialog())
                .setNegativeButton("Huỷ", null)
                .show();
    }

    // Xoa model: chon nhieu file trong app, bam XOÁ la xoa han (kem cache GPU)
    private void showDeleteDialog() {
        File appDir = getExternalFilesDir(null);
        File[] local = appDir.listFiles((d, n) ->
                (n.endsWith(".litertlm") || n.endsWith(".gguf")) && !n.startsWith("mmproj"));
        if (local == null || local.length == 0) { status.setText("Không có model nào trong app để xoá."); return; }
        String saved = getSharedPreferences("cfg", MODE_PRIVATE).getString("model", null);
        String[] names = new String[local.length];
        boolean[] checked = new boolean[local.length];
        for (int i = 0; i < local.length; i++) {
            names[i] = local[i].getName() + (local[i].getName().equals(saved) ? "  (đang dùng)" : "");
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle("Tick model cần xoá")
                .setMultiChoiceItems(names, checked, (d, w, isChecked) -> checked[w] = isChecked)
                .setPositiveButton("XOÁ HẲN", (d2, w2) -> {
                    long freed = 0;
                    boolean unloadedRunning = false;
                    for (int i = 0; i < local.length; i++) {
                        if (!checked[i]) continue;
                        File victim = local[i];
                        freed += victim.length();
                        if (victim.getName().equals(saved) && AssistantService.serviceRunning && !unloadedRunning) {
                            Intent i2 = new Intent(this, AssistantService.class);
                            i2.putExtra("unload", true);
                            startService(i2);
                            unloadedRunning = true;
                            getSharedPreferences("cfg", MODE_PRIVATE).edit().remove("model").apply();
                        }
                        victim.delete();
                        // cache GPU cua model: "<ten>_<hash>..." va "<ten>.vision_encoder_..."
                        File[] caches = appDir.listFiles((d, n) ->
                                n.startsWith(victim.getName() + "_") || n.startsWith(victim.getName() + "."));
                        if (caches != null) for (File c : caches) { freed += c.length(); c.delete(); }
                    }
                    status.setText(String.format(java.util.Locale.US,
                            "Đã xoá, giải phóng %.1f GB.", freed / 1e9));
                })
                .setNegativeButton("Huỷ", null)
                .show();
    }

    private void applyModel(String name) {
        getSharedPreferences("cfg", MODE_PRIVATE).edit().putString("model", name).apply();
        if (AssistantService.serviceRunning) {
            Intent i = new Intent(this, AssistantService.class);
            i.putExtra("model", name);
            startService(i);
            status.setText("Đang chuyển sang " + name + "…");
        } else {
            status.setText("Đã chọn " + name + " — bấm BẮT ĐẦU để nạp.");
        }
    }

    private static void copyFile(File src, File dst) {
        try (java.io.InputStream in = new java.io.FileInputStream(src);
             java.io.OutputStream out = new java.io.FileOutputStream(dst)) {
            byte[] buf = new byte[1 << 20];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
        } catch (Exception ignored) { }
    }

    // Stat realtime: tok/s khi dang sinh, cam fps, CPU load %, RAM, nhiet, trang thai
    private long prevCpuTotal = 0, prevCpuIdle = 0;

    private String buildStats() {
        StringBuilder sb = new StringBuilder();
        if (AssistantService.modelLoaded) {
            if (LlamaBridge.lastTps > 0) {
                sb.append(String.format(java.util.Locale.US, "%s  %.1f tok/s%s", AssistantService.modelName,
                        LlamaBridge.lastTps, LlamaBridge.isGenerating() ? "" : " (cuối)"));
            } else {
                sb.append((AssistantService.modelName.isEmpty() ? "model" : AssistantService.modelName) + "  tok/s: –");
            }
        } else {
            sb.append("model: chưa nạp");
        }
        sb.append('\n');
        sb.append("CAM ").append(AssistantService.camFps).append("fps");
        android.app.ActivityManager am = getSystemService(android.app.ActivityManager.class);
        android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        sb.append(String.format(java.util.Locale.US, "  RAM %.1f/%.1fG", (mi.totalMem - mi.availMem) / 1e9, mi.totalMem / 1e9));
        sb.append('\n');
        // CPU cua process app: delta utime+stime tu /proc/self/stat (SELinux chan /proc/stat toan he thong)
        try {
            java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader("/proc/self/stat"));
            String line = br.readLine(); br.close();
            String rest = line.substring(line.lastIndexOf(')') + 2);
            String[] p = rest.split(" ");
            long cpuTicks = Long.parseLong(p[11]) + Long.parseLong(p[12]); // utime + stime
            if (prevCpuTotal > 0 && cpuTicks > prevCpuTotal) {
                sb.append("CPU ").append(Math.round((cpuTicks - prevCpuTotal) * 100.0 / 100)).append('%'); // 100 tick/s
            } else sb.append("CPU …");
            prevCpuTotal = cpuTicks;
        } catch (Exception ignored) { }

        // GPU load % tu sysfs (Exynos/Mali) — fallback neu khong co duong dan
        sb.append(' ').append(readGpuBusyPercent());
        String freq = "";
        try {
            byte[] b = new byte[32];
            java.io.FileInputStream fi = new java.io.FileInputStream("/sys/devices/system/cpu/cpu4/cpufreq/scaling_cur_freq");
            int n = fi.read(b); fi.close();
            if (n > 0) freq = String.format(java.util.Locale.US, " %.2fGHz", Long.parseLong(new String(b, 0, n).trim()) / 1e6);
        } catch (Exception ignored) { }
        try {
            Intent bc = registerReceiver(null, new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
            if (bc != null) {
                int tmp = bc.getIntExtra("temperature", 0);
                sb.append(String.format(java.util.Locale.US, "%s  %.1f°C", freq, tmp / 10.0));
            }
        } catch (Exception ignored) { }
        sb.append('\n').append("● ").append(AssistantService.liveState);
        return sb.toString();
    }

    // Doc GPU load % tu sysfs (Exynos/Mali) — fallback neu khong co duong dan
    private String readGpuBusyPercent() {
        String[] paths = {
                "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage",
                "/sys/class/devfreq/exynos5-devfreq-gpu/load",
                "/sys/class/devfreq/exynos5-devfreq-gpu/busy",
                "/sys/class/devfreq/soc:qcom-gpu/load",
                "/sys/devices/platform/exynos-mif.0/load",
                "/sys/kernel/debug/gpu_freq/gpu_busy_percent",
        };
        for (String p : paths) {
            try {
                java.io.BufferedReader br = new java.io.BufferedReader(new FileReader(p));
                String line = br.readLine();
                br.close();
                if (line != null && !line.isEmpty()) {
                    String num = line.trim().split("\\s+")[0];
                    double v = Double.parseDouble(num);
                    return String.format(java.util.Locale.US, "GPU %.0f%%", v);
                }
            } catch (Exception ignored) { }
        }
        return "GPU …";
    }
}
