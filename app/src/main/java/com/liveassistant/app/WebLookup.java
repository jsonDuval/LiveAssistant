package com.liveassistant.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tra cuu tren mang cho model: tim kiem web + doc trang qua Keenable (API danh cho AI agent: mien phi,
 * khong can key, tra JSON kem van ban san cua trang) thay vi "cao" HTML trang tim kiem, va thoi tiet qua
 * Open-Meteo. Khong dung lop Android de tu kiem tra truc tiep tren may tinh (main()).
 * Luu y: ban luu cua Keenable co the cu, nen ket qua luon kem ngay hom nay va ngay dang bai.
 */
final class WebLookup {
    private WebLookup() {}

    private static final String API = "https://api.keenable.ai/v1/";
    private static final String APP = "LiveAssistant"; // Keenable yeu cau ten ung dung khi khong co key
    static final int MAX_RESULTS = 2;
    // 2 doan x 1200 ky tu ~ 1000 token: prefill tren dien thoai them khoang 1 giay. Doc sau hon qua readPage.
    private static final int SNIPPET_CHARS = 1200;
    private static final int PAGE_CHARS = 4000;
    private static final int MAX_BODY = 1_000_000;

    private static volatile HttpURLConnection current; // de abort() dut ket noi dang cho

    /** Noi dung cac trang ket qua gan nhat cho model. Nem IOException kem nguyen nhan tieng Viet. */
    static String search(String query, BooleanSupplier cancelled) throws IOException, JSONException {
        check(cancelled);
        JSONObject req = new JSONObject().put("query", query).put("max_results", MAX_RESULTS)
                .put("mode", "realtime").put("snippet_max_length", SNIPPET_CHARS);
        JSONArray rs = new JSONObject(request(API + "search/public", req, 8000)).optJSONArray("results");
        if (rs == null || rs.length() == 0) throw new IOException("không tìm được trang web nào cho câu này");
        StringBuilder out = new StringBuilder("Hôm nay là ").append(today())
                .append(". Nội dung các trang web tìm được cho câu hỏi \"").append(query).append("\":\n");
        int n = 0;
        for (int i = 0; i < rs.length() && n < MAX_RESULTS; i++) {
            check(cancelled);
            JSONObject r = rs.optJSONObject(i);
            if (r == null) continue;
            String s = clean(r.optString("snippet", ""));
            if (s.isEmpty()) continue;
            String pub = r.optString("published_at", "");
            out.append('[').append(++n).append("] ").append(clean(r.optString("title", "")))
                    .append(" (").append(r.optString("url", "")).append(')')
                    .append(pub.length() >= 10 ? ", đăng ngày " + pub.substring(0, 10) : "").append('\n')
                    .append(s).append('\n');
        }
        if (n == 0) throw new IOException("các trang web tìm được không có nội dung đọc được");
        return out.toString();
    }

    /** Phan dau cua mot trang (toi da PAGE_CHARS ky tu, da bo anh/link), lay ban Keenable dang luu. */
    static String readPage(String url, BooleanSupplier cancelled) throws IOException, JSONException {
        check(cancelled);
        if (!url.startsWith("http://") && !url.startsWith("https://")) throw new IOException("địa chỉ trang web không hợp lệ");
        // max_age_hours = 0: doc ban truc tiep moi nhat (ban luu trong chi muc co the cu); pham vi 5-11 giay
        JSONObject req = new JSONObject().put("urls", new JSONArray().put(url))
                .put("content", new JSONObject().put("max_chars", PAGE_CHARS))
                .put("retrieval", new JSONObject().put("max_age_hours", 0));
        JSONArray rs = new JSONObject(request(API + "fetch/public", req, 15000)).optJSONArray("results");
        JSONObject p = rs == null || rs.length() == 0 ? null : rs.optJSONObject(0);
        JSONObject err = p == null ? null : p.optJSONObject("error");
        if (p == null || err != null) {
            throw new IOException("không đọc được trang này" + (err == null ? "" : " (" + err.optString("code", "lỗi") + ")"));
        }
        String s = clean(p.optString("content", ""));
        if (s.isEmpty()) throw new IOException("trang này không có nội dung đọc được");
        return "Nội dung trang " + p.optString("url", url) + ":\n" + s;
    }

