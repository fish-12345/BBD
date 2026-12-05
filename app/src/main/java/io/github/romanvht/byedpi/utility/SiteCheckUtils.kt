package io.github.romanvht.byedpi.utility

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

class SiteCheckUtils(
    private val proxyIp: String,
    private val proxyPort: Int
) {

    data class SiteCheckResult(
        val domain: String,
        val successCount: Int,
        val avgPing: Long
    )

    companion object {
        // Сколько данных нужно получить, чтобы считать загрузку рабочей.
        // DPI часто режет поток после первых ~16-20 КБ, поэтому берём 512 КБ.
        private const val MIN_BYTES = 512L * 1024
        private const val VIDEO_RANGE_END = 1024L * 1024 - 1

        // Для этих доменов дополнительно проверяем отправку данных (upload).
        // ТСПУ может "замораживать" соединение после ~16-22 КБ ИСХОДЯЩИХ данных,
        // а обычный GET столько не отправляет.
        private val UPLOAD_CHECK_SUFFIXES = listOf("googlevideo.com")
        private const val UPLOAD_BYTES = 64 * 1024
    }

    suspend fun checkSitesAsync(
        sites: List<String>,
        requestsCount: Int,
        requestTimeout: Long,
        concurrentRequests: Int = 20,
        onSiteChecked: ((String, Int, Int) -> Unit)? = null
    ): List<SiteCheckResult> {
        val semaphore = Semaphore(concurrentRequests)
        return withContext(Dispatchers.IO) {
            sites.map { site ->
                async {
                    semaphore.withPermit {
                        val result = checkSiteAccess(site, requestsCount, requestTimeout)
                        onSiteChecked?.invoke(site, result.first, requestsCount)
                        SiteCheckResult(site, result.first, result.second)
                    }
                }
            }.awaitAll()
        }
    }

    private suspend fun checkSiteAccess(
        site: String,
        requestsCount: Int,
        timeout: Long
    ): Pair<Int, Long> = withContext(Dispatchers.IO) {
        var responseCount = 0
        var totalPing = 0L

        val formattedUrl = if (site.startsWith("http://") || site.startsWith("https://")) site
        else "https://$site"

        val url = try {
            URL(formattedUrl)
        } catch (_: Exception) {
            Log.e("SiteChecker", "Invalid URL: $formattedUrl")
            return@withContext 0 to 0L
        }

        val isVideoChunk = formattedUrl.contains("/videoplayback")
        val needUpload = UPLOAD_CHECK_SUFFIXES.any { url.host.endsWith(it) }
        val timeoutMs = (timeout * 1000).toInt()
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(proxyIp, proxyPort))

        repeat(requestsCount) { attempt ->
            Log.i("SiteChecker", "Attempt ${attempt + 1}/$requestsCount for $site")

            var connection: HttpURLConnection? = null
            val startTime = System.currentTimeMillis()
            try {
                connection = url.openConnection(proxy) as HttpURLConnection
                connection.connectTimeout = timeoutMs
                connection.readTimeout = timeoutMs
                connection.instanceFollowRedirects = true
                connection.setRequestProperty("Connection", "close")

                if (isVideoChunk) {
                    // Просим ~1 МБ реального видеопотока, а не пустой корень сайта
                    connection.setRequestProperty("Range", "bytes=0-$VIDEO_RANGE_END")
                }

                val responseCode = connection.responseCode
                val endTime = System.currentTimeMillis()

                val declaredLength =
                    connection.contentLengthLong

                // Сколько байт нужно прочитать максимум
                val limit = if (declaredLength > 0) minOf(declaredLength, MIN_BYTES) else MIN_BYTES

                var actualLength = 0L
                var readFailed = false
                var reachedEof = false

                try {
                    val inputStream = if (responseCode in 200..399) connection.inputStream else connection.errorStream
                    if (inputStream != null) {
                        val buffer = ByteArray(8192)
                        while (actualLength < limit) {
                            val toRead = minOf(buffer.size.toLong(), limit - actualLength).toInt()
                            val n = inputStream.read(buffer, 0, toRead)
                            if (n == -1) {
                                reachedEof = true
                                break
                            }
                            actualLength += n
                        }
                    } else {
                        reachedEof = true
                    }
                } catch (_: IOException) {
                    // Соединение оборвалось посреди передачи: признак блокировки
                    readFailed = true
                }

                val downloadOk = when {
                    readFailed -> false
                    // Сервер закрыл поток сам: успех, если пришло всё заявленное
                    reachedEof -> declaredLength <= 0L || actualLength >= declaredLength
                    // Цикл завершился по лимиту: нужный минимум данных получен
                    else -> true
                }

                // Проверка отправки данных (только для выбранных доменов)
                val uploadOk = !(downloadOk && needUpload) || uploadCheck(url, proxy, timeoutMs)

                if (downloadOk && uploadOk) {
                    Log.i("SiteChecker", "OK $site: $responseCode, Declared: $declaredLength, Actual: $actualLength, upload=$needUpload")
                    responseCount++
                    totalPing += (endTime - startTime)
                } else {
                    Log.w(
                        "SiteChecker",
                        "Block detected for $site, Declared: $declaredLength, Actual: $actualLength, " +
                                "readFailed=$readFailed, downloadOk=$downloadOk, uploadOk=$uploadOk"
                    )
                }

            } catch (e: Exception) {
                Log.e("SiteChecker", "Error accessing $site: ${e.message}")
            } finally {
                connection?.disconnect()
            }
        }

        val avgPing = if (responseCount > 0) totalPing / responseCount else 0L
        responseCount to avgPing
    }

    /**
     * Отправляет POST с UPLOAD_BYTES байт. Любой HTTP-ответ (даже 400/404/405)
     * означает, что сервер получил данные. Таймаут или обрыв означает,
     * что исходящий поток режется.
     */
    private fun uploadCheck(url: URL, proxy: Proxy, timeoutMs: Int): Boolean {
        var c: HttpURLConnection? = null
        return try {
            c = url.openConnection(proxy) as HttpURLConnection
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.requestMethod = "POST"
            c.doOutput = true
            c.instanceFollowRedirects = false
            c.setFixedLengthStreamingMode(UPLOAD_BYTES)
            c.setRequestProperty("Connection", "close")
            c.setRequestProperty("Content-Type", "application/octet-stream")
            c.outputStream.use { it.write(ByteArray(UPLOAD_BYTES)) }
            c.responseCode // любой код = данные дошли
            true
        } catch (e: IOException) {
            Log.w("SiteChecker", "Upload failed for ${url.host}: ${e.message}")
            false
        } finally {
            c?.disconnect()
        }
    }
}