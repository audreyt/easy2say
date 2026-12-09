package org.audreyt.v2s.android.app

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.system.Os
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.audreyt.v2s.android.core.CaptionDocument
import org.audreyt.v2s.android.core.CaptionPane
import org.audreyt.v2s.android.core.CaptionPaneProjection
import org.audreyt.v2s.android.core.CaptionPipeline
import org.audreyt.v2s.android.core.CaptionRow
import org.audreyt.v2s.android.core.LanguageIdentity
import org.audreyt.v2s.android.core.TaigiAsrEngine
import org.audreyt.v2s.android.core.TaiwanChineseNormalizer
import org.audreyt.v2s.android.core.VADEdge
import org.audreyt.v2s.android.core.WhisperTokenizer
import org.audreyt.v2s.android.ml.MicVadTap
import org.audreyt.v2s.android.ml.ModelProvisioning
import org.audreyt.v2s.android.ml.OrtWhisperBackend
import org.audreyt.v2s.android.ml.SileroVadEngine
import org.audreyt.v2s.android.ml.SortformerProvisioning
import org.audreyt.v2s.android.ml.TaigiCaptureSession
import org.audreyt.v2s.android.ml.TaigiProvisioning
import org.audreyt.v2s.android.spike.LanguageDetection
import org.audreyt.v2s.android.spike.LanguagePairRouter
import org.audreyt.v2s.android.spike.SpeechSpikeController
import org.audreyt.v2s.android.spike.SpeechSpikeEvents
import org.audreyt.v2s.android.spike.SpikeConfig
import org.audreyt.v2s.android.spike.SpikeMode
import org.audreyt.v2s.android.spike.SpokenResult
import org.audreyt.v2s.android.spike.SystemTranslationController
import org.audreyt.v2s.android.spike.SystemTranslationEvents
import org.audreyt.v2s.android.spike.TranslatedResult
import org.audreyt.v2s.android.spike.ConversationLane

/**
 * Easy2Say for Android, v1: on-device speech + translation through the
 * shared caption engine. The spike controllers stay the hardware seam;
 * [EngineSessionDriver] feeds them into [CaptionPipeline], and the halves
 * render the engine document — the same architecture as iOS.
 */
class Easy2SayActivity : Activity(), SpeechSpikeEvents, SystemTranslationEvents {
    private val background = Color.rgb(8, 11, 16)
    private val panel = Color.rgb(19, 25, 34)
    private val panelBorder = Color.rgb(47, 61, 76)
    private val primaryText = Color.rgb(239, 246, 255)
    private val secondaryText = Color.rgb(158, 173, 190)
    private val accent = Color.rgb(110, 231, 216)
    private val warning = Color.rgb(251, 191, 36)

    private val uiScope = MainScope()
    private lateinit var speech: SpeechSpikeController
    private lateinit var translation: SystemTranslationController
    private lateinit var driver: EngineSessionDriver
    private lateinit var pipeline: CaptionPipeline

    private lateinit var halvesBox: LinearLayout
    private lateinit var originalCard: LinearLayout
    private lateinit var translatedCard: LinearLayout
    private lateinit var originalHeader: TextView
    private lateinit var translatedHeader: TextView
    private lateinit var originalBody: TextView
    private lateinit var translatedBody: TextView
    private lateinit var captionMode: RadioButton
    private lateinit var conversationMode: RadioButton
    private lateinit var displayBoth: RadioButton
    private lateinit var displayOriginal: RadioButton
    private lateinit var displayTranslated: RadioButton
    private lateinit var flipTranslation: CheckBox
    private lateinit var primaryLanguage: EditText
    private lateinit var secondaryLanguage: EditText
    private lateinit var startButton: Button
    private lateinit var statusView: TextView
    private lateinit var translationStatusView: TextView
    private lateinit var transcriptView: TextView