    /** Thoi tiet hien tai + ngay mai tai vi tri (Open-Meteo: mien phi, khong key). */
    static String weather(double lat, double lon, BooleanSupplier cancelled) throws IOException, JSONException {
        check(cancelled);
        return weatherText(new JSONObject(request("https://api.open-meteo.com/v1/forecast?latitude=" + lat + "&longitude=" + lon
                + "&current=temperature_2m,relative_humidity_2m,weather_code,wind_speed_10m"
                + "&daily=temperature_2m_max,temperature_2m_min,weather_code&forecast_days=2&timezone=auto", null, 8000)));
    }

    // Mang daily: phan tu 0 = hom nay, 1 = ngay mai
    static String weatherText(JSONObject o) throws JSONException {
        JSONObject cur = o.getJSONObject("current");
        JSONObject daily = o.getJSONObject("daily");
        return "hiện tại: " + wmoVi(cur.getInt("weather_code")) + ", " + Math.round(cur.getDouble("temperature_2m")) + "°C"
                + ", độ ẩm " + Math.round(cur.getDouble("relative_humidity_2m")) + "%"
                + ", gió " + Math.round(cur.getDouble("wind_speed_10m")) + " km/h"
                + "; ngày mai: " + wmoVi(daily.getJSONArray("weather_code").getInt(1))
                + ", tối thiểu " + Math.round(daily.getJSONArray("temperature_2m_min").getDouble(1)) + "°C"
                + ", tối đa " + Math.round(daily.getJSONArray("temperature_2m_max").getDouble(1)) + "°C";
    }

    // WMO weather code -> tieng Viet ngan gon
    private static String wmoVi(int code) {
        if (code == 0) return "trời quang";
        if (code <= 2) return "ít mây";
        if (code == 3) return "nhiều mây";
        if (code <= 48) return "có sương mù";
        if (code <= 57) return "mưa phùn";
        if (code <= 67) return "có mưa";
        if (code <= 77) return "có tuyết";
        if (code <= 82) return "mưa rào";
        if (code <= 86) return "mưa tuyết";
        if (code == 95) return "có dông";
        return "thời tiết bất thường";
    }

    /** Dut ngay request dang cho mang (goi tu thread khac khi nguoi dung dung). */
    static void abort() {
        HttpURLConnection c = current;
        if (c != null) c.disconnect();
    }

    private static void check(BooleanSupplier cancelled) throws IOException {
        if (cancelled.getAsBoolean()) throw new IOException("đã hủy");
    }

    // body != null: POST JSON len Keenable (header ten ung dung bat buoc khi khong co key); body == null: GET
    private static String request(String url, JSONObject body, int timeoutMs) throws IOException, JSONException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        current = c;
        try {
            c.setConnectTimeout(4000);
            c.setReadTimeout(timeoutMs);
            if (body != null) {
                c.setRequestMethod("POST");
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                c.setRequestProperty("X-Keenable-Title", APP);
                c.setDoOutput(true);
                try (OutputStream os = c.getOutputStream()) {
                    os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
            }
            int code = c.getResponseCode();
            String text = read(code >= 400 ? c.getErrorStream() : c.getInputStream());
            if (code >= 400) throw new IOException(httpError(code, text));
            return text;
        } catch (UnknownHostException | SocketTimeoutException e) {
            throw new IOException("không kết nối được dịch vụ tra cứu (" + e.getMessage() + ")", e);
        } finally {
            c.disconnect();
            current = null;
        }
    }

