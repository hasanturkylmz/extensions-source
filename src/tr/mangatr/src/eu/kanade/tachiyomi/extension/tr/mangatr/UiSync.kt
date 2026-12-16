package eu.kanade.tachiyomi.extension.tr.mangatr

import android.util.Base64
import app.cash.quickjs.QuickJs
import eu.kanade.tachiyomi.network.HttpException
import keiyoushi.network.Fetch
import keiyoushi.network.post
import keiyoushi.utils.aesDecryptWithPrependedIv
import keiyoushi.utils.aesGcm
import keiyoushi.utils.hmacSha256
import keiyoushi.utils.parseAs
import keiyoushi.utils.sha256
import keiyoushi.utils.toJsonRequestBody
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import java.io.IOException
import kotlin.time.Clock

class UiSync(
    private val baseUrl: String,
    private val client: OkHttpClient,
    private val xhrHeaders: () -> Headers,
) {
    private val mutex = Mutex()
    private var sessionKey: ByteArray? = null
    private var clockSkewSec: Long = 0L

    suspend fun fetchPanels(chapterUrl: HttpUrl, ref: String, offset: Int): List<UiSyncPanelDto> {
        val key = ensureKey(chapterUrl, forceNew = false)
        return requestPanels(chapterUrl, ref, offset, key)
            ?: requestPanels(chapterUrl, ref, offset, ensureKey(chapterUrl, forceNew = true))
            ?: throw HttpException(401)
    }

    private suspend fun requestPanels(
        chapterUrl: HttpUrl,
        ref: String,
        offset: Int,
        key: ByteArray,
    ): List<UiSyncPanelDto>? {
        val ts = Clock.System.now().epochSeconds + clockSkewSec
        val sig = "panels:$ref:$offset:1:$ts".hmacSha256(key).toHexString()
        val headers = xhrHeaders().newBuilder()
            .set("X-Ui-Ts", ts.toString())
            .set("X-Ui-Sig", sig)
            .build()
        val body = UiSyncPanelsRequestDto(r = ref, o = offset, p = 1).toJsonRequestBody()

        client.post("$baseUrl/app/manga/api/ui-sync.php?m=panels", headers, Fetch.XHR.from(chapterUrl), body, ensureSuccess = false).use { response ->
            if (response.code == 401) return null
            if (!response.isSuccessful) throw HttpException(response.code)
            return response.aesDecryptWithPrependedIv(IV_SIZE) { iv -> aesGcm(key, iv) }
                .parseAs<UiSyncPanelsDto>()
                .pages
        }
    }

    private suspend fun ensureKey(chapterUrl: HttpUrl, forceNew: Boolean): ByteArray = mutex.withLock {
        if (!forceNew) {
            sessionKey?.let { return it }
        }
        val from = Fetch.XHR.from(chapterUrl)
        val headers = xhrHeaders()

        val initForm = FormBody.Builder().add("has_key", "0").build()
        val init = client.post("$baseUrl/app/manga/api/ui-sync.php?m=init", headers, from, initForm)
            .parseAs<UiSyncInitDto>()
        if (init.c.isEmpty() || init.s.isEmpty()) throw IOException("Okuyucu oturumu başlatılamadı")

        val jsAns = QuickJs.create().use { quickJs ->
            quickJs.evaluate("(function(){${init.c}})()").toString()
        }

        val powBytes = solvePow(init.s, jsAns, init.b)
        val verifyBody = UiSyncVerifyRequestDto(a = jsAns, p = powBytes.first.toString(), g = PROBE).toJsonRequestBody()
        val verify = client.post("$baseUrl/app/manga/api/ui-sync.php?m=verify", headers, from, verifyBody)
            .parseAs<UiSyncVerifyDto>()
        if (verify.k.isEmpty()) throw IOException("Okuyucu doğrulaması başarısız oldu")

        if (verify.st > 0L) {
            clockSkewSec = verify.st - Clock.System.now().epochSeconds
        }

        val masked = Base64.decode(verify.k, Base64.DEFAULT)
        if (masked.size != KEY_SIZE) throw IOException("Geçersiz oturum anahtarı")
        val key = ByteArray(KEY_SIZE) { i -> (masked[i].toInt() xor powBytes.second[i].toInt()).toByte() }
        sessionKey = key
        return key
    }

    private fun solvePow(salt: String, jsAns: String, bits: Int): Pair<Int, ByteArray> {
        for (nonce in 0..MAX_POW_NONCE) {
            val hash = "$salt:$jsAns:$nonce".sha256()
            if (hasLeadingZeroBits(hash, bits)) return nonce to hash
        }
        throw IOException("Okuyucu PoW limiti aşıldı")
    }

    private fun hasLeadingZeroBits(bytes: ByteArray, bits: Int): Boolean {
        val full = bits ushr 3
        val rem = bits and 7
        for (i in 0 until full) {
            if (bytes[i] != 0.toByte()) return false
        }
        if (rem > 0) {
            val mask = (0xFF shl (8 - rem)) and 0xFF
            if ((bytes[full].toInt() and mask) != 0) return false
        }
        return true
    }

    companion object {
        private const val IV_SIZE = 12
        private const val KEY_SIZE = 32
        private const val MAX_POW_NONCE = 500_000
        private const val PROBE = "1080x2400:8:1"
    }
}
