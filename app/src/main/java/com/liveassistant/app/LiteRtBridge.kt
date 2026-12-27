package com.liveassistant.app

import android.content.Context
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.tool

/**
 * Bridge sang LiteRT-LM (cung thu vien Google AI Edge Gallery dung) cho file .litertlm.
 * Conversation giu lich su hoi thoai + KV cache → sendPrompt() chi gui cau hoi moi. Khi lich su vuot
 * CONTEXT_RESET_TOKENS thi tao conversation moi va mang theo cac cap hoi/dap gan nhat (xem const).
 * Model tu goi tool: khi model yeu cau, LiteRT-LM chay ham trong [tools] ngay tren thread callback,
 * dua ket qua tro lai cho model roi sinh cau tra loi cuoi cung cung callback nay.
 */
// benchmarkInfo cua LiteRT-LM danh dau @ExperimentalApi (RequiresOptIn ERROR) → opt-in cho ca class
@OptIn(ExperimentalApi::class)
class LiteRtBridge(ctx: Context) : TokenClient {

    private val tools = AssistantTools(ctx)

    private var engine: Engine? = null
    private var conversation: Conversation? = null
    private var listener: LlamaBridge.TokenListener? = null
    private var lastSystem: String? = null
    private var sentSystem = false
    private var hasVision = false

    // Mot luot tra cuu web them 800-1000 token vao lich su. Do tren may: cau tra loi o ca nhanh 752-1800 token
    // chep dung cac con so, con tu ~2500 token model chep sai chu so (vd 14°C thanh 4°C). Vi the conversation
    // chi giu mot luot tra cuu; cac cap hoi/dap gan nhat duoc mang sang conversation moi (khong kem du lieu tool).
    private companion object {
        const val CONTEXT_RESET_TOKENS = 1500
        const val HISTORY_TURNS = 4
        const val HISTORY_ANSWER_CHARS = 120
    }

    private val qa = ArrayList<String>() // "Hỏi: …\nTrả lời: …" cua cac luot da tra loi xong
    private val acc = StringBuilder()

    fun setListener(l: LlamaBridge.TokenListener) {
        listener = l
    }

    fun supportsVision(): Boolean = hasVision

    fun init(modelPath: String, maxTokens: Int): Boolean {
        close()
        return try {
            // Gemma-4 co vision (metadata: llmSupportImage=true); model khong co vision thi de null
            hasVision = modelPath.contains("gemma", ignoreCase = true)
            val cfg = EngineConfig(
                modelPath = modelPath,
                backend = Backend.GPU(), // prefill 3x CPU, decode ngang — da bench tren may
                visionBackend = if (hasVision) Backend.GPU() else null,
                // Gemma 4 nghe audio truc tiep (metadata llmSupportAudio=true) — audio backend phai CPU
                audioBackend = if (hasVision) Backend.CPU() else null,
                maxNumTokens = maxTokens,
            )
            // speculative decoding (MTP drafter) — van con bat cho cau hoi van text thuat de giam TTFT (7s -> ~3-4s)
            var supportsSpec = false
            try {
                com.google.ai.edge.litertlm.ModelInfo.from(modelPath).use { mi ->
                    if (mi is com.google.ai.edge.litertlm.ModelInfo.Llm) {
                        supportsSpec = mi.hasSpeculativeDecodingSupport()
                    }
                }
            } catch (_: Exception) { }
            Log.d("LiveAsst", "speculative decoding support=$supportsSpec (vision=$hasVision)")
            val e = Engine(cfg)
            try {
                com.google.ai.edge.litertlm.ExperimentalFlags.enableSpeculativeDecoding = supportsSpec
                // getBenchmarkInfo() (tok/s thuc cho overlay) chi tra so lieu khi co` nay bat truoc khi tao engine
                com.google.ai.edge.litertlm.ExperimentalFlags.enableBenchmark = true
                e.initialize()
                Log.d("LiveAsst", "speculative decoding ACTIVE=${com.google.ai.edge.litertlm.ExperimentalFlags.enableSpeculativeDecoding}")
            } catch (ex: Exception) {
                com.google.ai.edge.litertlm.ExperimentalFlags.enableSpeculativeDecoding = false
                throw ex
            }
            engine = e
            sentSystem = false
            Log.d("LiveAsst", "litertlm engine ready: $modelPath vision=$hasVision")
            true
        } catch (e: Exception) {
            Log.e("LiveAsst", "litertlm init fail", e)
            false
        }
    }

