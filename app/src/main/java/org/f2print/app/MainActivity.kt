package org.f2print.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.roundToInt

private const val PICK_IMAGE = 1
private const val PICK_TABLE = 2
private val SERIAL_PORT: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

private class Page(val black: BooleanArray, val height: Int)

class MainActivity : Activity() {
    private lateinit var printers: Spinner
    private lateinit var rotate: CheckBox
    private lateinit var gammaLabel: TextView
    private lateinit var gammaBar: SeekBar
    private lateinit var preview: ImageView
    private lateinit var status: TextView
    private lateinit var tableButton: Button
    private lateinit var printButton: Button

    private var devices: List<BluetoothDevice> = emptyList()
    private var image: Uri? = null
    private var page: Page? = null
    private var renderNumber = 0
    private var printing = false

    private val tableFile get() = File(filesDir, "sbox.json")
    private val gamma get() = 1f + gammaBar.progress / 10f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        fun <T : View> add(view: T): T = view.also { column.addView(it) }
        fun button(label: String, action: () -> Unit) = add(Button(this).apply {
            text = label
            setOnClickListener { action() }
        })

        tableButton = button("Import table (sbox.json)") { pick("*/*", PICK_TABLE) }
        printers = add(Spinner(this))
        button("Choose picture") { pick("image/*", PICK_IMAGE) }
        rotate = add(CheckBox(this).apply {
            text = "Rotate 90°"
            setOnCheckedChangeListener { _, _ -> render() }
        })
        gammaLabel = add(TextView(this))
        gammaBar = add(SeekBar(this).apply { max = 20; progress = 6 })
        printButton = button("Print") { print() }
        status = add(TextView(this))
        preview = add(ImageView(this).apply { adjustViewBounds = true })
        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            addView(column)
        })

        gammaLabel.text = "Gamma %.1f (higher = lighter)".format(gamma)
        gammaBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                gammaLabel.text = "Gamma %.1f (higher = lighter)".format(gamma)
            }
            override fun onStartTrackingTouch(bar: SeekBar) {}
            override fun onStopTrackingTouch(bar: SeekBar) = render()
        })
        printers.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>, v: View?, position: Int, id: Long) {}
            override fun onNothingSelected(p: AdapterView<*>) {}
        }

        if (!mayUseBluetooth()) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 0)
        }
        updateButtons()
    }

    override fun onResume() {
        super.onResume()
        listPrinters()
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<out String>, results: IntArray) =
        listPrinters()

    private fun mayUseBluetooth() = Build.VERSION.SDK_INT < 31 ||
        checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    /** Lists paired devices, FlashToy first. The _BLE twin does not speak this protocol. */
    @SuppressLint("MissingPermission")
    private fun listPrinters() {
        val adapter = getSystemService(BluetoothManager::class.java).adapter
        val previous = devices.getOrNull(printers.selectedItemPosition)
        devices = if (adapter == null || !mayUseBluetooth()) emptyList() else
            adapter.bondedDevices
                .filter { it.name?.endsWith("_BLE") != true }
                .sortedBy { if (it.name?.startsWith("FlashToy") == true) 0 else 1 }
        val names = devices.map { "${it.name} (${it.address})" }
        printers.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
        printers.setSelection(max(0, devices.indexOf(previous)))
        if (!mayUseBluetooth()) status.text = "Allow Nearby devices for this app in Android settings."
        else if (devices.isEmpty()) status.text = "Turn Bluetooth on and pair the printer in Android settings."
        updateButtons()
    }

    private fun updateButtons() {
        tableButton.visibility = if (tableFile.exists()) View.GONE else View.VISIBLE
        printButton.isEnabled = !printing && page != null && devices.isNotEmpty() && tableFile.exists()
    }

    private fun pick(type: String, request: Int) {
        val intent = Intent(Intent.ACTION_GET_CONTENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(type)
        startActivityForResult(intent, request)
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (result != RESULT_OK) return
        if (request == PICK_IMAGE) {
            image = uri
            render()
        } else if (request == PICK_TABLE) {
            try {
                val text = contentResolver.openInputStream(uri)!!.use { it.reader().readText() }
                F2Core.parseTable(text)
                tableFile.writeText(text)
                status.text = "Table imported."
            } catch (e: Exception) {
                status.text = "Could not import the table: ${e.message}"
            }
            updateButtons()
        }
    }

    /** Decodes, rotates, scales and dithers off the main thread. */
    private fun render() {
        val uri = image ?: return
        val turn = rotate.isChecked
        val g = gamma
        val number = ++renderNumber
        page = null
        updateButtons()
        status.text = "Preparing preview…"
        thread {
            try {
                var bitmap = ImageDecoder.decodeBitmap(
                    ImageDecoder.createSource(contentResolver, uri)
                ) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    // Large photos are shrunk while decoding to save memory.
                    val shortSide = minOf(info.size.width, info.size.height)
                    decoder.setTargetSampleSize(max(1, shortSide / F2Core.WIDTH))
                }
                if (turn) {
                    val matrix = Matrix().apply { postRotate(-90f) }
                    bitmap = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
                }
                val width = F2Core.WIDTH
                val height = max(1, (bitmap.height.toFloat() * width / bitmap.width).roundToInt())
                require(height <= F2Core.MAX_HEIGHT) { "Picture too long, try rotating it" }
                val scaled = Bitmap.createScaledBitmap(bitmap, width, height, true)
                val flat = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                Canvas(flat).apply {
                    drawColor(Color.WHITE)
                    drawBitmap(scaled, 0f, 0f, null)
                }
                val pixels = IntArray(width * height)
                flat.getPixels(pixels, 0, width, 0, 0, width, height)
                val gray = IntArray(pixels.size) {
                    val p = pixels[it]
                    (Color.red(p) * 299 + Color.green(p) * 587 + Color.blue(p) * 114) / 1000
                }
                val black = F2Core.dither(gray, width, height, g)
                val shown = IntArray(black.size) { if (black[it]) Color.BLACK else Color.WHITE }
                val result = Bitmap.createBitmap(shown, width, height, Bitmap.Config.ARGB_8888)
                runOnUiThread {
                    if (number != renderNumber) return@runOnUiThread
                    page = Page(black, height)
                    preview.setImageBitmap(result)
                    status.text = "Ready: $width x $height dots"
                    updateButtons()
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    if (number == renderNumber) status.text = "Cannot open the picture: ${e.message}"
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun print() {
        val current = page ?: return
        val device = devices.getOrNull(printers.selectedItemPosition) ?: return
        printing = true
        updateButtons()
        status.text = "Printing…"
        thread {
            val message = try {
                val table = F2Core.parseTable(tableFile.readText())
                send(device, F2Core.job(current.black, F2Core.WIDTH, current.height, table))
            } catch (e: Exception) {
                "Printing failed: ${e.message}"
            }
            runOnUiThread {
                printing = false
                status.text = message
                updateButtons()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun send(device: BluetoothDevice, job: ByteArray): String {
        device.createRfcommSocketToServiceRecord(SERIAL_PORT).use { socket ->
            socket.connect()
            val out = socket.outputStream
            val input = socket.inputStream
            try {
                for (start in job.indices step 256) {
                    out.write(job, start, minOf(256, job.size - start))
                    out.flush()
                    Thread.sleep(20)
                }
            } finally {
                // Always close the job, or the printer can stop accepting data.
                out.write(F2Core.STOP)
                out.flush()
            }
            // Keep the link open until the printer confirms (0xAA), or closing may cut the print.
            val deadline = System.currentTimeMillis() + 30_000
            while (System.currentTimeMillis() < deadline) {
                while (input.available() > 0) {
                    val byte = input.read()
                    if (byte < 0) throw IOException("Connection closed")
                    if (byte == 0xAA) return "Printed."
                }
                Thread.sleep(100)
            }
            return "Sent, but the printer did not confirm."
        }
    }
}
