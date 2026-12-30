package com.mhd.voice

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

data class HourSlot(val label: String, val temp: Int, val code: Int, val rain: Int)

data class DaySlot(
    val label: String,
    val date: String,
    val code: Int,
    val min: Int,
    val max: Int,
    val rain: Int
)

data class WeatherInfo(
    val city: String,
    val nowTemp: Int,
    val feelsLike: Int,
    val humidity: Int,
    val windKmh: Int,
    val nowCode: Int,
    val todayMin: Int,
    val todayMax: Int,
    val todayRain: Int,
    val hours: List<HourSlot>,
    val days: List<DaySlot>,
    val speech: String
)

data class PriceRow(val label: String, val first: String, val second: String)

data class PriceBoard(
    val title: String,
    val firstHeader: String,
    val secondHeader: String,
    val rows: List<PriceRow>,
    val footer: String,
    val speech: String
)

class HttpStatusException(val code: Int) : IOException("HTTP $code")

/**
 * Data sources for the smart commands (weather, gold, fuel).
 *
 *  - Location: IP geolocation (ipwho.is, then geojs.io, then ipapi.co).
 *  - Weather: Open-Meteo (no API key).
 *  - Gold: VNAppMob public API (self-issued key), Bao Tin Minh Chau as fallback.
 *  - Fuel: community VietFuel API (Petrolimex prices), wifeed.vn demo as fallback.
 *
 * Every call blocks, so callers must run it off the main thread. Third-party endpoints
 * can change; each URL is a constant below so it is easy to replace.
 */
object InfoProvider {
    private const val TAG = "MhdVoiceInfo"

    private const val URL_IP_1 = "https://ipwho.is/"
    private const val URL_IP_2 = "https://get.geojs.io/v1/ip/geo.json"
    private const val URL_IP_3 = "https://ipapi.co/json/"
    private const val URL_WEATHER = "https://api.open-meteo.com/v1/forecast"
    private const val URL_VNAPPMOB = "https://vapi.vnappmob.com"
    private const val URL_BTMC =
        "https://api.btmc.vn/api/BTMCAPI/getpricebtmc?key=3kd8ub1llcg9t45hnoh8hmn7t5kc2v"
    private const val URL_FUEL_1 = "https://vietfuel-api.tranqui.workers.dev/api/fuel-prices/petrolimex"
    private const val URL_FUEL_2 =
        "https://wifeed.vn/api/du-lieu-vimo/hang-hoa/gia-xang-dau-trong-nuoc?page=1&limit=100&apikey=demo"

    private const val PREFS = "mhdvoice_info"
    private const val PREF_KEY = "vnappmob_key"
    private const val PREF_KEY_AT = "vnappmob_key_at"

    private class Cached<T>(val at: Long, val value: T)

    private data class Place(val city: String, val lat: Double, val lon: Double)

    @Volatile private var placeCache: Cached<Place>? = null
    @Volatile private var weatherCache: Cached<WeatherInfo>? = null
    @Volatile private var goldCache: Cached<PriceBoard>? = null
    @Volatile private var fuelCache: Cached<PriceBoard>? = null

    private fun <T> fresh(cache: Cached<T>?, ttlMs: Long): T? {
        val c = cache ?: return null
        return if (System.currentTimeMillis() - c.at < ttlMs) c.value else null
    }

    // ---------------------------------------------------------------- HTTP

