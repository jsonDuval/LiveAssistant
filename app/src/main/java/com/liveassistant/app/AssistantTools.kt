package com.liveassistant.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.util.Log
import com.google.ai.edge.litertlm.Tool
import com.google.ai.edge.litertlm.ToolParam
import com.google.ai.edge.litertlm.ToolSet
import java.net.URLEncoder
import java.util.Calendar
import java.util.Locale
import java.util.function.BooleanSupplier

/**
 * Cong cu ma model tu chon goi, lam giong AI Edge Gallery: LiteRT-LM doc @Tool/@ToolParam, chay ham khi
 * model yeu cau roi dua ket qua tro lai cho model. Ham chay dong bo tren thread callback cua LiteRT-LM:
 * khong duoc goi Conversation o day; loi duoc bat het va tra "error" + nguyen nhan de model noi lai.
 */
class AssistantTools(private val ctx: Context) : ToolSet {

    /** Bridge dat true khi nguoi dung dung hoac thay model: tool dut o buoc kiem tra gan nhat. */
    @Volatile var cancelled = false

    /** Sang true khi vua chay xong mot tool: van ban den sau do la mot lan sinh moi, khong duoc gop voi truoc do. */
    @Volatile var boundary = false

    @Tool(description = "Tìm trên mạng các trang web mới nhất về câu hỏi và trả về nội dung của chúng. Dùng cho tin tức, giá cả, sự kiện, kết quả trận đấu, con số, cách làm, hướng dẫn hoặc điều gì có thể đã thay đổi. Không dùng cho kiến thức chung (địa lý, lịch sử, định nghĩa).")
    fun searchWeb(
        @ToolParam(description = "Câu hỏi của người dùng giữ gần như nguyên văn, chỉ bỏ bớt từ thừa; không diễn giải lại theo cách khác.") query: String,
    ): Map<String, String> = run("Đang tra web…") {
        WebLookup.search(query, BooleanSupplier { cancelled })
    }

    @Tool(description = "Đọc toàn bộ nội dung một trang web theo địa chỉ url. Chỉ dùng khi nội dung từ searchWeb chưa đủ hoặc có ngày cũ hơn ngày hôm nay.")
    fun readWebPage(
        @ToolParam(description = "Địa chỉ url đầy đủ bắt đầu bằng http, lấy từ kết quả searchWeb.") url: String,
    ): Map<String, String> = run("Đang đọc trang web…") { WebLookup.readPage(url, BooleanSupplier { cancelled }) }

    @Tool(description = "Thời tiết hiện tại và ngày mai tại vị trí của điện thoại. Luôn dùng công cụ này cho câu hỏi về thời tiết.")
    fun getWeather(): Map<String, String> = run("Đang lấy thời tiết…") {
        val (lat, lon) = lastLocation()
        WebLookup.weather(lat, lon, BooleanSupplier { cancelled })
    }

    @Tool(description = "Ngày, thứ và giờ hiện tại của điện thoại. Chỉ dùng khi người dùng hỏi bây giờ là ngày mấy, thứ mấy, mấy giờ.")
    fun getCurrentDateTime(): Map<String, String> = run("Đang xem giờ…") {
        val c = Calendar.getInstance()
        val thu = arrayOf("Chủ nhật", "Thứ hai", "Thứ ba", "Thứ tư", "Thứ năm", "Thứ sáu", "Thứ bảy")
        "Hôm nay là " + thu[c.get(Calendar.DAY_OF_WEEK) - 1] + ", ngày " + c.get(Calendar.DAY_OF_MONTH) +
            " tháng " + (c.get(Calendar.MONTH) + 1) + " năm " + c.get(Calendar.YEAR) +
            ", bây giờ là " + String.format(Locale.US, "%02d:%02d", c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE)) + "."
    }

    @Tool(description = "Mở Google Maps chỉ đường tới một địa điểm, khi người dùng muốn đi tới nơi nào đó.")
    fun openNavigation(
        @ToolParam(description = "Địa điểm cần tới, ví dụ: sân bay Nội Bài.") destination: String,
    ): Map<String, String> = run("Đang mở chỉ đường…") {
        val i = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + URLEncoder.encode(destination, "UTF-8")))
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
        "Đã mở chỉ đường tới $destination trên Google Maps. Hãy nói với người dùng là đã mở chỉ đường."
    }

    @Tool(description = "Mở ứng dụng đồng hồ để người dùng đặt báo thức hoặc hẹn giờ.")
    fun openAlarmApp(): Map<String, String> = run("Đang mở đồng hồ…") {
        val i = ctx.packageManager.getLaunchIntentForPackage("com.sec.android.app.clockpackage")
            ?: Intent(android.provider.AlarmClock.ACTION_SET_ALARM)
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
        "Đã mở ứng dụng đồng hồ. Hãy nói với người dùng là đã mở đồng hồ, họ tự đặt báo thức."
    }

    // Chay mot tool: cap nhat trang thai hien thi, bat moi loi, tra ve kieu Gallery de model tu noi lai
    private inline fun run(state: String, body: () -> String): Map<String, String> {
        if (cancelled) return mapOf("result" to "error", "message" to "đã hủy") // nguoi dung da dung: khong mo app, khong goi mang
        AssistantService.liveState = state
        boundary = true
        val r = try {
            val content = body()
            WebLookup.toolText += "$content\n" // du lieu cua luot nay, de doi chieu so khi model chep (fixNumbers)
            mapOf("result" to "success", "content" to content)
        } catch (e: Throwable) { // ca Error (OOM, LinkageError): nem ra ngoai callback JNI lam app chết
                Log.w(TAG, "tool fail: $state $e")
            mapOf("result" to "error", "message" to (e.message ?: "lỗi không rõ"))
        }
        // ghi day du lieu model nhin thay: de doi chieu khi cau tra loi khong dung
        Log.d(TAG, "tool: $state -> " + r["content"])
        AssistantService.liveState = "Đang nghĩ…"
        return r
    }

    // Vi tri gan nhat cua may (khong cho cap nhat moi); khong co quyen hoac khong co du lieu thi Ha Noi
    private fun lastLocation(): DoubleArray {
        try {
            if (ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            ) {
                val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
                var best: Location? = null
                for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
                    try {
                        val l = lm.getLastKnownLocation(p)
                        if (l != null && (best == null || l.time > best.time)) best = l
                    } catch (_: Exception) {}
                }
                best?.let { return doubleArrayOf(it.latitude, it.longitude) }
            }
        } catch (_: Exception) {}
        return doubleArrayOf(21.028, 105.854)
    }

    private companion object { const val TAG = "LiveAsst" }
}
