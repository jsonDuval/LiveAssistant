# LiveAssistant
-----------------------------
1. Brother from another mother của Gemini Live
2. Chạy local trên thiết bị di động của bạn
3. Mình thừa token nên làm đại đại, hiện tại mới làm trên thiết bị mình đang dùng để build (Samsung Galaxy Note 20 Ultra)
-----------------------------

Trợ lý giọng nói tiếng Việt chạy **hoàn toàn trên điện thoại Android**: nghe micro → trả lời bằng LLM on-device → đọc thành tiếng. Không tài khoản, không API key, không telemetry; chỉ có tra web và thời tiết là cần mạng.

Dự án viết cho nhu cầu cá nhân (dùng hằng ngày trên một máy Android), không phải sản phẩm thương mại. Mã nguồn mở theo giấy phép MIT.

## Tính năng

- **Nghe liên tục, độ trễ thấp**: ASR streaming on-device (sherpa-onnx, model tiếng Việt VietNote), hiện chữ tạm thời và tự gửi câu khi chữ đã ổn định.
- **LLM on-device**: Gemma 4 E2B-it (`.litertlm`) qua LiteRT-LM GPU (cùng bộ chạy với Google AI Edge Gallery), có speculative decoding và KV cache.
- **Tự gọi công cụ (tool calling)**: model tự chọn gọi `searchWeb`, `readWebPage`, `getWeather`, `getCurrentDateTime`, `openNavigation`, `openAlarmApp`.
  - Tra web không cần API key: Keenable (tìm kiếm) + đọc nội dung tối đa 2 trang đầu.
  - Thời tiết: Open-Meteo.
- **Giọng đọc on-device**: VieNeu-TTS v3 Nano (4 graph ONNX + bộ ngữ âm sea-g2p), 24 kHz, tiếng Việt. Tự chuẩn hoá số, ngày, đơn vị, từ viết tắt.
- **Nhìn bằng camera**: gửi ảnh chụp màn hình hiện tại cho Gemma (vision) khi câu hỏi liên quan.
- **Nói chen (barge-in)**: đang đọc mà người dùng nói thì dừng đọc, huỷ câu trả lời và nghe lại (dùng AEC của hệ thống).
- **Nhắc việc bằng đồng hồ báo thức / mở chỉ đường** qua intent của hệ thống.

## Cách hoạt động

```
Mic 16 kHz ──► SherpaAsr (sherpa-onnx streaming, on-device)
                  │  chữ ổn định + đã im tiếng
                  ▼
            AssistantService ──► LiteRtBridge (Gemma 4 E2B-it .litertlm, GPU, KV cache, tools)
                  │                     │  gọi tool: web / thời tiết / giờ / map / báo thức
                  │                     ▼
                  │◄────────── token trả lời ──────────┐
                  │                                     │
                  ▼                                     │
      cắt câu / mệnh đề (~40 ký tự nói) ───────────────┘
                  │
                  ▼
      VieneuNano (sea-g2p → text_encoder → duration_predictor → vector_estimator (Euler + CFG)
                  → codec_decoder → 24 kHz) ──► AudioTrack (hàng đợi theo câu)
                  ▲
      Barge-in: mic phát hiện giọng nói khi đang đọc → dừng AudioTrack + huỷ sinh

Camera ──► frame mới nhất ──► saveLatestFrameJpeg() ──► Gemma vision
```

Chi tiết mã nguồn chính (tất cả trong `app/src/main/java/com/liveassistant/app/`):

| File | Vai trò |
|---|---|
| `AssistantService.java` | Vòng thoại, cắt câu cho TTS, barge-in, cầu nối ASR/LLM/TTS, các nhánh bench qua adb |
| `MainActivity.java` | Giao diện, quyền, camera (CameraX), chọn/xoá model |
| `LiteRtBridge.kt` | Engine LiteRT-LM (GPU), vision (TGA), đăng ký tool, tự đặt lại hội thoại khi ngữ cảnh dài |
| `AssistantTools.kt` | Bộ tool model tự gọi (kiểu `ToolSet` của AI Edge Gallery) |
| `WebLookup.java` | Tra web Keenable (keyless), đọc trang, thời tiết Open-Meteo, `fixNumbers()`, `noLinks()` |
| `SherpaAsr.kt` | ASR streaming on-device |
| `VieneuNano.kt` | TTS on-device: JNI + hàng đợi AudioTrack, ghi âm/bench |
| `app/src/main/cpp/vieneu_nano.cpp` | Nhân TTS C++: chạy 4 graph ONNX bằng `libonnxruntime.so` của sherpa-onnx, gọi `sea-g2p` |
| `app/src/main/jniLibs/arm64-v8a/libsea_g2p_rs.so` | Bộ chữ → âm vị `sea-g2p` (Rust), tự build cho arm64 bằng NDK r26d |

