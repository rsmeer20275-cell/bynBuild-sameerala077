package com.lynx.yemenbuild

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.lynx.yemenbuild.service.BuildForegroundService
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.lynx.yemenbuild.databinding.ActivityMainBinding
import com.lynx.yemenbuild.network.GitHubClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var githubToken = ""
    private var githubUser = ""
    private var clientId = ""
    private var selectedZipUri: Uri? = null
    private var customAppName = ""
    private var customAppId = ""
    private var customVersionName = ""

    private val pickZipLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            selectedZipUri = uri
            binding.tvSelectedZip.text = "تم اختيار الملف: ${uri.lastPathSegment ?: "project.zip"}"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val prefs = getSharedPreferences("yemenbuild_prefs", MODE_PRIVATE)
        githubToken = prefs.getString("gh_token", "") ?: ""
        githubUser = prefs.getString("gh_user", "") ?: ""
        clientId = prefs.getString("gh_client_id", "") ?: ""
        binding.etGithubToken.setText(githubToken)
        binding.etGithubClientId.setText(clientId)
        updateAccountBadge()

        val savedRepo = prefs.getString("pending_repo", "").orEmpty()
        if (savedRepo.isNotEmpty()) binding.etRepoName.setText(savedRepo)
        val savedZip = prefs.getString("pending_zip_uri", "").orEmpty()
        if (savedZip.isNotEmpty()) {
            try {
                selectedZipUri = Uri.parse(savedZip)
                binding.tvSelectedZip.text = "تم استعادة آخر مشروع: ${selectedZipUri?.lastPathSegment ?: "project.zip"}"
            } catch (_: Exception) {}
        }
        when (prefs.getString("pending_build_type", "debug")) {
            "release" -> binding.rbRelease.isChecked = true
            "aab" -> binding.rbAab.isChecked = true
            else -> binding.rbDebug.isChecked = true
        }
        customAppName = prefs.getString("custom_app_name", "").orEmpty()
        customAppId = prefs.getString("custom_app_id", "").orEmpty()
        customVersionName = prefs.getString("custom_ver", "").orEmpty()

        binding.btnCustomizeApp.setOnClickListener { showCustomizeDialog() }

        binding.btnOAuthLogin.setOnClickListener {
            val cid = binding.etGithubClientId.text.toString().trim()
            if (cid.isEmpty()) {
                Toast.makeText(this, "أدخل Client ID من GitHub OAuth Apps أو استخدم Token بالأسفل", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            clientId = cid
            prefs.edit().putString("gh_client_id", cid).apply()
            lifecycleScope.launch {
                val res = GitHubClient.startDeviceFlow(cid)
                res.onSuccess { dc ->
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("ربط حساب GitHub")
                        .setMessage("انسخ هذا الرمز وأدخله في صفحة GitHub التي ستفتح الآن:\n\n${dc.userCode}")
                        .setPositiveButton("فتح GitHub") { _, _ ->
                            val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("github_code", dc.userCode))
                            Toast.makeText(this@MainActivity, "تم نسخ الرمز ${dc.userCode} — الصقه في GitHub", Toast.LENGTH_LONG).show()
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(dc.verificationUri)))
                            pollForToken(cid, dc.deviceCode, dc.intervalSec)
                        }
                        .show()
                }.onFailure { err ->
                    Toast.makeText(this@MainActivity, "❌ ${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        binding.btnSaveToken.setOnClickListener {
            val t = binding.etGithubToken.text.toString().trim()
            if (t.isEmpty()) return@setOnClickListener
            githubToken = t
            lifecycleScope.launch {
                val res = GitHubClient.getUsername(t)
                res.onSuccess { user ->
                    githubUser = user
                    prefs.edit().putString("gh_token", t).putString("gh_user", user).apply()
                    updateAccountBadge()
                    Toast.makeText(this@MainActivity, "✅ تم ربط حساب @$user", Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    Toast.makeText(this@MainActivity, "❌ فشل التحقق: ${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        binding.btnPickZip.setOnClickListener {
            pickZipLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
        }

        BuildForegroundService.onStatusChanged = { msg, pct, working ->
            runOnUiThread {
                binding.tvBuildLog.text = msg
                binding.progressBuild.isIndeterminate = false
                binding.progressBuild.progress = pct
                binding.tvProgressPercent.text = "$pct%"
                val vis = if (working || pct > 0) View.VISIBLE else View.GONE
                binding.progressBuild.visibility = vis
                binding.tvProgressPercent.visibility = vis
            }
        }
        if (BuildForegroundService.isWorking) {
            binding.tvBuildLog.text = BuildForegroundService.liveStatus
            binding.progressBuild.progress = BuildForegroundService.liveProgress
            binding.tvProgressPercent.text = "${BuildForegroundService.liveProgress}%"
            binding.progressBuild.visibility = View.VISIBLE
            binding.tvProgressPercent.visibility = View.VISIBLE
        }

        binding.btnCopyErrorLog.setOnClickListener {
            val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("yemenbuild_log", binding.tvBuildLog.text.toString()))
            Toast.makeText(this, "تم نسخ السجل", Toast.LENGTH_SHORT).show()
        }

        binding.btnBatteryBypass.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val pm = getSystemService(POWER_SERVICE) as PowerManager
                if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                    val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                    startActivity(i)
                } else {
                    Toast.makeText(this, "✅ التطبيق مستثنى بالفعل من توفير البطارية", Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnUploadAndBuild.setOnClickListener {
            val uri = selectedZipUri
            val repo = binding.etRepoName.text.toString().trim()
            if (githubToken.isBlank() || githubUser.isBlank()) {
                Toast.makeText(this, "اربط حساب GitHub أولاً", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (uri == null || repo.isEmpty()) {
                Toast.makeText(this, "اختر ملف ZIP واكتب اسم المستودع", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {}
            if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
            val svcIntent = Intent(this, BuildForegroundService::class.java).apply {
                action = BuildForegroundService.ACTION_START_BUILD
                putExtra(BuildForegroundService.EXTRA_TOKEN, githubToken)
                putExtra(BuildForegroundService.EXTRA_OWNER, githubUser)
                putExtra(BuildForegroundService.EXTRA_REPO, repo)
                putExtra(BuildForegroundService.EXTRA_ZIP_URI, uri.toString())
                putExtra(BuildForegroundService.EXTRA_AUTO_DL, binding.switchAutoDownload.isChecked)
                val bType = when {
                    binding.rbRelease.isChecked -> "release"
                    binding.rbAab.isChecked -> "aab"
                    else -> "debug"
                }
                putExtra(BuildForegroundService.EXTRA_BUILD_TYPE, bType)
                putExtra(BuildForegroundService.EXTRA_CUSTOM_NAME, customAppName)
                putExtra(BuildForegroundService.EXTRA_CUSTOM_ID, customAppId)
                putExtra(BuildForegroundService.EXTRA_CUSTOM_VER, customVersionName)
            }
            ContextCompat.startForegroundService(this, svcIntent)
            Toast.makeText(this, "🚀 بدأ البناء في الخلفية بدون انقطاع", Toast.LENGTH_SHORT).show()
        }

        binding.btnCheckBuild.setOnClickListener {
            val repo = binding.etRepoName.text.toString().trim()
            if (githubToken.isBlank() || githubUser.isBlank() || repo.isEmpty()) return@setOnClickListener
            lifecycleScope.launch {
                val res = GitHubClient.getDetailedRunProgress(githubToken, githubUser, repo)
                res.onSuccess { info ->
                    binding.progressBuild.visibility = View.VISIBLE
                    binding.tvProgressPercent.visibility = View.VISIBLE
                    binding.progressBuild.progress = info.progressPct
                    binding.tvProgressPercent.text = "${info.progressPct}%"
                    binding.tvBuildLog.text = when {
                        info.conclusion == "failure" -> "❌ فشل البناء:\n\n${info.failureDetails}"
                        info.conclusion == "success" -> "🎉 اكتمل البناء بنجاح (100%)!"
                        else -> "🔄 ${info.currentStep} (${info.progressPct}%)"
                    }
                }.onFailure { err ->
                    binding.tvBuildLog.text = "❌ ${err.message}"
                }
            }
        }

        binding.btnPickRepo.setOnClickListener {
            if (githubToken.isBlank()) { Toast.makeText(this, "اربط حساب GitHub أولاً", Toast.LENGTH_SHORT).show(); return@setOnClickListener }
            lifecycleScope.launch {
                val res = GitHubClient.listUserRepos(githubToken)
                res.onSuccess { repos ->
                    if (repos.isEmpty()) { Toast.makeText(this@MainActivity, "لا توجد مستودعات", Toast.LENGTH_SHORT).show(); return@onSuccess }
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("📂 اختر مستودعاً")
                        .setItems(repos.toTypedArray()) { _, i -> binding.etRepoName.setText(repos[i]) }
                        .show()
                }.onFailure { Toast.makeText(this@MainActivity, "❌ ${it.message}", Toast.LENGTH_SHORT).show() }
            }
        }

        binding.btnRerunWorkflow.setOnClickListener {
            val repo = binding.etRepoName.text.toString().trim()
            if (githubToken.isBlank() || githubUser.isBlank() || repo.isEmpty()) return@setOnClickListener
            lifecycleScope.launch {
                val res = GitHubClient.rerunLatestWorkflow(githubToken, githubUser, repo)
                Toast.makeText(this@MainActivity, res.getOrElse { "❌ ${it.message}" }, Toast.LENGTH_LONG).show()
            }
        }

        binding.btnAiExplainError.setOnClickListener {
            val log = binding.tvBuildLog.text.toString()
            if (log.isBlank()) return@setOnClickListener
            Toast.makeText(this, "🤖 جاري تحليل الخطأ بالذكاء الاصطناعي...", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                val res = GitHubClient.explainErrorWithAi(log)
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("🤖 تشخيص الخطأ بالذكاء الاصطناعي")
                    .setMessage(res.getOrElse { "❌ ${it.message}" })
                    .setPositiveButton("حسناً", null)
                    .show()
            }
        }

        binding.btnQuickEditRepo.setOnClickListener { showQuickEditDialog() }

        binding.btnBuildHistory.setOnClickListener {
            val hist = getSharedPreferences("yemenbuild_prefs", MODE_PRIVATE).getString("build_history", "لا يوجد سجل بعد") ?: "لا يوجد سجل بعد"
            AlertDialog.Builder(this).setTitle("📜 سجل البناءات").setMessage(hist).setPositiveButton("إغلاق", null).show()
        }

        binding.btnWebToApk.setOnClickListener { showWebToApkDialog() }

        binding.btnDeleteRepo.setOnClickListener {
            val repo = binding.etRepoName.text.toString().trim()
            if (githubToken.isBlank() || githubUser.isBlank() || repo.isEmpty()) return@setOnClickListener
            AlertDialog.Builder(this)
                .setTitle("🗑️ حذف المستودع")
                .setMessage("هل تريد حذف $githubUser/$repo نهائياً من GitHub؟")
                .setPositiveButton("حذف") { _, _ ->
                    lifecycleScope.launch {
                        val res = GitHubClient.deleteRepo(githubToken, githubUser, repo)
                        Toast.makeText(this@MainActivity, if (res.isSuccess) "✅ تم حذف $repo" else "❌ ${res.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("إلغاء", null)
                .show()
        }

        binding.btnDownloadApk.setOnClickListener {
            val repo = binding.etRepoName.text.toString().trim()
            if (githubToken.isBlank() || githubUser.isBlank() || repo.isEmpty()) return@setOnClickListener
            binding.progressBuild.visibility = View.VISIBLE
            binding.tvBuildLog.text = "⬇️ جاري تنزيل ملف APK..."
            lifecycleScope.launch {
                val res = GitHubClient.downloadLatestApk(githubToken, githubUser, repo, cacheDir)
                binding.progressBuild.visibility = View.GONE
                res.onSuccess { apkFile ->
                    binding.tvBuildLog.text = "✅ تم التنزيل! جاري فتح مثبت التطبيقات..."
                    val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", apkFile)
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                }.onFailure { err ->
                    binding.tvBuildLog.text = "❌ ${err.message}"
                }
            }
        }
    }

    private fun pollForToken(cid: String, deviceCode: String, intervalSec: Int) {
        lifecycleScope.launch {
            repeat(24) {
                delay((intervalSec.coerceAtLeast(5)) * 1000L)
                val tok = GitHubClient.pollDeviceToken(cid, deviceCode)
                if (tok != null) {
                    githubToken = tok
                    binding.etGithubToken.setText(tok)
                    val uRes = GitHubClient.getUsername(tok)
                    githubUser = uRes.getOrDefault("github-user")
                    getSharedPreferences("yemenbuild_prefs", MODE_PRIVATE).edit()
                        .putString("gh_token", tok)
                        .putString("gh_user", githubUser)
                        .apply()
                    updateAccountBadge()
                    Toast.makeText(this@MainActivity, "✅ تم الربط المباشر بحساب @$githubUser", Toast.LENGTH_LONG).show()
                    return@launch
                }
            }
        }
    }

    private fun showQuickEditDialog() {
        val repo = binding.etRepoName.text.toString().trim()
        if (githubToken.isBlank() || githubUser.isBlank() || repo.isEmpty()) return
        val etPath = android.widget.EditText(this).apply {
            hint = "مسار الملف مثل app/build.gradle.kts"
            setText("app/build.gradle.kts")
        }
        AlertDialog.Builder(this)
            .setTitle("✏️ فتح ملف من GitHub")
            .setView(etPath)
            .setPositiveButton("فتح") { _, _ ->
                val p = etPath.text.toString().trim()
                lifecycleScope.launch {
                    val res = GitHubClient.fetchRepoFile(githubToken, githubUser, repo, p)
                    res.onSuccess { (sha, content) ->
                        val etCode = android.widget.EditText(this@MainActivity).apply {
                            setText(content)
                            minLines = 10
                            textSize = 11f
                        }
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("تعديل $p")
                            .setView(etCode)
                            .setPositiveButton("حفظ وبناء") { _, _ ->
                                lifecycleScope.launch {
                                    val uRes = GitHubClient.updateRepoFile(githubToken, githubUser, repo, p, etCode.text.toString(), sha)
                                    Toast.makeText(this@MainActivity, if (uRes.isSuccess) "✅ تم التعديل وبدء البناء!" else "❌ ${uRes.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                                }
                            }
                            .setNegativeButton("إلغاء", null)
                            .show()
                    }.onFailure { Toast.makeText(this@MainActivity, "❌ ${it.message}", Toast.LENGTH_LONG).show() }
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showWebToApkDialog() {
        val repo = binding.etRepoName.text.toString().trim()
        if (githubToken.isBlank() || githubUser.isBlank() || repo.isEmpty()) {
            Toast.makeText(this, "اربط حساب GitHub واكتب اسم المستودع أولاً", Toast.LENGTH_SHORT).show()
            return
        }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(40, 20, 40, 10)
        }
        val etName = android.widget.EditText(this).apply { hint = "اسم التطبيق (مثلاً: MySite)" }
        val etUrl = android.widget.EditText(this).apply { hint = "رابط الموقع (https://...)" }
        box.addView(etName); box.addView(etUrl)
        AlertDialog.Builder(this)
            .setTitle("🌐 تحويل موقع إلى APK")
            .setView(box)
            .setPositiveButton("إنشاء وبناء") { _, _ ->
                val appName = etName.text.toString().trim().ifEmpty { "WebApp" }
                val url = etUrl.text.toString().trim().ifEmpty { "https://google.com" }
                val zipFile = createWebToApkZip(appName, url)
                selectedZipUri = Uri.fromFile(zipFile)
                binding.tvSelectedZip.text = "تم توليد مشروع Web-to-APK: $appName"
                binding.btnUploadAndBuild.performClick()
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun createWebToApkZip(appName: String, targetUrl: String): java.io.File {
        val outZip = java.io.File(cacheDir, "web_to_apk.zip")
        val files = mapOf(
            ".github/workflows/build.yml" to "name: Build\non: [push]\njobs:\n  build:\n    runs-on: ubuntu-latest\n    steps:\n      - uses: actions/checkout@v4\n      - uses: actions/setup-java@v4\n        with: { java-version: '17', distribution: 'temurin' }\n      - uses: gradle/actions/setup-gradle@v4\n        with: { gradle-version: '8.6' }\n      - run: gradle assembleDebug --no-daemon\n      - uses: actions/upload-artifact@v4\n        with: { name: app-debug, path: app/build/outputs/apk/debug/*.apk }\n",
            "settings.gradle.kts" to "pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }\ndependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { google(); mavenCentral() } }\nrootProject.name = \"$appName\"\ninclude(\":app\")\n",
            "build.gradle.kts" to "plugins { id(\"com.android.application\") version \"8.4.2\" apply false; id(\"org.jetbrains.kotlin.android\") version \"1.9.24\" apply false }\n",
            "gradle.properties" to "org.gradle.jvmargs=-Xmx2048m\nandroid.useAndroidX=true\n",
            "app/build.gradle.kts" to "plugins { id(\"com.android.application\"); id(\"org.jetbrains.kotlin.android\") }\nandroid { namespace = \"com.lynx.webapp\"; compileSdk = 34; defaultConfig { applicationId = \"com.lynx.webapp\"; minSdk = 24; targetSdk = 34; versionCode = 1; versionName = \"1.0\" }; compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }; kotlinOptions { jvmTarget = \"17\" } }\ndependencies { implementation(\"androidx.appcompat:appcompat:1.6.1\") }\n",
            "app/src/main/AndroidManifest.xml" to "<?xml version=\"1.0\" encoding=\"utf-8\"?><manifest xmlns:android=\"http://schemas.android.com/apk/res/android\"><uses-permission android:name=\"android.permission.INTERNET\"/><uses-permission android:name=\"android.permission.ACCESS_FINE_LOCATION\"/><application android:label=\"$appName\" android:usesCleartextTraffic=\"true\" android:theme=\"@style/Theme.AppCompat.Light.NoActionBar\"><activity android:name=\".MainActivity\" android:exported=\"true\"><intent-filter><action android:name=\"android.intent.action.MAIN\"/><category android:name=\"android.intent.category.LAUNCHER\"/></intent-filter></activity></application></manifest>",
            "app/src/main/java/com/lynx/webapp/MainActivity.kt" to "package com.lynx.webapp\nimport android.content.Intent\nimport android.net.Uri\nimport android.os.Bundle\nimport android.view.View\nimport android.webkit.*\nimport android.widget.FrameLayout\nimport android.widget.ProgressBar\nimport androidx.activity.result.contract.ActivityResultContracts\nimport androidx.appcompat.app.AppCompatActivity\nclass MainActivity : AppCompatActivity() {\n  private lateinit var w: WebView\n  private var fileCb: ValueCallback<Array<Uri>>? = null\n  private val picker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res -> val uri = res.data?.data; fileCb?.onReceiveValue(if (uri != null) arrayOf(uri) else null); fileCb = null }\n  override fun onCreate(b: Bundle?) {\n    super.onCreate(b)\n    val root = FrameLayout(this)\n    w = WebView(this)\n    val pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }\n    w.settings.apply { javaScriptEnabled = true; domStorageEnabled = true; allowFileAccess = true; setGeolocationEnabled(true) }\n    w.webViewClient = WebViewClient()\n    w.webChromeClient = object : WebChromeClient() {\n      override fun onProgressChanged(v: WebView?, p: Int) { pb.progress = p; pb.visibility = if (p < 100) View.VISIBLE else View.GONE }\n      override fun onGeolocationPermissionsShowPrompt(origin: String?, cb: GeolocationPermissions.Callback?) { cb?.invoke(origin, true, false) }\n      override fun onShowFileChooser(v: WebView?, cb: ValueCallback<Array<Uri>>?, p: FileChooserParams?): Boolean { fileCb = cb; picker.launch(p?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply { type = \"*/*\" }); return true }\n    }\n    w.loadUrl(\"$targetUrl\")\n    root.addView(w)\n    root.addView(pb, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, 10))\n    setContentView(root)\n  }\n  @Deprecated(\"Deprecated in Java\") override fun onBackPressed() { if (w.canGoBack()) w.goBack() else super.onBackPressed() }\n}"
        )
        java.util.zip.ZipOutputStream(java.io.FileOutputStream(outZip)).use { zos ->
            for ((k, v) in files) {
                zos.putNextEntry(java.util.zip.ZipEntry(k))
                zos.write(v.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return outZip
    }

    private fun showCustomizeDialog() {
        val prefs = getSharedPreferences("yemenbuild_prefs", MODE_PRIVATE)
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(40, 20, 40, 10)
        }
        val etName = android.widget.EditText(this).apply {
            hint = "اسم التطبيق الجديد (اتركه فارغاً للإبقاء)"
            setText(customAppName)
        }
        val etId = android.widget.EditText(this).apply {
            hint = "applicationId (مثل com.example.app)"
            setText(customAppId)
        }
        val etVer = android.widget.EditText(this).apply {
            hint = "رقم الإصدار (مثل 1.5.0)"
            setText(customVersionName)
        }
        box.addView(etName); box.addView(etId); box.addView(etVer)
        AlertDialog.Builder(this)
            .setTitle("⚙️ تخصيص التطبيق قبل الرفع")
            .setView(box)
            .setPositiveButton("حفظ") { _, _ ->
                customAppName = etName.text.toString().trim()
                customAppId = etId.text.toString().trim()
                customVersionName = etVer.text.toString().trim()
                prefs.edit()
                    .putString("custom_app_name", customAppName)
                    .putString("custom_app_id", customAppId)
                    .putString("custom_ver", customVersionName)
                    .apply()
                Toast.makeText(this, "✅ تم حفظ التخصيصات", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun updateAccountBadge() {
        binding.tvAccountBadge.text = if (githubUser.isNotBlank()) "@$githubUser ✓" else "غير مربوط"
    }
}