    private fun httpGet(urlString: String, headers: Map<String, String> = emptyMap()): String {
        val conn = URL(urlString).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 8000
            conn.readTimeout = 10000
            conn.requestMethod = "GET"
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", "MhdVoice/1.0 (Android TV)")
            for ((k, v) in headers) conn.setRequestProperty(k, v)
            val code = conn.responseCode
            if (code !in 200..299) throw HttpStatusException(code)
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    // ------------------------------------------------------------- Location

    private val cityNames = mapOf(
        "hanoi" to "Hà Nội",
        "ha noi" to "Hà Nội",
        "ho chi minh city" to "TP. Hồ Chí Minh",
        "ho chi minh" to "TP. Hồ Chí Minh",
        "saigon" to "TP. Hồ Chí Minh",
        "da nang" to "Đà Nẵng",
        "danang" to "Đà Nẵng",
        "hai phong" to "Hải Phòng",
        "haiphong" to "Hải Phòng",
        "can tho" to "Cần Thơ",
        "hue" to "Huế",
        "nha trang" to "Nha Trang",
        "bien hoa" to "Biên Hòa",
        "vung tau" to "Vũng Tàu",
        "da lat" to "Đà Lạt",
        "buon ma thuot" to "Buôn Ma Thuột",
        "quy nhon" to "Quy Nhơn",
        "vinh" to "Vinh",
        "thanh hoa" to "Thanh Hóa",
        "nam dinh" to "Nam Định",
        "thai nguyen" to "Thái Nguyên",
        "bac ninh" to "Bắc Ninh",
        "hai duong" to "Hải Dương",
        "quang ninh" to "Quảng Ninh",
        "ha long" to "Hạ Long"
    )

    private fun viCityName(raw: String): String =
        cityNames[raw.trim().lowercase(Locale.US)] ?: raw.trim()

    private fun locate(): Place {
        fresh(placeCache, 6 * 3600_000L)?.let { return it }
        var last: Exception? = null
        for (u in listOf(URL_IP_1, URL_IP_2, URL_IP_3)) {
            try {
                val o = JSONObject(httpGet(u))
                if (o.has("success") && !o.optBoolean("success", true)) continue
                val lat = o.optDouble("latitude", Double.NaN)
                val lon = o.optDouble("longitude", Double.NaN)
                if (lat.isNaN() || lon.isNaN()) continue
                val city = o.optString("city").ifBlank { o.optString("region") }
                    .ifBlank { o.optString("country") }
                val place = Place(viCityName(city), lat, lon)
                placeCache = Cached(System.currentTimeMillis(), place)
                return place
            } catch (e: Exception) {
                last = e
                Log.w(TAG, "IP location failed: $u", e)
            }
        }
        throw IOException("Không xác định được vị trí theo địa chỉ IP", last)
    }

    // -------------------------------------------------------------- Weather

    private fun weatherText(code: Int): String = when (code) {
        0 -> "Trời quang"
        1 -> "Ít mây"
        2 -> "Có mây"
        3 -> "Nhiều mây"
        45, 48 -> "Sương mù"
        51, 53, 55 -> "Mưa phùn"
        56, 57 -> "Mưa phùn lạnh"
        61 -> "Mưa nhỏ"
        63 -> "Mưa vừa"
        65 -> "Mưa to"
        66, 67 -> "Mưa lạnh"
        71, 73, 75, 77 -> "Có tuyết"
        80 -> "Mưa rào nhẹ"
        81 -> "Mưa rào"
        82 -> "Mưa rào lớn"
        85, 86 -> "Mưa tuyết"
        95 -> "Có dông"
        96, 99 -> "Dông kèm mưa đá"
        else -> "Thời tiết thay đổi"
    }

    fun weatherDescription(code: Int): String = weatherText(code)

    private val weekdayNames = arrayOf("", "Chủ nhật", "Thứ 2", "Thứ 3", "Thứ 4", "Thứ 5", "Thứ 6", "Thứ 7")

    private fun dayLabel(isoDate: String, index: Int): String {
        if (index == 1) return "Ngày mai"
        return try {
            val d = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(isoDate) ?: Date()
            val cal = Calendar.getInstance().apply { time = d }
            weekdayNames[cal.get(Calendar.DAY_OF_WEEK)]
        } catch (e: Exception) {
            isoDate
        }
    }

    private fun shortDate(isoDate: String): String =
        if (isoDate.length >= 10) "${isoDate.substring(8, 10)}/${isoDate.substring(5, 7)}" else isoDate

    private fun JSONArray.intAt(i: Int): Int = optDouble(i, 0.0).roundToInt()

    fun loadWeather(): WeatherInfo {
        fresh(weatherCache, 10 * 60_000L)?.let { return it }
        val place = locate()
        val url = "$URL_WEATHER?latitude=${place.lat}&longitude=${place.lon}" +
            "&current=temperature_2m,relative_humidity_2m,apparent_temperature,weather_code,wind_speed_10m" +
            "&hourly=temperature_2m,weather_code,precipitation_probability" +
            "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
            "&timezone=auto&forecast_days=6&wind_speed_unit=kmh"
        val root = JSONObject(httpGet(url))
        val cur = root.getJSONObject("current")
        val hourly = root.getJSONObject("hourly")
        val daily = root.getJSONObject("daily")

        // Next six 3-hour slots (03:00, 06:00, ...) after the current time.
        val hTimes = hourly.getJSONArray("time")
        val hTemp = hourly.getJSONArray("temperature_2m")
        val hCode = hourly.getJSONArray("weather_code")
        val hRain = hourly.optJSONArray("precipitation_probability") ?: JSONArray()
        val nowIso = cur.optString("time")
        val hours = ArrayList<HourSlot>()
        for (i in 0 until hTimes.length()) {
            val t = hTimes.optString(i)
            if (t <= nowIso || t.length < 16) continue
            val hour = t.substring(11, 13).toIntOrNull() ?: continue
            if (hour % 3 != 0) continue
            hours.add(HourSlot(t.substring(11, 16), hTemp.intAt(i), hCode.optInt(i), hRain.intAt(i)))
            if (hours.size >= 6) break
        }

        val dTimes = daily.getJSONArray("time")
        val dCode = daily.getJSONArray("weather_code")
        val dMax = daily.getJSONArray("temperature_2m_max")
        val dMin = daily.getJSONArray("temperature_2m_min")
        val dRain = daily.optJSONArray("precipitation_probability_max") ?: JSONArray()
        val days = ArrayList<DaySlot>()
        for (i in 1 until minOf(dTimes.length(), 6)) {
            val iso = dTimes.optString(i)
            days.add(
                DaySlot(
                    dayLabel(iso, i), shortDate(iso), dCode.optInt(i),
                    dMin.intAt(i), dMax.intAt(i), dRain.intAt(i)
                )
            )
        }

        val nowCode = cur.optInt("weather_code")
        val nowTemp = cur.optDouble("temperature_2m", 0.0).roundToInt()
        val todayMin = dMin.intAt(0)
        val todayMax = dMax.intAt(0)
        val todayRain = dRain.intAt(0)

        val sb = StringBuilder()
        sb.append("Thời tiết hôm nay ở ${place.city}. ${weatherText(nowCode)}, ")
        sb.append("nhiệt độ hiện tại $nowTemp độ, cao nhất $todayMax độ, thấp nhất $todayMin độ")
        if (todayRain > 0) sb.append(", khả năng có mưa $todayRain phần trăm")
        sb.append(".")
        days.firstOrNull()?.let {
            sb.append(" Ngày mai ${weatherText(it.code).lowercase(Locale.ROOT)}, từ ${it.min} đến ${it.max} độ.")
        }

        val info = WeatherInfo(
            city = place.city,
            nowTemp = nowTemp,
            feelsLike = cur.optDouble("apparent_temperature", nowTemp.toDouble()).roundToInt(),
            humidity = cur.optDouble("relative_humidity_2m", 0.0).roundToInt(),
            windKmh = cur.optDouble("wind_speed_10m", 0.0).roundToInt(),
            nowCode = nowCode,
            todayMin = todayMin,
            todayMax = todayMax,
            todayRain = todayRain,
            hours = hours,
            days = days,
            speech = sb.toString()
        )
        weatherCache = Cached(System.currentTimeMillis(), info)
        return info
    }

    // ----------------------------------------------------------------- Gold

    /** Prices are shown per tael (luong). Some feeds use thousands or per-chi units. */
    private fun normalizeGold(value: Double): Double {
        var v = value
        if (v in 1.0..999_999.0) v *= 1000.0
        if (v in 1.0..29_999_999.0) v *= 10.0
        return v
    }

    private fun millions(value: Double): String {
        val s = String.format(Locale.US, "%.2f", value / 1_000_000.0)
        return s.replace(Regex("\\.?0+$"), "").replace('.', ',')
    }

    private fun millionsSpoken(value: Double): String = millions(value).replace(",", " phẩy ")

    private fun vnAppMobKey(ctx: Context, forceNew: Boolean): String {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saved = prefs.getString(PREF_KEY, null)
        val at = prefs.getLong(PREF_KEY_AT, 0L)
        if (!forceNew && !saved.isNullOrBlank() && System.currentTimeMillis() - at < 10L * 24 * 3600_000L) {
            return saved
        }
        val key = JSONObject(httpGet("$URL_VNAPPMOB/api/request_api_key?scope=gold")).optString("results")
        if (key.isBlank()) throw IOException("Không lấy được khoá dữ liệu giá vàng")
        prefs.edit().putString(PREF_KEY, key).putLong(PREF_KEY_AT, System.currentTimeMillis()).apply()
        return key
    }

    private fun vnAppMobGet(ctx: Context, path: String): JSONObject {
        fun call(key: String) = JSONObject(httpGet("$URL_VNAPPMOB$path", mapOf("Authorization" to "Bearer $key")))
        return try {
            call(vnAppMobKey(ctx, false))
        } catch (e: HttpStatusException) {
            if (e.code == 401 || e.code == 403) call(vnAppMobKey(ctx, true)) else throw e
        }
    }

    private fun stampOf(o: JSONObject): String {
        for (k in listOf("datetime", "date", "updated_at", "time")) {
            if (!o.has(k)) continue
            val raw = o.opt(k)
            val asLong = (raw as? Number)?.toLong() ?: o.optString(k).toLongOrNull()
            if (asLong != null && asLong > 1_000_000_000L) {
                val millis = if (asLong < 100_000_000_000L) asLong * 1000 else asLong
                return SimpleDateFormat("HH:mm dd/MM", Locale.US).format(Date(millis))
            }
            val s = o.optString(k)
            if (s.isNotBlank()) return s
        }
        return ""
    }

    fun loadGold(ctx: Context): PriceBoard {
        fresh(goldCache, 5 * 60_000L)?.let { return it }
        val rows = ArrayList<PriceRow>()
        val spoken = ArrayList<String>()
        var stamp = ""
        var source = ""

        fun add(label: String, spokenLabel: String, buy: Double, sell: Double) {
            if (buy.isNaN() || sell.isNaN() || buy <= 0 || sell <= 0) return
            val b = normalizeGold(buy)
            val s = normalizeGold(sell)
            rows.add(PriceRow(label, millions(b), millions(s)))
            spoken.add("$spokenLabel, mua vào ${millionsSpoken(b)} triệu, bán ra ${millionsSpoken(s)} triệu")
        }

        try {
            val sjc = vnAppMobGet(ctx, "/api/v2/gold/sjc").optJSONArray("results")?.optJSONObject(0)
            if (sjc != null) {
                add("SJC miếng 1 lượng", "Vàng miếng SJC", sjc.optDouble("buy_1l", Double.NaN), sjc.optDouble("sell_1l", Double.NaN))
                stamp = stampOf(sjc)
                source = "VNAppMob"
            }
        } catch (e: Exception) {
            Log.w(TAG, "VNAppMob SJC failed", e)
        }
        try {
            val doji = vnAppMobGet(ctx, "/api/v2/gold/doji").optJSONArray("results")?.optJSONObject(0)
            if (doji != null) {
                add("DOJI Hà Nội", "DOJI Hà Nội", doji.optDouble("buy_hn", Double.NaN), doji.optDouble("sell_hn", Double.NaN))
                add("DOJI TP.HCM", "DOJI Hồ Chí Minh", doji.optDouble("buy_hcm", Double.NaN), doji.optDouble("sell_hcm", Double.NaN))
                if (stamp.isBlank()) stamp = stampOf(doji)
                source = "VNAppMob"
            }
        } catch (e: Exception) {
            Log.w(TAG, "VNAppMob DOJI failed", e)
        }

        if (rows.isEmpty()) {
            try {
                val data = JSONObject(httpGet(URL_BTMC)).getJSONObject("DataList").getJSONArray("Data")
                for (i in 0 until data.length()) {
                    val item = data.optJSONObject(i) ?: continue
                    var name = ""
                    var buy = ""
                    var sell = ""
                    val keys = item.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        when {
                            k.startsWith("@n_") -> name = item.optString(k)
                            k.startsWith("@pb_") -> buy = item.optString(k)
                            k.startsWith("@ps_") -> sell = item.optString(k)
                        }
                    }
                    val up = name.uppercase(Locale.ROOT)
                    if (!(up.contains("SJC") || up.contains("RỒNG THĂNG LONG"))) continue
                    val b = buy.filter { it.isDigit() }.toDoubleOrNull() ?: continue
                    val s = sell.filter { it.isDigit() }.toDoubleOrNull() ?: continue
                    add(name.replace(Regex("\\s*\\(.*\\)"), "").trim().take(32), "Bảo Tín Minh Châu", b, s)
                    if (rows.size >= 3) break
                }
                source = "Bảo Tín Minh Châu"
            } catch (e: Exception) {
                Log.w(TAG, "BTMC failed", e)
            }
        }

        if (rows.isEmpty()) throw IOException("Không lấy được giá vàng")
        val footer = "Triệu đồng/lượng · Nguồn: $source" + if (stamp.isNotBlank()) " · $stamp" else ""
        val speech = "Giá vàng hôm nay. " + spoken.take(2).joinToString(". ") + ". Đơn vị đồng một lượng."
        val board = PriceBoard("Giá vàng hôm nay", "Mua vào", "Bán ra", rows, footer, speech)
        goldCache = Cached(System.currentTimeMillis(), board)
        return board
    }