    private fun tokenCount(conv: Conversation): Int =
        runCatching { conv.getTokenCount() }.getOrDefault(0)

    private fun ensureConversation(system: String): Conversation? {
        val cur = conversation
        if (cur != null && sentSystem && system == lastSystem && tokenCount(cur) <= CONTEXT_RESET_TOKENS) return cur
        cur?.let {
            try { it.cancelProcess() } catch (_: Exception) {}
            try { it.close() } catch (_: Exception) {}
        }
        conversation = null
        val history = if (qa.isEmpty()) "" else
            "\n\nCác lượt trước với người dùng (chỉ để hiểu câu hỏi liên quan, không dùng làm dữ liệu trả lời):\n" +
                qa.takeLast(HISTORY_TURNS).joinToString("\n")
        return try {
            val conv = engine!!.createConversation(
                ConversationConfig(
                    systemInstruction = Contents.of(listOf(Content.Text(system + history))),
                    tools = listOf(tool(tools)), // model tu chon tool va goi, khong can router tu khoa
                    automaticToolCalling = true,
                )
            )
            conversation = conv
            sentSystem = true
            lastSystem = system
            conv
        } catch (e: Exception) {
            Log.e("LiveAsst", "createConversation fail", e)
            null
        }
    }

    override fun sendPrompt(system: String, user: String) {
        val conv = ensureConversation(system) ?: run {
            listener?.onDone()
            return
        }
        dispatch(conv, user, Contents.of(listOf(Content.Text(user))))
    }

    // Vision: anh (TGA) + question — dung Content.ImageBytes nhu Gallery lam
    override fun askVision(system: String, question: String, imagePath: String) {
        if (!hasVision) {
            Log.w("LiveAsst", "askVision: model khong ho tro vision")
            listener?.onDone()
            return
        }
        val conv = ensureConversation(system) ?: run {
            listener?.onDone()
            return
        }
        try {
            var bmp = android.graphics.BitmapFactory.decodeFile(imagePath)
            if (bmp == null) {
                Log.e("LiveAsst", "askVision: khong doc duoc anh $imagePath")
                listener?.onDone()
                return
            }
            // downscale 768px: giam nua so vision token -> prefill nhanh gan 2x, chat luong van du
            val maxSide = 768
            val longest = maxOf(bmp.width, bmp.height)
            if (longest > maxSide) {
                val scale = maxSide.toFloat() / longest
                val small = android.graphics.Bitmap.createScaledBitmap(
                    bmp, (bmp.width * scale).toInt().coerceAtLeast(1), (bmp.height * scale).toInt().coerceAtLeast(1), true)
                if (small != bmp) bmp.recycle()
                bmp = small
            }
            Log.d("LiveAsst", "askVision: ${bmp.width}x${bmp.height} -> TGA")
            dispatch(conv, question, Contents.of(listOf(Content.ImageBytes(encodeTga(bmp)), Content.Text(question))))
        } catch (e: Exception) {
            Log.e("LiveAsst", "askVision fail", e)
            listener?.onDone()
        }
    }

