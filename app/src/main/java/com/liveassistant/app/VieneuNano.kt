package com.liveassistant.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * TTS on-device: VieNeu-TTS v3 Nano (ONNX/CPU, 24 kHz) — 100% offline, khong quota.
 * text -> sea-g2p phonemize -> vocab ids -> text_encoder -> duration_predictor ->
 * Euler steps tren vector_estimator (co CFG) -> codec_decoder -> trim/fade.
 * Nano khong stream: ca menh de duoc tong hop xong roi moi phat (hang doi AudioTrack).
 */
object VieneuNano {
    const val SAMPLE_RATE = 24000
    @JvmField @Volatile var ready = false

    // 8 buoc la du (16 buoc khong ro hon ma RTF 1.1+); speed 0.9 doc ro hon 1.0 (do bang vieneucheck)
    private const val STEPS = 8
    private const val CFG = 3.0f
    private const val SWAY = -1f
    private const val SPEED = 0.9f
    // Nano to gap ~2 lan Supertonic cu (rms 130 so voi 60) -> ha con 0.5 cho cung am luong
    private const val GAIN = 0.5f

    private val vocab = HashMap<Char, Int>()
    private var bos = 1
    private var eos = 2
    private var fps = 15.625f
    private var spk = FloatArray(0)
    private var style = FloatArray(0)

    private var track: AudioTrack? = null
    private val queue = ConcurrentLinkedQueue<String>()
    @JvmField @Volatile var queueBusy = false
    @JvmField @Volatile var playing = false   // AudioTrack dang thuc su phat ra loa
    @Volatile private var stopFlag = false
    private var appCtx: Context? = null

    init { System.loadLibrary("vieneu_nano") }

    private external fun nativeInit(modelDir: String, dictPath: String, threads: Int, bos: Long, eos: Long,
                                    nullSpk: FloatArray, nullStyle: FloatArray): String
    private external fun nativePhonemize(text: String): String?
    private external fun nativeNormalize(text: String): String?
    private external fun nativeSynth(ids: LongArray, spk: FloatArray, style: FloatArray, steps: Int, cfg: Float,
                                     sway: Float, speed: Float, fps: Float): FloatArray?

    private fun f32(path: String): FloatArray {
        val b = File(path).readBytes()
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(b.size / 4) { bb.getFloat() }
    }

