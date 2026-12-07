package com.automontage.pro

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var ivVideoThumb: ImageView
    private lateinit var tvSelectedVideoName: TextView
    private lateinit var tvVideoSpecs: TextView
    private lateinit var switchAutoJumpCut: Switch
    private lateinit var tvJumpCutSavings: TextView
    private lateinit var switchNoiseReduction: Switch
    private lateinit var switchCathedralReverb: Switch
    private lateinit var etHookTitle: EditText
    private lateinit var spinnerImageLayoutMode: Spinner
    private lateinit var tvNoImagesHint: TextView
    private lateinit var switchCaptions: Switch
    private lateinit var spinnerCaptionStyle: Spinner
    private lateinit var switchSmartHighlight: Switch
    private lateinit var tvVoiceSegmentsStatus: TextView
    private lateinit var etCaptionScript: EditText
    private lateinit var spinnerZoomMode: Spinner
    private lateinit var spinnerTransition: Spinner
    private lateinit var spinnerSfx: Spinner
    private lateinit var progressRender: ProgressBar
    private lateinit var tvRenderStatus: TextView
    private lateinit var btnExportVideo: Button

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var selectedVideoUri: Uri? = null
    private var videoDurationMs: Long = 10_000L
    private var videoWidth: Int = 1080
    private var videoHeight: Int = 1920
    private var detectedSpeechIntervals: List<Pair<Long, Long>> = emptyList()
    private var computedJumpCutClips: List<JumpCutClip> = emptyList()
    private var selectedHook: HookType = HookType.THUNDER
    private var speechRecognizer: SpeechRecognizer? = null

    private val overlayImageItems = mutableListOf<OverlayImageItem>()
    private lateinit var overlayImagesAdapter: OverlayImagesAdapter

    private val pickVideoLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null) {
                onVideoSelected(uri)
            }
        }

    private val pickOverlayImageLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null) {
                onOverlayImageAdded(uri)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        requestAppPermissions()
        setupHooksGrid()
        setupOverlayImagesList()
        setupSpinners()
        setupActions()
    }

    private fun bindViews() {
        ivVideoThumb = findViewById(R.id.ivVideoThumb)
        tvSelectedVideoName = findViewById(R.id.tvSelectedVideoName)
        tvVideoSpecs = findViewById(R.id.tvVideoSpecs)
        switchAutoJumpCut = findViewById(R.id.switchAutoJumpCut)
        tvJumpCutSavings = findViewById(R.id.tvJumpCutSavings)
        switchNoiseReduction = findViewById(R.id.switchNoiseReduction)
        switchCathedralReverb = findViewById(R.id.switchCathedralReverb)
        etHookTitle = findViewById(R.id.etHookTitle)
        spinnerImageLayoutMode = findViewById(R.id.spinnerImageLayoutMode)
        tvNoImagesHint = findViewById(R.id.tvNoImagesHint)
        switchCaptions = findViewById(R.id.switchCaptions)
        spinnerCaptionStyle = findViewById(R.id.spinnerCaptionStyle)
        switchSmartHighlight = findViewById(R.id.switchSmartHighlight)
        tvVoiceSegmentsStatus = findViewById(R.id.tvVoiceSegmentsStatus)
        etCaptionScript = findViewById(R.id.etCaptionScript)
        spinnerZoomMode = findViewById(R.id.spinnerZoomMode)
        spinnerTransition = findViewById(R.id.spinnerTransition)
        spinnerSfx = findViewById(R.id.spinnerSfx)
        progressRender = findViewById(R.id.progressRender)
        tvRenderStatus = findViewById(R.id.tvRenderStatus)
        btnExportVideo = findViewById(R.id.btnExportVideo)
    }

    private fun requestAppPermissions() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VIDEO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.READ_MEDIA_VIDEO)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.READ_MEDIA_IMAGES)
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 301)
        }
    }

    private fun setupHooksGrid() {
        val recycler = findViewById<RecyclerView>(R.id.recyclerHooks)
        recycler.layoutManager = GridLayoutManager(this, 2)
        val adapter = HooksAdapter(HookType.entries.toList(), selectedHook) { chosen ->
            selectedHook = chosen
            Toast.makeText(this, "تم اختيار: ${chosen.titleAr}", Toast.LENGTH_SHORT).show()
        }
        recycler.adapter = adapter
    }

    private fun setupOverlayImagesList() {
        val recycler = findViewById<RecyclerView>(R.id.recyclerOverlayImages)
        recycler.layoutManager = LinearLayoutManager(this)
        overlayImagesAdapter = OverlayImagesAdapter(overlayImageItems) {
            tvNoImagesHint.visibility = if (overlayImageItems.isEmpty()) View.VISIBLE else View.GONE
        }
        recycler.adapter = overlayImagesAdapter
    }

    private fun setupSpinners() {
        val imageLayoutOptions = listOf(
            "بطاقة شرح علوية احترافية (خلفية ضبابية بدون حواف سوداء)",
            "عرض كامل بملء الشاشة مع خلفية ضبابية (Full B-Roll)",
            "بطاقة جانبية عائمة في الزاوية العلوية (Corner Card)"
        )
        spinnerImageLayoutMode.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            imageLayoutOptions
        )

        val captionStyleOptions = listOf(
            "كاريوكي نيون متحرك كلمة بكلمة (CapCut Pro Pop)",
            "شريط سينمائي داكن مع تلوين الكلمات (Cinema Pill)",
            "نص عريض بظل ثقيل بدون خلفية (Clean Bold Shadow)"
        )
        spinnerCaptionStyle.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            captionStyleOptions
        )

        val zoomOptions = listOf(
            "زوم إن وأوت تلقائي متناوب (Zoom In & Out)",
            "زوم إن سينمائي تدريجي (Smooth Zoom In)",
            "زوم أوت تدريجي (Smooth Zoom Out)",
            "بدون حركة زوم (ثابت 1.0x)"
        )
        spinnerZoomMode.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            zoomOptions
        )

        val transitionOptions = listOf(
            "انتقال وميض وزوم خاطف (Flash & Punch)",
            "انتقال جليتش رقمي (Cyber Glitch Cut)",
            "انتقال ستارة سينمائية (Cinema Wipe)",
            "انتقال تلاشي ناعم (Smooth Fade)"
        )
        spinnerTransition.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            transitionOptions
        )

        val sfxOptions = listOf(
            "صوت هووش سينمائي سريع (Whoosh SFX)",
            "صوت ضربة باس قوية (Bass Impact SFX)",
            "صوت شرارة جليتش رقمية (Glitch Zap SFX)",
            "صوت بوب خفيف للانتقالات (Pop Chime SFX)",
            "بدون مؤثرات صوتية (صامت)"
        )
        spinnerSfx.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            sfxOptions
        )
    }

    private fun setupActions() {
        findViewById<Button>(R.id.btnPickVideo).setOnClickListener {
            pickVideoLauncher.launch("video/*")
        }

        findViewById<Button>(R.id.btnPreviewAudioFx).setOnClickListener {
            SoundFxGenerator.previewVocalDspDemo(
                context = this,
                noiseReductionEnabled = switchNoiseReduction.isChecked,
                cathedralReverbEnabled = switchCathedralReverb.isChecked
            )
            Toast.makeText(this, "🎧 جاري تشغيل عينة الصوت بالفلتر المحدد", Toast.LENGTH_SHORT).show()
        }

        switchCathedralReverb.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                spinnerSfx.setSelection(4)
                Toast.makeText(
                    this,
                    "🕌 تم تفعيل ريفرب الكنيسة وكتم المؤثرات الجانبية لتناسب القرآن والإنشاد",
                    Toast.LENGTH_SHORT
                ).show()
            }
            recalculateJumpCuts()
        }

        findViewById<Button>(R.id.btnSuggestHooks).setOnClickListener {
            showAiHookSuggestionsDialog()
        }

        findViewById<Button>(R.id.btnAddOverlayImage).setOnClickListener {
            pickOverlayImageLauncher.launch("image/*")
        }

        findViewById<Button>(R.id.btnAutoExtractSpeech).setOnClickListener {
            val uri = selectedVideoUri
            if (uri == null) {
                Toast.makeText(this, "اختر الفيديو أولاً لتفريغ كلامه تلقائياً", Toast.LENGTH_SHORT).show()
            } else {
                runChunkedVideoTranscription(uri)
            }
        }

        findViewById<Button>(R.id.btnTranscribeVoice).setOnClickListener {
            startVoiceDictation()
        }

        findViewById<Button>(R.id.btnAutoSyncScript).setOnClickListener {
            previewSmartColoredCaptions()
        }

        findViewById<Button>(R.id.btnPreviewSfx).setOnClickListener {
            SoundFxGenerator.previewSfx(this, spinnerSfx.selectedItemPosition)
        }

        btnExportVideo.setOnClickListener {
            checkAndStartVideoRender()
        }
    }

    private fun runChunkedVideoTranscription(uri: Uri) {
        tvVoiceSegmentsStatus.text = "⏳ جاري تقسيم صوت الفيديو وتفريغ الكلام بالكامل..."
        uiScope.launch {
            val transcript = VideoAutoTranscriber.transcribeFullVideoAudio(
                context = this@MainActivity,
                videoUri = uri,
                speechIntervalsMs = detectedSpeechIntervals,
                languageTag = "ar-EG",
                onProgress = { prog ->
                    etCaptionScript.setText(prog.partialTranscript)
                    tvVoiceSegmentsStatus.text =
                        "⏳ تم تفريغ مقطع ${prog.currentChunk} من ${prog.totalChunks}..."
                }
            )
            val wordCount = transcript?.split(Regex("\\s+"))?.filter { it.isNotBlank() }?.size ?: 0
            if (!transcript.isNullOrBlank() && wordCount >= 4) {
                etCaptionScript.setText(transcript)
                tvVoiceSegmentsStatus.text =
                    "✅ اكتمل التفريغ! تم استخراج $wordCount كلمة ومزامنتها بالكامل"
                Toast.makeText(this@MainActivity, "✅ تم استخراج $wordCount كلمة من الفيديو!", Toast.LENGTH_SHORT).show()
            } else {
                if (!transcript.isNullOrBlank()) {
                    etCaptionScript.setText(transcript)
                }
                tvVoiceSegmentsStatus.text =
                    "⚠️ التفريغ التلقائي على الجهاز التقط $wordCount كلمة فقط — استخدم (🎙️ بالمايك) أو الصق النص"
            }
        }
    }

    private fun showAiHookSuggestionsDialog() {
        val script = etCaptionScript.text.toString().trim()
        val ideas = SmartTextEngine.generateHookIdeas(script)
        AlertDialog.Builder(this)
            .setTitle("✨ اختر هوك مقترح بالذكاء الاصطناعي")
            .setItems(ideas.toTypedArray()) { _, which ->
                etHookTitle.setText(ideas[which])
                Toast.makeText(this, "✅ تم تطبيق الهوك المختار!", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun previewSmartColoredCaptions() {
        val script = etCaptionScript.text.toString().trim()
        if (script.isEmpty()) {
            Toast.makeText(this, "اضغط (تفريغ الكل) أو اكتب النص أولاً", Toast.LENGTH_SHORT).show()
            return
        }
        val segments = VoiceCaptionAnalyzer.buildAlignedCaptions(
            rawScript = script,
            speechIntervalsMs = detectedSpeechIntervals,
            jumpCutClips = computedJumpCutClips,
            autoJumpCutEnabled = switchAutoJumpCut.isChecked,
            smartHighlightEnabled = switchSmartHighlight.isChecked,
            totalDurationMs = videoDurationMs
        )
        val sb = SpannableStringBuilder()
        for ((idx, seg) in segments.withIndex()) {
            val startSec = seg.startMs / 1000.0
            sb.append(String.format("[%.1fث] ", startSec))
            for (sw in seg.styledWords) {
                val start = sb.length
                sb.append(sw.word).append(" ")
                val color = try {
                    android.graphics.Color.parseColor(sw.colorHex)
                } catch (_: Exception) {
                    android.graphics.Color.WHITE
                }
                sb.setSpan(
                    ForegroundColorSpan(color),
                    start,
                    sb.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            if (idx < segments.lastIndex) sb.append("\n")
        }

        AlertDialog.Builder(this)
            .setTitle("🎨 معاينة الكابشن والتوقيت (${segments.size} جملة)")
            .setMessage(sb)
            .setPositiveButton("ممتاز", null)
            .show()
    }

    private fun onOverlayImageAdded(uri: Uri) {
        val index = overlayImageItems.size + 1
        val defaultStart = if (overlayImageItems.isEmpty()) {
            3.0f
        } else {
            val last = overlayImageItems.last()
            (last.startSec + last.durationSec + 0.5f)
        }
        val item = OverlayImageItem(
            uri = uri,
            label = "صورة شرح #$index",
            startSec = defaultStart,
            durationSec = 3.2f
        )
        overlayImageItems.add(item)
        overlayImagesAdapter.notifyItemInserted(overlayImageItems.size - 1)
        tvNoImagesHint.visibility = View.GONE
        Toast.makeText(
            this,
            "🖼️ تم إضافة صورة شرح (تظهر عند الثانية ${String.format("%.1f", defaultStart)})",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun recalculateJumpCuts() {
        if (selectedVideoUri == null) return
        computedJumpCutClips = VoiceCaptionAnalyzer.buildJumpCutClips(
            speechIntervalsMs = detectedSpeechIntervals,
            totalDurationMs = videoDurationMs,
            preserveReverbTail = switchCathedralReverb.isChecked
        )
        val origSec = videoDurationMs / 1000.0
        val newSec = (computedJumpCutClips.lastOrNull()?.outputEndMs ?: videoDurationMs) / 1000.0
        val savedSec = (origSec - newSec).coerceAtLeast(0.0)
        tvJumpCutSavings.text = String.format(
            "✅ تم رصد %d لقطة كلام • سيوفر قص الصمت %.1f ثانية (المدة الصافية %.1f ث)",
            computedJumpCutClips.size,
            savedSec,
            newSec
        )
    }

    private fun onVideoSelected(uri: Uri) {
        selectedVideoUri = uri
        tvSelectedVideoName.text = uri.lastPathSegment ?: "فيديو محدد للمونتاج"
        tvVideoSpecs.text = "جاري تحليل الصوت واكتشاف فترات الصمت والكلام..."

        uiScope.launch {
            val thumb = withContext(Dispatchers.IO) {
                try {
                    val retriever = MediaMetadataRetriever()
                    retriever.setDataSource(this@MainActivity, uri)
                    val bmp = retriever.getFrameAtTime(500_000L)
                    retriever.release()
                    bmp
                } catch (_: Exception) {
                    null
                }
            }
            if (thumb != null) {
                ivVideoThumb.setImageBitmap(thumb)
            }

            val analysis = withContext(Dispatchers.IO) {
                VoiceCaptionAnalyzer.analyzeVideoAndVoice(this@MainActivity, uri)
            }

            videoDurationMs = analysis.durationMs
            videoWidth = analysis.width
            videoHeight = analysis.height
            detectedSpeechIntervals = analysis.speechIntervalsMs

            val origSec = videoDurationMs / 1000.0
            val orientLabel = if (videoHeight >= videoWidth) "طولي 9:16" else "عرضي 16:9"
            tvVideoSpecs.text = String.format(
                "المدة: %.1f ث • %s (%dx%d)",
                origSec,
                orientLabel,
                videoWidth,
                videoHeight
            )
            recalculateJumpCuts()

            if (switchCaptions.isChecked) {
                runChunkedVideoTranscription(uri)
            }
        }
    }

    private fun startVoiceDictation() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 302)
            return
        }

        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, "التعرف الصوتي غير متاح على هذا الجهاز", Toast.LENGTH_SHORT).show()
            return
        }

        speechRecognizer?.destroy()
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    Toast.makeText(this@MainActivity, "🎙️ تكلّم الآن لتفريغ النص...", Toast.LENGTH_SHORT).show()
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) {
                    Toast.makeText(this@MainActivity, "لم يتم التقاط صوت واضح، حاول مرة أخرى", Toast.LENGTH_SHORT).show()
                }
                override fun onResults(results: Bundle?) {
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val spoken = matches?.firstOrNull() ?: ""
                    if (spoken.isNotBlank()) {
                        val existing = etCaptionScript.text.toString().trim()
                        etCaptionScript.setText(if (existing.isEmpty()) spoken else "$existing $spoken")
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-EG")
        }
        speechRecognizer?.startListening(intent)
    }

    private fun checkAndStartVideoRender() {
        val uri = selectedVideoUri
        if (uri == null) {
            Toast.makeText(this, "اختر الفيديو أولاً قبل بدء المونتاج!", Toast.LENGTH_SHORT).show()
            return
        }

        val script = etCaptionScript.text.toString().trim()
        val wordCount = script.split(Regex("\\s+")).filter { it.isNotBlank() }.size
        if (switchCaptions.isChecked && wordCount < 3 && videoDurationMs > 6000L) {
            AlertDialog.Builder(this)
                .setTitle("📝 نص الكابشن ناقص ($wordCount كلمة فقط)")
                .setMessage("خانة الكابشن تحتوي على $wordCount كلمة فقط مقارنة بمدة الفيديو. هل تريد محاولة التفريغ الكامل الآن أم المتابعة بالنص الحالي؟")
                .setPositiveButton("🤖 تفريغ صوت الفيديو") { _, _ ->
                    runChunkedVideoTranscription(uri)
                }
                .setNegativeButton("متابعة كما هو") { _, _ ->
                    executeVideoRender(uri)
                }
                .show()
            return
        }

        executeVideoRender(uri)
    }

    private fun executeVideoRender(uri: Uri) {
        btnExportVideo.isEnabled = false
        progressRender.visibility = View.VISIBLE
        progressRender.isIndeterminate = true
        tvRenderStatus.text = "⏳ جاري معالجة الفيديو 1080p وهندسة الصوت ودمج المونتاج..."

        uiScope.launch {
            val preparedOverlays = withContext(Dispatchers.IO) {
                val list = mutableListOf<PreparedOverlayImage>()
                for (item in overlayImageItems) {
                    val bmp = VideoMontageEngine.decodeSampledOverlayBitmap(this@MainActivity, item.uri, 1080)
                    if (bmp != null) {
                        val blurred = VideoMontageEngine.createBlurredAmbientBackdrop(bmp)
                        val startMs = (item.startSec * 1000f).toLong().coerceAtLeast(0L)
                        val endMs = startMs + (item.durationSec * 1000f).toLong().coerceAtLeast(300L)
                        list.add(PreparedOverlayImage(bmp, blurred, startMs, endMs))
                    }
                }
                list
            }

            val autoJumpCut = switchAutoJumpCut.isChecked
            val clips = if (autoJumpCut && computedJumpCutClips.isNotEmpty()) {
                computedJumpCutClips
            } else {
                listOf(JumpCutClip(0L, videoDurationMs, 0L, videoDurationMs))
            }

            val script = etCaptionScript.text.toString().trim()
            val captions = if (switchCaptions.isChecked && script.isNotEmpty()) {
                VoiceCaptionAnalyzer.buildAlignedCaptions(
                    rawScript = script,
                    speechIntervalsMs = detectedSpeechIntervals,
                    jumpCutClips = clips,
                    autoJumpCutEnabled = autoJumpCut,
                    smartHighlightEnabled = switchSmartHighlight.isChecked,
                    totalDurationMs = videoDurationMs
                )
            } else {
                emptyList()
            }

            val transitions = if (autoJumpCut && clips.size > 1) {
                clips.drop(1).map { it.outputStartMs }
            } else if (detectedSpeechIntervals.size > 1) {
                detectedSpeechIntervals.drop(1).map { it.first }
            } else {
                val list = mutableListOf<Long>()
                var t = 3000L
                while (t < videoDurationMs - 500L) {
                    list.add(t)
                    t += 3000L
                }
                list
            }

            val config = MontageConfig(
                hookType = selectedHook,
                hookHeadline = etHookTitle.text.toString(),
                autoJumpCutEnabled = autoJumpCut,
                jumpCutClips = clips,
                noiseReductionEnabled = switchNoiseReduction.isChecked,
                cathedralReverbEnabled = switchCathedralReverb.isChecked,
                captionsEnabled = switchCaptions.isChecked,
                captionStyleIndex = spinnerCaptionStyle.selectedItemPosition,
                smartHighlightEnabled = switchSmartHighlight.isChecked,
                captions = captions,
                zoomModeIndex = spinnerZoomMode.selectedItemPosition,
                transitionIndex = spinnerTransition.selectedItemPosition,
                sfxIndex = spinnerSfx.selectedItemPosition,
                transitionTimestampsMs = transitions,
                imageLayoutModeIndex = spinnerImageLayoutMode.selectedItemPosition,
                overlayImages = preparedOverlays
            )

            VideoMontageEngine.exportMontageVideo(
                context = this@MainActivity,
                inputUri = uri,
                videoWidth = videoWidth,
                videoHeight = videoHeight,
                durationMs = videoDurationMs,
                config = config,
                onCompleted = { savedPath ->
                    btnExportVideo.isEnabled = true
                    progressRender.visibility = View.GONE
                    tvRenderStatus.text = "✅ تم تصدير الفيديو 1080p وحفظه في: $savedPath"
                    Toast.makeText(this@MainActivity, "🎉 اكتمل المونتاج بجودة 1080p!", Toast.LENGTH_LONG).show()
                },
                onError = { err ->
                    btnExportVideo.isEnabled = true
                    progressRender.visibility = View.GONE
                    tvRenderStatus.text = "❌ تعذر التصدير: $err"
                    Toast.makeText(this@MainActivity, "حدث خطأ: $err", Toast.LENGTH_LONG).show()
                }
            )
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        speechRecognizer?.destroy()
        uiScope.cancel()
    }
}