    private fun dispatch(conv: Conversation, question: String, contents: Contents) {
        val l = listener
        generating(true)
        acc.setLength(0)
        tools.cancelled = false
        tools.boundary = false
        WebLookup.toolText = ""
        val tStart = System.currentTimeMillis()
        var firstTokenAt = 0L
        var ended = false // mot luot chi ket thuc mot lan: callback lei sang sau khi stop khong duoc di tiep
        try {
            conv.sendMessageAsync(
                contents,
                object : MessageCallback {
                    // Callback chi lay text: khong goi JNI cua Conversation o day, benchmark doc o afterTurn().
                    override fun onMessage(message: Message) {
                        if (ended) return
                        val text = message.toString()
                        if (text.isEmpty()) return
                        if (tools.boundary) {
                            // Van ban dau tien sau khi tool chay: neu text luy ke da bao gom phan doc truoc tool
                            // thi giu nguyen (khong doc lap), con khong thi day la lan sinh moi tinh tu dau.
                            tools.boundary = false
                            if (!text.startsWith(acc.toString())) {
                                // phan truoc tool con trong bo dem cua app: them dau cach de khong dinh thanh "nhé.Theo"
                                if (acc.isNotEmpty() && !Character.isWhitespace(acc.last()) && text.isNotEmpty()
                                        && !Character.isWhitespace(text[0])) l?.onToken(" ")
                                acc.setLength(0)
                            }
                        }
                        if (firstTokenAt == 0L) {
                            firstTokenAt = System.currentTimeMillis()
                            Log.d("LiveAsst", "TTFT=" + (firstTokenAt - tStart) + "ms")
                        }
                        // onMessage co the tra text luy ke hoac delta — chuan hoa thanh delta
                        val cur = acc.toString()
                        val delta = if (text.length >= cur.length && text.startsWith(cur)) {
                            text.substring(cur.length)
                        } else text
                        acc.append(delta)
                        l?.onToken(delta)
                    }

                    override fun onDone() {
                        if (ended) return
                        ended = true
                        generating(false)
                        Log.d("LiveAsst", "gen total=" + (System.currentTimeMillis() - tStart) + "ms")
                        if (acc.isNotEmpty() && !tools.cancelled) qa.add("Hỏi: $question\nTrả lời: " + acc.take(HISTORY_ANSWER_CHARS)) // luot bi dung: khong lam lich su
                        l?.onDone()
                    }

                    override fun onError(throwable: Throwable) {
                        if (ended) return
                        ended = true
                        Log.e("LiveAsst", "litertlm onError", throwable)
                        generating(false)
                        l?.onDone()
                    }
                },
            )
        } catch (e: Exception) {
            Log.e("LiveAsst", "sendMessageAsync fail", e)
            generating(false)
            l?.onDone()
        }
    }

    // TGA 32-bit BGRA top-down — dung cach Gallery (ImageUtils.encodeTga) lam
    private fun encodeTga(bitmap: android.graphics.Bitmap): ByteArray {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val tga = ByteArray(20 + width * height * 4)
        val buffer = java.nio.ByteBuffer.wrap(tga)
        buffer.order(java.nio.ByteOrder.LITTLE_ENDIAN)
        tga[0] = 2
        tga[2] = 2
        tga[12] = (width and 0xFF).toByte()
        tga[13] = ((width shr 8) and 0xFF).toByte()
        tga[14] = (height and 0xFF).toByte()
        tga[15] = ((height shr 8) and 0xFF).toByte()
        tga[16] = 32
        tga[17] = 0x28
        buffer.position(20)
        buffer.asIntBuffer().put(pixels)
        return tga
    }

    // Doc benchmark (tok/s thuc cua vua tra loi) sau khi TTS phat xong, tren thread rieng. Exception nem trong
    // callback cua LiteRT-LM se bo qua onDone cua app → co busy ket vinh vien (da thay tren may: "Benchmark is not enabled").
    override fun afterTurn() {
        val conv = conversation ?: return
        Thread {
            try {
                val t0 = System.currentTimeMillis()
                val b = conv.getBenchmarkInfo()
                val decodeTps = b.lastDecodeTokensPerSecond
                if (decodeTps > 0) LlamaBridge.lastTps = decodeTps
                Log.d("LiveAsst", "stats: decode=" + (if (decodeTps > 0) "%.1f".format(decodeTps) else "?") + " tok/s"
                        + " prefill=" + b.lastPrefillTokenCount + " ctx=" + conv.getTokenCount() + " tokens"
                        + " (+" + (System.currentTimeMillis() - t0) + "ms)")
            } catch (e: Throwable) {
                Log.w("LiveAsst", "stats fail: $e")
            }
        }.start()
    }

    private fun generating(g: Boolean) {
        LlamaBridge.markGenerating(g)
    }

    // cancelProcess khong ngat duoc tool dang chay trong callback: tool dut qua co cancelled, va luot sinh
    // sau do van chay het moi bao onDone (ngan, vi model chi nhan "da huy")
    override fun stop() {
        tools.cancelled = true
        WebLookup.abort()
        try { conversation?.cancelProcess() } catch (_: Exception) {}
        sentSystem = false // tai khoi dong engine khong ho tro dung lai conversation sau cancel → luot sau tao moi
    }

    override fun close() {
        tools.cancelled = true
        WebLookup.abort()
        try { conversation?.cancelProcess() } catch (_: Exception) {}
        try { conversation?.close() } catch (_: Exception) {}
        conversation = null
        try { engine?.close() } catch (_: Exception) {}
        engine = null
        generating(false)
    }
}