    @JvmStatic
    @Synchronized
    fun init(modelDir: String, dictPath: String, threads: Int, ctx: Context): Boolean {
        if (ready) return true // init 2 lan = 2 engine + 2 thread phat audio
        appCtx = ctx.applicationContext
        return try {
            val cfg = JSONObject(File(modelDir, "config.json").readText(Charsets.UTF_8))
            val v = cfg.getJSONObject("vocab")
            for (k in v.keys()) if (k.length == 1) vocab[k[0]] = v.getInt(k)
            bos = cfg.getInt("bos_id")
            eos = cfg.getInt("eos_id")
            fps = cfg.getDouble("flow_fps").toFloat()
            spk = f32("$modelDir/voice_spk.f32")
            style = f32("$modelDir/voice_style.f32")
            val err = nativeInit(modelDir, dictPath, threads, bos.toLong(), eos.toLong(),
                f32("$modelDir/null_spk.f32"), f32("$modelDir/null_style.f32"))
            if (err.isNotEmpty()) { Log.e("LiveAsst", "vieneu init fail: $err"); return false }
            ready = true
            // warm-up: cau dau tien khong bi cham
            val w0 = System.currentTimeMillis()
            synth("a")
            Log.d("LiveAsst", "vieneu warm-up " + (System.currentTimeMillis() - w0) + "ms")
            Thread {
                runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) }
                workLoop()
            }.start()
            Log.d("LiveAsst", "vieneu nano ready, vocab=${vocab.size} fps=$fps")
            true
        } catch (e: Exception) {
            Log.e("LiveAsst", "vieneu init fail", e)
            false
        }
    }

    /** text -> chu da chuan hoa (so/ngay/don vi thanh chu). Dung de do do dai loi noi khi cat cau. */
    @JvmStatic
    fun normalize(text: String): String = if (ready) nativeNormalize(text) ?: text else text

    /** text -> phonemes (sea-g2p: tu chuan hoa so/ngay/don vi, nen gui text tho). */
    @JvmStatic
    fun phonemize(text: String): String? = if (ready) nativePhonemize(text) else null

    @JvmStatic
    fun synth(text: String, steps: Int = STEPS, cfg: Float = CFG, sway: Float = SWAY, speed: Float = SPEED): FloatArray? {
        if (!ready) return null
        val ph = nativePhonemize(text) ?: return null
        val ids = LongArray(ph.length + 2)
        ids[0] = bos.toLong()
        var n = 1
        for (c in ph) vocab[c]?.let { ids[n++] = it.toLong() }
        ids[n++] = eos.toLong()
        return nativeSynth(ids.copyOf(n), spk, style, steps, cfg, sway, speed, fps)
    }

    /** Dua 1 cau vao hang doi — tra ve ngay, phat ngon duoi background. */
    @JvmStatic
    fun speak(text: String) {
        if (!ready) return
        Log.d("LiveAsst", "tts normalized: " + normalize(text))
        queue.add(text)
        queueBusy = true
    }

    /** Dung ngay: xoa hang doi + ngat playback (barge-in). */
    @JvmStatic
    fun stop() {
        stopFlag = true
        queue.clear()
        queueBusy = false
        try { track?.pause(); track?.flush() } catch (_: Exception) {}
    }

    @JvmStatic
    fun isBusy(): Boolean = queueBusy

    // ---- Voice test: phat cau hoi qua loa + ghi am cau tra loi ----
    private val recChunks = java.util.ArrayList<FloatArray>()
    @JvmField @Volatile var recording = false

    @JvmStatic
    fun startRecord() {
        synchronized(recChunks) { recChunks.clear() }
        recording = true
    }

    @JvmStatic
    fun stopRecord() { recording = false }

    /** Phat ngay 1 cau qua loa (voice test: loa -> mic -> ASR -> LLM -> TTS). Khong di qua hang doi TTS. */
    @JvmStatic
    fun playRaw(text: String) {
        val wav = synth(text) ?: return
        val out = FloatArray(wav.size) { wav[it] * GAIN }
        val tr = newTrack()
        tr.play()
        val w = tr.write(out, 0, out.size, AudioTrack.WRITE_BLOCKING)
        Log.d("LiveAsst", "playRaw: samples=${out.size} sr=$SAMPLE_RATE sec=${out.size / SAMPLE_RATE.toFloat()} wrote=$w state=${tr.playState}")
        Thread.sleep(out.size * 1000L / SAMPLE_RATE + 300)
        try { tr.stop(); tr.release() } catch (_: Exception) {}
    }

    /** Ghi am thanh TTS da phat ra file WAV 16-bit mono. Tra ve so byte du lieu. */
    @JvmStatic
    fun dumpWav(path: String): Long {
        val chunks = synchronized(recChunks) { ArrayList(recChunks) }
        val n = chunks.sumOf { it.size }
        val pcm = ByteArray(n * 2)
        var o = 0
        for (c in chunks) for (v in c) {
            val s = (v.coerceIn(-1f, 1f) * 32767f).toInt()
            pcm[o++] = (s and 0xFF).toByte()
            pcm[o++] = ((s shr 8) and 0xFF).toByte()
        }
        val h = java.io.ByteArrayOutputStream(44)
        fun le32(v: Int) { h.write(v and 0xFF); h.write((v shr 8) and 0xFF); h.write((v shr 16) and 0xFF); h.write((v shr 24) and 0xFF) }
        fun le16(v: Int) { h.write(v and 0xFF); h.write((v shr 8) and 0xFF) }
        h.write("RIFF".toByteArray()); le32(36 + pcm.size); h.write("WAVEfmt ".toByteArray())
        le32(16); le16(1); le16(1); le32(SAMPLE_RATE); le32(SAMPLE_RATE * 2); le16(2); le16(16)
        h.write("data".toByteArray()); le32(pcm.size)
        java.io.File(path).writeBytes(h.toByteArray() + pcm)
        return pcm.size.toLong()
    }

    /** Cho ASR nghe lai chinh am thanh TTS vua phat (de biet chu nao bi doc sai trong cau tra loi that). */
    @JvmStatic
    fun transcribeRecorded(): String {
        val chunks = synchronized(recChunks) { ArrayList(recChunks) }
        SherpaAsr.reset()
        for (c in chunks) SherpaAsr.feed(to16k(c))
        SherpaAsr.feed(FloatArray(16000))
        return SherpaAsr.feed(FloatArray(160)) ?: ""
    }

    /** 24 kHz -> 16 kHz cua ASR: noi suy tuyen tinh. */
    private fun to16k(wav: FloatArray): FloatArray {
        val out = FloatArray((wav.size.toLong() * 16000 / SAMPLE_RATE).toInt())
        for (i in out.indices) {
            val pos = if (out.size < 2) 0f else i * (wav.size - 1).toFloat() / (out.size - 1)
            val j = pos.toInt().coerceAtMost(wav.size - 1)
            val nx = if (j + 1 < wav.size) wav[j + 1] else wav[j]
            out[i] = wav[j] + (nx - wav[j]) * (pos - j)
        }
        return out
    }

    /** Bench: tong hop roi dua thang cho ASR nghe lai (khong qua loa) -> do do ro cua giong doc. */
    @JvmStatic
    fun roundTrip(text: String, steps: Int, cfg: Float, sway: Float, speed: Float): String {
        SherpaAsr.reset()
        val t0 = System.currentTimeMillis()
        val wav = synth(text, steps, cfg, sway, speed) ?: return "<vieneu chua san sang>"
        val synthMs = System.currentTimeMillis() - t0
        val out = to16k(wav)
        var en = 0.0
        for (v in out) en += v.toDouble() * v
        var peak = 0f
        for (v in wav) if (kotlin.math.abs(v) > peak) peak = kotlin.math.abs(v)
        SherpaAsr.feed(out)
        val sec = out.size / 16000f
        // 1s im lang de ASR chot cau (0,2s truoc day lam mat chu cuoi)
        SherpaAsr.feed(FloatArray(16000))
        val heard = SherpaAsr.feed(FloatArray(160)) ?: ""
        // chan doan cat duoi: rms 300ms cuoi cua audio TTS (≈0 = TTS tu ket thuc, con tieng = bi cat)
        val tn = (0.3f * SAMPLE_RATE).toInt().coerceAtMost(wav.size)
        var tailEn = 0.0
        for (i in wav.size - tn until wav.size) tailEn += wav[i].toDouble() * wav[i]
        val tailRms = (kotlin.math.sqrt(tailEn / tn) * 1000).toInt()
        Log.d("LiveAsst", "vieneu result: steps=$steps cfg=$cfg sway=$sway speed=$speed synth=${synthMs}ms " +
                "audio=${sec}s rtf=" + String.format("%.2f", synthMs / 1000f / sec) + " rms=" +
                (kotlin.math.sqrt(en / (sec * 16000)) * 1000).toInt() + " peak=" + (peak * 1000).toInt() +
                " tail300=" + tailRms + " said='" + normalize(text) + "' heard='" + heard + "'")
        return heard
    }

    private fun newTrack(): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        val tr = AudioTrack(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
            AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build(),
            kotlin.math.max(minBuf, SAMPLE_RATE * 4 * 2), // ~2s buffer (15s lam AudioFlinger het bo nho -12)
            AudioTrack.MODE_STREAM,
            0)
        // Man hinh noi HDMI: Android day audio ra HDMI (display-port) -> ep ve loa trong dien thoai
        try {
            val am = appCtx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val spk = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                ?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            if (spk != null) {
                val ok = tr.setPreferredDevice(spk)
                Log.d("LiveAsst", "vieneu: setPreferredDevice SPEAKER=$ok")
            } else {
                Log.w("LiveAsst", "vieneu: khong tim thay loa trong")
            }
        } catch (e: Exception) {
            Log.w("LiveAsst", "vieneu: setPreferredDevice err $e")
        }
        return tr
    }

    private fun workLoop() {
        var tr: AudioTrack? = null
        var totalFrames = 0L
        var audioSec = 0f
        var t0 = 0L
        var chunks = 0
        var peak = 0f

        fun closeTrack() {
            playing = false
            try { tr?.stop() } catch (_: Exception) {}
            try { tr?.release() } catch (_: Exception) {}
            if (track === tr) track = null
            tr = null
            totalFrames = 0L; audioSec = 0f; chunks = 0; peak = 0f
        }

        while (true) {
            if (stopFlag) { // bi ngat (barge-in): dong track hien tai, khong nuot cau moi trong queue
                closeTrack()
                stopFlag = false
                queueBusy = !queue.isEmpty()
            }
            val text = queue.poll()
            if (text == null) {
                if (tr != null) {
                    if (queue.isEmpty() && !stopFlag) {
                        // phat het phan con trong buffer roi moi dong track (khong cat duoi cau)
                        val played = tr?.playbackHeadPosition?.toLong() ?: 0
                        val deadline = System.currentTimeMillis() + (totalFrames - played) * 1000 / SAMPLE_RATE + 300
                        while (queue.isEmpty() && !stopFlag && System.currentTimeMillis() < deadline) {
                            val cur = tr ?: break
                            if (cur.playbackHeadPosition.toLong() >= totalFrames) break
                            if (cur.playState != AudioTrack.PLAYSTATE_PLAYING) break
                            Thread.sleep(15)
                        }
                        Log.d("LiveAsst", "vieneu: drain check head=${tr?.playbackHeadPosition} state=${tr?.playState} total=$totalFrames")
                        if (queue.isEmpty() && !stopFlag) {
                            Log.d("LiveAsst", "vieneu: done total=${System.currentTimeMillis() - t0}ms audio=${audioSec}s chunks=$chunks underruns=${tr?.underrunCount} peak=$peak")
                            closeTrack()
                            queueBusy = false
                            continue
                        }
                    }
                    continue // con cau moi hoac bi ngat -> top xu ly tiep
                }
                queueBusy = false
                try { Thread.sleep(80) } catch (_: InterruptedException) { return }
                continue
            }
            if (tr == null) {
                val created = newTrack()
                tr = created
                track = created
                Log.d("LiveAsst", "vieneu: track state=${created.state} bufBytes=${created.bufferSizeInFrames} sr=${created.sampleRate}")
                t0 = System.currentTimeMillis()
            }
            val cur = tr ?: continue
            val g0 = System.currentTimeMillis() // thoi gian tong hop rieng cua cau nay
            try {
                val wav = synth(text) ?: continue
                if (stopFlag) continue // barge-in trong luc dang tong hop -> bo, top xu ly stopFlag
                val out = FloatArray(wav.size) { wav[it] * GAIN }
                if (chunks == 0) { // chi play() khi co du lieu dau tien (tranh underrun/dead track)
                    cur.play()
                    playing = true
                }
                chunks++
                totalFrames += out.size
                audioSec += out.size / SAMPLE_RATE.toFloat()
                for (v in wav) if (kotlin.math.abs(v) > peak) peak = kotlin.math.abs(v)
                val w = cur.write(out, 0, out.size, AudioTrack.WRITE_BLOCKING)
                if (recording) synchronized(recChunks) { recChunks.add(out) }
                if (w <= 0) Log.w("LiveAsst", "vieneu: write FAIL ${out.size} -> $w")
                if (!stopFlag) {
                    Log.d("LiveAsst", "vieneu: gen ${System.currentTimeMillis() - t0}ms audio=${audioSec}s chunks=$chunks chars=${text.length} synth=${System.currentTimeMillis() - g0}ms peak=$peak")
                }
            } catch (e: Exception) {
                Log.w("LiveAsst", "vieneu play err " + e)
                closeTrack()
            }
        }
    }
}