    // ----------------------------------------------------------------- Fuel

    private data class FuelItem(val name: String, val region1: Double, val region2: Double?)

    private fun findFuelItems(node: Any?): List<FuelItem> {
        when (node) {
            is JSONArray -> {
                val direct = ArrayList<FuelItem>()
                for (i in 0 until node.length()) {
                    val o = node.optJSONObject(i) ?: continue
                    if (o.has("name") && o.has("region1")) {
                        val r1 = o.optDouble("region1", Double.NaN)
                        if (!r1.isNaN() && r1 > 0) {
                            val r2 = o.optDouble("region2", Double.NaN)
                            direct.add(FuelItem(o.optString("name"), r1, if (r2.isNaN() || r2 <= 0) null else r2))
                        }
                    }
                }
                if (direct.isNotEmpty()) return direct
                for (i in 0 until node.length()) {
                    val sub = findFuelItems(node.opt(i))
                    if (sub.isNotEmpty()) return sub
                }
            }
            is JSONObject -> {
                val keys = node.keys()
                while (keys.hasNext()) {
                    val sub = findFuelItems(node.opt(keys.next()))
                    if (sub.isNotEmpty()) return sub
                }
            }
        }
        return emptyList()
    }

    private fun humanizeFuelKey(key: String): String {
        val tokens = key.removePrefix("vung_1_").split("_").filter { it.isNotBlank() }
        return tokens.joinToString(" ") { t ->
            when {
                t == "xang" -> "Xăng"
                t == "dau" -> "Dầu"
                t == "hoa" -> "hỏa"
                t == "ron" -> "RON"
                t == "do" -> "DO"
                Regex("^[ev]?\\d+s?$").matches(t) || t in listOf("e5", "e10") -> t.uppercase(Locale.ROOT)
                t in listOf("i", "ii", "iii", "v") -> t.uppercase(Locale.ROOT)
                else -> t
            }
        }
    }

