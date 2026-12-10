package com.tools.simplecalculator.ui.qr

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.tools.simplecalculator.R
import com.tools.simplecalculator.databinding.ActivityQrBinding
import com.tools.simplecalculator.ui.base.EdgeToEdge
import java.io.File
import java.io.FileOutputStream

/**
 * 赞赏码大图页。
 *
 * 两个诉求：点一下放大（看得清）、长按保存（存得下来）。
 * 收款码是公开信息，所以这里**不加 FLAG_SECURE** —— 加了就截不了图、存不了图，
 * 也就违背了"打赏"这个功能本身的目的。
 */
class QrActivity : AppCompatActivity() {

    private lateinit var binding: ActivityQrBinding
    private var bitmap: Bitmap? = null
    private var pendingSave = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) doSave() else toast(R.string.qr_save_no_perm)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityQrBinding.inflate(layoutInflater)
        setContentView(binding.root)
        EdgeToEdge.pad(binding.root)

        val resId = intent.getIntExtra(EXTRA_RES, 0)
        if (resId == 0) {
            finish()
            return
        }

        bitmap = runCatching {
            BitmapFactory.decodeResource(resources, resId)
        }.getOrNull()

        binding.image.setImageBitmap(bitmap)
        binding.image.setOnLongClickListener {
            save()
            true
        }
        // 吃掉点击，避免"点图看一眼"直接退出页面
        binding.image.setOnClickListener { }
        binding.root.setOnClickListener { finish() }
        binding.btnClose.setOnClickListener { finish() }
    }

    private fun save() {
        if (bitmap == null) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingSave = true
            permissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        doSave()
    }

    private fun doSave() {
        val bmp = bitmap ?: return
        val ok = runCatching { writeToGallery(bmp) }.getOrDefault(false)
        toast(if (ok) R.string.qr_saved else R.string.qr_save_failed)
    }

    private fun writeToGallery(bmp: Bitmap): Boolean {
        val name = "qr_" + System.currentTimeMillis() + ".png"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_PICTURES + "/" + getString(R.string.app_name)
                )
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
            ) ?: return false
            contentResolver.openOutputStream(uri)?.use {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
            } ?: return false
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            return true
        }

        // API 26~28：直接写公共 Pictures 目录，再插一条 MediaStore 记录让相册能扫到
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
            getString(R.string.app_name)
        ).apply { mkdirs() }
        val file = File(dir, name)
        FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DATA, file.absolutePath)
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
        }
        contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        return file.isFile
    }

    override fun onDestroy() {
        super.onDestroy()
        bitmap?.recycle()
        bitmap = null
        binding.image.setImageDrawable(null)
    }

    private fun toast(resId: Int) {
        Toast.makeText(this, resId, Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val EXTRA_RES = "res"
    }
}
