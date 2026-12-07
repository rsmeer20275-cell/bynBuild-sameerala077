package com.lynx.yemenbuild.network

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.zip.ZipInputStream

data class DeviceCodeResponse(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val intervalSec: Int
)

object GitHubClient {

    private const val API = "https://api.github.com"

    suspend fun startDeviceFlow(clientId: String): Result<DeviceCodeResponse> = withContext(Dispatchers.IO) {
        try {
            val form = "client_id=${URLEncoder.encode(clientId, "UTF-8")}&scope=${URLEncoder.encode("repo workflow", "UTF-8")}"
            val conn = (URL("https://github.com/login/device/code").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            OutputStreamWriter(conn.outputStream).use { it.write(form) }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            if (code !in 200..299) return@withContext Result.failure(Exception("HTTP $code: $body"))
            val obj = JSONObject(body)
            val dc = obj.optString("device_code")
            if (dc.isBlank()) return@withContext Result.failure(Exception(obj.optString("error_description", body)))
            Result.success(
                DeviceCodeResponse(
                    deviceCode = dc,
                    userCode = obj.getString("user_code"),
                    verificationUri = obj.getString("verification_uri"),
                    intervalSec = obj.optInt("interval", 5)
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun pollDeviceToken(clientId: String, deviceCode: String): String? = withContext(Dispatchers.IO) {
        try {
            val form = "client_id=${URLEncoder.encode(clientId, "UTF-8")}&device_code=${URLEncoder.encode(deviceCode, "UTF-8")}&grant_type=urn:ietf:params:oauth:grant-type:device_code"
            val conn = (URL("https://github.com/login/oauth/access_token").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            OutputStreamWriter(conn.outputStream).use { it.write(form) }
            val body = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val obj = JSONObject(body)
            obj.optString("access_token", "").ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun getUsername(token: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val conn = openApi("$API/user", "GET", token)
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            if (code !in 200..299) return@withContext Result.failure(Exception("HTTP $code: $body"))
            Result.success(JSONObject(body).getString("login"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun ensureRepo(token: String, repoName: String): Result<Boolean> = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().put("name", repoName).put("auto_init", false).put("private", false)
            val conn = openApi("$API/user/repos", "POST", token).apply { doOutput = true }
            OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }
            val code = conn.responseCode
            conn.disconnect()
            // 201 created, 422 already exists
            if (code == 201 || code == 422) Result.success(true)
            else Result.failure(Exception("HTTP $code"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun pushZipBatchViaTree(
        token: String,
        owner: String,
        repo: String,
        entries: List<Pair<String, ByteArray>>,
        waitUntilOnline: suspend () -> Unit = {},
        onProgress: suspend (String, Int) -> Unit
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            if (entries.isEmpty()) return@withContext Result.failure(Exception("ملف ZIP فارغ"))

            // Detect default branch & head commit SHA
            var branch = "main"
            var headCommitSha = getBranchHeadSha(token, owner, repo, "main")
            if (headCommitSha == null) {
                val masterSha = getBranchHeadSha(token, owner, repo, "master")
                if (masterSha != null) {
                    branch = "master"
                    headCommitSha = masterSha
                }
            }

            // If repository is completely empty, upload first entry via contents API to initialize branch
            var startIndex = 0
            if (headCommitSha == null) {
                val (firstPath, firstBytes) = entries[0]
                withContext(Dispatchers.Main) { onProgress("📤 تهيئة المستودع: $firstPath", 5) }
                val initRes = putSingleFileWithRetry(token, owner, repo, firstPath, firstBytes, waitUntilOnline)
                if (initRes.isFailure) return@withContext Result.failure(initRes.exceptionOrNull()!!)
                startIndex = 1
                headCommitSha = getBranchHeadSha(token, owner, repo, "main")
                    ?: return@withContext pushEntriesSequentially(token, owner, repo, entries.drop(1), waitUntilOnline, onProgress)
            }

            if (startIndex >= entries.size) return@withContext Result.success(entries.size)

            val baseTreeSha = getCommitTreeSha(token, owner, repo, headCommitSha)
            val treeItems = JSONArray()
            val remaining = entries.subList(startIndex, entries.size)
            for ((idx, pair) in remaining.withIndex()) {
                val (path, bytes) = pair
                val pct = 5 + ((idx + 1) * 40) / remaining.size.coerceAtLeast(1)
                withContext(Dispatchers.Main) { onProgress("⚡ تجهيز (${idx + 1}/${remaining.size}): $path", pct) }
                val blobSha = createBlobWithRetry(token, owner, repo, bytes, waitUntilOnline)
                    ?: return@withContext pushEntriesSequentially(token, owner, repo, entries, waitUntilOnline, onProgress)
                treeItems.put(JSONObject().apply {
                    put("path", path)
                    put("mode", "100644")
                    put("type", "blob")
                    put("sha", blobSha)
                })
            }

            withContext(Dispatchers.Main) { onProgress("🚀 إرسال جميع الملفات دفعة واحدة (Commit واحد)...", 48) }
            val treePayload = JSONObject().apply {
                if (baseTreeSha != null) put("base_tree", baseTreeSha)
                put("tree", treeItems)
            }
            val newTreeSha = postJsonForSha(token, "$API/repos/$owner/$repo/git/trees", treePayload, waitUntilOnline)
                ?: return@withContext pushEntriesSequentially(token, owner, repo, entries, waitUntilOnline, onProgress)

            val commitPayload = JSONObject().apply {
                put("message", "Upload ${entries.size} files via YemenBuild (Batch)")
                put("tree", newTreeSha)
                put("parents", JSONArray().put(headCommitSha))
            }
            val newCommitSha = postJsonForSha(token, "$API/repos/$owner/$repo/git/commits", commitPayload, waitUntilOnline)
                ?: return@withContext pushEntriesSequentially(token, owner, repo, entries, waitUntilOnline, onProgress)

            val refOk = patchRef(token, owner, repo, branch, newCommitSha, waitUntilOnline)
            if (!refOk) return@withContext pushEntriesSequentially(token, owner, repo, entries, waitUntilOnline, onProgress)

            Result.success(entries.size)
        } catch (e: Exception) {
            pushEntriesSequentially(token, owner, repo, entries, waitUntilOnline, onProgress)
        }
    }

    private suspend fun pushEntriesSequentially(
        token: String,
        owner: String,
        repo: String,
        entries: List<Pair<String, ByteArray>>,
        waitUntilOnline: suspend () -> Unit,
        onProgress: suspend (String, Int) -> Unit
    ): Result<Int> {
        var count = 0
        for ((path, bytes) in entries) {
            count++
            val pct = (count * 50) / entries.size.coerceAtLeast(1)
            withContext(Dispatchers.Main) { onProgress("📤 رفع ($count/${entries.size}): $path", pct) }
            val r = putSingleFileWithRetry(token, owner, repo, path, bytes, waitUntilOnline)
            if (r.isFailure) return Result.failure(r.exceptionOrNull()!!)
        }
        return Result.success(count)
    }

    private suspend fun putSingleFileWithRetry(
        token: String,
        owner: String,
        repo: String,
        path: String,
        bytes: ByteArray,
        waitUntilOnline: suspend () -> Unit
    ): Result<Boolean> {
        var lastErr = ""
        var attempt = 0
        while (attempt < 50) {
            waitUntilOnline()
            attempt++
            var conn: HttpURLConnection? = null
            try {
                val existingSha = getFileSha(token, owner, repo, path)
                val localBlobSha = gitBlobSha1(bytes)
                if (existingSha != null && existingSha == localBlobSha) return Result.success(true)
                val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                val payload = JSONObject().apply {
                    put("message", "Upload $path via YemenBuild")
                    put("content", b64)
                    if (existingSha != null) put("sha", existingSha)
                }
                conn = openApi("$API/repos/$owner/$repo/contents/$path", "PUT", token).apply {
                    connectTimeout = 20000
                    readTimeout = 45000
                    doOutput = true
                }
                OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }
                val code = conn.responseCode
                val err = if (code !in 200..299) conn.errorStream?.bufferedReader()?.readText().orEmpty() else ""
                if (code in 200..299) return Result.success(true)
                lastErr = "HTTP $code: $err"
                if (code in 400..499 && code != 409 && code != 429) break
                kotlinx.coroutines.delay((attempt * 3000L).coerceAtMost(15000L))
            } catch (e: Exception) {
                lastErr = e.message ?: "انقطع الاتصال"
                waitUntilOnline()
                kotlinx.coroutines.delay((attempt * 3000L).coerceAtMost(15000L))
            } finally {
                conn?.disconnect()
            }
        }
        return Result.failure(Exception("تعذر رفع $path: $lastErr"))
    }

    private fun getBranchHeadSha(token: String, owner: String, repo: String, branch: String): String? {
        return try {
            val conn = openApi("$API/repos/$owner/$repo/git/ref/heads/$branch", "GET", token)
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            if (code !in 200..299) null else JSONObject(body).getJSONObject("object").getString("sha")
        } catch (_: Exception) { null }
    }

    private fun getCommitTreeSha(token: String, owner: String, repo: String, commitSha: String): String? {
        return try {
            val conn = openApi("$API/repos/$owner/$repo/git/commits/$commitSha", "GET", token)
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            if (code !in 200..299) null else JSONObject(body).getJSONObject("tree").getString("sha")
        } catch (_: Exception) { null }
    }

    private suspend fun createBlobWithRetry(
        token: String,
        owner: String,
        repo: String,
        bytes: ByteArray,
        waitUntilOnline: suspend () -> Unit
    ): String? {
        val payload = JSONObject().apply {
            put("content", Base64.encodeToString(bytes, Base64.NO_WRAP))
            put("encoding", "base64")
        }
        return postJsonForSha(token, "$API/repos/$owner/$repo/git/blobs", payload, waitUntilOnline)
    }

    private suspend fun postJsonForSha(
        token: String,
        url: String,
        payload: JSONObject,
        waitUntilOnline: suspend () -> Unit
    ): String? {
        repeat(15) { attempt ->
            waitUntilOnline()
            var conn: HttpURLConnection? = null
            try {
                conn = openApi(url, "POST", token).apply {
                    connectTimeout = 20000
                    readTimeout = 45000
                    doOutput = true
                }
                OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
                if (code in 200..299) return JSONObject(body).optString("sha", "").ifBlank { null }
                if (code in 400..499 && code != 409 && code != 429) return null
            } catch (_: Exception) {
                waitUntilOnline()
            } finally {
                conn?.disconnect()
            }
            kotlinx.coroutines.delay(((attempt + 1) * 2500L).coerceAtMost(12000L))
        }
        return null
    }

    private suspend fun patchRef(
        token: String,
        owner: String,
        repo: String,
        branch: String,
        commitSha: String,
        waitUntilOnline: suspend () -> Unit
    ): Boolean {
        val payload = JSONObject().apply {
            put("sha", commitSha)
            put("force", true)
        }
        repeat(10) { attempt ->
            waitUntilOnline()
            var conn: HttpURLConnection? = null
            try {
                conn = openApi("$API/repos/$owner/$repo/git/refs/heads/$branch", "PATCH", token).apply {
                    connectTimeout = 20000
                    readTimeout = 30000
                    doOutput = true
                }
                OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }
                val code = conn.responseCode
                if (code in 200..299) return true
            } catch (_: Exception) {
                waitUntilOnline()
            } finally {
                conn?.disconnect()
            }
            kotlinx.coroutines.delay(((attempt + 1) * 2000L).coerceAtMost(10000L))
        }
        return false
    }

    suspend fun pushZipToRepo(
        token: String,
        owner: String,
        repo: String,
        zipBytes: ByteArray,
        waitUntilOnline: suspend () -> Unit = {},
        onProgress: suspend (String, Int) -> Unit
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            val entries = mutableListOf<Pair<String, ByteArray>>()
            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        entries.add(entry.name.trimStart('/') to zis.readBytes())
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            var count = 0
            for ((path, bytes) in entries) {
                count++
                val pct = (count * 50) / entries.size.coerceAtLeast(1)
                withContext(Dispatchers.Main) { onProgress("📤 رفع ($count/${entries.size}): $path", pct) }

                var uploaded = false
                var lastErr = ""
                var attempt = 0
                while (attempt < 50) {
                    waitUntilOnline()
                    attempt++
                    var conn: HttpURLConnection? = null
                    try {
                        val existingSha = getFileSha(token, owner, repo, path)
                        val localBlobSha = gitBlobSha1(bytes)
                        if (existingSha != null && existingSha == localBlobSha) {
                            uploaded = true
                            break
                        }
                        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                        val payload = JSONObject().apply {
                            put("message", "Upload $path via YemenBuild")
                            put("content", b64)
                            if (existingSha != null) put("sha", existingSha)
                        }
                        conn = openApi("$API/repos/$owner/$repo/contents/$path", "PUT", token).apply {
                            connectTimeout = 20000
                            readTimeout = 45000
                            doOutput = true
                        }
                        OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }
                        val code = conn.responseCode
                        val err = if (code !in 200..299) conn.errorStream?.bufferedReader()?.readText().orEmpty() else ""
                        if (code in 200..299) {
                            uploaded = true
                            break
                        }
                        lastErr = "HTTP $code: $err"
                        if (code in 400..499 && code != 409 && code != 429) break
                        val waitMs = (attempt * 3000L).coerceAtMost(15000L)
                        withContext(Dispatchers.Main) { onProgress("⏳ إعادة محاولة $path ($attempt)...", pct) }
                        kotlinx.coroutines.delay(waitMs)
                    } catch (e: Exception) {
                        lastErr = e.message ?: "انقطع الاتصال"
                        withContext(Dispatchers.Main) { onProgress("📡 انقطع الاتصال أثناء $path — بانتظار الاستقرار ($attempt)...", pct) }
                        waitUntilOnline()
                        kotlinx.coroutines.delay((attempt * 3000L).coerceAtMost(15000L))
                    } finally {
                        conn?.disconnect()
                    }
                }
                if (!uploaded) {
                    return@withContext Result.failure(Exception("تعذر رفع $path: $lastErr"))
                }
            }
            Result.success(count)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun gitBlobSha1(bytes: ByteArray): String {
        val header = "blob ${bytes.size}\u0000".toByteArray(Charsets.US_ASCII)
        val md = java.security.MessageDigest.getInstance("SHA-1")
        md.update(header)
        md.update(bytes)
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun getFileSha(token: String, owner: String, repo: String, path: String): String? {
        val conn = openApi("$API/repos/$owner/$repo/contents/$path", "GET", token).apply {
            connectTimeout = 20000
            readTimeout = 30000
        }
        try {
            val code = conn.responseCode
            if (code == 404) return null
            if (code !in 200..299) throw java.io.IOException("HTTP $code")
            val body = conn.inputStream.bufferedReader().readText()
            return JSONObject(body).optString("sha", "").ifBlank { null }
        } finally {
            conn.disconnect()
        }
    }

    data class RunProgressInfo(
        val runId: Long,
        val status: String,
        val conclusion: String,
        val currentStep: String,
        val progressPct: Int,
        val failureDetails: String
    )

    suspend fun getDetailedRunProgress(token: String, owner: String, repo: String): Result<RunProgressInfo> = withContext(Dispatchers.IO) {
        try {
            val conn = openApi("$API/repos/$owner/$repo/actions/runs?per_page=1", "GET", token)
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            if (code !in 200..299) {
                val msg = if (code == 404) "المستودع أو تشغيلات البناء غير موجودة (HTTP 404) — تأكد من اسم المستودع وصلاحيات التوكن"
                          else "HTTP $code: $body"
                return@withContext Result.failure(Exception(msg))
            }
            val runs = JSONObject(body).optJSONArray("workflow_runs") ?: JSONArray()
            if (runs.length() == 0) {
                return@withContext Result.success(RunProgressInfo(0L, "waiting", "", "في انتظار بدء GitHub Actions...", 52, ""))
            }
            val r = runs.getJSONObject(0)
            val runId = r.optLong("id")
            val status = r.optString("status")
            val conclusion = r.optString("conclusion", "")

            var stepText = status
            var pct = if (status == "completed") 100 else 60
            var failedJobId = 0L
            var failedStepName = ""

            try {
                val jConn = openApi("$API/repos/$owner/$repo/actions/runs/$runId/jobs", "GET", token)
                val jBody = jConn.inputStream.bufferedReader().readText()
                jConn.disconnect()
                val jobs = JSONObject(jBody).optJSONArray("jobs") ?: JSONArray()
                if (jobs.length() > 0) {
                    val job = jobs.getJSONObject(0)
                    val jobId = job.optLong("id")
                    val steps = job.optJSONArray("steps") ?: JSONArray()
                    val totalSteps = steps.length().coerceAtLeast(1)
                    var doneCount = 0
                    for (i in 0 until steps.length()) {
                        val st = steps.getJSONObject(i)
                        val stStatus = st.optString("status")
                        val stConc = st.optString("conclusion", "")
                        val stName = st.optString("name", "")
                        if (stStatus == "completed") doneCount++
                        if (stStatus == "in_progress") stepText = "⚙️ $stName"
                        if (stConc == "failure") {
                            failedJobId = jobId
                            failedStepName = stName
                        }
                    }
                    if (status != "completed") {
                        pct = (55 + (doneCount * 40) / totalSteps).coerceIn(55, 95)
                    }
                }
            } catch (_: Exception) {}

            var failureLog = ""
            if (conclusion == "failure" && failedJobId > 0L) {
                failureLog = fetchJobErrorSnippet(token, owner, repo, failedJobId, failedStepName)
            }
            Result.success(RunProgressInfo(runId, status, conclusion, stepText, pct, failureLog))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun fetchJobErrorSnippet(token: String, owner: String, repo: String, jobId: Long, stepName: String): String {
        return try {
            val conn = openApi("$API/repos/$owner/$repo/actions/jobs/$jobId/logs", "GET", token)
            conn.instanceFollowRedirects = true
            val raw = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val errorLines = raw.lines().filter { l ->
                l.contains("e: ") || l.contains("ERROR") || l.contains("FAILED") ||
                l.contains("Exception") || l.contains("Unresolved") || l.contains("##[error]")
            }.takeLast(18)
            val header = if (stepName.isNotBlank()) "الخطوة الفاشلة: $stepName\n\n" else ""
            header + if (errorLines.isNotEmpty()) errorLines.joinToString("\n") else raw.lines().takeLast(18).joinToString("\n")
        } catch (e: Exception) {
            "الخطوة الفاشلة: $stepName (تعذر جلب التفاصيل: ${e.message})"
        }
    }

    suspend fun getLatestRunStatus(token: String, owner: String, repo: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val conn = openApi("$API/repos/$owner/$repo/actions/runs?per_page=1", "GET", token)
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            if (code !in 200..299) return@withContext Result.failure(Exception("HTTP $code: تعذر الوصول لتشغيلات البناء"))
            val runs = JSONObject(body).optJSONArray("workflow_runs") ?: JSONArray()
            if (runs.length() == 0) return@withContext Result.success("لا يوجد تشغيل بناء بعد.")
            val r = runs.getJSONObject(0)
            val status = r.optString("status")
            val conclusion = r.optString("conclusion", "قيد التنفيذ")
            val id = r.optLong("id")
            Result.success("تشغيل #$id • الحالة: $status • النتيجة: $conclusion")
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun downloadLatestApk(token: String, owner: String, repo: String, outDir: File): Result<File> = withContext(Dispatchers.IO) {
        try {
            val conn = openApi("$API/repos/$owner/$repo/actions/artifacts?per_page=5", "GET", token)
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            if (code !in 200..299) return@withContext Result.failure(Exception("HTTP $code: تعذر جلب ملفات APK"))
            val arts = JSONObject(body).optJSONArray("artifacts") ?: JSONArray()
            if (arts.length() == 0) return@withContext Result.failure(Exception("لا يوجد APK جاهز بعد. انتظر اكتمال البناء."))
            val dlUrl = arts.getJSONObject(0).getString("archive_download_url")
            val dlConn = openApi(dlUrl, "GET", token)
            val zipBytes = dlConn.inputStream.readBytes()
            dlConn.disconnect()

            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory && (entry.name.endsWith(".apk") || entry.name.endsWith(".aab"))) {
                        val apkFile = File(outDir, if (entry.name.endsWith(".aab")) "built_app_${System.currentTimeMillis()}.aab" else "built_app_${System.currentTimeMillis()}.apk")
                        apkFile.writeBytes(zis.readBytes())
                        return@withContext Result.success(apkFile)
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            Result.failure(Exception("لم يتم العثور على ملف APK داخل الـ Artifact."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun listUserRepos(token: String): Result<List<String>> = withContext(Dispatchers.IO) {
        try {
            val conn = openApi("$API/user/repos?sort=updated&per_page=30", "GET", token)
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            if (code !in 200..299) return@withContext Result.failure(Exception("HTTP $code: تعذر جلب المستودعات"))
            val arr = JSONArray(body)
            val list = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val n = arr.getJSONObject(i).optString("name")
                if (n.isNotBlank()) list.add(n)
            }
            Result.success(list)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun rerunLatestWorkflow(token: String, owner: String, repo: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val conn = openApi("$API/repos/$owner/$repo/actions/runs?per_page=1", "GET", token)
            val body = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val runs = JSONObject(body).optJSONArray("workflow_runs") ?: JSONArray()
            if (runs.length() == 0) return@withContext Result.failure(Exception("لا يوجد تشغيل سابق لإعادته."))
            val runId = runs.getJSONObject(0).getLong("id")
            val rConn = openApi("$API/repos/$owner/$repo/actions/runs/$runId/rerun", "POST", token).apply { doOutput = true }
            OutputStreamWriter(rConn.outputStream).use { it.write("") }
            val code = rConn.responseCode
            rConn.disconnect()
            if (code in 200..299) Result.success("⚡ تم إعادة تشغيل البناء #$runId")
            else Result.failure(Exception("HTTP $code"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun fetchRepoFile(token: String, owner: String, repo: String, path: String): Result<Pair<String, String>> = withContext(Dispatchers.IO) {
        try {
            val conn = openApi("$API/repos/$owner/$repo/contents/$path", "GET", token)
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            if (code !in 200..299) return@withContext Result.failure(Exception("HTTP $code: الملف غير موجود"))
            val obj = JSONObject(body)
            val sha = obj.getString("sha")
            val contentB64 = obj.getString("content").replace("\n", "")
            val text = String(Base64.decode(contentB64, Base64.DEFAULT), Charsets.UTF_8)
            Result.success(sha to text)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun updateRepoFile(token: String, owner: String, repo: String, path: String, text: String, sha: String): Result<Boolean> = withContext(Dispatchers.IO) {
        try {
            val b64 = Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val payload = JSONObject().apply {
                put("message", "Edit $path via YemenBuild")
                put("content", b64)
                put("sha", sha)
            }
            val conn = openApi("$API/repos/$owner/$repo/contents/$path", "PUT", token).apply { doOutput = true }
            OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }
            val code = conn.responseCode
            conn.disconnect()
            if (code in 200..299) Result.success(true) else Result.failure(Exception("HTTP $code"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun deleteRepo(token: String, owner: String, repo: String): Result<Boolean> = withContext(Dispatchers.IO) {
        try {
            val conn = openApi("$API/repos/$owner/$repo", "DELETE", token)
            val code = conn.responseCode
            conn.disconnect()
            if (code in 200..299) Result.success(true) else Result.failure(Exception("HTTP $code (تأكد من صلاحية delete_repo)"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun explainErrorWithAi(logText: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                put("model", "openai")
                put("messages", JSONArray().apply {
                    put(JSONObject().put("role", "system").put("content", "أنت خبير Android وGradle. اشرح سبب خطأ البناء التالي بالعربية باختصار واذكر الحل الدقيق."))
                    put(JSONObject().put("role", "user").put("content", logText.take(2500)))
                })
            }
            val conn = (URL("https://text.pollinations.ai/openai").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10000
                readTimeout = 30000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(payload.toString()) }
            val body = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val content = JSONObject(body).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
            Result.success(content.trim())
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun openApi(urlStr: String, method: String, token: String): HttpURLConnection {
        return (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 10000
            readTimeout = 25000
            setRequestProperty("Authorization", "Bearer ${token.trim()}")
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("Content-Type", "application/json")
        }
    }
}