    // 429 = qua gioi han so luot trong gio cua Keenable (1000 luot/gio moi dia chi IP, khong key)
    private static String httpError(int code, String text) {
        String detail = "";
        try {
            JSONObject e = new JSONObject(text).optJSONObject("error");
            if (e != null) detail = e.optString("code", "");
        } catch (Exception ignored) { // trang loi khong phai JSON
        }
        if (code == 429) return "dịch vụ tra cứu đang giới hạn số lượt, hãy hỏi lại sau ít phút";
        return "dịch vụ tra cứu trả lỗi HTTP " + code + (detail.isEmpty() ? "" : " (" + detail + ")");
    }

    private static String read(InputStream in) throws IOException {
        if (in == null) return "";
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while (b.size() < MAX_BODY && (n = in.read(buf)) > 0) b.write(buf, 0, n);
        return b.toString("UTF-8");
    }

    // (url) cho phep mot cap ngoac long: url Wikipedia dang Ten_bai_(tieng_Anh)
    private static final String PAREN = "\\((?:[^()\\s]|\\([^()]*\\))*\\)";

    /** Markdown cua Keenable -> van ban thuan: bo anh, lay chu cua link (URL rat dai, ton token), bo dau ### va **. */
    static String clean(String md) {
        String s = md.replaceAll("!\\[[^\\]]*\\]" + PAREN, "")
                .replaceAll("\\[([^\\]]*)\\]" + PAREN, "$1")
                .replaceAll("https?://\\S+", "") // dia chi con sot (link chu, muc menu): ton token, khong co gia tri cho model
                .replaceAll("(?m)^\\s*#{1,6}\\s*", "")
                .replaceAll("(?<!\\d)\\*{1,3}(?!\\d)", "") // de dau "*" giua hai chu so (4*5) khong thanh "45"
                .replaceAll("[\\u00A0\\t]", " ");
        StringBuilder out = new StringBuilder(s.length());
        for (String line : s.split("\n")) {
            String t = line.trim().replaceAll(" {2,}", " ");
            if (!t.isEmpty()) out.append(t).append('\n');
        }
        return out.toString().trim();
    }

    private static String today() {
        LocalDate d = LocalDate.now();
        String[] thu = {"Thứ hai", "Thứ ba", "Thứ tư", "Thứ năm", "Thứ sáu", "Thứ bảy", "Chủ nhật"};
        return thu[d.getDayOfWeek().getValue() - 1] + ", " + d.getDayOfMonth() + "/" + d.getMonthValue() + "/" + d.getYear();
    }

    /** Noi dung cac tool cua luot hoi hien tai (de doi chieu so lieu khi model chep). Bridge xoa o dau moi luot. */
    public static volatile String toolText = "";

    /** Model nho thi goi sai mot chu so khi chep so tu du lieu tool ("2027" thanh "20207", "21" thanh "211"):
     *  so tu 2 chu so khong co trong du lieu nhung them hoac bot dung mot chu so thi khop dung MOT so trong du
     *  lieu thi thay bang so do; con lai (so dung, so 1 chu so, khong ro) giu nguyen. */
    public static String fixNumbers(String text) {
        String src = toolText;
        if (src.isEmpty()) return text;
        java.util.Set<String> data = new java.util.HashSet<>();
        Matcher m = NUM.matcher(src);
        while (m.find()) data.add(m.group());
        Matcher t = NUM.matcher(text);
        StringBuffer out = new StringBuffer();
        while (t.find()) {
            String v = t.group(), ok = null;
            int hits = 0;
            if (digits(v) >= 2 && !data.contains(v)) {
                for (String c : data) if (digits(c) >= 2 && near(v, c)) { hits++; ok = c; }
            }
            t.appendReplacement(out, Matcher.quoteReplacement(hits == 1 ? ok : v));
        }
        t.appendTail(out);
        return out.toString();
    }

    private static final Pattern NUM = Pattern.compile("\\d+(?:[.,]\\d+)*");

