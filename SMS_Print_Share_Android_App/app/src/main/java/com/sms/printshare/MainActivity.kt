package com.sms.printshare

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException

class MainActivity : AppCompatActivity() {

    private val client = OkHttpClient()
    private var selectedUri: Uri? = null
    private var selectedFileName: String = "shared_file"
    private var sessionCookie: String? = null
    private val printerIds = mutableListOf<String>()
    private val printerLabels = mutableListOf<String>()

    private lateinit var tvSharedFile: TextView
    private lateinit var tvStatus: TextView
    private lateinit var spinnerPrinters: Spinner
    private lateinit var etCopies: EditText
    private lateinit var etServerUrl: EditText
    private lateinit var etUsername: EditText
    private lateinit var etPassword: EditText

    private val pickFileLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) {
            setSelectedFile(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvSharedFile = findViewById(R.id.tvSharedFile)
        tvStatus = findViewById(R.id.tvStatus)
        spinnerPrinters = findViewById(R.id.spinnerPrinters)
        etCopies = findViewById(R.id.etCopies)
        etServerUrl = findViewById(R.id.etServerUrl)
        etUsername = findViewById(R.id.etUsername)
        etPassword = findViewById(R.id.etPassword)

        val prefs = getSharedPreferences("sms_print_prefs", MODE_PRIVATE)
        etServerUrl.setText(prefs.getString("server_url", "http://10.0.0.93:8080"))
        etUsername.setText(prefs.getString("username", "staff"))
        etPassword.setText(prefs.getString("password", "staff123"))

        findViewById<Button>(R.id.btnPickFile).setOnClickListener {
            pickFileLauncher.launch("*/*")
        }

        findViewById<Button>(R.id.btnSaveConnect).setOnClickListener {
            prefs.edit()
                .putString("server_url", etServerUrl.text.toString().trim().trimEnd('/'))
                .putString("username", etUsername.text.toString().trim())
                .putString("password", etPassword.text.toString())
                .apply()
            loginAndLoadPrinters()
        }

        findViewById<Button>(R.id.btnPrintNow).setOnClickListener {
            sendPrintJob()
        }

        handleIncomingShareIntent(intent)
        loginAndLoadPrinters()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingShareIntent(intent)
    }

    private fun handleIncomingShareIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND) {
            val streamUri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            if (streamUri != null) {
                setSelectedFile(streamUri)
            }
        }
    }

    private fun setSelectedFile(uri: Uri) {
        selectedUri = uri
        selectedFileName = queryDisplayName(uri)
        tvSharedFile.text = "Ready to Print: $selectedFileName"
    }

    private fun queryDisplayName(uri: Uri): String {
        var name = "document"
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) {
                name = cursor.getString(idx) ?: "document"
            }
        }
        return name
    }

    private fun loginAndLoadPrinters() {
        val baseUrl = etServerUrl.text.toString().trim().trimEnd('/')
        val user = etUsername.text.toString().trim()
        val pass = etPassword.text.toString()

        tvStatus.text = "Connecting to $baseUrl..."
        val bodyJson = JSONObject().put("username", user).put("password", pass).toString()
        val req = Request.Builder()
            .url("$baseUrl/api/auth/login")
            .post(bodyJson.toRequestBody("application/json".toMediaTypeOrNull()))
            .build()

        client.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread { tvStatus.text = "Connection failed: ${e.message}" }
            }

            override fun onResponse(call: Call, response: Response) {
                if (!response.isSuccessful) {
                    runOnUiThread { tvStatus.text = "Login failed (${response.code}). Check staff credentials in Admin." }
                    return
                }
                val setCookie = response.headers("Set-Cookie").firstOrNull { it.startsWith("session_token=") }
                sessionCookie = setCookie?.substringAfter("session_token=")?.substringBefore(";")

                val prnReq = Request.Builder()
                    .url("$baseUrl/api/printers?saved_only=true")
                    .apply { sessionCookie?.let { addHeader("Cookie", "session_token=$it") } }
                    .get()
                    .build()

                client.newCall(prnReq).enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        runOnUiThread { tvStatus.text = "Could not load printers: ${e.message}" }
                    }

                    override fun onResponse(call: Call, prnResp: Response) {
                        val txt = prnResp.body?.string() ?: "{}"
                        val arr = JSONObject(txt).optJSONArray("printers")
                        printerIds.clear()
                        printerLabels.clear()
                        if (arr != null) {
                            for (i in 0 until arr.length()) {
                                val obj = arr.getJSONObject(i)
                                printerIds.add(obj.optString("id"))
                                printerLabels.add("${obj.optString("display_name")} (${obj.optString("status")})")
                            }
                        }
                        runOnUiThread {
                            val adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, printerLabels)
                            spinnerPrinters.adapter = adapter
                            tvStatus.text = "Connected as $user • ${printerLabels.size} printer(s) ready"
                        }
                    }
                })
            }
        })
    }

    private fun sendPrintJob() {
        val uri = selectedUri
        if (uri == null) {
            Toast.makeText(this, "Please pick or share an image/PDF first", Toast.LENGTH_SHORT).show()
            return
        }
        if (printerIds.isEmpty()) {
            Toast.makeText(this, "No printer available yet", Toast.LENGTH_SHORT).show()
            return
        }
        val baseUrl = etServerUrl.text.toString().trim().trimEnd('/')
        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
        if (bytes == null || bytes.isEmpty()) {
            Toast.makeText(this, "Could not read file", Toast.LENGTH_SHORT).show()
            return
        }

        val printerId = printerIds[spinnerPrinters.selectedItemPosition.coerceAtLeast(0)]
        val copies = etCopies.text.toString().toIntOrNull()?.coerceIn(1, 99) ?: 1

        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("printer_id", printerId)
            .addFormDataPart("copies", copies.toString())
            .addFormDataPart("paper_size", "A4")
            .addFormDataPart("orientation", "Portrait")
            .addFormDataPart("color_mode", "Color")
            .addFormDataPart("file", selectedFileName, bytes.toRequestBody("application/octet-stream".toMediaTypeOrNull()))
            .build()

        val req = Request.Builder()
            .url("$baseUrl/api/print")
            .apply { sessionCookie?.let { addHeader("Cookie", "session_token=$it") } }
            .post(multipart)
            .build()

        tvStatus.text = "Sending print job..."
        client.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread { tvStatus.text = "Print error: ${e.message}" }
            }

            override fun onResponse(call: Call, response: Response) {
                val msg = if (response.isSuccessful) "Sent to printer! ($selectedFileName)" else "Print rejected (${response.code})"
                runOnUiThread {
                    tvStatus.text = msg
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
        })
    }
}