    private fun fuelFallback(): List<FuelItem> {
        val root = JSONObject(httpGet(URL_FUEL_2))
        val first = root.optJSONArray("data")?.optJSONObject(0) ?: return emptyList()
        val items = ArrayList<FuelItem>()
        val keys = first.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (!k.startsWith("vung_1_")) continue
            val v1 = first.optDouble(k, Double.NaN)
            if (v1.isNaN() || v1 <= 0) continue
            val v2 = first.optDouble("vung_2_" + k.removePrefix("vung_1_"), Double.NaN)
            items.add(FuelItem(humanizeFuelKey(k), v1, if (v2.isNaN() || v2 <= 0) null else v2))
        }
        return items
    }

    private fun vnd(value: Double): String =
        String.format(Locale.US, "%,d", value.toLong()).replace(',', '.')

    private fun speakableFuel(name: String): String =
        name.replace("-III", " ba").replace("-II", " hai").replace("-V", " V")
            .replace("0,001S", "không phẩy không không một S")
            .replace("0,05S", "không phẩy không năm S")

    fun loadFuel(): PriceBoard {
        fresh(fuelCache, 30 * 60_000L)?.let { return it }
        var items: List<FuelItem> = emptyList()
        var stamp = ""
        var source = "Petrolimex"
        try {
            val body = httpGet(URL_FUEL_1)
            val json = JSONTokener(body).nextValue()
            items = findFuelItems(json)
            if (json is JSONObject) {
                for (k in listOf("updatedAt", "priceDate", "updated_at", "lastUpdated", "scrapedAt", "date")) {
                    val v = json.optString(k)
                    if (v.isNotBlank()) { stamp = v.take(16).replace('T', ' '); break }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "VietFuel failed", e)
        }
        if (items.isEmpty()) {
            try {
                items = fuelFallback()
                source = "wifeed.vn"
            } catch (e: Exception) {
                Log.w(TAG, "wifeed fuel failed", e)
            }
        }
        if (items.isEmpty()) throw IOException("Không lấy được giá xăng dầu")

        val shown = items.take(7)
        val rows = shown.map {
            PriceRow(it.name, vnd(it.region1), it.region2?.let { r -> vnd(r) } ?: "-")
        }
        val speech = "Giá xăng dầu hôm nay, vùng 1. " + shown.take(4).joinToString(". ") {
            "${speakableFuel(it.name)}, ${it.region1.toLong()} đồng một lít"
        } + "."
        val footer = "Đồng/lít · Nguồn: $source" + if (stamp.isNotBlank()) " · $stamp" else ""
        val board = PriceBoard("Giá xăng dầu hôm nay", "Vùng 1", "Vùng 2", rows, footer, speech)
        fuelCache = Cached(System.currentTimeMillis(), board)
        return board
    }
}