    private var active = false
    private var pendingConfig: SpikeConfig? = null
    private var translationReady = false
    private var lastDocument = CaptionDocument(emptyList(), 0)
    private val micVadOwnership = MicVadOwnership { active }
    private var micVadActive = false
    private var taigiCapture: TaigiCaptureSession? = null
    private var taigiVadEngine: SileroVadEngine? = null
    private var taigiBackend: OrtWhisperBackend? = null
    private var taigiGeneration = 0
    private var dualSession: DualSpeechSession? = null
    private var laneNote: String? = null
    private var lastStatusMessage = "Ready"
    private var lastStatusActive = false
    private var lastSpeechReport = "not captured yet (start a session first)"
    private var lastTranslationReport = "not captured yet (start a session first)"

    private fun renderStatus() {
        statusView.text = laneNote?.let { "$lastStatusMessage · $it" } ?: lastStatusMessage
        statusView.setTextColor(if (lastStatusActive) accent else warning)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The full ONNX Runtime opt-out must be set before this activity starts any ONNX work.
        Os.setenv("ORT_DISABLE_TELEMETRY", "1", true)
        setContentView(buildSurface())
        speech = SpeechSpikeController(this, this)
        translation = SystemTranslationController(this, this)
        pipeline = CaptionPipeline(
            scope = uiScope,
            translate = { request ->
                translation.translateText(request.text, request.sourceLanguageID, request.targetLanguageID)
            },
        )
        driver = EngineSessionDriver(sink = pipeline::handle)
        pipeline.onDocumentChange = ::renderDocument
        layoutHalves(resources.configuration.orientation)
        updateDisplayMode()
    }

