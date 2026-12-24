package cyou.planasli.kaman

import android.util.Base64
import org.json.JSONObject

/** Parsed kaman:// link, exactly as issued by `kamanctl user add`. */
data class KamanLink(
    val name: String,
    val server: String,
    val port: Int,
    val serverKey: ByteArray,
    val privateKey: ByteArray,
    val ip: String,
    val dns: String,
    val mtu: Int,
    val pad: String,
    val raw: String
) {
    companion object {
        fun parse(text: String): KamanLink {
            val trimmed = text.trim()
            require(trimmed.startsWith("kaman://")) { "لینک باید با kaman:// شروع شود" }
            val payload = trimmed.removePrefix("kaman://").substringBefore('#').substringBefore('?')
            val jsonBytes = try {
                Base64.decode(payload, Base64.URL_SAFE or Base64.NO_WRAP)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("قالب لینک خراب است")
            }
            val json = try {
                JSONObject(String(jsonBytes, Charsets.UTF_8))
            } catch (e: Exception) {
                throw IllegalArgumentException("محتوای لینک خوانا نیست")
            }
            require(json.optInt("v") == 1) { "نسخه لینک پشتیبانی نمی‌شود" }
            val server = json.optString("server")
            val port = json.optInt("port")
            val ip = json.optString("ip")
            require(server.isNotEmpty()) { "آدرس سرور در لینک نیست" }
            require(port in 1..65535) { "پورت لینک معتبر نیست" }
            require(ip.isNotEmpty()) { "IP تونل در لینک نیست" }
            val serverKey = decodeKey(json.optString("server_key"), "کلید سرور")
            val privateKey = decodeKey(json.optString("private_key"), "کلید خصوصی")
            return KamanLink(
                name = json.optString("name").ifEmpty { "Kaman" },
                server = server,
                port = port,
                serverKey = serverKey,
                privateKey = privateKey,
                ip = ip,
                dns = json.optString("dns").ifEmpty { "1.1.1.1" },
                mtu = json.optInt("mtu").takeIf { it in 576..9000 } ?: 1280,
                pad = json.optString("pad").ifEmpty { "light" },
                raw = trimmed
            )
        }

        private fun decodeKey(b64: String, label: String): ByteArray {
            require(b64.isNotEmpty()) { "$label در لینک نیست" }
            val raw = try {
                Base64.decode(b64, Base64.DEFAULT)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("$label خراب است")
            }
            require(raw.size == 32) { "$label باید ۳۲ بایت باشد" }
            return raw
        }
    }

    override fun equals(other: Any?): Boolean =
        other is KamanLink && raw == other.raw

    override fun hashCode(): Int = raw.hashCode()
}
