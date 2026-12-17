package com.phoneagent.companion

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.RecognitionListener
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.content.ActivityNotFoundException
import android.database.Cursor
import android.provider.OpenableColumns
import android.os.Handler
import android.os.Looper
import android.net.Uri
import android.provider.Settings
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.text.Editable
import android.text.TextWatcher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import org.json.JSONObject
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import android.util.Base64
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

private object PhoneAgentSession {
    var initialized = false
    var screenshotName: String = "screenshot"
    var chatDraft: String = ""
    var tokenDraft: String = ""
    var captureStatus: String = "Capture is not active."
    var pendingAttachmentPath: String? = null
    val pendingAttachmentPaths: MutableList<String> = mutableListOf()
    val tabScrollPositions: MutableMap<Int, Int> = mutableMapOf()
}

class MainActivity : AppCompatActivity() {

    private data class ChatMessage(val text: String, val fromUser: Boolean, val attachmentPaths: List<String> = emptyList())
    private data class Conversation(val id: String, val title: String, val messageCount: Int)

    private val preferences by lazy {
        getSharedPreferences("phoneagent", MODE_PRIVATE)
    }
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val chatHistory = mutableListOf<ChatMessage>()

    private lateinit var contentFrame: FrameLayout
    private lateinit var backendStatusText: TextView
    private lateinit var backendStatusDot: TextView
    private lateinit var bottomNavigation: BottomNavigationView
    private var currentTab = TAB_CHAT
    private var messageInput: TextInputEditText? = null
    private var sendButton: MaterialButton? = null
    private var messagesContainer: LinearLayout? = null
    private var chatScroll: ScrollView? = null
    private var captureStatusText: TextView? = null
    private var settingsStatusText: TextView? = null
    private var tokenInput: TextInputEditText? = null
    private var screenshotNameInput: TextInputEditText? = null
    private var waitingForOverlayPermission = false
    private var attachmentContainer: LinearLayout? = null
    private var modelSelectorButton: MaterialButton? = null
    private var liveToolButton: MaterialButton? = null
    private var activeConversationId: String? = null
    private var conversationTitleText: TextView? = null
    private val conversations = mutableListOf<Conversation>()
    private var selectedProvider = "local"
    private var selectedModel = "local-model"
    private var modelStatusText: TextView? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var textToSpeech: TextToSpeech? = null
    private var liveModeActive = false
    private var speechListening = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastAssistantReply = ""

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) launchCaptureConsent() else updateCaptureStatus("Notifications are disabled. Enable them to see capture controls.")
    }

    private val capturePermission = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, ScreenCaptureService::class.java).apply {
                putExtra("resultCode", result.resultCode)
                putExtra("data", result.data)
                putExtra("fileName", getSavedScreenshotName())
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            updateCaptureStatus(
                "Screen sharing is active. A floating P bubble is now available over other apps. Tap it to capture a clean screenshot. Images are saved locally and are not uploaded or analyzed."
            )
        } else {
            updateCaptureStatus("Screen capture permission was not granted.")
        }
    }

    private val attachmentPicker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        uris.forEach { uri ->
            if (PhoneAgentSession.pendingAttachmentPaths.size >= 5) return@forEach
            try {
                val mime = contentResolver.getType(uri) ?: "application/octet-stream"
                val name = getDisplayName(uri)
                val target = File(cacheDir, "phoneagent_attachments").apply { mkdirs() }
                val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(100).ifBlank { "attachment" }
                val copy = File(target, "${java.util.UUID.randomUUID()}_$safeName")
                contentResolver.openInputStream(uri)?.use { input ->
                    copy.outputStream().use { output -> input.copyTo(output) }
                } ?: return@forEach
                if (copy.length() > 12L * 1024L * 1024L) {
                    copy.delete()
                    Toast.makeText(this, "$safeName exceeds the 12 MiB limit.", Toast.LENGTH_SHORT).show()
                    return@forEach
                }
                if (isSupportedAttachment(mime, copy.name)) {
                    PhoneAgentSession.pendingAttachmentPaths.add(copy.absolutePath)
                } else {
                    copy.delete()
                    Toast.makeText(this, "Unsupported file type: $safeName", Toast.LENGTH_SHORT).show()
                }
            } catch (error: Exception) {
                Toast.makeText(this, "Could not read selected file.", Toast.LENGTH_SHORT).show()
            }
        }
        renderAttachmentPreview()
    }

    private val microphonePermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) beginSpeechCapture(liveModeActive)
        else {
            liveModeActive = false
            modelStatusText?.text = modelButtonLabel()
            Toast.makeText(this, "Microphone permission was not granted.", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = color(BG)
        window.navigationBarColor = color(BG)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        if (!PhoneAgentSession.initialized) {
            // Screenshot names are session-only: clear the previous process session.
            preferences.edit().remove("screenshot_name").apply()
            PhoneAgentSession.screenshotName = "screenshot"
            PhoneAgentSession.chatDraft = ""
            PhoneAgentSession.tokenDraft = ""
            PhoneAgentSession.captureStatus = "Capture is not active."
            PhoneAgentSession.tabScrollPositions.clear()
            PhoneAgentSession.initialized = true
        }
        initializeTextToSpeech()
        if (!preferences.getBoolean("auto_routing_default_migrated", false)) {
            selectedProvider = "auto"
            selectedModel = "auto"
            preferences.edit()
                .putString("selected_provider", selectedProvider)
                .putString("selected_model", selectedModel)
                .putBoolean("auto_routing_default_migrated", true)
                .apply()
        } else {
            selectedProvider = preferences.getString("selected_provider", "auto") ?: "auto"
            selectedModel = preferences.getString("selected_model", "auto") ?: "auto"
        }
        buildApp()
        handleScreenshotIntent(intent)
        checkBackend()
        loadConversations()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleScreenshotIntent(intent)
    }

    private fun handleScreenshotIntent(intent: Intent?) {
        if (intent == null) return
        val path = intent.getStringExtra(EXTRA_SCREENSHOT_PATH) ?: return
        val file = File(path)
        if (!file.exists() || !file.isFile) {
            AlertDialog.Builder(this).setMessage("The captured screenshot could not be found.")
                .setPositiveButton("OK", null).show()
            intent.removeExtra(EXTRA_SCREENSHOT_PATH)
            return
        }
        when (intent.action) {
            ACTION_ATTACH_SCREENSHOT -> {
                addPendingAttachment(file)
                showTab(TAB_CHAT)
                bottomNavigation.selectedItemId = TAB_CHAT
                renderAttachmentPreview()
            }
            ACTION_REVIEW_SCREENSHOT -> showReviewDialog(file)
        }
        intent.removeExtra(EXTRA_SCREENSHOT_PATH)
    }

    private fun showReviewDialog(file: File) {
        if (!file.exists()) return
        val image = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageBitmap(decodeScreenshotBitmap(file, dp(900), dp(1200)))
            contentDescription = "Screenshot review"
        }
        val scroll = ScrollView(this).apply {
            addView(image)
            isFillViewport = true
        }
        AlertDialog.Builder(this)
            .setTitle("Review screenshot")
            .setMessage("Attach the full screenshot or select a region to crop.")
            .setView(scroll)
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Select Region", null)
            .setPositiveButton("Attach Full Screen") { _, _ -> attachScreenshotToChat(file) }
            .create()
            .also { dialog ->
                dialog.setOnShowListener {
                    dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                        dialog.dismiss()
                        showRegionSelectionDialog(file)
                    }
                }
                dialog.show()
            }
    }

    private fun attachScreenshotToChat(file: File) {
        if (!file.exists()) {
            Toast.makeText(this, "Screenshot file is no longer available.", Toast.LENGTH_SHORT).show()
            return
        }
        addPendingAttachment(file)
        showTab(TAB_CHAT)
        bottomNavigation.selectedItemId = TAB_CHAT
        renderAttachmentPreview()
    }

    private fun showRegionSelectionDialog(file: File) {
        val bitmap = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.RGB_565
        })
        if (bitmap == null) {
            Toast.makeText(this, "Could not open this screenshot.", Toast.LENGTH_LONG).show()
            return
        }
        val selector = RegionSelectionView(bitmap).apply {
            layoutParams = ViewGroup.LayoutParams(-1, dp(520))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Select screenshot region")
            .setMessage("Drag across the image to mark the area you want to attach.")
            .setView(selector)
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Reset", null)
            .setPositiveButton("Crop & Attach", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                selector.clearSelection()
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val cropRect = selector.getSelectedSourceRect()
                if (cropRect == null || cropRect.width() < 2 || cropRect.height() < 2) {
                    Toast.makeText(this, "Drag on the screenshot to select a region first.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                try {
                    val cropped = Bitmap.createBitmap(
                        bitmap,
                        cropRect.left,
                        cropRect.top,
                        cropRect.width(),
                        cropRect.height()
                    )
                    val output = File(
                        screenshotDirectory(),
                        "${file.nameWithoutExtension}_crop_${System.currentTimeMillis()}.png"
                    )
                    output.parentFile?.mkdirs()
                    output.outputStream().use { stream ->
                        if (!cropped.compress(Bitmap.CompressFormat.PNG, 100, stream)) {
                            throw IllegalStateException("PNG encoding failed")
                        }
                    }
                    if (cropped !== bitmap) cropped.recycle()
                    dialog.dismiss()
                    attachScreenshotToChat(output)
                    Toast.makeText(this, "Cropped screenshot saved to Library.", Toast.LENGTH_SHORT).show()
                } catch (error: Exception) {
                    Toast.makeText(
                        this,
                        "Could not crop screenshot: ${error.localizedMessage ?: "unknown error"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
        dialog.setOnDismissListener { bitmap.recycle() }
        dialog.show()
    }

    private inner class RegionSelectionView(private val source: Bitmap) : View(this@MainActivity) {
        private val imageRect = RectF()
        private val selectionRect = RectF()
        private var startX = 0f
        private var startY = 0f
        private var hasSelection = false
        private val imagePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val shadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(145, 0, 0, 0)
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = color(ACCENT)
            style = Paint.Style.STROKE
            strokeWidth = dp(3).toFloat()
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(35, 57, 127, 234)
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawColor(color(BG))
            if (source.width <= 0 || source.height <= 0 || width <= 0 || height <= 0) return
            val scale = minOf(width.toFloat() / source.width, height.toFloat() / source.height)
            val drawnWidth = source.width * scale
            val drawnHeight = source.height * scale
            val left = (width - drawnWidth) / 2f
            val top = (height - drawnHeight) / 2f
            imageRect.set(left, top, left + drawnWidth, top + drawnHeight)
            canvas.drawBitmap(source, null, imageRect, imagePaint)
            if (hasSelection) {
                canvas.save()
                canvas.clipRect(imageRect)
                canvas.drawRect(imageRect, shadePaint)
                canvas.drawRect(selectionRect, fillPaint)
                canvas.drawRect(selectionRect, borderPaint)
                canvas.restore()
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    if (!imageRect.contains(event.x, event.y)) return false
                    startX = event.x.coerceIn(imageRect.left, imageRect.right)
                    startY = event.y.coerceIn(imageRect.top, imageRect.bottom)
                    selectionRect.set(startX, startY, startX, startY)
                    hasSelection = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!hasSelection) return false
                    updateSelection(event.x, event.y)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!hasSelection) return false
                    updateSelection(event.x, event.y)
                    performClick()
                    return true
                }
            }
            return true
        }

        private fun updateSelection(x: Float, y: Float) {
            val endX = x.coerceIn(imageRect.left, imageRect.right)
            val endY = y.coerceIn(imageRect.top, imageRect.bottom)
            selectionRect.set(
                minOf(startX, endX),
                minOf(startY, endY),
                maxOf(startX, endX),
                maxOf(startY, endY)
            )
            invalidate()
        }

        override fun performClick(): Boolean {
            super.performClick()
            return true
        }

        fun clearSelection() {
            hasSelection = false
            selectionRect.setEmpty()
            invalidate()
        }

        fun getSelectedSourceRect(): Rect? {
            if (!hasSelection || imageRect.width() <= 0f || imageRect.height() <= 0f) return null
            val left = (((selectionRect.left - imageRect.left) / imageRect.width()) * source.width)
                .toInt().coerceIn(0, source.width - 1)
            val top = (((selectionRect.top - imageRect.top) / imageRect.height()) * source.height)
                .toInt().coerceIn(0, source.height - 1)
            val right = (((selectionRect.right - imageRect.left) / imageRect.width()) * source.width)
                .toInt().coerceIn(left + 1, source.width)
            val bottom = (((selectionRect.bottom - imageRect.top) / imageRect.height()) * source.height)
                .toInt().coerceIn(top + 1, source.height)
            return Rect(left, top, right, bottom)
        }
    }

    override fun onResume() {
        super.onResume()
        if (::backendStatusText.isInitialized) checkBackend()
        if (waitingForOverlayPermission && Settings.canDrawOverlays(this)) {
            waitingForOverlayPermission = false
            continueCapturePermissionFlow()
        }
    }

    private fun buildApp() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(BG))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(18), dp(22), dp(12))
        }
        header.addView(label("PhoneAgent", 27f, TEXT, true))
        header.addView(label("Your personal AI assistant", 13f, MUTED).apply {
            setPadding(0, dp(3), 0, dp(10))
        })
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        backendStatusDot = TextView(this).apply {
            text = "●"
            textSize = 10f
            setTextColor(color(WARNING))
        }
        backendStatusText = label("Checking local backend…", 12f, MUTED)
        statusRow.addView(backendStatusDot)
        statusRow.addView(backendStatusText, LinearLayout.LayoutParams(0, -2, 1f).apply {
            leftMargin = dp(7)
        })
        header.addView(statusRow)
        root.addView(header)

        contentFrame = FrameLayout(this)
        root.addView(contentFrame, LinearLayout.LayoutParams(-1, 0, 1f))

        bottomNavigation = BottomNavigationView(this).apply {
            setBackgroundColor(color(CARD))
            itemIconTintList = null
            labelVisibilityMode = BottomNavigationView.LABEL_VISIBILITY_LABELED
            menu.add(Menu.NONE, TAB_CHAT, Menu.NONE, "Chat")
                .setIcon(android.R.drawable.ic_dialog_email)
            menu.add(Menu.NONE, TAB_CAPTURE, Menu.NONE, "Capture")
                .setIcon(android.R.drawable.ic_menu_camera)
            menu.add(Menu.NONE, TAB_LIBRARY, Menu.NONE, "Library")
                .setIcon(android.R.drawable.ic_menu_gallery)
            menu.add(Menu.NONE, TAB_SETTINGS, Menu.NONE, "Settings")
                .setIcon(android.R.drawable.ic_menu_preferences)
            setOnItemSelectedListener { item ->
                showTab(item.itemId)
                true
            }
        }
        root.addView(bottomNavigation, LinearLayout.LayoutParams(-1, -2))

        setContentView(root)
        bottomNavigation.selectedItemId = TAB_CHAT
        showTab(TAB_CHAT)
    }

    private fun showTab(tab: Int) {
        if (contentFrame.childCount > 0) {
            findFirstScrollView(contentFrame.getChildAt(0))?.let { oldScroll ->
                PhoneAgentSession.tabScrollPositions[currentTab] = oldScroll.scrollY
            }
        }
        currentTab = tab
        messageInput = null
        sendButton = null
        attachmentContainer = null
        messagesContainer = null
        chatScroll = null
        contentFrame.removeAllViews()
        val view = when (tab) {
            TAB_CHAT -> createChatScreen()
            TAB_CAPTURE -> createCaptureScreen()
            TAB_LIBRARY -> createLibraryScreen()
            else -> createSettingsScreen()
        }
        contentFrame.addView(view, FrameLayout.LayoutParams(-1, -1))
        findFirstScrollView(view)?.post {
            val savedY = PhoneAgentSession.tabScrollPositions[tab] ?: 0
            findFirstScrollView(view)?.scrollTo(0, savedY)
        }
    }

    private fun findFirstScrollView(view: View?): ScrollView? {
        if (view == null) return null
        if (view is ScrollView) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findFirstScrollView(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    private fun createChatScreen(): View {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(10))
        }

        val heading = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(2), dp(8))
        }
        val headingText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        headingText.addView(label("PhoneAgent", 21f, TEXT, true))
        headingText.addView(label("Your personal assistant", 12f, MUTED).apply { setPadding(0, dp(2), 0, 0) })
        heading.addView(headingText, LinearLayout.LayoutParams(0, -2, 1f))
        heading.addView(outlineButton("Chats") { showConversationManager() }.apply {
            minHeight = dp(38)
            setPadding(dp(10), 0, dp(10), 0)
        })
        heading.addView(actionButton("＋ New") { createNewConversation() }.apply {
            minHeight = dp(38)
            setPadding(dp(10), 0, dp(10), 0)
        }, LinearLayout.LayoutParams(-2, dp(40)).apply { leftMargin = dp(6) })
        page.addView(heading)

        conversationTitleText = label("Loading conversations…", 12f, MUTED, true).apply {
            setPadding(dp(2), 0, 0, dp(8))
        }
        page.addView(conversationTitleText)

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = true
            isSmoothScrollingEnabled = true
            clipToPadding = false
        }
        val messages = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(12))
        }
        scroll.addView(messages)
        messagesContainer = messages
        chatScroll = scroll
        if (chatHistory.isEmpty()) {
            chatHistory.add(ChatMessage("Hello! I'm PhoneAgent. Ask me anything to get started.", false))
        }
        renderMessages()
        page.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        // Attachment previews live ABOVE the composer, never inside the typing surface.
        val attachmentPreview = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(4), dp(2), dp(6))
        }
        attachmentContainer = attachmentPreview
        renderAttachmentPreview()
        page.addView(attachmentPreview, LinearLayout.LayoutParams(-1, -2))

        val composer = MaterialCardView(this).apply {
            radius = dp(22).toFloat()
            cardElevation = dp(2).toFloat()
            setCardBackgroundColor(color(CARD))
            strokeWidth = dp(1)
            setStrokeColor(ColorStateList.valueOf(color(BORDER)))
            useCompatPadding = false
        }
        val composerContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }

        // Dedicated, uncluttered toolbar: model selector on the left; tools on the right.
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val modelButton = MaterialButton(this).apply {
            text = modelButtonLabel()
            isAllCaps = false
            textSize = 12f
            setTextColor(color(TEXT))
            backgroundTintList = ColorStateList.valueOf(color(BG))
            strokeColor = ColorStateList.valueOf(color(BORDER))
            strokeWidth = dp(1)
            cornerRadius = dp(18)
            minHeight = dp(38)
            minimumHeight = dp(38)
            insetTop = 0
            insetBottom = 0
            setPadding(dp(12), 0, dp(12), 0)
            setOnClickListener { showModelPicker() }
        }
        modelSelectorButton = modelButton
        modelStatusText = modelButton
        toolbar.addView(modelButton, LinearLayout.LayoutParams(-2, dp(38)))

        val tools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun toolButton(text: String, action: () -> Unit): MaterialButton = outlineButton(text, action).apply {
            textSize = 11f
            minHeight = dp(36)
            minimumHeight = dp(36)
            insetTop = 0
            insetBottom = 0
            setPadding(dp(9), 0, dp(9), 0)
        }
        tools.addView(toolButton("＋ Attach") {
            attachmentPicker.launch(arrayOf(
                "image/*", "application/pdf", "text/*", "application/json",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            ))
        })
        tools.addView(toolButton("Voice") { requestVoiceCapture(false) }, LinearLayout.LayoutParams(-2, dp(36)).apply { leftMargin = dp(5) })
        val liveButton = toolButton(if (liveModeActive) "Live · On" else "Live") { toggleLiveMode() }
        liveToolButton = liveButton
        tools.addView(liveButton, LinearLayout.LayoutParams(-2, dp(36)).apply { leftMargin = dp(5) })
        val toolsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            addView(tools)
        }
        toolbar.addView(toolsScroll, LinearLayout.LayoutParams(0, dp(40), 1f).apply {
            leftMargin = dp(7)
        })
        composerContent.addView(toolbar)

        val divider = View(this).apply {
            setBackgroundColor(color(BORDER))
        }
        composerContent.addView(divider, LinearLayout.LayoutParams(-1, dp(1)).apply {
            topMargin = dp(7)
            bottomMargin = dp(5)
        })

        val composerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
        }
        messageInput = TextInputEditText(this).apply {
            hint = "Message PhoneAgent…"
            setHintTextColor(color(MUTED))
            setTextColor(color(TEXT))
            textSize = 15f
            minLines = 1
            maxLines = 5
            background = null
            setPadding(dp(7), dp(9), dp(7), dp(9))
            setText(PhoneAgentSession.chatDraft)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    PhoneAgentSession.chatDraft = s?.toString().orEmpty()
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
            onFocusChangeListener = View.OnFocusChangeListener { view, hasFocus ->
                if (hasFocus) view.post {
                    view.requestRectangleOnScreen(Rect(0, 0, view.width, view.height), true)
                }
            }
        }
        sendButton = MaterialButton(this).apply {
            text = "Send  ↑"
            isAllCaps = false
            textSize = 13f
            setTextColor(Color.WHITE)
            backgroundTintList = ColorStateList.valueOf(color(ACCENT))
            cornerRadius = dp(17)
            minHeight = dp(44)
            minimumHeight = dp(44)
            insetTop = 0
            insetBottom = 0
            setPadding(dp(13), 0, dp(13), 0)
            setOnClickListener { sendMessage() }
        }
        composerRow.addView(messageInput, LinearLayout.LayoutParams(0, -2, 1f))
        composerRow.addView(sendButton, LinearLayout.LayoutParams(-2, dp(44)).apply { leftMargin = dp(5) })
        composerContent.addView(composerRow)

        val bottomTools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(3), dp(4), 0)
        }
        bottomTools.addView(label("Cloud requests always ask first", 10f, MUTED), LinearLayout.LayoutParams(0, -2, 1f))
        bottomTools.addView(label("Speak last reply", 10f, ACCENT, true).apply {
            setPadding(dp(8), dp(5), dp(4), dp(5))
            setOnClickListener { speakLastReply() }
        })
        composerContent.addView(bottomTools)
        composer.addView(composerContent)
        page.addView(composer, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
        return page
    }

    private fun renderAttachmentPreview() {
        val container = attachmentContainer ?: return
        container.removeAllViews()
        val paths = linkedSetOf<String>().apply {
            PhoneAgentSession.pendingAttachmentPath?.let { add(it) }
            addAll(PhoneAgentSession.pendingAttachmentPaths)
        }.toList()
        if (paths.isEmpty()) {
            container.visibility = View.GONE
            return
        }
        container.visibility = View.VISIBLE
        val strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        paths.forEach { path ->
            val file = File(path)
            if (!file.exists()) {
                PhoneAgentSession.pendingAttachmentPaths.remove(path)
                if (PhoneAgentSession.pendingAttachmentPath == path) PhoneAgentSession.pendingAttachmentPath = null
                return@forEach
            }
            val tile = MaterialCardView(this).apply {
                radius = dp(13).toFloat()
                cardElevation = 0f
                setCardBackgroundColor(color(CARD))
                strokeWidth = dp(1)
                setStrokeColor(ColorStateList.valueOf(color(BORDER)))
            }
            val tileBody = FrameLayout(this).apply {
                layoutParams = ViewGroup.LayoutParams(dp(76), dp(76))
            }
            if (file.extension.lowercase() in setOf("png", "jpg", "jpeg", "webp")) {
                tileBody.addView(ImageView(this).apply {
                    layoutParams = FrameLayout.LayoutParams(-1, -1)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setImageBitmap(decodeScreenshotBitmap(file, dp(220), dp(220)))
                    contentDescription = file.name
                })
            } else {
                tileBody.addView(label(file.extension.uppercase().ifBlank { "FILE" }, 12f, TEXT, true).apply {
                    gravity = Gravity.CENTER
                }, FrameLayout.LayoutParams(-1, -1))
            }
            val remove = TextView(this).apply {
                text = "×"
                textSize = 17f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(0xCC101827.toInt())
                }
                contentDescription = "Remove ${file.name}"
                setOnClickListener {
                    PhoneAgentSession.pendingAttachmentPaths.remove(path)
                    if (PhoneAgentSession.pendingAttachmentPath == path) PhoneAgentSession.pendingAttachmentPath = null
                    renderAttachmentPreview()
                }
            }
            tileBody.addView(remove, FrameLayout.LayoutParams(dp(25), dp(25), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(4); rightMargin = dp(4)
            })
            tile.addView(tileBody)
            strip.addView(tile, LinearLayout.LayoutParams(dp(76), dp(76)).apply { rightMargin = dp(7) })
        }
        container.addView(strip)
        container.addView(label("${paths.size} attachment${if (paths.size == 1) "" else "s"} · ready to send", 10f, MUTED).apply {
            setPadding(dp(3), dp(4), 0, 0)
        })
    }

    private fun renderMessages() {
        val container = messagesContainer ?: return
        container.removeAllViews()
        chatHistory.forEach { message ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = if (message.fromUser) Gravity.END else Gravity.START
                setPadding(0, dp(5), 0, dp(5))
            }
            val bubble = MaterialCardView(this).apply {
                radius = dp(18).toFloat()
                cardElevation = 0f
                setCardBackgroundColor(color(if (message.fromUser) USER_BUBBLE else CARD))
                strokeWidth = if (message.fromUser) 0 else dp(1)
                if (!message.fromUser) setStrokeColor(ColorStateList.valueOf(color(BORDER)))
            }
            val bubbleContent = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(11), dp(10), dp(11), dp(10))
            }
            message.attachmentPaths.forEach { path ->
                val file = File(path)
                if (!file.exists()) return@forEach
                val imageFile = file.extension.lowercase() in setOf("png", "jpg", "jpeg", "webp")
                if (imageFile) {
                    val image = ImageView(this).apply {
                        adjustViewBounds = true
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        maxWidth = dp(260)
                        maxHeight = dp(250)
                        setImageBitmap(decodeScreenshotBitmap(file, dp(700), dp(700)))
                        contentDescription = "Attached image: ${file.name}"
                    }
                    bubbleContent.addView(image, LinearLayout.LayoutParams(-1, -2).apply {
                        bottomMargin = if (message.text.isNotBlank()) dp(8) else 0
                    })
                } else {
                    val fileCard = label("▤  ${file.name}", 12f, TEXT, true).apply {
                        setPadding(dp(10), dp(9), dp(10), dp(9))
                        background = android.graphics.drawable.GradientDrawable().apply {
                            cornerRadius = dp(10).toFloat()
                            setColor(0x33203048)
                        }
                    }
                    bubbleContent.addView(fileCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(7) })
                }
            }
            if (message.text.isNotBlank()) {
                val text = label(message.text, 14f, TEXT)
                text.setPadding(dp(2), dp(2), dp(2), dp(2))
                bubbleContent.addView(text)
            }
            bubble.addView(bubbleContent)
            val maxBubbleWidth = (resources.displayMetrics.widthPixels * 0.84f).toInt()
            row.addView(bubble, LinearLayout.LayoutParams(-2, -2).apply { width = maxBubbleWidth.coerceAtMost(dp(340)) })
            container.addView(row)
        }
        chatScroll?.post { chatScroll?.fullScroll(View.FOCUS_DOWN) }
    }

    private fun sendMessage() {
        val input = messageInput ?: return
        val message = input.text?.toString()?.trim().orEmpty()
        val paths = linkedSetOf<String>().apply {
            PhoneAgentSession.pendingAttachmentPath?.let { add(it) }
            addAll(PhoneAgentSession.pendingAttachmentPaths)
        }.toList()
        if (message.isEmpty() && paths.isEmpty()) return

        val hasImages = paths.any { File(it).extension.lowercase() in setOf("png", "jpg", "jpeg", "webp") }

        when (selectedProvider) {
            "auto" -> previewAutomaticRoute(message, paths, hasImages)
            "openrouter" -> {
                val description = if (hasImages) {
                    "This request will send your message and image attachments to the selected OpenRouter model. This is a cloud transmission and may incur charges. Do you approve this one request?"
                } else {
                    "This request will send your message and document attachments to the selected OpenRouter model. This is a cloud transmission and may incur charges. Do you approve this one request?"
                }
                AlertDialog.Builder(this)
                    .setTitle("Approve cloud request")
                    .setMessage(description)
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Approve once") {
                            _, _ -> sendMessageApproved(message, paths, cloudApproved = hasImages,
                                costApproved = true, providerOverride = "openrouter", modelOverride = selectedModel)
                    }
                    .show()
            }
            else -> sendMessageApproved(message, paths, cloudApproved = false, costApproved = false,
                providerOverride = "local", modelOverride = "local-model")
        }
    }

    private fun previewAutomaticRoute(message: String, paths: List<String>, hasImages: Boolean) {
        val token = getApiToken()
        if (token.isBlank()) {
            addChatMessage("No backend token is saved. Open Settings to configure the local connection.", false)
            return
        }
        val mimeTypes = JSONArray()
        paths.forEach { mimeTypes.put(attachmentMimeType(File(it))) }
        val routeRequest = JSONObject()
            .put("message", message)
            .put("attachment_mime_types", mimeTypes)

        sendButton?.isEnabled = false
        executor.execute {
            try {
                val route = backendRequest("POST", "/api/route", routeRequest, token)
                val provider = route.optString("provider", "local")
                val model = route.optString("model", "local-model")
                val labelText = route.optString("label", model)
                val reason = route.optString("reason", "Automatic task routing")
                runOnUiThread {
                    sendButton?.isEnabled = true
                    if (provider == "openrouter") {
                        val imageNote = if (hasImages) "\n\nYour image will be transmitted to the selected vision model." else ""
                        AlertDialog.Builder(this)
                            .setTitle("Automatic model selection")
                            .setMessage("Suggested model: $labelText\n\n$reason\n\nThis sends your request to OpenRouter. Free-tier labels are not a live price guarantee; cloud providers may impose limits or change pricing. Approve this request?" + imageNote)
                            .setNegativeButton("Use Local Qwen") { _, _ ->
                                sendMessageApproved(message, paths, cloudApproved = false, costApproved = false,
                                    providerOverride = "local", modelOverride = "local-model")
                            }
                            .setPositiveButton("Approve cloud once") { _, _ ->
                                sendMessageApproved(message, paths, cloudApproved = hasImages, costApproved = true,
                                    providerOverride = "openrouter", modelOverride = model)
                            }
                            .setNeutralButton("Cancel", null)
                            .show()
                    } else {
                        val note = if (route.optBoolean("image_not_analyzed")) {
                            "\n\nNo configured free vision model is available. The image will remain local and will not be analyzed."
                        } else ""
                        Toast.makeText(this, "Automatic: Local Qwen · $reason", Toast.LENGTH_LONG).show()
                        if (note.isNotEmpty()) {
                            AlertDialog.Builder(this).setTitle("Using Local Qwen")
                                .setMessage(reason + note)
                                .setPositiveButton("Continue") { _, _ ->
                                    sendMessageApproved(message, paths, cloudApproved = false, costApproved = false,
                                        providerOverride = "local", modelOverride = "local-model")
                                }
                                .setNegativeButton("Cancel", null).show()
                        } else {
                            sendMessageApproved(message, paths, cloudApproved = false, costApproved = false,
                                providerOverride = "local", modelOverride = "local-model")
                        }
                    }
                }
            } catch (error: Exception) {
                runOnUiThread {
                    sendButton?.isEnabled = true
                    AlertDialog.Builder(this)
                        .setTitle("Automatic routing unavailable")
                        .setMessage("${error.localizedMessage ?: "Could not determine a route."}\n\nUse Local Qwen instead?")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Use Local Qwen") { _, _ ->
                            sendMessageApproved(message, paths, cloudApproved = false, costApproved = false,
                                providerOverride = "local", modelOverride = "local-model")
                        }.show()
                }
            }
        }
    }

    private fun sendMessageApproved(
        message: String,
        paths: List<String>,
        cloudApproved: Boolean,
        costApproved: Boolean,
        providerOverride: String,
        modelOverride: String
    ) {
        val token = getApiToken()
        val conversationId = activeConversationId
        if (token.isBlank()) {
            addChatMessage("No backend token is saved. Open Settings to configure the local connection.", false)
            return
        }
        if (conversationId.isNullOrBlank()) {
            addChatMessage("Your chat session is still loading. Try again in a moment.", false)
            loadConversations()
            return
        }
        chatHistory.add(ChatMessage(message, true, paths.toList()))
        renderMessages()
        messageInput?.setText("")
        val thinkingIndex = chatHistory.size
        val provider = providerOverride
        val model = modelOverride
        val routeLabel = if (provider == "local") "Local Qwen" else model
        addChatMessage("Sending to $routeLabel…", false)
        sendButton?.isEnabled = false
        messageInput?.isEnabled = false
        val clientMessageId = java.util.UUID.randomUUID().toString()

        executor.execute {
            var reply: String? = null
            var errorMessage: String? = null
            try {
                val attachmentIds = JSONArray()
                paths.forEach { path ->
                    val file = File(path)
                    if (!file.exists() || !file.isFile) throw IllegalStateException("Attachment is no longer available: ${file.name}")
                    if (file.length() > 12L * 1024L * 1024L) throw IllegalStateException("${file.name} exceeds the 12 MiB limit")
                    val originalMime = attachmentMimeType(file)
                    val prepared = if (originalMime.startsWith("image/")) prepareImageForUpload(file)
                        else originalMime to file.readBytes()
                    val mime = prepared.first
                    val upload = JSONObject()
                        .put("filename", if (mime == "image/jpeg") file.name.substringBeforeLast('.') + ".jpg" else file.name)
                        .put("mime_type", mime)
                        .put("data_base64", Base64.encodeToString(prepared.second, Base64.NO_WRAP))
                    val uploaded = backendRequest("POST", "/api/attachments", upload, token)
                    attachmentIds.put(uploaded.getString("id"))
                }
                val body = JSONObject()
                    .put("message", message)
                    .put("conversation_id", conversationId)
                    .put("client_message_id", clientMessageId)
                    .put("provider", provider)
                    .put("model", model)
                    .put("attachment_ids", attachmentIds)
                    .put("cloud_approved", cloudApproved)
                    .put("cost_approved", costApproved)
                val data = backendRequest("POST", "/api/chat", body, token)
                reply = data.optString("reply", "The backend returned an empty reply.")
                val usedProvider = data.optString("provider", provider)
                val usedModel = data.optString("model", model)
                if (usedProvider == "openrouter") reply = "[OpenRouter · $usedModel]\n$reply"
                else reply = "[Local Qwen]\n$reply"
            } catch (error: Exception) {
                errorMessage = error.localizedMessage ?: "Unknown error"
            }
            runOnUiThread {
                if (activeConversationId == conversationId && thinkingIndex in chatHistory.indices) {
                    chatHistory[thinkingIndex] = ChatMessage(reply ?: "Request failed: ${errorMessage ?: "unknown error"}", false)
                    if (reply != null) {
                        lastAssistantReply = reply!!
                        paths.forEach { path ->
                            PhoneAgentSession.pendingAttachmentPaths.remove(path)
                            if (PhoneAgentSession.pendingAttachmentPath == path) PhoneAgentSession.pendingAttachmentPath = null
                        }
                        renderAttachmentPreview()
                        if (liveModeActive) speakText(lastAssistantReply, resumeLive = true)
                    } else if (liveModeActive) {
                        mainHandler.postDelayed({ if (liveModeActive) beginSpeechCapture(true) }, 1200)
                    }
                    renderMessages()
                }
                sendButton?.isEnabled = true
                messageInput?.isEnabled = true
                if (reply != null) loadConversations()
            }
        }
    }

    private fun uploadAttachmentMime(file: File): String = attachmentMimeType(file)

    private fun attachmentMimeType(file: File): String = when (file.extension.lowercase()) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "pdf" -> "application/pdf"
        "md" -> "text/markdown"
        "txt", "log" -> "text/plain"
        "csv" -> "text/csv"
        "json" -> "application/json"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        else -> "application/octet-stream"
    }

    private fun isSupportedAttachment(mime: String, filename: String): Boolean {
        val extension = filename.substringAfterLast('.', "").lowercase()
        return mime.startsWith("image/") && extension in setOf("png", "jpg", "jpeg", "webp") ||
            mime == "application/pdf" || extension in setOf("txt", "md", "csv", "json", "docx", "pptx", "xlsx")
    }

    private fun addPendingAttachment(file: File) {
        if (!file.exists()) return
        if (PhoneAgentSession.pendingAttachmentPaths.size >= 5) {
            Toast.makeText(this, "Maximum five attachments per message.", Toast.LENGTH_SHORT).show()
            return
        }
        if (PhoneAgentSession.pendingAttachmentPaths.none { it == file.absolutePath }) {
            PhoneAgentSession.pendingAttachmentPaths.add(file.absolutePath)
        }
    }

    private fun getDisplayName(uri: Uri): String {
        var name = "attachment"
        val cursor: Cursor? = contentResolver.query(uri, null, null, null, null)
        cursor?.use {
            val index = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && it.moveToFirst()) name = it.getString(index) ?: name
        }
        return name
    }

    private fun modelButtonLabel(): String = when (selectedProvider) {
        "auto" -> "Model: Auto"
        "local" -> "Model: Local Qwen"
        else -> "Model: ${selectedModel.substringAfterLast('/').take(22)}"
    }

    private fun showModelPicker() {
        val token = getApiToken()
        if (token.isBlank()) {
            Toast.makeText(this, "Save the Termux backend token in Settings first.", Toast.LENGTH_SHORT).show()
            return
        }
        executor.execute {
            try {
                val data = backendRequest("GET", "/api/models", token = token)
                val models = data.optJSONArray("openrouter_models") ?: JSONArray()
                runOnUiThread {
                    val list = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(16), dp(8), dp(16), dp(12))
                    }
                    val scroll = ScrollView(this).apply {
                        isFillViewport = true
                        addView(list)
                    }
                    val dialog = AlertDialog.Builder(this)
                        .setTitle("Choose your model")
                        .setView(scroll)
                        .setNegativeButton("Close", null)
                        .create()

                    list.addView(label("Choose how PhoneAgent handles your next message.", 12f, MUTED).apply {
                        setPadding(dp(2), 0, dp(2), dp(12))
                    })

                    fun addChoice(title: String, subtitle: String, provider: String, model: String, tag: String) {
                        val selected = selectedProvider == provider && selectedModel == model
                        val card = MaterialCardView(this).apply {
                            radius = dp(15).toFloat()
                            cardElevation = 0f
                            setCardBackgroundColor(color(if (selected) "#1B3454" else CARD))
                            strokeWidth = dp(if (selected) 2 else 1)
                            setStrokeColor(ColorStateList.valueOf(color(if (selected) ACCENT else BORDER)))
                            isClickable = true
                            isFocusable = true
                        }
                        val row = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(13), dp(12), dp(13), dp(12))
                        }
                        val textColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                        textColumn.addView(label(title, 14f, TEXT, true))
                        textColumn.addView(label(subtitle, 11f, MUTED).apply { setPadding(0, dp(3), 0, 0) })
                        row.addView(textColumn, LinearLayout.LayoutParams(0, -2, 1f))
                        row.addView(label(if (selected) "✓" else tag, 12f, if (selected) GREEN else MUTED, true))
                        card.addView(row)
                        card.setOnClickListener {
                            selectedProvider = provider
                            selectedModel = model
                            preferences.edit().putString("selected_provider", provider)
                                .putString("selected_model", model).apply()
                            modelStatusText?.text = modelButtonLabel()
                            if (provider == "openrouter") {
                                Toast.makeText(this, "Cloud model selected. You'll approve every cloud request.", Toast.LENGTH_SHORT).show()
                            }
                            dialog.dismiss()
                        }
                        list.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                    }

                    addChoice("Automatic", "Chooses a suitable model; routine chat stays local", "auto", "auto", "AUTO")
                    addChoice("Local Qwen", "Private, offline, and no cloud transmission", "local", "local-model", "LOCAL")
                    if (data.optBoolean("openrouter_configured")) {
                        if (models.length() > 0) {
                            list.addView(label("CLOUD MODELS", 10f, MUTED, true).apply {
                                setPadding(dp(3), dp(10), 0, dp(8))
                            })
                        }
                        for (i in 0 until models.length()) {
                            val item = models.optJSONObject(i) ?: continue
                            val id = item.optString("id")
                            if (id.isBlank()) continue
                            val name = item.optString("label", id)
                            val vision = item.optBoolean("supports_vision")
                            val cost = item.optString("cost", "unknown").uppercase()
                            addChoice(name, "$cost · ${if (vision) "Image + text" else "Text only"} · approval required",
                                "openrouter", id, if (vision) "VISION" else "TEXT")
                        }
                    } else {
                        list.addView(label("Cloud models are unavailable. Configure your OpenRouter key in Termux to enable them.", 12f, WARNING).apply {
                            setPadding(dp(3), dp(12), dp(3), dp(4))
                        })
                    }
                    dialog.show()
                    dialog.window?.setLayout((resources.displayMetrics.widthPixels * 0.92f).toInt(),
                        (resources.displayMetrics.heightPixels * 0.78f).toInt())
                }
            } catch (error: Exception) {
                runOnUiThread { Toast.makeText(this, "Could not load models: ${error.localizedMessage}", Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun initializeTextToSpeech() {
        textToSpeech = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                textToSpeech?.language = Locale.getDefault()
                textToSpeech?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = Unit
                    override fun onDone(utteranceId: String?) {
                        if (utteranceId == "phoneagent_live_reply") {
                            mainHandler.post { if (liveModeActive) beginSpeechCapture(true) }
                        }
                    }
                    override fun onError(utteranceId: String?) {
                        if (utteranceId == "phoneagent_live_reply") {
                            mainHandler.postDelayed({ if (liveModeActive) beginSpeechCapture(true) }, 700)
                        }
                    }
                })
            }
        }
    }

    private fun requestVoiceCapture(live: Boolean) {
        if (live && selectedProvider != "local") {
            Toast.makeText(this, "Live mode currently uses local Qwen only. Switch to Local Qwen first.", Toast.LENGTH_LONG).show()
            return
        }
        liveModeActive = live
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            beginSpeechCapture(live)
        } else {
            microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun toggleLiveMode() {
        if (liveModeActive) {
            stopLiveMode()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Start Live mode?")
            .setMessage("Live mode listens only while this screen is active and you have explicitly started it. Android's speech recognition service may process speech outside this device. PhoneAgent does not save audio recordings. Live mode stops when you leave this screen.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Start Live") { _, _ -> requestVoiceCapture(true) }
            .show()
    }

    private fun beginSpeechCapture(live: Boolean) {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            liveModeActive = false
            modelStatusText?.text = modelButtonLabel()
            Toast.makeText(this, "No Android speech recognition service is available.", Toast.LENGTH_LONG).show()
            return
        }
        try {
            if (speechRecognizer == null) {
                speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
                speechRecognizer?.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        speechListening = true
                        if (liveModeActive) liveToolButton?.text = "Live · Listening"
                    }
                    override fun onBeginningOfSpeech() = Unit
                    override fun onRmsChanged(rmsdB: Float) = Unit
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() { speechListening = false }
                    override fun onError(error: Int) {
                        speechListening = false
                        if (liveModeActive && error in setOf(SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT)) {
                            mainHandler.postDelayed({ if (liveModeActive) beginSpeechCapture(true) }, 900)
                        } else if (liveModeActive) {
                            stopLiveMode()
                            Toast.makeText(this@MainActivity, "Live mode stopped because speech recognition failed.", Toast.LENGTH_LONG).show()
                        }
                    }
                    override fun onResults(results: Bundle?) {
                        speechListening = false
                        val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                        if (spoken.isNotBlank()) {
                            messageInput?.setText(spoken)
                            messageInput?.setSelection(spoken.length)
                            if (liveModeActive) sendMessage()
                        } else if (liveModeActive) {
                            mainHandler.postDelayed({ if (liveModeActive) beginSpeechCapture(true) }, 500)
                        }
                    }
                    override fun onPartialResults(partialResults: Bundle?) = Unit
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                })
            } else {
                speechRecognizer?.cancel()
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            speechRecognizer?.startListening(intent)
        } catch (error: Exception) {
            speechListening = false
            if (liveModeActive) stopLiveMode()
            Toast.makeText(this, "Could not start speech recognition: ${error.localizedMessage}", Toast.LENGTH_LONG).show()
        }
    }

    private fun speakLastReply() {
        if (lastAssistantReply.isBlank()) {
            Toast.makeText(this, "There is no assistant reply to read yet.", Toast.LENGTH_SHORT).show()
            return
        }
        speakText(lastAssistantReply, resumeLive = liveModeActive)
    }

    private fun speakText(text: String, resumeLive: Boolean = false) {
        if (liveModeActive) {
            try { speechRecognizer?.cancel() } catch (_: Exception) { }
            speechListening = false
        }
        val utteranceId = if (resumeLive) "phoneagent_live_reply" else "phoneagent_reply"
        val engine = textToSpeech
        if (engine == null) {
            if (resumeLive) mainHandler.postDelayed({ if (liveModeActive) beginSpeechCapture(true) }, 1200)
            return
        }
        val result = engine.speak(text.take(3500), TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        if (resumeLive && result == TextToSpeech.ERROR) {
            mainHandler.postDelayed({ if (liveModeActive) beginSpeechCapture(true) }, 1200)
        }
    }

    private fun stopLiveMode() {
        liveModeActive = false
        speechListening = false
        mainHandler.removeCallbacksAndMessages(null)
        try { speechRecognizer?.cancel() } catch (_: Exception) { }
        textToSpeech?.stop()
        modelStatusText?.text = modelButtonLabel()
        liveToolButton?.text = "Live"
    }

    override fun onPause() {
        if (liveModeActive) stopLiveMode()
        try { speechRecognizer?.cancel() } catch (_: Exception) { }
        speechListening = false
        super.onPause()
    }

    private fun loadConversations() {
        val token = getApiToken()
        if (token.isBlank()) {
            conversationTitleText?.text = "Configure backend token to load chats"
            return
        }
        executor.execute {
            try {
                val response = backendRequest("GET", "/api/conversations", token = token)
                val array = response.optJSONArray("conversations") ?: JSONArray()
                val loaded = mutableListOf<Conversation>()
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    loaded.add(Conversation(
                        item.optString("id"),
                        item.optString("title", "New chat"),
                        item.optInt("message_count", 0)
                    ))
                }
                runOnUiThread {
                    conversations.clear()
                    conversations.addAll(loaded)
                    val savedId = preferences.getString("active_conversation_id", null)
                    val selected = loaded.firstOrNull { it.id == activeConversationId }
                        ?: loaded.firstOrNull { it.id == savedId }
                        ?: loaded.firstOrNull()
                    if (selected != null) {
                        if (selected.id != activeConversationId) switchConversation(selected)
                        else conversationTitleText?.text = selected.title
                    } else {
                        createNewConversation()
                    }
                }
            } catch (error: Exception) {
                runOnUiThread {
                    conversationTitleText?.text = "Could not load chats · tap New to retry"
                }
            }
        }
    }

    private fun createNewConversation() {
        val token = getApiToken()
        if (token.isBlank()) {
            Toast.makeText(this, "Save the Termux backend token in Settings first.", Toast.LENGTH_SHORT).show()
            return
        }
        executor.execute {
            try {
                val response = backendRequest(
                    "POST", "/api/conversations", JSONObject().put("title", "New chat"), token
                )
                val conversation = Conversation(response.getString("id"), response.optString("title", "New chat"), 0)
                runOnUiThread {
                    conversations.add(0, conversation)
                    switchConversation(conversation, loadMessages = false)
                }
            } catch (error: Exception) {
                runOnUiThread { Toast.makeText(this, "Could not create chat: ${error.localizedMessage}", Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun switchConversation(conversation: Conversation, loadMessages: Boolean = true) {
        activeConversationId = conversation.id
        preferences.edit().putString("active_conversation_id", conversation.id).apply()
        conversationTitleText?.text = conversation.title
        chatHistory.clear()
        if (!loadMessages) {
            renderMessages()
            return
        }
        val token = getApiToken()
        executor.execute {
            try {
                val response = backendRequest("GET", "/api/conversations/${conversation.id}/messages", token = token)
                val array = response.optJSONArray("messages") ?: JSONArray()
                val loaded = mutableListOf<ChatMessage>()
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val role = item.optString("role")
                    if (role == "user" || role == "assistant") {
                        var content = item.optString("content")
                        val attached = item.optJSONArray("attachments") ?: JSONArray()
                        val attachmentPaths = mutableListOf<String>()
                        for (attachmentIndex in 0 until attached.length()) {
                            val attachment = attached.optJSONObject(attachmentIndex) ?: continue
                            val mime = attachment.optString("mime_type")
                            val attachmentId = attachment.optString("id")
                            val filename = attachment.optString("filename", "attachment")
                            try {
                                val local = downloadConversationAttachment(attachmentId, filename, mime, token)
                                if (local != null) attachmentPaths.add(local.absolutePath)
                            } catch (_: Exception) { }
                        }
                        loaded.add(ChatMessage(content, role == "user", attachmentPaths))
                    }
                }
                runOnUiThread {
                    if (activeConversationId == conversation.id) {
                        chatHistory.clear()
                        chatHistory.addAll(loaded)
                        renderMessages()
                    }
                }
            } catch (error: Exception) {
                runOnUiThread { Toast.makeText(this, "Could not load conversation history.", Toast.LENGTH_SHORT).show() }
            }
        }
    }

    private fun showConversationManager() {
        val token = getApiToken()
        if (token.isBlank()) {
            Toast.makeText(this, "Save the backend token in Settings first.", Toast.LENGTH_SHORT).show()
            return
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val scroll = ScrollView(this).apply { addView(body) }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Your conversations")
            .setView(scroll)
            .setPositiveButton("Done", null)
            .create()
        fun render() {
            body.removeAllViews()
            if (conversations.isEmpty()) body.addView(label("No saved conversations yet.", 13f, MUTED))
            conversations.forEach { item ->
                val cardView = card()
                val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(10), dp(12), dp(10)) }
                column.addView(label(item.title, 14f, TEXT, true))
                column.addView(label("${item.messageCount} messages", 11f, MUTED).apply { setPadding(0, dp(3), 0, dp(8)) })
                val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                actions.addView(actionButton("Open") {
                    switchConversation(item)
                    dialog.dismiss()
                })
                actions.addView(outlineButton("Rename") { dialog.dismiss(); showRenameConversation(item) }.apply {
                    setPadding(dp(8), 0, dp(8), 0)
                }, LinearLayout.LayoutParams(-2, dp(44)).apply { leftMargin = dp(6) })
                actions.addView(outlineButton("Delete") { dialog.dismiss(); confirmDeleteConversation(item) }.apply {
                    setPadding(dp(8), 0, dp(8), 0)
                }, LinearLayout.LayoutParams(-2, dp(44)).apply { leftMargin = dp(6) })
                column.addView(actions)
                cardView.addView(column)
                body.addView(cardView, matchWrap().apply { bottomMargin = dp(8) })
            }
        }
        render()
        dialog.show()
    }

    private fun showRenameConversation(conversation: Conversation) {
        val input = EditText(this).apply {
            setText(conversation.title)
            setSingleLine(true)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        AlertDialog.Builder(this)
            .setTitle("Rename conversation")
            .setView(input)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                val title = input.text.toString().trim().take(80)
                if (title.isBlank()) return@setPositiveButton
                val token = getApiToken()
                executor.execute {
                    try {
                        backendRequest("PATCH", "/api/conversations/${conversation.id}", JSONObject().put("title", title), token)
                        runOnUiThread {
                            val index = conversations.indexOfFirst { it.id == conversation.id }
                            if (index >= 0) conversations[index] = conversation.copy(title = title)
                            if (activeConversationId == conversation.id) conversationTitleText?.text = title
                            showConversationManager()
                        }
                    } catch (_: Exception) {
                        runOnUiThread { Toast.makeText(this, "Rename failed.", Toast.LENGTH_SHORT).show() }
                    }
                }
            }.show()
    }

    private fun confirmDeleteConversation(conversation: Conversation) {
        AlertDialog.Builder(this)
            .setTitle("Delete conversation?")
            .setMessage("This permanently deletes its saved messages from the local Termux database.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                val token = getApiToken()
                executor.execute {
                    try {
                        backendRequest("DELETE", "/api/conversations/${conversation.id}", token = token)
                        runOnUiThread {
                            conversations.removeAll { it.id == conversation.id }
                            if (activeConversationId == conversation.id) {
                                activeConversationId = null
                                preferences.edit().remove("active_conversation_id").apply()
                                chatHistory.clear()
                                conversationTitleText?.text = "Choose or create a chat"
                            }
                            loadConversations()
                        }
                    } catch (_: Exception) {
                        runOnUiThread { Toast.makeText(this, "Delete failed.", Toast.LENGTH_SHORT).show() }
                    }
                }
            }.show()
    }

    private fun downloadConversationAttachment(id: String, filename: String, mime: String, token: String): File? {
        if (!id.matches(Regex("[0-9a-fA-F-]{36}"))) return null
        val directory = File(cacheDir, "phoneagent_history").apply { mkdirs() }
        val safeName = filename.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)
        val target = File(directory, "${id}_$safeName")
        if (!mime.startsWith("image/")) {
            if (!target.exists()) target.createNewFile()
            return target
        }
        if (target.exists() && target.length() > 0) return target
        val connection = (URL("http://127.0.0.1:8000/api/attachments/$id/content").openConnection() as HttpURLConnection)
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 10000
            connection.readTimeout = 30000
            connection.setRequestProperty("X-PhoneAgent-Token", token)
            if (connection.responseCode !in 200..299) return null
            connection.inputStream.use { input -> target.outputStream().use { output -> input.copyTo(output) } }
            return target
        } finally {
            connection.disconnect()
        }
    }

    private fun prepareImageForUpload(file: File): Pair<String, ByteArray> {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return attachmentMimeType(file) to file.readBytes()
        val maxDimension = 1600
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxDimension || bounds.outHeight / (sample * 2) >= maxDimension) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample.coerceAtLeast(1) }
        val bitmap = BitmapFactory.decodeFile(file.absolutePath, options)
            ?: return attachmentMimeType(file) to file.readBytes()
        try {
            val scale = minOf(1f, maxDimension.toFloat() / maxOf(bitmap.width, bitmap.height).toFloat())
            val scaled = if (scale < 1f) Bitmap.createScaledBitmap(bitmap,
                (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1), true) else bitmap
            try {
                val output = java.io.ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 82, output)
                return "image/jpeg" to output.toByteArray()
            } finally {
                if (scaled !== bitmap) scaled.recycle()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun backendRequest(
        method: String,
        path: String,
        body: JSONObject? = null,
        token: String = getApiToken()
    ): JSONObject {
        var connection: HttpURLConnection? = null
        try {
            connection = (URL("http://127.0.0.1:8000$path").openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 10000
                readTimeout = 150000
                setRequestProperty("X-PhoneAgent-Token", token)
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                }
            }
            if (body != null) connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            val json = if (text.isBlank()) JSONObject() else JSONObject(text)
            if (code !in 200..299) throw IllegalStateException(json.optString("error", "HTTP $code"))
            return json
        } finally {
            connection?.disconnect()
        }
    }

    private fun addChatMessage(text: String, fromUser: Boolean) {
        chatHistory.add(ChatMessage(text, fromUser))
        renderMessages()
    }

    private fun createCaptureScreen(): View {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(20))
        }
        page.addView(label("Screen capture", 23f, TEXT, true))
        page.addView(label("Capture your screen for later use with PhoneAgent.", 14f, MUTED).apply {
            setPadding(0, dp(5), 0, dp(18))
        })
        val card = card()
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        body.addView(label("Capture session", 18f, TEXT, true))
        body.addView(label("Android requires your permission before PhoneAgent can capture the screen.", 13f, MUTED).apply {
            setPadding(0, dp(8), 0, dp(14))
        })
        body.addView(label("Screenshot name", 14f, TEXT, true).apply {
            setPadding(0, dp(2), 0, dp(7))
        })
        val nameLayout = TextInputLayout(this).apply {
            hint = "e.g. project-dashboard"
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            setBoxCornerRadii(dp(14).toFloat(), dp(14).toFloat(), dp(14).toFloat(), dp(14).toFloat())
            setBoxStrokeColor(color(ACCENT))
            setDefaultHintTextColor(ColorStateList.valueOf(color(MUTED)))
        }
        val screenshotNamePreview = label("File name: ${displayScreenshotName(getSavedScreenshotName())}.png", 12f, ACCENT).apply {
            setPadding(dp(2), dp(5), dp(2), dp(5))
        }
        screenshotNameInput = TextInputEditText(this).apply {
            setSingleLine(true)
            setTextColor(color(TEXT))
            setHintTextColor(color(MUTED))
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(getSavedScreenshotName())
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    val draft = s?.toString().orEmpty()
                    PhoneAgentSession.screenshotName = draft
                    screenshotNameInput?.error = null
                    screenshotNamePreview.text = "File name: ${displayScreenshotName(draft)}.png"
                    // The service reads this session value when the floating bubble is tapped.
                    preferences.edit().putString("screenshot_name", draft).apply()
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
            onFocusChangeListener = View.OnFocusChangeListener { view, hasFocus ->
                if (hasFocus) view.post {
                    view.requestRectangleOnScreen(Rect(0, 0, view.width, view.height), true)
                }
            }
        }
        nameLayout.addView(screenshotNameInput)
        body.addView(nameLayout, matchWrap().apply { bottomMargin = dp(2) })
        body.addView(screenshotNamePreview, matchWrap())
        body.addView(label("Your name is saved automatically as you type and stays during this app session. Duplicate names get -2, -3, and so on.", 12f, MUTED).apply {
            setPadding(0, 0, 0, dp(12))
        })
        val start = actionButton("Start screen capture") {
            requestCapture()
        }
        body.addView(start, matchWrap().apply { bottomMargin = dp(8) })
        body.addView(outlineButton("Show floating bubble") { showFloatingBubble() }, matchWrap().apply {
            bottomMargin = dp(8)
        })
        val stop = outlineButton("Stop sharing") { stopCapture() }
        body.addView(stop, matchWrap())
        captureStatusText = label(PhoneAgentSession.captureStatus, 13f, MUTED).apply {
            setPadding(0, dp(14), 0, 0)
        }
        body.addView(captureStatusText)
        card.addView(body)
        page.addView(card, matchWrap())

        val note = card()
        val noteBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }
        noteBody.addView(label("What happens next?", 16f, TEXT, true))
        noteBody.addView(label(
            "After sharing starts, drag the floating P bubble to move it. While dragging, a red Remove bubble target appears at the bottom; drop the bubble there to hide it without stopping screen sharing. Tap the bubble to capture. Screenshots are saved locally.",
            13f, MUTED
        ).apply { setPadding(0, dp(8), 0, 0) })
        note.addView(noteBody)
        page.addView(note, matchWrap().apply { topMargin = dp(14) })
        return makeScrollable(page)
    }

    private fun createLibraryScreen(): View {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(20))
        }
        page.addView(label("Library", 23f, TEXT, true))
        page.addView(label("Browse and preview screenshots saved on this phone.", 14f, MUTED).apply {
            setPadding(0, dp(5), 0, dp(12))
        })
        page.addView(outlineButton("Refresh screenshots") { populateScreenshotLibrary() }, matchWrap())
        page.addView(actionButton("Manage Termux screenshot queue") { showTermuxQueue() }, matchWrap().apply { topMargin = dp(8) })
        page.addView(outlineButton("Manage chat attachments") { showTermuxAttachments() }, matchWrap().apply { topMargin = dp(8) })
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            isSmoothScrollingEnabled = true
            scrollBarStyle = View.SCROLLBARS_INSIDE_INSET
        }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, dp(12))
            tag = "phoneagent_screenshot_list"
        }
        scroll.addView(list)
        page.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        page.post { populateScreenshotLibrary() }
        return page
    }

    private fun showTermuxAttachments() {
        val token = getApiToken()
        if (token.isBlank()) {
            Toast.makeText(this, "Save the backend token in Settings first.", Toast.LENGTH_SHORT).show()
            return
        }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(10), dp(8), dp(10), dp(8)) }
        val scroll = ScrollView(this).apply { addView(body) }
        val dialog = AlertDialog.Builder(this).setTitle("Termux chat attachments").setView(scroll)
            .setPositiveButton("Done", null).create()
        fun refresh() {
            body.removeAllViews()
            body.addView(label("Loading attachments…", 13f, MUTED))
            executor.execute {
                try {
                    val response = backendRequest("GET", "/api/attachments", token = token)
                    val items = response.optJSONArray("attachments") ?: JSONArray()
                    runOnUiThread {
                        body.removeAllViews()
                        if (items.length() == 0) body.addView(label("No saved attachments.", 13f, MUTED))
                        for (index in 0 until items.length()) {
                            val item = items.optJSONObject(index) ?: continue
                            val id = item.optString("id")
                            val name = item.optString("filename", "Attachment")
                            val size = item.optLong("size") / 1024
                            val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(10), dp(8), dp(10), dp(8)) }
                            row.addView(label(name, 13f, TEXT, true))
                            row.addView(label("${item.optString("mime_type")} · ${size} KB", 11f, MUTED))
                            row.addView(outlineButton("Delete") {
                                AlertDialog.Builder(this).setTitle("Delete attachment?")
                                    .setMessage("This removes the stored file and its message attachment link.")
                                    .setNegativeButton("Cancel", null)
                                    .setPositiveButton("Delete") { _, _ ->
                                        executor.execute {
                                            try {
                                                backendRequest("DELETE", "/api/attachments/$id", token = token)
                                                runOnUiThread { refresh() }
                                            } catch (error: Exception) {
                                                runOnUiThread { Toast.makeText(this, "Delete failed: ${error.localizedMessage}", Toast.LENGTH_LONG).show() }
                                            }
                                        }
                                    }.show()
                            }, matchWrap())
                            body.addView(row)
                        }
                    }
                } catch (error: Exception) {
                    runOnUiThread { body.removeAllViews(); body.addView(label("Could not load attachments: ${error.localizedMessage}", 13f, WARNING)) }
                }
            }
        }
        refresh()
        dialog.show()
    }

    private fun screenshotDirectory(): File {
        val base = getExternalFilesDir(android.os.Environment.DIRECTORY_PICTURES) ?: filesDir
        return File(base, "PhoneAgent")
    }

    private fun populateScreenshotLibrary() {
        val list = contentFrame.findViewWithTag<LinearLayout>("phoneagent_screenshot_list") ?: return
        list.removeAllViews()
        val files = screenshotDirectory().listFiles { file ->
            file.isFile && file.extension.equals("png", ignoreCase = true)
        }?.sortedByDescending { it.lastModified() }.orEmpty()
        if (files.isEmpty()) {
            list.addView(card().apply {
                val message = label("No screenshots yet. Start screen sharing and tap the floating P bubble to capture your first screenshot.", 14f, MUTED)
                message.setPadding(dp(16), dp(16), dp(16), dp(16))
                addView(message)
            }, matchWrap())
            return
        }
        files.forEach { file ->
            val item = card()
            item.setOnClickListener { showScreenshotPreview(file) }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }
            val thumb = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                val size = dp(66)
                layoutParams = LinearLayout.LayoutParams(size, size)
                setImageBitmap(decodeScreenshotBitmap(file, 180, 180))
                contentDescription = "Screenshot preview"
            }
            row.addView(thumb)
            val details = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, 0, 0)
            }
            details.addView(label(file.name, 14f, TEXT, true))
            details.addView(label("${file.length() / 1024} KB · ${java.text.SimpleDateFormat("MMM d, HH:mm", java.util.Locale.getDefault()).format(java.util.Date(file.lastModified()))}", 12f, MUTED).apply {
                setPadding(0, dp(4), 0, 0)
            })
            details.addView(label("Tap to preview", 12f, ACCENT).apply { setPadding(0, dp(5), 0, 0) })
            row.addView(details, LinearLayout.LayoutParams(0, -2, 1f))
            item.addView(row)
            list.addView(item, matchWrap().apply { bottomMargin = dp(9) })
        }
    }

    private fun showScreenshotPreview(file: File) {
        if (!file.exists()) return
        val image = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageBitmap(decodeScreenshotBitmap(file, dp(1000), dp(1400)))
            contentDescription = file.name
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        val scroll = ScrollView(this).apply { addView(image) }
        AlertDialog.Builder(this)
            .setTitle(file.name)
            .setView(scroll)
            .setNegativeButton("Close", null)
            .setPositiveButton("Queue on local Termux") { _, _ -> queueScreenshotToBackend(file) }
            .show()
    }

    private fun decodeScreenshotBitmap(file: File, requestedWidth: Int, requestedHeight: Int): android.graphics.Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= requestedWidth &&
            bounds.outHeight / (sample * 2) >= requestedHeight) {
            sample *= 2
        }
        return BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
        })
    }

    private fun queueScreenshotToBackend(file: File) {
        val token = getApiToken()
        if (token.isBlank()) {
            AlertDialog.Builder(this)
                .setMessage("Save your local backend token in Settings before sending screenshots to Termux.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        if (file.length() > 20L * 1024L * 1024L) {
            AlertDialog.Builder(this)
                .setMessage("This screenshot is larger than the backend's 20 MiB upload limit.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        executor.execute {
            var connection: HttpURLConnection? = null
            var resultMessage: String
            try {
                connection = (URL("http://127.0.0.1:8000/api/screenshots").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 10000
                    readTimeout = 30000
                    doOutput = true
                    setRequestProperty("Content-Type", "image/png")
                    setRequestProperty("X-PhoneAgent-Token", token)
                    setFixedLengthStreamingMode(file.length().toInt())
                }
                FileInputStream(file).use { input ->
                    connection.outputStream.use { output -> input.copyTo(output) }
                }
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val response = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                resultMessage = if (code == 201) {
                    val data = JSONObject(response)
                    "Screenshot added to the local Termux queue. Status: ${data.optString("status", "pending")}. It has not been sent to OpenRouter or analyzed yet."
                } else {
                    "Termux rejected the screenshot (HTTP $code). Check that the backend is running and your token is correct."
                }
            } catch (error: Exception) {
                resultMessage = "Could not reach the local Termux backend: ${error.localizedMessage ?: "unknown error"}"
            } finally {
                connection?.disconnect()
            }
            runOnUiThread {
                AlertDialog.Builder(this)
                    .setTitle("Screenshot transfer")
                    .setMessage(resultMessage)
                    .setPositiveButton("OK", null)
                    .show()
            }
        }
    }

    private fun showTermuxQueue() {
        val token = getApiToken()
        if (token.isBlank()) {
            Toast.makeText(this, "Save the backend token in Settings first.", Toast.LENGTH_SHORT).show()
            return
        }
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(8)) }
        val scroll = ScrollView(this).apply { addView(container) }
        val dialog = AlertDialog.Builder(this).setTitle("Local Termux queue").setView(scroll)
            .setNeutralButton("Refresh", null)
            .setPositiveButton("Close", null).create()
        fun refresh() {
            executor.execute {
                try {
                    val response = backendRequest("GET", "/api/screenshots", token = token)
                    val items = response.optJSONArray("screenshots") ?: JSONArray()
                    val limits = response.optJSONObject("limits")
                    runOnUiThread {
                        container.removeAllViews()
                        val count = limits?.optInt("item_count", items.length()) ?: items.length()
                        val bytes = limits?.optLong("total_bytes", 0L) ?: 0L
                        container.addView(label("$count queued item(s) · ${bytes / (1024 * 1024)} MiB used of 500 MiB\nLocal-only: pending items are not processed or sent to a cloud model yet.", 12f, MUTED).apply {
                            setPadding(0, 0, 0, dp(10))
                        })
                        if (items.length() == 0) {
                            container.addView(label("The Termux queue is empty.", 14f, MUTED))
                        }
                        for (index in 0 until items.length()) {
                            val item = items.optJSONObject(index) ?: continue
                            val id = item.optString("id")
                            val filename = item.optString("filename", "Screenshot")
                            val status = item.optString("status", "pending")
                            val sizeKb = item.optLong("size", 0L) / 1024
                            val itemCard = card()
                            val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(10), dp(12), dp(10)) }
                            column.addView(label(filename, 13f, TEXT, true))
                            val queueError = item.optString("error", "")
                            column.addView(label("$status · ${sizeKb} KB" + if (queueError.isNotBlank()) "\n$queueError" else "", 12f, MUTED).apply { setPadding(0, dp(4), 0, dp(8)) })
                            val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                            if (status != "processing") {
                                actions.addView(outlineButton("Retry") { retryQueueScreenshot(id, dialog, ::refresh) })
                            }
                            actions.addView(outlineButton("Delete") { confirmDeleteQueueScreenshot(id, dialog, ::refresh) }, LinearLayout.LayoutParams(-2, dp(44)).apply { leftMargin = dp(8) })
                            column.addView(actions)
                            itemCard.addView(column)
                            container.addView(itemCard, matchWrap().apply { bottomMargin = dp(8) })
                        }
                        if (dialog.isShowing) scroll.post { scroll.fullScroll(View.FOCUS_UP) }
                    }
                } catch (error: Exception) {
                    runOnUiThread {
                        container.removeAllViews()
                        container.addView(label("Could not load the Termux queue: ${error.localizedMessage ?: "connection error"}", 13f, WARNING))
                    }
                }
            }
        }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { refresh() }
            refresh()
        }
        dialog.show()
    }

    private fun retryQueueScreenshot(id: String, dialog: AlertDialog, refresh: () -> Unit) {
        val token = getApiToken()
        executor.execute {
            try {
                backendRequest("POST", "/api/screenshots/$id/retry", JSONObject(), token)
                runOnUiThread {
                    Toast.makeText(this, "Screenshot returned to pending queue. No cloud upload was started.", Toast.LENGTH_SHORT).show()
                    if (dialog.isShowing) refresh()
                }
            } catch (error: Exception) {
                runOnUiThread { Toast.makeText(this, "Retry failed: ${error.localizedMessage}", Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun confirmDeleteQueueScreenshot(id: String, dialog: AlertDialog, refresh: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle("Delete queued screenshot?")
            .setMessage("This deletes the screenshot file and its queue record from Termux.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                val token = getApiToken()
                executor.execute {
                    try {
                        backendRequest("DELETE", "/api/screenshots/$id", token = token)
                        runOnUiThread {
                            Toast.makeText(this, "Queued screenshot deleted.", Toast.LENGTH_SHORT).show()
                            if (dialog.isShowing) refresh()
                        }
                    } catch (error: Exception) {
                        runOnUiThread { Toast.makeText(this, "Delete failed: ${error.localizedMessage}", Toast.LENGTH_LONG).show() }
                    }
                }
            }.show()
    }

    private fun createSettingsScreen(): View {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(20))
        }
        page.addView(label("Settings", 23f, TEXT, true))
        page.addView(label("Manage your private local connection.", 14f, MUTED).apply {
            setPadding(0, dp(5), 0, dp(18))
        })
        val connectionCard = card()
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        body.addView(label("Termux backend", 17f, TEXT, true))
        val configured = getApiToken().isNotBlank()
        settingsStatusText = label(
            if (configured) "Authentication token is saved on this device." else "No authentication token has been saved yet.",
            13f, MUTED
        ).apply { setPadding(0, dp(6), 0, dp(14)) }
        body.addView(settingsStatusText)

        val tokenLayout = TextInputLayout(this).apply {
            hint = "New API token"
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            setBoxCornerRadii(dp(14).toFloat(), dp(14).toFloat(), dp(14).toFloat(), dp(14).toFloat())
            setBoxStrokeColor(color(ACCENT))
            setDefaultHintTextColor(ColorStateList.valueOf(color(MUTED)))
        }
        tokenInput = TextInputEditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            setTextColor(color(TEXT))
            setHintTextColor(color(MUTED))
            setText(PhoneAgentSession.tokenDraft)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    PhoneAgentSession.tokenDraft = s?.toString().orEmpty()
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
            onFocusChangeListener = View.OnFocusChangeListener { view, hasFocus ->
                if (hasFocus) view.post {
                    view.requestRectangleOnScreen(Rect(0, 0, view.width, view.height), true)
                }
            }
        }
        tokenLayout.addView(tokenInput)
        body.addView(tokenLayout, matchWrap())
        body.addView(label("The saved token is never filled into this field or shown again. Enter a new token only when setting up or replacing it.", 12f, MUTED).apply {
            setPadding(0, dp(8), 0, dp(12))
        })
        body.addView(actionButton("Save token") { saveToken() }, matchWrap())
        body.addView(outlineButton("Remove saved token") {
            AlertDialog.Builder(this)
                .setTitle("Remove backend token?")
                .setMessage("PhoneAgent will no longer be able to authenticate with the Termux backend until you save a token again.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Remove") { _, _ ->
                    preferences.edit().remove("api_token").apply()
                    PhoneAgentSession.tokenDraft = ""
                    tokenInput?.setText("")
                    settingsStatusText?.text = "Token removed from this device."
                }
                .show()
        }, matchWrap().apply { topMargin = dp(8) })
        connectionCard.addView(body)
        page.addView(connectionCard, matchWrap())
        return makeScrollable(page)
    }

    private fun saveToken() {
        val token = tokenInput?.text?.toString()?.trim().orEmpty()
        if (token.length < 32) {
            settingsStatusText?.text = "That token looks too short. Check the value in Termux."
            return
        }
        preferences.edit().putString("api_token", token).apply()
        PhoneAgentSession.tokenDraft = ""
        tokenInput?.setText("")
        settingsStatusText?.text = "Token saved. It will stay hidden when you reopen the app."
        checkBackend()
        loadConversations()
    }

    private fun getApiToken(): String = preferences.getString("api_token", "") ?: ""

    private fun checkBackend() {
        if (!::backendStatusText.isInitialized) return
        executor.execute {
            var connected = false
            var connection: HttpURLConnection? = null
            try {
                connection = (URL("http://127.0.0.1:8000/health").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 2500
                    readTimeout = 2500
                }
                connected = connection.responseCode in 200..299
            } catch (_: Exception) {
                connected = false
            } finally {
                connection?.disconnect()
            }
            runOnUiThread {
                if (::backendStatusText.isInitialized) {
                    backendStatusText.text = if (connected) "Termux backend connected" else "Termux backend unavailable"
                    backendStatusText.setTextColor(color(if (connected) GREEN else WARNING))
                    backendStatusDot.setTextColor(color(if (connected) GREEN else WARNING))
                }
            }
        }
    }

    private fun getSavedScreenshotName(): String = PhoneAgentSession.screenshotName

    private fun displayScreenshotName(value: String): String {
        return value.trim().replace(Regex("[^A-Za-z0-9_-]+"), "-")
            .trim('-', '_').take(64).ifBlank { "screenshot" }
    }

    private fun makeScrollable(content: View): View {
        return ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            isSmoothScrollingEnabled = true
            scrollBarStyle = View.SCROLLBARS_INSIDE_INSET
            // Keep scrolling predictable; the persistent scrollbar provides position feedback.
            addView(content, ViewGroup.LayoutParams(-1, -2))
        }
    }

    private fun showFloatingBubble() {
        val intent = Intent(this, ScreenCaptureService::class.java).apply {
            action = "com.phoneagent.companion.SHOW_BUBBLE"
        }
        startService(intent)
        updateCaptureStatus("Requested the floating bubble. This works while a screen-sharing session is active.")
    }

    private fun requestCapture() {
        if (!Settings.canDrawOverlays(this)) {
            waitingForOverlayPermission = true
            updateCaptureStatus("Allow PhoneAgent to display over other apps. Return here afterward to continue.")
            val overlayIntent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(overlayIntent)
            return
        }
        continueCapturePermissionFlow()
    }

    private fun continueCapturePermissionFlow() {
        // Notification permission is optional for this workflow; the floating bubble
        // is the capture control. Android still manages the foreground-service notice.
        launchCaptureConsent()
    }

    private fun launchCaptureConsent() {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        capturePermission.launch(manager.createScreenCaptureIntent())
    }

    private fun stopCapture() {
        stopService(Intent(this, ScreenCaptureService::class.java))
        updateCaptureStatus("Screen sharing stopped.")
    }

    private fun updateCaptureStatus(message: String) {
        PhoneAgentSession.captureStatus = message
        runOnUiThread { captureStatusText?.text = message }
    }

    private fun card(): MaterialCardView = MaterialCardView(this).apply {
        radius = dp(20).toFloat()
        cardElevation = 0f
        setCardBackgroundColor(color(CARD))
        strokeWidth = dp(1)
        setStrokeColor(ColorStateList.valueOf(color(BORDER)))
    }

    private fun label(textValue: String, size: Float, textColor: String, bold: Boolean = false): TextView =
        TextView(this).apply {
            text = textValue
            textSize = size
            setTextColor(color(textColor))
            if (bold) setTypeface(typeface, Typeface.BOLD)
            includeFontPadding = true
        }

    private fun actionButton(textValue: String, action: () -> Unit): MaterialButton =
        MaterialButton(this).apply {
            text = textValue
            isAllCaps = false
            setTextColor(Color.WHITE)
            backgroundTintList = ColorStateList.valueOf(color(ACCENT))
            cornerRadius = dp(14)
            setOnClickListener { action() }
        }

    private fun outlineButton(textValue: String, action: () -> Unit): MaterialButton =
        MaterialButton(this).apply {
            text = textValue
            isAllCaps = false
            setTextColor(color(TEXT))
            backgroundTintList = ColorStateList.valueOf(color(CARD))
            strokeColor = ColorStateList.valueOf(color(BORDER))
            strokeWidth = dp(1)
            cornerRadius = dp(14)
            setOnClickListener { action() }
        }

    private fun matchWrap() = LinearLayout.LayoutParams(-1, -2)
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun color(hex: String): Int = Color.parseColor(hex)

    override fun onDestroy() {
        stopLiveMode()
        try { speechRecognizer?.destroy() } catch (_: Exception) { }
        speechRecognizer = null
        textToSpeech?.stop()
        textToSpeech?.shutdown()
        textToSpeech = null
        executor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val ACTION_ATTACH_SCREENSHOT = "com.phoneagent.companion.ATTACH_SCREENSHOT"
        private const val ACTION_REVIEW_SCREENSHOT = "com.phoneagent.companion.REVIEW_SCREENSHOT"
        private const val EXTRA_SCREENSHOT_PATH = "com.phoneagent.companion.extra.SCREENSHOT_PATH"
        private const val TAB_CHAT = 1
        private const val TAB_CAPTURE = 2
        private const val TAB_LIBRARY = 3
        private const val TAB_SETTINGS = 4

        private const val BG = "#0B1220"
        private const val CARD = "#152238"
        private const val BORDER = "#263750"
        private const val TEXT = "#F3F6FC"
        private const val MUTED = "#A5B3C7"
        private const val ACCENT = "#397FEA"
        private const val USER_BUBBLE = "#24466F"
        private const val GREEN = "#39C98A"
        private const val WARNING = "#E6AE54"
    }
}