    override fun onDestroy() {
        stopMicVad()
        stopTaigi()
        stopDual()
        driver.stop()
        speech.close()
        translation.close()
        uiScope.cancel()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        layoutHalves(newConfig.orientation)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != MICROPHONE_PERMISSION_REQUEST) return
        val config = pendingConfig
        pendingConfig = null
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED && config != null) {
            beginSession(config)
        } else {
            onStatus("Microphone permission denied.", active = false)
        }
    }

    // MARK: - Speech events

    override fun onStatus(message: String, active: Boolean) {
        this.active = active
        if (!active) stopMicVad()
        lastStatusMessage = message
        lastStatusActive = active
        renderStatus()
        startButton.text = if (active) "STOP" else "START"
        startButton.backgroundTintList =
            ColorStateList.valueOf(if (active) Color.rgb(190, 70, 70) else accent)
        startButton.setTextColor(if (active) Color.WHITE else Color.rgb(4, 32, 32))
        setInputsEnabled(!active)
        if (!active) renderHalvesPlaceholder()
    }

    override fun onCapabilityReport(report: String) {
        lastSpeechReport = report
    }

    override fun onSpeechEdge(edge: VADEdge) {
        // Recognizer bounds are the fallback VAD source; Silero owns the
        // edges while the mic tap runs so the engine never double-seals.
        if (!micVadActive) driver.onSpeechEdge(edge)
    }

    override fun onPartial(result: SpokenResult) {
        driver.onPartial(result)
    }

    override fun onFinal(result: SpokenResult) {
        driver.onFinal(result)
    }

    override fun onLanguageDetection(detection: LanguageDetection) = Unit

    // MARK: - Translation events (engine path uses translateText; these are status only)

    override fun onTranslationStatus(message: String) {
        translationStatusView.text = message
        translationStatusView.setTextColor(accent)
    }

    override fun onTranslationCapabilityReport(report: String) {
        lastTranslationReport = report
    }

    override fun onTranslationPreparationFailed(message: String) {
        translationReady = false
        translationStatusView.text = "$message Speech continues; translations will appear when ready."
        translationStatusView.setTextColor(warning)
    }

    override fun onTranslationResult(result: TranslatedResult) = Unit

    override fun onTranslationFailure(sourceText: String, targetLane: ConversationLane, message: String) {
        translationStatusView.text = message
        translationStatusView.setTextColor(warning)
    }

    // MARK: - Rendering

    private fun renderDocument(document: CaptionDocument) {
        lastDocument = document
        val rows = document.rows
        if (rows.isEmpty()) {
            renderHalvesPlaceholder()
            transcriptView.text = ""
            return
        }
        val panes = CaptionPaneProjection.suppressingDuplicatePanes(
            CaptionPaneProjection.paneTexts(rows.last(), driver.paneConfig()),
            CaptionPane.ORIGINAL,
        )
        val original = panes[CaptionPane.ORIGINAL]
        val translated = panes[CaptionPane.TRANSLATED]
        val live = !rows.last().isSealed
        originalBody.text = original?.text.orEmpty()
        translatedBody.text = translated?.text.orEmpty()
        val color = if (live || (translated?.isDraft == true)) secondaryText else accent
        originalBody.setTextColor(color)
        translatedBody.setTextColor(color)

        val transcript = StringBuilder()
        for (row in rows.takeLast(50)) {
            appendTranscriptRow(transcript, row)
        }
        transcriptView.text = transcript.toString().trimEnd()
    }

    private fun appendTranscriptRow(transcript: StringBuilder, row: CaptionRow) {
        val panes = CaptionPaneProjection.paneTexts(row, driver.paneConfig())
        val original = panes[CaptionPane.ORIGINAL]?.text.orEmpty()
        val translated = panes[CaptionPane.TRANSLATED]?.text.orEmpty()
        if (transcript.isNotEmpty()) transcript.append("\n\n")
        transcript.append(original)
        if (translated.isNotEmpty() && translated != original) {
            transcript.append("\n").append(translated)
        }
    }

    private fun renderHalvesPlaceholder() {
        if (lastDocument.rows.isNotEmpty()) return
        originalBody.text = if (active) "Listening…" else "Source captions appear here."
        translatedBody.text = if (active) "Listening…" else "Translations appear here."
        originalBody.setTextColor(secondaryText)
        translatedBody.setTextColor(secondaryText)
    }

    // MARK: - Session control

    private fun toggleSession() {
        if (active) {
            translationReady = false
            translation.stop()
            speech.stop()
            driver.stop()
            stopTaigi()
            stopDual()
            return
        }
        val config = validatedConfig() ?: return
        updateHeaders(config)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            beginSession(config)
        } else {
            pendingConfig = config
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE_PERMISSION_REQUEST)
        }
    }

    private fun beginSession(config: SpikeConfig) {
        lastDocument = CaptionDocument(emptyList(), 0)
        transcriptView.text = ""
        renderHalvesPlaceholder()
        if (isTaigiConfig(config)) {
            beginTaigiSession(config.secondaryLanguageTag ?: "en-US")
            return
        }
        onStatus("Preparing on-device speech…", active = true)
        translation.prepare(config) { translationReady = true }
        if (isDualCaptionConfig(config)) {
            beginDualCaption(config)
        } else {
            driver.start(config)
            speech.start(config)
        }
        startMicVad()
    }

    /** zh→en caption attempts dual recognizers; everything else is single-lane. */
    private fun isDualCaptionConfig(config: SpikeConfig): Boolean =
        config.mode == SpikeMode.CAPTION &&
            LanguageIdentity.isTraditionalChinese(config.primaryLanguageTag) &&
            LanguageIdentity.isEnglish(config.secondaryLanguageTag ?: "")

    private fun beginDualCaption(config: SpikeConfig) {
        stopDual()
        laneNote = "probing dual-lane"
        val secondary = config.secondaryLanguageTag ?: "en-US"
        dualSession = DualSpeechSession(
            context = this,
            primaryTag = config.primaryLanguageTag,
            secondaryTag = secondary,
            driver = driver,
            primaryEvents = this,
            supervisorListener = object : DualLaneSupervisor.Listener {
                override fun onDualReady() {
                    laneNote = "dual-lane zh+en"
                    renderStatus()
                }

                override fun onSingleFallback(reason: String) {
                    laneNote = "single-lane"
                    renderStatus()
                    toast(reason)
                }
            },
        )
        dualSession?.start()
    }

    private fun stopDual() {
        dualSession?.close()
        dualSession = null
        laneNote = null
    }

    private fun isTaigiConfig(config: SpikeConfig): Boolean =
        LanguagePairRouter.baseLanguage(config.primaryLanguageTag) == "nan"

    /**
     * Taigi path: no system recognizer (it doesn't cover Taigi). VAD-gated
     * mic segments decode through Breeze-ASR-26 ONNX weights and land as
     * `zh-Hant` finals — Mandarin characters, labeled 台語（華文轉寫）.
     */
    private fun beginTaigiSession(targetTag: String) {
        when (val status = TaigiProvisioning.weightStatus(this)) {
            is TaigiProvisioning.WeightStatus.Ready -> Unit
            is TaigiProvisioning.WeightStatus.Missing,
            is TaigiProvisioning.WeightStatus.Corrupt -> {
                val detail = (status as? TaigiProvisioning.WeightStatus.Missing)?.detail
                    ?: (status as TaigiProvisioning.WeightStatus.Corrupt).detail
                onStatus("Taigi unavailable.", active = false)
                translationStatusView.text = detail
                translationStatusView.setTextColor(warning)
                return
            }
        }
        onStatus("Loading Taigi weights…", active = true)
        setInputsEnabled(false)
        val generation = ++taigiGeneration
        Thread({
            try {
                val textAssets = TaigiProvisioning.loadTextAssets(assets)
                val tokenizer = WhisperTokenizer.load(
                    textAssets.vocabJson, textAssets.mergesTxt, textAssets.addedTokensJson
                )
                val scriptConverter = android.icu.text.Transliterator.getInstance("Hans-Hant")
                val normalizer = TaiwanChineseNormalizer(textAssets.phrasesTxt, scriptConverter::transliterate)
                val (encoderBytes, decoderBytes) = TaigiProvisioning.loadWeights(this@Easy2SayActivity)
                val backend = OrtWhisperBackend.create(encoderBytes, decoderBytes)
                val vadBytes = assets.open("silero_vad.onnx").use { it.readBytes() }
                val vad = SileroVadEngine.create(vadBytes)
                val engine = TaigiAsrEngine(backend, tokenizer, normalizer)
                val capture = TaigiCaptureSession(
                    vadEngine = vad,
                    asrEngine = engine,
                    onTranscript = { text, _, _ ->
                        runOnUiThread { driver.onTaigiFinal(text) }
                    },
                    onError = { message ->
                        runOnUiThread {
                            translationStatusView.text = message
                            translationStatusView.setTextColor(warning)
                        }
                    },
                )
                runOnUiThread {
                    if (!active || generation != taigiGeneration) {
                        capture.stop()
                        vad.close()
                        backend.close()
                        return@runOnUiThread
                    }
                    taigiBackend = backend
                    taigiVadEngine = vad
                    taigiCapture = capture
                    // Translation runs zh-Hant → target over the transcripts.
                    translation.prepare(SpikeConfig(SpikeMode.CAPTION, "zh-Hant", targetTag)) {
                        translationReady = true
                    }
                    driver.startTaigiSession(targetTag)
                    if (!capture.start()) {
                        onStatus("Taigi microphone unavailable.", active = false)
                        stopTaigi()
                        return@runOnUiThread
                    }
                    onStatus("Listening for Taigi on device", active = true)
                }
            } catch (error: Exception) {
                runOnUiThread {
                    if (generation != taigiGeneration) return@runOnUiThread
                    onStatus("Taigi failed to start.", active = false)
                    translationStatusView.text = "Taigi failed to start (${error.message})."
                    translationStatusView.setTextColor(warning)
                }
            }
        }, "v2s-taigi-start").start()
    }

    private fun stopTaigi() {
        taigiGeneration++
        taigiCapture?.stop()
        taigiCapture = null
        taigiVadEngine?.close()
        taigiVadEngine = null
        taigiBackend?.close()
        taigiBackend = null
    }

    /** Starts Silero VAD on a mic tap; recognizer bounds cover any failure. */
    private fun startMicVad() {
        if (!active) return
        micVadActive = false
        val startup = micVadOwnership.begin()
        Thread({
            val engine = try {
                val bytes = assets.open("silero_vad.onnx").use { it.readBytes() }
                SileroVadEngine.create(bytes)
            } catch (error: Exception) {
                runOnUiThread {
                    startup.deliver {
                        noteVadFallback("Silero VAD unavailable (${error.message}); using recognizer bounds.")
                    }
                }
                return@Thread
            }
            if (!startup.isCurrent) {
                engine.close()
                return@Thread
            }
            val tap = MicVadTap(
                engine = engine,
                onEdge = { edge -> runOnUiThread { startup.deliver { driver.onSpeechEdge(edge) } } },
                onError = { message -> runOnUiThread { startup.deliver { noteVadFallback(message) } } },
            )
            tap.onStarted = {
                runOnUiThread { startup.deliver { noteVadSource("VAD: Silero on-device") } }
            }
            if (!tap.start()) {
                engine.close()
                return@Thread
            }
            runOnUiThread {
                if (startup.handoff {
                    try {
                        tap.stop()
                    } finally {
                        engine.close()
                    }
                }) {
                    micVadActive = true
                }
            }
        }, "v2s-mic-vad-start").start()
    }

    private fun stopMicVad() {
        micVadActive = false
        micVadOwnership.stop()
    }

    private fun noteVadSource(message: String) {
        if (active) {
            lastStatusMessage = message
            renderStatus()
        }
    }

    private fun noteVadFallback(message: String) {
        micVadActive = false
        if (active) {
            lastStatusMessage = "Listening on device (VAD fallback)"
            renderStatus()
            translationStatusView.text = message
            translationStatusView.setTextColor(warning)
        }
    }

    private fun validatedConfig(): SpikeConfig? {
        val primary = primaryLanguage.text.toString().trim()
        if (!isLanguageTag(primary)) {
            toast("Enter a valid primary BCP-47 language tag.")
            return null
        }
        val secondary = secondaryLanguage.text.toString().trim()
        if (!isLanguageTag(secondary)) {
            toast("Enter a valid translation/secondary BCP-47 language tag.")
            return null
        }
        if (LanguagePairRouter.baseLanguage(primary) == LanguagePairRouter.baseLanguage(secondary)) {
            toast("Source and target must be distinct spoken languages.")
            return null
        }
        val mode = if (conversationMode.isChecked) SpikeMode.CONVERSATION else SpikeMode.CAPTION
        if (mode == SpikeMode.CONVERSATION && LanguagePairRouter.baseLanguage(primary) == "nan") {
            toast("Taigi is caption-only; two-way mode needs detected system languages.")
            return null
        }
        return SpikeConfig(mode, primary, secondary)
    }

    private fun isLanguageTag(value: String): Boolean {
        if (value.isBlank() || value.contains("_")) return false
        val locale = Locale.forLanguageTag(value)
        return locale.language.isNotBlank() && locale.language != "und"
    }

    private fun updateHeaders(config: SpikeConfig) {
        val primary = LanguagePairRouter.displayTag(config.primaryLanguageTag)
        val secondary = LanguagePairRouter.displayTag(config.secondaryLanguageTag)
        // Breeze-ASR-26 emits Mandarin characters, never native Taibun.
        originalHeader.text = if (isTaigiConfig(config)) {
            "SOURCE · 台語（華文轉寫）"
        } else {
            "SOURCE · $primary"
        }
        translatedHeader.text = if (config.mode == SpikeMode.CAPTION) {
            "TRANSLATION · $secondary"
        } else {
            "SECONDARY · $secondary"
        }
    }

    // MARK: - Layout

    private fun layoutHalves(orientation: Int) {
        val horizontal = orientation == Configuration.ORIENTATION_LANDSCAPE
        halvesBox.orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        for (card in listOf(originalCard, translatedCard)) {
            val params = card.layoutParams as LinearLayout.LayoutParams
            params.width = if (horizontal) 0 else ViewGroup.LayoutParams.MATCH_PARENT
            params.height = if (horizontal) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
            params.weight = 1f
            val margin = dp(if (horizontal) 5 else 0)
            val vertical = dp(if (horizontal) 0 else 5)
            params.setMargins(margin, vertical, margin, vertical)
            card.layoutParams = params
        }
        halvesBox.minimumHeight = if (horizontal) dp(220) else 0
    }

    private fun updateDisplayMode() {
        originalCard.visibility = if (displayTranslated.isChecked) View.GONE else View.VISIBLE
        translatedCard.visibility = if (displayOriginal.isChecked) View.GONE else View.VISIBLE
        translatedCard.rotation = if (flipTranslation.isChecked) 180f else 0f
    }

    private fun buildSurface(): View {
        val scrollView = ScrollView(this).apply {
            setBackgroundColor(this@Easy2SayActivity.background)
            isFillViewport = true
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(32))
        }
        scrollView.setOnApplyWindowInsetsListener { _, insets ->
            val systemBars = insets.getInsets(WindowInsets.Type.systemBars())
            scrollView.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }
        scrollView.addView(
            content,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        content.addView(text("Easy2Say", 31f, primaryText, Typeface.BOLD))
        content.addView(text("ON-DEVICE BILINGUAL CAPTIONS", 12f, accent, Typeface.BOLD).apply {
            letterSpacing = 0.16f
        })
        content.addView(verticalSpace(8))
        content.addView(
            text(
                "Two languages, one shared moment. No account, no network client — " +
                    "microphone audio never leaves this device.",
                14f,
                secondaryText,
            )
        )
        content.addView(verticalSpace(18))

        halvesBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val originalViews = halfCard("SOURCE")
        originalCard = originalViews.first
        originalHeader = originalViews.second
        originalBody = originalViews.third
        val translatedViews = halfCard("TRANSLATION")
        translatedCard = translatedViews.first
        translatedHeader = translatedViews.second
        translatedBody = translatedViews.third
        halvesBox.addView(originalCard)
        halvesBox.addView(translatedCard)
        content.addView(halvesBox)
        content.addView(verticalSpace(12))

        val displayCard = card()
        displayCard.addView(sectionLabel("DISPLAY"))
        val display = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        displayBoth = radio("Both", checked = true)
        displayOriginal = radio("Source", checked = false)
        displayTranslated = radio("Translation", checked = false)
        display.addView(displayBoth)
        display.addView(displayOriginal)
        display.addView(displayTranslated)
        display.setOnCheckedChangeListener { _, _ -> updateDisplayMode() }
        displayCard.addView(display)
        flipTranslation = CheckBox(this).apply {
            text = "Flip translation half 180° (read across a table)"
            setTextColor(secondaryText)
            textSize = 13f
            setOnCheckedChangeListener { _, _ -> updateDisplayMode() }
        }
        displayCard.addView(flipTranslation)
        content.addView(displayCard)
        content.addView(verticalSpace(12))

        val modeCard = card()
        modeCard.addView(sectionLabel("MODE"))
        val modes = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        captionMode = radio("One-language live captions", checked = true)
        conversationMode = radio("Automatic two-language conversation", checked = false)
        modes.addView(captionMode)
        modes.addView(conversationMode)
        modeCard.addView(modes)
        content.addView(modeCard)
        content.addView(verticalSpace(12))

        val languageCard = card()
        languageCard.addView(sectionLabel("BCP-47 LANGUAGE TAGS"))
        languageCard.addView(text("Primary", 13f, secondaryText))
        primaryLanguage = languageField("en-US")
        languageCard.addView(primaryLanguage)
        languageCard.addView(verticalSpace(10))
        languageCard.addView(text("Translation target / secondary speaker", 13f, secondaryText))
        secondaryLanguage = languageField("zh-TW")
        languageCard.addView(secondaryLanguage)
        content.addView(languageCard)
        content.addView(verticalSpace(14))

        startButton = Button(this).apply {
            text = "START"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
            isAllCaps = false
            minHeight = dp(54)
            backgroundTintList = ColorStateList.valueOf(accent)
            setTextColor(Color.rgb(4, 32, 32))
            setOnClickListener { toggleSession() }
        }
        content.addView(startButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)))
        content.addView(verticalSpace(12))

        statusView = boxedText("Ready", accent, 15f)
        content.addView(statusView)
        content.addView(verticalSpace(10))
        translationStatusView = boxedText("SYSTEM TRANSLATION  waiting", secondaryText, 13f)
        content.addView(translationStatusView)
        content.addView(verticalSpace(18))

        content.addView(sectionLabel("TRANSCRIPT"))
        transcriptView = boxedText("", primaryText, 15f).apply {
            setTextIsSelectable(true)
            minHeight = dp(120)
        }
        content.addView(transcriptView)
        content.addView(verticalSpace(12))
        content.addView(sectionLabel("DEVICE COVERAGE"))
        val receiptButton = Button(this).apply {
            text = "Export capability receipt"
            textSize = 13f
            isAllCaps = false
            minHeight = dp(48)
            backgroundTintList = ColorStateList.valueOf(panelBorder)
            setTextColor(primaryText)
            setOnClickListener { exportReceipt() }
        }
        content.addView(receiptButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)))

        renderHalvesPlaceholder()
        return scrollView
    }

    /** Writes a capability receipt (device + on-device support snapshot). */
    private fun exportReceipt() {
        toast("Writing capability receipt…")
        Thread({
            try {
                val ortDetail = try {
                    ai.onnxruntime.OrtEnvironment.getEnvironment()
                    "ok"
                } catch (error: Exception) {
                    "unavailable: ${error.message}"
                }
                fun assetSha(name: String): String? = try {
                    val bytes = assets.open(name).use { it.readBytes() }
                    ModelProvisioning.sha256Hex(bytes)
                } catch (_: Exception) {
                    null
                }
                val taigiAssets = listOf("vocab.json", "merges.txt", "added_tokens.json", "TWPhrases.txt")
                    .mapNotNull { name ->
                        assetSha("taigi/$name")?.let { name to it }
                    }.toMap()
                val receipt = CapabilityReceipt.build(
                    CapabilityReceipt.Inputs(
                        device = CapabilityReceipt.Device(
                            manufacturer = android.os.Build.MANUFACTURER,
                            model = android.os.Build.MODEL,
                            fingerprint = android.os.Build.FINGERPRINT,
                            sdk = android.os.Build.VERSION.SDK_INT,
                        ),
                        speechReport = lastSpeechReport,
                        translationReport = lastTranslationReport,
                        ortAvailable = ortDetail == "ok",
                        ortDetail = ortDetail,
                        sileroModelSha256 = assetSha("silero_vad.onnx"),
                        taigiTextAssetsSha256 = taigiAssets,
                        taigiWeights = when (TaigiProvisioning.weightStatus(this@Easy2SayActivity)) {
                            is TaigiProvisioning.WeightStatus.Ready -> "ready"
                            is TaigiProvisioning.WeightStatus.Missing -> "missing"
                            is TaigiProvisioning.WeightStatus.Corrupt -> "corrupt"
                        },
                        diarizationWeights = when (SortformerProvisioning.status(this@Easy2SayActivity)) {
                            is SortformerProvisioning.Status.Ready -> "ready"
                            is SortformerProvisioning.Status.Missing -> "missing"
                            is SortformerProvisioning.Status.Corrupt -> "corrupt"
                        },
                    )
                )
                val dir = java.io.File(filesDir, "receipts").apply { mkdirs() }
                val file = java.io.File(dir, "receipt-${System.currentTimeMillis()}.json")
                file.writeText(receipt, Charsets.UTF_8)
                runOnUiThread { toast("Receipt saved: ${file.name} (app files/receipts/)") }
            } catch (error: Exception) {
                runOnUiThread { toast("Receipt failed: ${error.message}") }
            }
        }, "v2s-receipt").start()
    }

    private fun halfCard(header: String): Triple<LinearLayout, TextView, TextView> {
        val cardView = card()
        val headerView = sectionLabel(header)
        val bodyView = text("", 26f, secondaryText, Typeface.BOLD).apply {
            minHeight = dp(90)
        }
        cardView.addView(headerView)
        cardView.addView(verticalSpace(8))
        cardView.addView(bodyView)
        return Triple(cardView, headerView, bodyView)
    }

    private fun setInputsEnabled(enabled: Boolean) {
        captionMode.isEnabled = enabled
        conversationMode.isEnabled = enabled
        primaryLanguage.isEnabled = enabled
        secondaryLanguage.isEnabled = enabled
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun verticalSpace(heightDp: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp))
    }

    private fun text(content: String, sizeSp: Float, color: Int, style: Int = Typeface.NORMAL): TextView =
        TextView(this).apply {
            text = content
            textSize = sizeSp
            setTextColor(color)
            typeface = Typeface.DEFAULT_BOLD.takeIf { style == Typeface.BOLD } ?: Typeface.DEFAULT
        }

    private fun sectionLabel(content: String): TextView =
        text(content, 12f, accent, Typeface.BOLD).apply { letterSpacing = 0.14f }

    private fun boxedText(content: String, color: Int, sizeSp: Float): TextView =
        text(content, sizeSp, color).apply {
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = panelBackground(12f)
        }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(14))
        background = panelBackground(14f)
    }

    private fun panelBackground(radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(panel)
            cornerRadius = radiusDp * resources.displayMetrics.density
            setStroke(dp(1), panelBorder)
        }

    private fun radio(label: String, checked: Boolean): RadioButton =
        RadioButton(this).apply {
            text = label
            isChecked = checked
            setTextColor(primaryText)
            textSize = 14f
            buttonTintList = ColorStateList.valueOf(accent)
        }

    private fun languageField(initial: String): EditText =
        EditText(this).apply {
            setText(initial)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setTextColor(primaryText)
            textSize = 15f
            setHintTextColor(secondaryText)
            backgroundTintList = ColorStateList.valueOf(panelBorder)
        }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val MICROPHONE_PERMISSION_REQUEST = 41
    }
}

/** The UI thread owns the tap; the loader may read its token before opening the mic. */
internal class MicVadOwnership(private val isActive: () -> Boolean) {
    @Volatile
    private var current: Startup? = null
    private var disposeTap: (() -> Unit)? = null

    fun begin(): Startup {
        stop()
        return Startup().also { current = it }
    }

    fun stop() {
        current = null
        val dispose = disposeTap
        disposeTap = null
        dispose?.invoke()
    }

    /** Each startup is its own generation token and hands off at most once. */
    inner class Startup {
        val isCurrent: Boolean get() = current === this

        fun handoff(dispose: () -> Unit): Boolean {
            if (!isCurrent || !isActive()) {
                dispose()
                return false
            }
            disposeTap = dispose
            return true
        }

        fun deliver(callback: () -> Unit) {
            if (isCurrent && isActive()) callback()
        }
    }
}