## Yêu cầu

- Điện thoại Android 12+ (minSdk 31), **arm64-v8a**. Khuyến nghị RAM 8 GB trở lên (đã chạy thật trên Samsung Galaxy Note 20 Ultra: bộ nhớ app chiếm ~660 MB khi đã nạp đủ model).
- Khoảng 3,4 GB bộ nhớ trong cho model.
- Mạng khi hỏi thời tiết hoặc tra web.

## Build

Cần sẵn: JDK 17, Android SDK 36, NDK `26.3.11579264`, CMake `3.22.1`.

```bash
./gradlew assembleDebug
```

Hoặc mở thư mục bằng Android Studio. Các lib đã có sẵn trong repo: `app/libs/sherpa-onnx-2.0.4.aar`, header ONNX Runtime 1.28.2 (`app/src/main/cpp/include/`), `libsea_g2p_rs.so`. Phần C++ của TTS (`vieneu_nano.cpp`) được CMake build cùng APK.

## Cài model

Model **không nằm trong repo** (dung lượng lớn và mỗi model có giấy phép riêng). Chép vào thư mục dữ liệu của app:

```
/sdcard/Android/data/com.liveassistant.app/files/
├── gemma-4-E2B-it.litertlm        (~2,6 GB, tải trong app Google AI Edge Gallery)
├── asr-vietnote/
│   ├── encoder.int8.onnx
│   ├── decoder.onnx
│   ├── joiner.int8.onnx
│   └── tokens.txt
└── tts-vieneu-nano/
    ├── text_encoder.onnx
    ├── duration_predictor.onnx
    ├── vector_estimator.onnx
    ├── codec_decoder.onnx
    ├── config.json
    ├── sea_g2p.bin                (từ điển ngữ âm của sea-g2p)
    ├── voice_spk.f32, voice_style.f32   (giọng đọc đã chọn sẵn)
    └── null_spk.f32, null_style.f32     (đầu vào rỗng cho lượt CFG)
```

Ví dụ:

```bash
adb push gemma-4-E2B-it.litertlm /sdcard/Android/data/com.liveassistant.app/files/
adb push asr-vietnote          /sdcard/Android/data/com.liveassistant.app/files/
adb push tts-vieneu-nano       /sdcard/Android/data/com.liveassistant.app/files/
```

Thiếu model ASR thì app lùi về `SpeechRecognizer` của Google (cần mạng); thiếu model TTS thì lùi về Google TextToSpeech; thiếu `.litertlm` thì app báo không có model.

## Chạy

1. Cài APK debug, mở **Live Assistant**, cấp quyền micro / camera / vị trí / thông báo.
2. Bấm **BẮT ĐẦU** (lần đầu nạp model mất ~6–10 s).
3. Nói câu hỏi; muốn ngắt lúc đang đọc thì cứ nói tiếp.

Thử nhanh bằng adb (chỉ chạy được với bản debug vì dùng `run-as`):

```bash
# đo độ rõ TTS: tổng hợp 14 câu rồi cho ASR nghe lại (không qua loa), ghi log "vieneu result:"
adb shell "run-as com.liveassistant.app am startservice --user 0 -n com.liveassistant.app/.AssistantService --ez vieneucheck true --ei steps 8 --ef cfg 3.0 --ef sway -1 --ef speed 0.9"

# hỏi bằng chữ, chạy nguyên pipeline LLM → TTS
adb shell "run-as com.liveassistant.app am startservice --user 0 -n com.liveassistant.app/.AssistantService --ez bench true --es q 'giá vàng hôm nay'"

# voice test: loa đọc câu hỏi → mic → ASR → LLM → TTS, ghi câu trả lời ra voicetest.wav
adb shell "run-as com.liveassistant.app am startservice --user 0 -n com.liveassistant.app/.AssistantService --ez voicetest true"

adb logcat -s LiveAsst
```

