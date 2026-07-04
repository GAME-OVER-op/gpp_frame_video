package com.gppfrc.video

import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.gppfrc.video.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.lifecycleScope
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var pickedUri: Uri? = null
    private var resultUri: Uri? = null

    private val pickVideo =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) {
                pickedUri = uri
                binding.fileName.text = uri.lastPathSegment ?: uri.toString()
                binding.startButton.isEnabled = true
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.pickButton.setOnClickListener {
            pickVideo.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
            )
        }

        binding.startButton.setOnClickListener { startProcessing() }

        binding.openButton.setOnClickListener {
            resultUri?.let { uri ->
                startActivity(Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "video/mp4")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                })
            }
        }

        binding.shareButton.setOnClickListener {
            resultUri?.let { uri ->
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                    type = "video/mp4"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }, getString(R.string.share_result)))
            }
        }
    }

    private fun currentMultiplier(): Int = when (binding.factorGroup.checkedRadioButtonId) {
        R.id.factor3 -> 3
        R.id.factor4 -> 4
        else -> 2
    }

    private fun startProcessing() {
        val input = pickedUri ?: run {
            Toast.makeText(this, R.string.no_video, Toast.LENGTH_SHORT).show()
            return
        }
        val multiplier = currentMultiplier()
        val motionStrength = (binding.strengthBar.progress / 100f).coerceIn(0f, 1f)

        setBusy(true)
        binding.status.text = getString(R.string.processing)
        binding.openButton.visibility = android.view.View.GONE
        binding.shareButton.visibility = android.view.View.GONE

        lifecycleScope.launch {
            val tempFile = File(cacheDir, "smooth_${System.currentTimeMillis()}.mp4")
            try {
                withContext(Dispatchers.Default) {
                    val interpolator = FrameInterpolator(
                        applicationContext,
                        FrameInterpolator.Params(
                            multiplier = multiplier,
                            motionStrength = motionStrength,
                        )
                    )
                    interpolator.process(input, tempFile.absolutePath) { fraction ->
                        runOnUiThread { binding.progress.progress = (fraction * 100).toInt() }
                    }
                }
                val saved = saveToGallery(tempFile)
                resultUri = saved
                binding.status.text = getString(R.string.done)
                binding.openButton.visibility = android.view.View.VISIBLE
                binding.shareButton.visibility = android.view.View.VISIBLE
            } catch (e: Exception) {
                binding.status.text = "Error: ${e.message}"
            } finally {
                tempFile.delete()
                setBusy(false)
            }
        }
    }

    private fun setBusy(busy: Boolean) {
        binding.progress.visibility = if (busy) android.view.View.VISIBLE else android.view.View.GONE
        binding.progress.progress = 0
        binding.pickButton.isEnabled = !busy
        binding.startButton.isEnabled = !busy && pickedUri != null
        binding.factorGroup.isEnabled = !busy
    }

    /**
     * Saves the processed file into the shared Movies collection so it shows up
     * in the gallery, and returns a shareable content Uri.
     */
    private fun saveToGallery(file: File): Uri {
        val name = "GPP_FRC_${System.currentTimeMillis()}.mp4"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/GPP FRC Video")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val resolver = contentResolver
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("cannot create MediaStore entry")
            resolver.openOutputStream(uri).use { out ->
                file.inputStream().use { it.copyTo(out!!) }
            }
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return uri
        } else {
            val outDir = File(getExternalFilesDir(android.os.Environment.DIRECTORY_MOVIES), "")
            outDir.mkdirs()
            val outFile = File(outDir, name)
            file.copyTo(outFile, overwrite = true)
            return FileProvider.getUriForFile(this, "$packageName.fileprovider", outFile)
        }
    }
}