    /** TTS khong duoc doc dia chi web: bo cum trong ngoac chua link, roi xoa link roi ra con sot (neu trong).
     *  shortcut: link bi cat ra hai chunk cau thi phan "(Nguồn:" co the con sot, nang cap khi thay xay ra thuong xuyen. */
    static String noLinks(String text) {
        return text.replaceAll("(?i)\\s*\\([^()]*https?://[^()]*\\)", "") // (Nguồn: https://…)
                .replaceAll("(?i)\\s*(?:https?://|www\\.)\\S+", "")
                // ten mien kem duong dan nhung khong co https:// (thanhnien.vn/…): phan sau dau cham cuoi phai bat dau bang chu cai
                // de khong soi cac so kieu "1.5/2"
                .replaceAll("(?i)\\s*[a-z0-9-]+(?:\\.[a-z0-9-]+)*\\.[a-z][a-z0-9-]*/\\S+", "");
    }

    private static int digits(String s) {
        return s.replaceAll("\\D", "").length();
    }

    /** a khac b dung mot chu so (mot ben them hoac bot mot chu so, phan con lai giong het). */
    private static boolean near(String a, String b) {
        String lo = a.length() > b.length() ? a : b, sh = lo == a ? b : a;
        if (lo.length() - sh.length() != 1) return false;
        int i = 0;
        while (i < sh.length() && lo.charAt(i) == sh.charAt(i)) i++;
        return Character.isDigit(lo.charAt(i)) && lo.regionMatches(i + 1, sh, i, sh.length() - i);
    }

