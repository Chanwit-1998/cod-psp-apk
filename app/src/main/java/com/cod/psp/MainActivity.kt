package com.cod.psp

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.File
import java.io.FileOutputStream
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

class MainActivity : AppCompatActivity() {

    companion object {
        init {
            System.loadLibrary("codpsp")
        }
        private const val TARGET_ISO =
            "/storage/emulated/0/PSP/GAME/Call of Duty - Roads to Victory (USA) (En,Ja,Fr,De,Es,It).iso"
    }

    private external fun nativeInit(corePath: String, systemDir: String, saveDir: String): Boolean
    private external fun nativeLoadGame(isoPath: String): Boolean
    private external fun nativeOnSurfaceCreated()
    private external fun nativeOnSurfaceChanged(w: Int, h: Int)
    private external fun nativeStepFrame()
    private external fun nativeSetInput(mask: Int, lx: Int, ly: Int, rx: Int, ry: Int)
    private external fun nativeDestroy()

    private lateinit var rootLayout: FrameLayout
    private var glView: GLSurfaceView? = null
    private var audioTrack: AudioTrack? = null
    private var gameLoaded = false

    private val manageStorageLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            checkAndStartGame()
        }

    private val legacyPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            checkAndStartGame()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hideSystemBars()

        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        setContentView(rootLayout)
        checkAndStartGame()
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun hasStoragePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:$packageName")
            }
            manageStorageLauncher.launch(intent)
        } else {
            legacyPermLauncher.launch(
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                )
            )
        }
    }

    private fun findIsoPath(): String? {
        val exact = File(TARGET_ISO)
        if (exact.exists() && exact.isFile) return exact.absolutePath
        val dir = File("/storage/emulated/0/PSP/GAME")
        if (dir.exists() && dir.isDirectory) {
            val firstIso = dir.listFiles()?.firstOrNull {
                it.isFile && (it.name.endsWith(".iso", true) || it.name.endsWith(".cso", true))
            }
            if (firstIso != null) return firstIso.absolutePath
        }
        return null
    }

    private fun showStatus(msg: String) {
        rootLayout.removeAllViews()
        val tv = TextView(this).apply {
            text = msg
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
        }
        rootLayout.addView(tv)
    }

    private fun checkAndStartGame() {
        if (gameLoaded) return
        if (!hasStoragePermission()) {
            showStatus("กรุณาอนุญาตสิทธิ์เข้าถึงไฟล์เพื่ออ่านเกมใน /PSP/GAME/")
            requestStoragePermission()
            return
        }

        val isoPath = findIsoPath()
        if (isoPath == null) {
            showStatus("ไม่พบไฟล์เกม:\n$TARGET_ISO")
            return
        }

        showStatus("กำลังเตรียมระบบและเปิดเกม...")
        copyAssetsFolder("system", File(filesDir, "system"))

        val systemDir = File(filesDir, "system").apply { mkdirs() }.absolutePath
        val saveDir = File(filesDir, "saves").apply { mkdirs() }.absolutePath
        val corePath = "${applicationInfo.nativeLibraryDir}/libppsspp_libretro_android.so"

        if (!nativeInit(corePath, systemDir, saveDir)) {
            showStatus("โหลด PPSSPP Core ไม่สำเร็จ: $corePath")
            return
        }
        if (!nativeLoadGame(isoPath)) {
            showStatus("เปิดไฟล์ ISO ไม่สำเร็จ:\n$isoPath")
            return
        }

        gameLoaded = true
        setupAudio()
        setupGameViews()
    }

    private fun setupAudio() {
        val sampleRate = 44100
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        audioTrack?.play()
    }

    fun onAudioSamples(samples: ShortArray, count: Int) {
        audioTrack?.write(samples, 0, count, AudioTrack.WRITE_NON_BLOCKING)
    }

    private fun setupGameViews() {
        rootLayout.removeAllViews()

        val gl = GLSurfaceView(this).apply {
            setEGLContextClientVersion(3)
            preserveEGLContextOnPause = true
            setRenderer(object : GLSurfaceView.Renderer {
                override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
                    nativeOnSurfaceCreated()
                }
                override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
                    nativeOnSurfaceChanged(width, height)
                }
                override fun onDrawFrame(gl: GL10?) {
                    nativeStepFrame()
                }
            })
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        }

        val overlay = TouchOverlayView(this).apply {
            onInputChanged = { mask, lx, ly, rx, ry ->
                nativeSetInput(mask, lx, ly, rx, ry)
            }
        }

        glView = gl
        rootLayout.addView(gl)
        rootLayout.addView(overlay)
    }

    private fun copyAssetsFolder(assetPath: String, outDir: File) {
        val marker = File(outDir, ".copied_ok")
        if (marker.exists()) return
        outDir.mkdirs()
        copyAssetsRecursive(assetPath, outDir)
        marker.createNewFile()
    }

    private fun copyAssetsRecursive(assetPath: String, outDir: File) {
        val list = assets.list(assetPath) ?: return
        if (list.isEmpty()) {
            assets.open(assetPath).use { input ->
                FileOutputStream(outDir).use { output ->
                    input.copyTo(output)
                }
            }
        } else {
            outDir.mkdirs()
            for (item in list) {
                copyAssetsRecursive("$assetPath/$item", File(outDir, item))
            }
        }
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        glView?.onResume()
        audioTrack?.play()
    }

    override fun onPause() {
        super.onPause()
        glView?.onPause()
        audioTrack?.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        audioTrack?.release()
        audioTrack = null
        if (gameLoaded) {
            nativeDestroy()
            gameLoaded = false
        }
    }
}
