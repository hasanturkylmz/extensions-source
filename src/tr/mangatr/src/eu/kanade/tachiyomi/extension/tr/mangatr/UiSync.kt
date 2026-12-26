package eu.kanade.tachiyomi.extension.tr.mangatr

import android.util.Base64
import app.cash.quickjs.QuickJs
import eu.kanade.tachiyomi.network.HttpException
import keiyoushi.network.Fetch
import keiyoushi.network.post
import keiyoushi.utils.aesDecrypt
import keiyoushi.utils.aesDecryptWithPrependedIv
import keiyoushi.utils.aesGcm
import keiyoushi.utils.hmacSha256
import keiyoushi.utils.parseAs
import keiyoushi.utils.runWebView
import keiyoushi.utils.sha256
import keiyoushi.utils.toJsonRequestBody
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.io.IOException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

class UiSync(
    private val baseUrl: String,
    private val client: OkHttpClient,
    private val xhrHeaders: () -> Headers,
) {
    private val mutex = Mutex()
    private var sessionKey: ByteArray? = null
    private var clockSkewSec: Long = 0L

    suspend fun openFrames(chapterUrl: HttpUrl, ref: String): List<UiSyncPanelDto>? {
        var misses = 0
        for (attempt in 0..MAX_OPEN_ATTEMPTS) {
            if (attempt > 0) delay(attempt.seconds)
            var arrived = false
            try {
                val data = client.post(
                    "$baseUrl/app/manga/api/ui-sync.php?m=open",
                    xhrHeaders(),
                    Fetch.XHR.from(chapterUrl),
                    UiSyncOpenRequestDto(r = ref, t = misses).toJsonRequestBody(),
                    ensureSuccess = false,
                ).use { response ->
                    if (response.code == 403 || response.code == 404) return null
                    if (!response.isSuccessful) throw HttpException(response.code)
                    response.parseAs<UiSyncOpenDto>()
                }
                arrived = true
                if (data.c.isEmpty() || data.s.isEmpty() || data.d.isEmpty()) {
                    throw IOException("Geçersiz okuyucu yanıtı")
                }

                val answer = solveLock(chapterUrl.toString(), data.c)
                val rawKey = "${data.s}:$answer:$ref".sha256()
                val blob = Base64.decode(data.d, Base64.DEFAULT)
                if (blob.size < IV_SIZE + TAG_SIZE) throw IOException("Geçersiz panel yanıtı")
                val iv = blob.copyOfRange(0, IV_SIZE)
                val ct = blob.copyOfRange(IV_SIZE, blob.size)
                val plain = ct.aesDecrypt(aesGcm(rawKey, iv))
                return plain.decodeToString().parseAs<UiSyncPanelsDto>().pages
            } catch (e: Exception) {
                if (arrived) misses++
                if (attempt >= MAX_OPEN_ATTEMPTS) throw e
            }
        }
        throw IOException("Sayfa listesi alınamadı")
    }

    private suspend fun solveLock(chapterUrl: String, code: String): String {
        val origin = baseUrl.toHttpUrl().let { "${it.scheme}://${it.host}" }
        return runWebView(timeout = 15.seconds) {
            webMessageBridge("lockBridge", setOf(origin)) { message ->
                if (message.startsWith(ERR_PREFIX)) {
                    reject(IOException(message.removePrefix(ERR_PREFIX)))
                } else {
                    resolve(message)
                }
            }
            onPageFinished {
                val script = """
                    (async function() {
                        var host = document.createElement('div');
                        host.style.cssText = 'position:fixed;left:0;top:0;width:0;height:0;overflow:hidden;visibility:hidden;pointer-events:none;';
                        document.documentElement.appendChild(host);
                        try {
                            var res = String(await (new Function('h', ${code.toJsonString()}))(host.attachShadow({ mode: 'closed' })));
                            window.lockBridge.postMessage(res);
                        } catch (e) {
                            window.lockBridge.postMessage('$ERR_PREFIX' + (e && e.message ? e.message : String(e)));
                        } finally {
                            host.remove();
                        }
                    })();
                """.trimIndent()
                evaluateJs(script)
            }
            loadData(chapterUrl, """<!doctype html><html><head><link rel="icon" href="data:,"></head><body></body></html>""")
        }
    }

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
        val verifyBody = UiSyncVerifyRequestDto(a = jsAns, p = powBytes.first.toString(), g = PROBE, s = init.s).toJsonRequestBody()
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
        private const val TAG_SIZE = 16
        private const val KEY_SIZE = 32
        private const val MAX_OPEN_ATTEMPTS = 2
        private const val MAX_POW_NONCE = 500_000
        private const val PROBE = "1080x2400:8:1"
        private const val ERR_PREFIX = "ERR:"
    }
}