Sau khi chạy bench, micro bị tắt cho tới khi bấm BẮT ĐẦU lại (hoặc force-stop rồi mở lại app).

## Giới hạn đã biết

- Mới kiểm thử trên một máy (Galaxy Note 20 Ultra, Android 13). Ngưỡng âm lượng cho barge-in, lúc gửi câu và kích thước bộ đệm audio được chỉnh cho máy đó.
- Chưa có giao diện tải / chọn model, chọn giọng: phải chép file bằng tay, đổi giọng bằng cách thay `voice_spk.f32` / `voice_style.f32`.
- TTS không stream từng khung: cả mệnh đề (~40 ký tự nói) tổng hợp xong mới phát, nên có khoảng lặng ngắn giữa các mệnh đề; barge-in chỉ cắt sau khi mệnh đề đang tổng hợp xong.
- Barge-in cần AEC của hệ thống; máy không có hoặc loa ngoài to có thể tự ngắt.
- Web lookup dựa vào API công khai keyless của Keenable: có thể bị đổi hoặc chặn bất cứ lúc nào.
- Không có test tự động (`app/src/test` không có); kiểm tra bằng các lệnh bench ở trên.
- Model ASR VietNote có giấy phép **CC BY-NC-SA 4.0** — chỉ dùng phi thương mại.

## Quyền riêng tư

- Không có tài khoản, không API key, không analytics, không gửi dữ liệu về máy chủ nào của dự án.
- Âm thanh và ảnh camera không rời khỏi điện thoại; chỉ khi bạn hỏi thời tiết thì toạ độ được gửi tới Open-Meteo, khi tra web thì câu truy vấn được gửi tới Keenable.
- Nếu thiếu model on-device, app có thể dùng `SpeechRecognizer` / `TextToSpeech` của Google (cần mạng) — khi đó dữ liệu đi theo chính sách của Google.

## Giấy phép & ghi công

Mã nguồn của dự án: **MIT** (xem [LICENSE](LICENSE)).

Thành phần bên thứ ba đi kèm hoặc được dùng (giấy phép của từng thành phần giữ nguyên):

| Thành phần | Giấy phép |
|---|---|
| sherpa-onnx (`app/libs/sherpa-onnx-2.0.4.aar`) | Apache-2.0 |
| ONNX Runtime — `libonnxruntime.so` (trong AAR sherpa-onnx) và header 1.28.2 (`app/src/main/cpp/include/`) | MIT |
| Google LiteRT-LM (`com.google.ai.edge.litertlm:litertlm-android`) | Apache-2.0 |
| AndroidX CameraX | Apache-2.0 |
| VieNeu-TTS v3 Nano (model + kiến trúc) | Apache-2.0 |
| sea-g2p (`libsea_g2p_rs.so`, từ điển `sea_g2p.bin`) | Apache-2.0 |
| Model ASR VietNote (không kèm trong repo) | CC BY-NC-SA 4.0 (phi thương mại) |
| Gemma 4 E2B-it (không kèm trong repo) | Gemma Terms of Use |
| Open-Meteo (API thời tiết) | dữ liệu CC BY 4.0; API miễn phí cho mục đích phi thương mại |
| Keenable (API tìm kiếm công khai, không cần key) | của bên thứ ba, có thể thay đổi |

Dự án học cách dùng LiteRT-LM và ý tưởng tool calling từ mã nguồn mở của Google AI Edge Gallery (Apache-2.0).

## Lời cảm ơn

- **Tác giả:** `jsonDuval` — ý tưởng, thiết kế, thử nghiệm trên thiết bị thật.
- **Trợ lý AI:** DeepSeek V4.1 Flash (chạy trên OpenCode) — dựng đường chạy VieNeu-TTS v3 Nano trên Android (JNI C++ + ONNX Runtime + sea-g2p), sửa lỗi ASR/barge-in, viết tài liệu.
