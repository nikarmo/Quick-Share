import JSZip from 'jszip';
import type { NativeAppConfig } from '../types/apk';

export interface GeneratedProjectFile {
  path: string;
  label: string;
  language: 'xml' | 'kotlin' | 'gradle' | 'markdown';
  content: string;
}

export function sanitizePackageId(raw: string): string {
  const cleaned = raw
    .toLowerCase()
    .replace(/[^a-z0-9_.]/g, '')
    .replace(/\.+/g, '.')
    .replace(/^\.+|\.+$/g, '');
  const parts = cleaned.split('.').filter(Boolean);
  if (parts.length < 2) {
    return 'dev.quickapk.receiver';
  }
  return parts
    .map((p) => (/^[a-z]/.test(p) ? p : `a${p}`))
    .join('.');
}

export function generateAndroid13ProjectFiles(config: NativeAppConfig): GeneratedProjectFile[] {
  const pkg = sanitizePackageId(config.packageId);
  const pkgPath = pkg.replace(/\./g, '/');
  const appName = config.appName.trim() || 'QuickAPK Receiver';
  const targetSdk = config.targetSdk;
  const androidReleaseLabel =
    targetSdk === 33
      ? 'Android 13'
      : targetSdk === 34
        ? 'Android 14'
        : targetSdk === 35
          ? 'Android 15'
          : 'Android 16';

  const intentFilters: string[] = [];

  if (config.handleActionView) {
    intentFilters.push(`            <!-- Triggered when tapping a received .apk in Quick Share or Files on Android 13+ -->
            <intent-filter>
                <action android:name="android.intent.action.VIEW" />
                <category android:name="android.intent.category.DEFAULT" />
                <category android:name="android.intent.category.BROWSABLE" />
                <data android:scheme="content" />
                <data android:scheme="file" />
                <data android:mimeType="application/vnd.android.package-archive" />
            </intent-filter>`);
  }

  if (config.handleActionSend) {
    intentFilters.push(`            <!-- Triggered when sharing a single .apk via Quick Share / Android Sharesheet -->
            <intent-filter>
                <action android:name="android.intent.action.SEND" />
                <category android:name="android.intent.category.DEFAULT" />
                <data android:mimeType="application/vnd.android.package-archive" />
                <data android:mimeType="application/octet-stream" />
            </intent-filter>`);
  }

  if (config.handleActionSendMultiple) {
    intentFilters.push(`            <!-- Triggered when receiving a batch of .apk files together -->
            <intent-filter>
                <action android:name="android.intent.action.SEND_MULTIPLE" />
                <category android:name="android.intent.category.DEFAULT" />
                <data android:mimeType="application/vnd.android.package-archive" />
            </intent-filter>`);
  }

  const notificationPermission = config.postCompletionNotification
    ? `    <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />\n`
    : '';

  const manifestXml = `<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android">

    <!-- Required on Android 13+ to forward received APKs to the system Package Installer -->
    <uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES" />
${notificationPermission}
    <application
        android:allowBackup="false"
        android:label="@string/app_name"
        android:supportsRtl="true"
        android:theme="@style/Theme.QuickApk">

        <activity
            android:name=".MainActivity"
            android:exported="true"
            android:launchMode="singleTask">

            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>

${intentFilters.join('\n\n')}
        </activity>

        <!-- Exposes copied Quick Share APKs to the Android 13+ Package Installer safely -->
        <provider
            android:name="androidx.core.content.FileProvider"
            android:authorities="\${applicationId}.apkprovider"
            android:exported="false"
            android:grantUriPermissions="true">
            <meta-data
                android:name="android.support.FILE_PROVIDER_PATHS"
                android:resource="@xml/file_paths" />
        </provider>
    </application>
</manifest>
`;

  const filePathsXml = `<?xml version="1.0" encoding="utf-8"?>
<paths xmlns:android="http://schemas.android.com/apk/res/android">
    <cache-path name="received_apks" path="received_apks/" />
</paths>
`;

  const stringsXml = `<resources>
    <string name="app_name">${appName.replace(/&/g, '&amp;').replace(/</g, '&lt;')}</string>
</resources>
`;

  const themesXml = `<resources>
    <style name="Theme.QuickApk" parent="android:Theme.DeviceDefault.Light.NoActionBar" />
</resources>
`;

  const helperKt = `package ${pkg}

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import java.io.File
import java.security.MessageDigest

data class ReceivedApkInfo(
    val file: File,
    val displayName: String,
    val sizeBytes: Long,
    val packageName: String?,
    val versionName: String?,
    val versionCode: Long?,
    val sha256: String?,
)

object ApkReceiverHelper {

    fun copyAndInspect(context: Context, uri: Uri, computeSha256: Boolean): ReceivedApkInfo {
        val displayName = resolveDisplayName(context, uri)
            .let { if (it.endsWith(".apk", ignoreCase = true)) it else "$it.apk" }

        val targetDir = File(context.cacheDir, "received_apks").apply { mkdirs() }
        val safeName = displayName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val destFile = File(targetDir, "\${System.currentTimeMillis()}_$safeName")

        context.contentResolver.openInputStream(uri)?.use { input ->
            destFile.outputStream().use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        } ?: error("Unable to open Quick Share stream for URI: $uri")

        val pm = context.packageManager
        val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(
                destFile.absolutePath,
                PackageManager.PackageInfoFlags.of(0L)
            )
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(destFile.absolutePath, 0)
        }

        val sha256 = if (computeSha256) computeFileSha256(destFile) else null

        return ReceivedApkInfo(
            file = destFile,
            displayName = displayName,
            sizeBytes = destFile.length(),
            packageName = pkgInfo?.packageName,
            versionName = pkgInfo?.versionName,
            versionCode = pkgInfo?.longVersionCode,
            sha256 = sha256,
        )
    }

    fun archiveToDownloads(context: Context, apkInfo: ReceivedApkInfo): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, apkInfo.displayName)
            put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
            put(
                MediaStore.Downloads.RELATIVE_PATH,
                "\${Environment.DIRECTORY_DOWNLOADS}/QuickAPK"
            )
        }
        val resolver = context.contentResolver
        val destUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: return null
        resolver.openOutputStream(destUri)?.use { out ->
            apkInfo.file.inputStream().use { input ->
                input.copyTo(out)
            }
        }
        return destUri
    }

    fun buildInstallIntent(context: Context, apkFile: File): Intent {
        val contentUri = FileProvider.getUriForFile(
            context,
            "\${context.packageName}.apkprovider",
            apkFile
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val name = cursor.getString(0)
                    if (!name.isNullOrBlank()) return name
                }
            }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "received.apk"
    }

    private fun computeFileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
`;

  const mainActivityKt = `package ${pkg}

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.IntentCompat
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val worker = Executors.newSingleThreadExecutor()
    private val receivedQueue = mutableListOf<ReceivedApkInfo>()

    private lateinit var statusView: TextView
    private lateinit var detailsView: TextView
    private lateinit var installButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(incoming: Intent?) {
        if (incoming == null) return
        val uris = extractApkUris(incoming)
        if (uris.isEmpty()) return

        statusView.text = "Receiving \${uris.size} APK file(s) from Quick Share..."
        worker.execute {
            val parsed = uris.mapNotNull { uri ->
                runCatching {
                    val info = ApkReceiverHelper.copyAndInspect(
                        context = this,
                        uri = uri,
                        computeSha256 = ${config.verifySha256}
                    )
                    ${
                      config.archiveToDownloads
                        ? 'ApkReceiverHelper.archiveToDownloads(this, info)'
                        : '// Archiving to Downloads disabled in generator config'
                    }
                    info
                }.getOrNull()
            }

            runOnUiThread {
                if (parsed.isEmpty()) {
                    statusView.text = "Could not read shared APK stream."
                    return@runOnUiThread
                }
                receivedQueue.addAll(0, parsed)
                val latest = parsed.first()
                renderApk(latest)
                ${
                  config.autoLaunchInstaller
                    ? 'launchInstaller(latest)'
                    : '// Tap "Install Package" to hand off to the Android Package Installer'
                }
            }
        }
    }

    private fun extractApkUris(incoming: Intent): List<Uri> {
        return when (incoming.action) {
            Intent.ACTION_VIEW -> listOfNotNull(incoming.data)
            Intent.ACTION_SEND -> listOfNotNull(
                IntentCompat.getParcelableExtra(incoming, Intent.EXTRA_STREAM, Uri::class.java)
            )
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(
                incoming,
                Intent.EXTRA_STREAM,
                Uri::class.java
            )?.filterNotNull().orEmpty()
            else -> emptyList()
        }
    }

    private fun renderApk(info: ReceivedApkInfo) {
        statusView.text = "Ready to install: \${info.displayName}"
        detailsView.text = buildString {
            appendLine("Package: \${info.packageName ?: "Unknown"}")
            appendLine("Version: \${info.versionName ?: "-"} (\${info.versionCode ?: 0})")
            appendLine("Size: \${info.sizeBytes / 1024} KB")
            if (info.sha256 != null) {
                appendLine("SHA-256: \${info.sha256}")
            }
            appendLine("Queue count: \${receivedQueue.size}")
        }
        installButton.isEnabled = true
        installButton.setOnClickListener { launchInstaller(info) }
    }

    private fun launchInstaller(info: ReceivedApkInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            Toast.makeText(
                this,
                "Enable 'Install unknown apps' for ${appName}, then return.",
                Toast.LENGTH_LONG
            ).show()
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:\$packageName")
            )
            startActivity(settingsIntent)
            return
        }
        startActivity(ApkReceiverHelper.buildInstallIntent(this, info.file))
    }

    private fun buildUi(): ScrollView {
        val pad = (24 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val title = TextView(this).apply {
            text = "${appName}"
            textSize = 22f
        }
        statusView = TextView(this).apply {
            text = "Waiting for an .apk from Quick Share (Android 13+)."
            textSize = 15f
            setPadding(0, pad / 2, 0, pad / 2)
        }
        detailsView = TextView(this).apply {
            text = "Send an .apk via Quick Share and tap Open or Share -> ${appName}."
            textSize = 13f
            setPadding(0, 0, 0, pad)
        }
        installButton = Button(this).apply {
            text = "Install Package"
            isEnabled = false
        }
        container.addView(title)
        container.addView(statusView)
        container.addView(detailsView)
        container.addView(installButton)

        // Handles Android 15+ enforced edge-to-edge system bar insets cleanly
        val root = ScrollView(this).apply { addView(container) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            root.setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        return root
    }
}
`;

  const agpVersion = targetSdk >= 35 ? '8.7.3' : '8.5.2';
  const kotlinVersion = targetSdk >= 35 ? '2.0.21' : '1.9.24';
  const coreKtxVersion = targetSdk >= 35 ? '1.15.0' : '1.13.1';

  const appGradleKts = `plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "${pkg}"
    compileSdk = ${targetSdk}

    defaultConfig {
        applicationId = "${pkg}"
        minSdk = 26
        targetSdk = ${targetSdk}
        versionCode = 1
        versionName = "1.0.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:${coreKtxVersion}")
}
`;

  const rootGradleKts = `plugins {
    id("com.android.application") version "${agpVersion}" apply false
    id("org.jetbrains.kotlin.android") version "${kotlinVersion}" apply false
}
`;

  const settingsGradleKts = `pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "${appName.replace(/[^a-zA-Z0-9_-]/g, '') || 'QuickApkReceiver'}"
include(":app")
`;

  const gradleProps = `org.gradle.jvmargs=-Xmx2048m -Dfile.encoding=UTF-8
android.useAndroidX=true
kotlin.code.style=official
`;

  const githubActionsApkYml = `name: Build Android APK

on:
  push:
    branches: [main]
  workflow_dispatch:

jobs:
  build-apk:
    runs-on: ubuntu-latest
    steps:
      - name: Checkout repository
        uses: actions/checkout@v4

      - name: Set up JDK 17
        uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: 17

      - name: Setup Gradle
        uses: gradle/actions/setup-gradle@v4
        with:
          gradle-version: '${targetSdk >= 35 ? '8.9' : '8.7'}'

      - name: Build Debug APK
        run: gradle assembleDebug

      - name: Upload APK Artifact
        uses: actions/upload-artifact@v4
        with:
          name: ${appName.replace(/[^a-zA-Z0-9_-]/g, '-').toLowerCase()}-debug-apk
          path: app/build/outputs/apk/debug/app-debug.apk
`;

  const readme = `# ${appName} (Android 13–16+ / Target API ${targetSdk})

Lightweight native Android app that receives \`.apk\` files sent via **Quick Share** on **Android 13, 14, 15, and newer**, forwarding them cleanly to the system Package Installer. Works 100% offline with zero internet permissions.

## Configured Capabilities
- Package ID: \`${pkg}\`
- Target / Compile SDK: ${androidReleaseLabel} (API ${targetSdk}), Min SDK: Android 8.0 (API 26) — runs on Android 13, 14, 15, and 16+
- Android 15+ edge-to-edge \`WindowInsets\` layout support included
- Handles \`ACTION_VIEW\` (.apk): ${config.handleActionView ? 'Enabled' : 'Disabled'}
- Handles \`ACTION_SEND\` (.apk): ${config.handleActionSend ? 'Enabled' : 'Disabled'}
- Handles \`ACTION_SEND_MULTIPLE\` (.apk): ${config.handleActionSendMultiple ? 'Enabled' : 'Disabled'}
- Computes SHA-256 checksum on arrival: ${config.verifySha256 ? 'Enabled' : 'Disabled'}
- Archives copy to \`Downloads/QuickAPK\`: ${config.archiveToDownloads ? 'Enabled' : 'Disabled'}
- Auto-launches Package Installer: ${config.autoLaunchInstaller ? 'Enabled' : 'Disabled'}

## Build via GitHub Actions (No Android Studio Required)
1. Push this project folder to a GitHub repository.
2. Open the **Actions** tab and run **Build Android APK** (or push to \`main\`).
3. Download \`app-debug.apk\` from the completed workflow **Artifacts** section and install it on your phone.

## Or Build Locally in Android Studio
1. Open this folder in **Android Studio** (Ladybug or newer recommended for API 35/36).
2. Connect your Android 13+ phone via USB Debugging or build a debug APK:
   \`\`\`bash
   ./gradlew assembleDebug
   adb install app/build/outputs/apk/debug/app-debug.apk
   \`\`\`
3. Send any \`.apk\` via **Quick Share** and tap the notification or open it from **Files → Downloads → Quick Share**, choosing **${appName}**.
4. On first install, approve **Allow from this source** when prompted by Android.
`;

  return [
    { path: 'app/src/main/AndroidManifest.xml', label: 'AndroidManifest.xml', language: 'xml', content: manifestXml },
    { path: `app/src/main/java/${pkgPath}/MainActivity.kt`, label: 'MainActivity.kt', language: 'kotlin', content: mainActivityKt },
    { path: `app/src/main/java/${pkgPath}/ApkReceiverHelper.kt`, label: 'ApkReceiverHelper.kt', language: 'kotlin', content: helperKt },
    { path: 'app/build.gradle.kts', label: 'app/build.gradle.kts', language: 'gradle', content: appGradleKts },
    { path: '.github/workflows/build-apk.yml', label: 'build-apk.yml', language: 'markdown', content: githubActionsApkYml },
    { path: 'app/src/main/res/xml/file_paths.xml', label: 'file_paths.xml', language: 'xml', content: filePathsXml },
    { path: 'build.gradle.kts', label: 'build.gradle.kts', language: 'gradle', content: rootGradleKts },
    { path: 'settings.gradle.kts', label: 'settings.gradle.kts', language: 'gradle', content: settingsGradleKts },
    { path: 'gradle.properties', label: 'gradle.properties', language: 'gradle', content: gradleProps },
    { path: 'app/src/main/res/values/strings.xml', label: 'strings.xml', language: 'xml', content: stringsXml },
    { path: 'app/src/main/res/values/themes.xml', label: 'themes.xml', language: 'xml', content: themesXml },
    { path: 'README.md', label: 'README.md', language: 'markdown', content: readme },
  ];
}

export async function downloadAndroid13ProjectZip(config: NativeAppConfig): Promise<void> {
  const files = generateAndroid13ProjectFiles(config);
  const zip = new JSZip();
  const folderName = (config.appName.trim() || 'QuickApkReceiver')
    .replace(/[^a-zA-Z0-9_-]/g, '-')
    .toLowerCase();

  for (const file of files) {
    zip.file(`${folderName}/${file.path}`, file.content);
  }

  const blob = await zip.generateAsync({ type: 'blob', compression: 'DEFLATE' });
  const url = URL.createObjectURL(blob);
  const anchor = document.createElement('a');
  anchor.href = url;
  anchor.download = `${folderName}-android-api${config.targetSdk}.zip`;
  document.body.appendChild(anchor);
  anchor.click();
  anchor.remove();
  URL.revokeObjectURL(url);
}
