package com.zyron.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var logText: TextView
    private lateinit var keyInput: EditText
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null

    private val prefs by lazy { getSharedPreferences("zyron", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        logText = findViewById(R.id.logText)
        keyInput = findViewById(R.id.keyInput)
        tts = TextToSpeech(this, this)

        findViewById<Button>(R.id.saveKeyButton).setOnClickListener {
            val key = keyInput.text.toString().trim()
            if (key.isNotEmpty()) {
                prefs.edit().putString("key", key).apply()
                keyInput.setText("")
                Toast.makeText(this, "चाबी सेव हो गई", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<Button>(R.id.accessButton).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        findViewById<Button>(R.id.micButton).setOnClickListener { startListening() }

        ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 1)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale("hi", "IN")
        }
    }

    private fun log(text: String) {
        runOnUiThread { logText.append(text + "\n\n") }
    }

    private fun say(text: String) {
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "zyron")
    }

    private fun startListening() {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Toast.makeText(this, "माइक की अनुमति दीजिए", Toast.LENGTH_SHORT).show()
            return
        }
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull() ?: return
                log("आपने कहा: $text")
                askGemini(text)
            }
            override fun onError(error: Int) { log("सुनने में दिक्कत, दोबारा बोलिए") }
            override fun onReadyForSpeech(params: Bundle?) { log("सुन रहा हूँ...") }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
        }
        recognizer?.startListening(intent)
    }

    private fun askGemini(userText: String) {
        val key = prefs.getString("key", null)
        if (key == null) {
            log("पहले Gemini की चाबी सेव कीजिए")
            return
        }
        thread {
            try {
                val prompt = """
तुम Zyron हो, एक हिंदी वॉइस असिस्टेंट जो फोन कंट्रोल करता है।
यूज़र का आदेश: "$userText"
सिर्फ एक JSON दो, और कुछ नहीं। फॉर्मैट:
{"action":"open_app","app":"ऐप का नाम","say":"छोटा हिंदी जवाब"}
{"action":"tap_text","text":"स्क्रीन पर दिखने वाला शब्द","say":"..."}
{"action":"type_text","text":"जो लिखना है","say":"..."}
{"action":"back","say":"..."}
{"action":"home","say":"..."}
{"action":"scroll_down","say":"..."}
{"action":"chat","say":"सिर्फ बातचीत का जवाब"}
""".trimIndent()

                val body = JSONObject().put(
                    "contents",
                    JSONArray().put(
                        JSONObject().put(
                            "parts",
                            JSONArray().put(JSONObject().put("text", prompt))
                        )
                    )
                ).put(
                    "generationConfig",
                    JSONObject().put("responseMimeType", "application/json")
                )

                val url = URL(
                    "https://generativelanguage.googleapis.com/v1beta/models/gemini-flash-latest:generateContent?key=$key"
                )
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toString().toByteArray()) }

                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val response = stream.bufferedReader().readText()
                if (code !in 200..299) {
                    log("Gemini की दिक्कत ($code)")
                    return@thread
                }

                val reply = JSONObject(response)
                    .getJSONArray("candidates").getJSONObject(0)
                    .getJSONObject("content").getJSONArray("parts")
                    .getJSONObject(0).getString("text")

                runOnUiThread { handleCommand(JSONObject(reply)) }
            } catch (e: Exception) {
                log("गड़बड़: ${e.message}")
            }
        }
    }

    private fun handleCommand(cmd: JSONObject) {
        val speech = cmd.optString("say", "")
        if (speech.isNotEmpty()) {
            log("Zyron: $speech")
            say(speech)
        }
        when (cmd.optString("action")) {
            "open_app" -> openApp(cmd.optString("app"))
            "tap_text" -> ZyronAccessibilityService.instance?.tapText(cmd.optString("text"))
                ?: log("Accessibility चालू नहीं है")
            "type_text" -> ZyronAccessibilityService.instance?.typeText(cmd.optString("text"))
                ?: log("Accessibility चालू नहीं है")
            "back" -> ZyronAccessibilityService.instance?.goBack()
            "home" -> ZyronAccessibilityService.instance?.goHome()
            "scroll_down" -> ZyronAccessibilityService.instance?.scrollDown()
        }
    }

    private fun openApp(name: String) {
        val pm = packageManager
        val wanted = name.lowercase().trim()
        val apps = pm.getInstalledApplications(0)
        val match = apps.firstOrNull {
            val label = pm.getApplicationLabel(it).toString().lowercase()
            label == wanted || label.contains(wanted) || wanted.contains(label)
        }
        val launch = match?.let { pm.getLaunchIntentForPackage(it.packageName) }
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(launch)
        } else {
            log("ऐप नहीं मिला: $name")
        }
    }

    override fun onDestroy() {
        recognizer?.destroy()
        tts?.shutdown()
        super.onDestroy()
    }
}
