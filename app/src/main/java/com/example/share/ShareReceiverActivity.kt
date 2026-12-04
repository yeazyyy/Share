package com.example.share

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.InputStream
import java.util.concurrent.TimeUnit

/** Один OkHttpClient на процесс — держит пул соединений. */
object Http {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
}

class ShareReceiverActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "ShareReceiver"
        private const val CHANNEL_ID = "downloads"
        private const val NOTIFICATION_ID_SUCCESS = 1001
        private const val NOTIFICATION_ID_ERROR = 1002

        private const val HOST = "https://ssstik.io"
        private const val HOME_URL = "$HOST/ru"
        private const val POST_URL = "$HOST/abc?url=dl"
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

        private fun d(msg: String) { if (BuildConfig.DEBUG) Log.d(TAG, msg) }
        private fun e(msg: String, tr: Throwable? = null) {
            if (BuildConfig.DEBUG) { if (tr != null) Log.e(TAG, msg, tr) else Log.e(TAG, msg) }
        }
    }

    private sealed class PipelineResult {
        data class Success(val isAudio: Boolean) : PipelineResult()
        object NotAVideo : PipelineResult()
        object Failed : PipelineResult()
    }

    private val http get() = Http.client

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        createNotificationChannel()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val sharedText = intent?.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        val videoUrl = Regex("""https?://\S+""").find(sharedText)?.value
        d("shared=[$sharedText] url=[$videoUrl]")

        if (videoUrl == null) { finish(); return }

        val preferMp3 = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)
            .getBoolean(MainActivity.KEY_PREFER_MP3, false)

        lifecycleScope.launch {
            when (val r = withContext(Dispatchers.IO) { runPipeline(videoUrl, preferMp3) }) {
                is PipelineResult.Success -> notifySuccess(isAudio = r.isAudio)
                PipelineResult.NotAVideo  -> notifyNotVideo()
                PipelineResult.Failed     -> notifyError()
            }
            finish()
        }
    }

    private fun runPipeline(videoUrl: String, preferMp3: Boolean): PipelineResult {
        return try {
            repeat(2) { attempt ->
                val token = fetchToken()
                if (token == null) { e("Попытка ${attempt + 1}: tt не получен"); return@repeat }
                d("Попытка ${attempt + 1}: tt=$token")

                val html = postToSsstik(videoUrl, token)
                if (html.isNullOrBlank()) { e("Попытка ${attempt + 1}: пустой POST"); return@repeat }
                d("Попытка ${attempt + 1}: POST ${html.length} символов")

                if (html.contains("not a valid TikTok link", ignoreCase = true) ||
                    html.contains("has a video on a page", ignoreCase = true)
                ) {
                    d("ssstik: ссылка не видео (фото-пост?)")
                    return PipelineResult.NotAVideo
                }

                val fileUrl = extractFileUrl(html, preferMp3)
                if (fileUrl == null) {
                    e("Попытка ${attempt + 1}: ссылка не найдена, фрагмент:\n${html.take(1200)}")
                    return@repeat
                }
                d("Попытка ${attempt + 1}: fileUrl=$fileUrl")

                val saved = downloadFile(fileUrl)   // теперь возвращает формат или null
                if (saved != null) return PipelineResult.Success(isAudio = saved == "mp3")
                e("Попытка ${attempt + 1}: скачивание не удалось")
            }
            PipelineResult.Failed
        } catch (t: Throwable) {
            e("pipeline exception", t)
            PipelineResult.Failed
        }
    }

    private fun fetchToken(): String? {
        val req = Request.Builder()
            .url(HOME_URL)
            .header("User-Agent", USER_AGENT)
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) { e("GET home HTTP ${resp.code}"); return null }
            val html = resp.body?.string().orEmpty()
            return Regex("""s_tt\s*=\s*'([^']+)'""").find(html)?.groupValues?.get(1)
        }
    }

    private fun postToSsstik(videoUrl: String, token: String): String? {
        val body = "id=${enc(videoUrl)}&locale=ru&tt=${enc(token)}"
            .toRequestBody("application/x-www-form-urlencoded; charset=UTF-8".toMediaType())

        val req = Request.Builder()
            .url(POST_URL)
            .header("User-Agent", USER_AGENT)
            .header("HX-Request", "true")
            .header("HX-Trigger", "_gcaptcha_pt")
            .header("HX-Target", "target")
            .header("HX-Current-URL", HOME_URL)
            .header("Origin", HOST)
            .header("Referer", HOME_URL)
            .post(body)
            .build()

        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) { e("POST HTTP ${resp.code}"); return null }
            return resp.body?.string()
        }
    }

    private fun extractFileUrl(html: String, preferMp3: Boolean): String? {
        val anchorRegex = Regex("""<a\b[^>]*>""", RegexOption.DOT_MATCHES_ALL)
        val desired = if (preferMp3) "music" else "without_watermark"

        for (m in anchorRegex.findAll(html)) {
            val tag = m.value
            val classMatch = Regex("""class\s*=\s*"([^"]*)"""").find(tag) ?: continue
            val classes = classMatch.groupValues[1].split(Regex("\\s+"))
            if (desired !in classes) continue
            val hrefMatch = Regex("""href\s*=\s*"([^"]*)"""").find(tag) ?: continue
            val url = hrefMatch.groupValues[1]
            if (url.startsWith("http")) return url
        }
        return null
    }

    /** Возвращает "mp3" / "mp4" при успехе, null при ошибке. */
    private fun downloadFile(url: String): String? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Referer", HOME_URL)
            .build()

        http.newCall(req).execute().use { resp ->
            d("DL HTTP ${resp.code} ctype=${resp.header("Content-Type")}")
            if (!resp.isSuccessful) return null

            val body = resp.body ?: return null
            val contentType = body.contentType()?.toString() ?: "application/octet-stream"
            val length = body.contentLength()

            if (contentType.startsWith("text/")) {
                e("Ожидали файл, получили $contentType"); return null
            }
            if (length in 0..(10 * 1024)) {
                e("Слишком маленький файл ($length байт)"); return null
            }

            val ext = when {
                url.contains("/m/") -> "mp3"
                contentType.contains("audio") || contentType.contains("mp3") -> "mp3"
                else -> "mp4"
            }
            val filename = "ssstik_${System.currentTimeMillis()}.$ext"
            saveStreamToDownloads(body.byteStream(), filename, contentType)
            return ext
        }
    }

    private fun saveStreamToDownloads(input: InputStream, filename: String, mime: String) {
        try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            }
            val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                MediaStore.Downloads.EXTERNAL_CONTENT_URI
            else MediaStore.Files.getContentUri("external")

            val uri = contentResolver.insert(collection, values)
            if (uri == null) { e("insert uri=null"); return }

            contentResolver.openOutputStream(uri)?.use { out -> input.copyTo(out) }
                ?: run { e("openOutputStream null"); return }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
            }
            d("Saved $filename")
        } catch (t: Throwable) {
            e("saveStreamToDownloads failed", t)
        }
    }

    private fun enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Загрузки", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
    }

    private fun canNotify(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED

    private fun notifySuccess(isAudio: Boolean) {
        if (!canNotify()) return
        val title = if (isAudio) "Аудио скачано" else "Видео скачано"
        val text  = if (isAudio) "MP3 сохранён в папку Downloads"
        else "MP4 сохранён в папку Downloads"

        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true).build()
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID_SUCCESS, n)
    }

    private fun notifyNotVideo() {
        if (!canNotify()) return
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("Это фото-пост")
            .setContentText("ssstik.io поддерживает только видео. Фото не скачиваются.")
            .setAutoCancel(true).build()
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID_ERROR, n)
    }

    private fun notifyError() {
        if (!canNotify()) return
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("Не удалось скачать")
            .setContentText("Попробуйте ещё раз")
            .setAutoCancel(true).build()
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID_ERROR, n)
    }
}