    // ---- tu kiem tra: java -cp <thu muc dich>;<json.jar> com.liveassistant.app.WebLookup [cau hoi...] ----
    public static void main(String[] args) throws Exception {
        String md = "# Tiêu đề\n**Đậm** và [chữ link](https://x.example/a?b=1) ![ảnh](https://i.example/x.png)\n"
                + "[Việt Nam](https://vi.wikipedia.org/wiki/Việt_Nam_(đất_nước)) https://bare.example/\n\u00a0Cuối\u00a0\t  dòng  \n";
        check(clean(md).equals("Tiêu đề\nĐậm và chữ link\nViệt Nam\nCuối dòng"), "clean: [" + clean(md) + "]");
        check(today().endsWith("/" + LocalDate.now().getYear()), "today: " + today());
        String w = weatherText(new JSONObject("{\"current\":{\"temperature_2m\":28.4,\"relative_humidity_2m\":71.2,\"weather_code\":3,\"wind_speed_10m\":9.6},"
                + "\"daily\":{\"weather_code\":[61,0],\"temperature_2m_min\":[21.2,22.0],\"temperature_2m_max\":[29.8,31.4]}}"));
        check(w.equals("hiện tại: nhiều mây, 28°C, độ ẩm 71%, gió 10 km/h; ngày mai: trời quang, tối thiểu 22°C, tối đa 31°C"), "weatherText: [" + w + "]");
        toolText = "Hôm nay là Thứ bảy, 26/12/2026. ngày 6/2/2027 dương lịch. cao hơn 21 triệu đồng, giảm 0.05% trong 24 giờ."
                + " Thứ Bảy, 26 Tháng 12, 2026. 1 Ounce = 94.920.480 VNĐ. 5 trận gần nhất, thua 3. SJC bán 135,5 triệu.";
        check(fixNumbers("ngày 6/2/20207 dương lịch, năm 207").equals("ngày 6/2/2027 dương lịch, năm 2027"), "sửa năm: [" + fixNumbers("ngày 6/2/20207 dương lịch, năm 207") + "]");
        check(fixNumbers("cao hơn 211 triệu đồng, giảm 0.5%.").equals("cao hơn 21 triệu đồng, giảm 0.05%."), "sửa giá: [" + fixNumbers("cao hơn 211 triệu đồng, giảm 0.5%.") + "]");
        // so dung, so tu 1 chu so, so khong co "gan dung mot" gia tri trong du lieu: giu nguyen
        check(fixNumbers("26/12/2026, 3,636.80 USD, 94.920.480 VNĐ, 135,5 triệu; 5 trận, thua 3; gồm 3 bước, 17 giờ, 12 bước; 2026.")
                .equals("26/12/2026, 3,636.80 USD, 94.920.480 VNĐ, 135,5 triệu; 5 trận, thua 3; gồm 3 bước, 17 giờ, 12 bước; 2026."), "giữ nguyên: [" + fixNumbers("26/12/2026, 3,636.80 USD, 94.920.480 VNĐ, 135,5 triệu; 5 trận, thua 3; gồm 3 bước, 17 giờ, 12 bước; 2026.") + "]");
        toolText = "";
        check(fixNumbers("năm 20207").equals("năm 20207"), "không có dữ liệu tool thì không sửa");
        check(noLinks("theo MarketWatch Việt Nam (Nguồn: https://marketwatch.vn/ty-gia-ngoai-te). Tỷ giá trung tâm").equals("theo MarketWatch Việt Nam. Tỷ giá trung tâm"),
                "noLinks có ngoặc: [" + noLinks("theo MarketWatch Việt Nam (Nguồn: https://marketwatch.vn/ty-gia-ngoai-te). Tỷ giá trung tâm") + "]");
        check(noLinks("xem https://a.example/b?x=1 nhé (Nguồn: thanhnien.vn)").equals("xem nhé (Nguồn: thanhnien.vn)"),
                "noLinks link đơn: [" + noLinks("xem https://a.example/b?x=1 nhé (Nguồn: thanhnien.vn)") + "]");
        check(noLinks("xem HTTPS://Example.com/a?b=1 nhé").equals("xem nhé"),
                "noLinks chữ hoa: [" + noLinks("xem HTTPS://Example.com/a?b=1 nhé") + "]");
        check(noLinks("xem www.example.com/ty-gia.htm nhé").equals("xem nhé"),
                "noLinks www: [" + noLinks("xem www.example.com/ty-gia.htm nhé") + "]");
        check(noLinks("theo thanhnien.vn/ty-gia-ngoai-te.htm nhé").equals("theo nhé"),
                "noLinks tên miền không scheme: [" + noLinks("theo thanhnien.vn/ty-gia-ngoai-te.htm nhé") + "]");
        check(noLinks("tỉ số 1.5/2, giá 25.701 VND/USD").equals("tỉ số 1.5/2, giá 25.701 VND/USD"),
                "noLinks giữ số có dấu gạch: [" + noLinks("tỉ số 1.5/2, giá 25.701 VND/USD") + "]");
        check(clean("phòng rộng 4*5 mét, 2*3=6").equals("phòng rộng 4*5 mét, 2*3=6"),
                "clean giữ dấu nhân giữa hai chữ số: [" + clean("phòng rộng 4*5 mét, 2*3=6") + "]");
        try {
            search("bài kiểm tra", () -> true);
            throw new AssertionError("check huy");
        } catch (IOException e) {
            check(e.getMessage().equals("đã hủy"), "check huy: " + e);
        }
        for (String q : args.length > 0 ? args : new String[]{"giá vàng hôm nay", "kết quả trận đấu gần nhất của đội tuyển Việt Nam"}) {
            long t0 = System.currentTimeMillis();
            String r = search(q, () -> false);
            System.out.println("=== " + q + " (" + (System.currentTimeMillis() - t0) + "ms, " + r.length() + " ký tự) ===\n" + r);
            check(r.contains("[1]") && r.length() > 300, "search không đủ dữ liệu");
        }
        String page = readPage("https://vi.wikipedia.org/wiki/B%C3%A1nh_flan", () -> false);
        System.out.println("=== readPage: " + page.length() + " ký tự ===\n" + page);
        check(page.length() > 500 && !page.contains("]("), "readPage: " + page.length());
        String wt = weather(21.028, 105.854, () -> false);
        System.out.println("=== weather: " + wt);
        check(wt != null && wt.startsWith("hiện tại: "), "weather: " + wt);
        System.out.println("SELF-CHECK OK");
    }

    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }
}
