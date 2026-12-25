package com.example.floatingvolume

import android.app.Activity
import android.app.Dialog
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Modular AMOLED / Light bottom-sheet hub for v6.0 Full-Chat Tools:
 * 1. Brain (Mem0 Core Facts CRUD + Pin)
 * 2. Clipboard Vault v4 (SQLite structured URL/email/number chips + sensitive-clip guard)
 * 3. Quick Skill Packs (1-tap offline routines + Skill Pack Editor jump)
 * 4. Local RAG Knowledge (live FTS5/FTS4/BM25 + EmbeddingGemma Vector status)
 */
class ChatToolsSheetsController(
    private val context: Context,
    private val prefs: SharedPreferences,
    private val store: AsmChatRagStore,
    private val orchestrator: AsmModelOrchestrator,
    private val isDarkThemeProvider: () -> Boolean,
    private val isRagEnabledProvider: () -> Boolean,
    private val onToggleRagEnabled: () -> Unit,
    private val onPickRagTxt: () -> Unit,
    private val onInsertPromptText: (String) -> Unit,
    private val onExecuteSkillPack: (SkillPackRepository.SkillPack) -> Unit,
    private val onRefreshChatHeader: () -> Unit
) {
    private var activeDialog: Dialog? = null

    private val isDark: Boolean get() = isDarkThemeProvider()
    private val colorCard: Int get() = if (isDark) 0xFF0E0E12.toInt() else 0xFFFFFFFF.toInt()
    private val colorSurface: Int get() = if (isDark) 0xFF16161D.toInt() else 0xFFF1F5F9.toInt()
    private val colorBorder: Int get() = if (isDark) 0xFF1E1E26.toInt() else 0xFFE2E8F0.toInt()
    private val colorText: Int get() = if (isDark) 0xFFF2F2F5.toInt() else 0xFF0F172A.toInt()
    private val colorMuted: Int get() = if (isDark) 0xFF9CA3AF.toInt() else 0xFF64748B.toInt()
    private val colorMutedBright: Int get() = if (isDark) 0xFFD1D5DB.toInt() else 0xFF334155.toInt()
    private val colorCyan: Int get() = if (isDark) 0xFF00E5FF.toInt() else 0xFF0284C7.toInt()
    private val colorReasoning: Int get() = if (isDark) 0xFFA78BFA.toInt() else 0xFF7C3AED.toInt()
    private val colorSuccess: Int get() = 0xFF10B981.toInt()
    private val colorWarning: Int get() = 0xFFF59E0B.toInt()
    private val colorAccent: Int get() = if (isDark) 0xFF1D4ED8.toInt() else 0xFF2563EB.toInt()
    private val colorDangerText: Int get() = if (isDark) 0xFFF87171.toInt() else 0xFFDC2626.toInt()
    private val colorDangerBg: Int get() = if (isDark) 0xFF1A1114.toInt() else 0xFFFEF2F2.toInt()
    private val colorDangerBorder: Int get() = if (isDark) 0xFF3F1D24.toInt() else 0xFFFECACA.toInt()

    fun dismiss() {
        runCatching { activeDialog?.dismiss() }
        activeDialog = null
    }

    // -------------------------------------------------------------------------
    // 1. MEM0 CORE FACTS ("Brain") SHEET
    // -------------------------------------------------------------------------

    fun openBrainFactsSheet() {
        val facts = store.listCoreFacts(40)
        openSheet("Core Brain · Mem0 Facts (${facts.size}/40)") { bodyCol ->
            bodyCol.addView(TextView(context).apply {
                text = "Pinned facts are automatically injected into every offline chat turn so the agent remembers your preferences."
                setTextColor(colorMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, 0, 0, dp(10))
            })

            val addRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(12)
                }
            }
            val etFact = EditText(context).apply {
                hint = "Add fact (e.g., Prefer concise bullet answers)"
                setHintTextColor(colorMuted)
                setTextColor(colorText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setSingleLine(true)
                minHeight = dp(48)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = makeRoundDrawable(colorSurface, colorBorder, 12)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
            }
            val btnAdd = TextView(context).apply {
                text = "+ Pin"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                minHeight = dp(48)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = makeRoundDrawable(colorAccent, colorAccent, 12)
                setOnClickListener {
                    val txt = etFact.text.toString().trim()
                    if (txt.length >= 3) {
                        store.upsertCoreFact(txt, category = "user", pinned = true)
                        Toast.makeText(context, "Pinned to Core Brain", Toast.LENGTH_SHORT).show()
                        onRefreshChatHeader()
                        openBrainFactsSheet()
                    }
                }
            }
            addRow.addView(etFact)
            addRow.addView(btnAdd)
            bodyCol.addView(addRow)

            if (facts.isEmpty()) {
                bodyCol.addView(TextView(context).apply {
                    text = "No core facts saved yet. Say 'Remember that...' in chat, tap Pin on any message, or add one above."
                    setTextColor(colorMuted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    setPadding(0, dp(4), 0, dp(8))
                })
            } else {
                facts.forEach { fact ->
                    val card = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        background = makeRoundDrawable(colorSurface, if (fact.pinned) colorWarning else colorBorder, 12)
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = dp(8)
                        }
                    }
                    card.addView(TextView(context).apply {
                        val pinMark = if (fact.pinned) "📌 " else ""
                        text = "$pinMark[${fact.category}] ${fact.factText}"
                        setTextColor(colorText)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    })
                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.END
                        setPadding(0, dp(8), 0, 0)
                    }
                    row.addView(makeChip(if (fact.pinned) "Unpin" else "Pin", colorWarning) {
                        store.setCoreFactPinned(fact.id, !fact.pinned)
                        openBrainFactsSheet()
                    }, wrapEnd(6))
                    row.addView(makeChip("Use", colorCyan) {
                        onInsertPromptText(fact.factText)
                        dismiss()
                    }, wrapEnd(6))
                    row.addView(makeDangerChip("Remove") {
                        store.deleteCoreFact(fact.id)
                        onRefreshChatHeader()
                        openBrainFactsSheet()
                    })
                    card.addView(row)
                    bodyCol.addView(card)
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // 2. CLIPBOARD VAULT v4 (SQLite Structured Extracts + Sensitive Guard)
    // -------------------------------------------------------------------------

    fun openClipboardVaultSheet() {
        val entries = store.listClipboardVault(30)
        // Privacy-safe live system clipboard peek (API 33+ skips EXTRA_IS_SENSITIVE passwords/OTPs)
        val liveText = runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val desc = cm?.primaryClipDescription
            val sensitive = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                desc?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) == true
            } else false
            if (sensitive) "" else cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
        }.getOrDefault("")

        openSheet("Clipboard Vault v4 (${entries.size})") { bodyCol ->
            val topActions = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(10)
                }
            }
            if (liveText.isNotBlank()) {
                topActions.addView(makeChip("+ Save Current Clipboard", colorCyan) {
                    store.saveClipboardVaultEntry("Live Clipboard", liveText)
                    Toast.makeText(context, "Saved & extracted into Vault", Toast.LENGTH_SHORT).show()
                    openClipboardVaultSheet()
                }, wrapEnd(8))
            }
            if (entries.isNotEmpty()) {
                topActions.addView(makeDangerChip("Clear All") {
                    store.clearClipboardVault()
                    openClipboardVaultSheet()
                })
            }
            if (topActions.childCount > 0) bodyCol.addView(topActions)

            if (liveText.isNotBlank() && entries.none { it.rawText == liveText }) {
                val liveCard = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = makeRoundDrawable(colorSurface, colorCyan, 12)
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(8)
                    }
                    setOnClickListener {
                        onInsertPromptText(liveText)
                        dismiss()
                    }
                }
                liveCard.addView(TextView(context).apply {
                    text = "LIVE SYSTEM CLIPBOARD · Tap to insert"
                    setTextColor(colorCyan)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    typeface = Typeface.MONOSPACE
                })
                liveCard.addView(TextView(context).apply {
                    text = liveText.take(220)
                    setTextColor(colorText)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    maxLines = 3
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(4), 0, 0)
                })
                bodyCol.addView(liveCard)
            }

            if (entries.isEmpty() && liveText.isBlank()) {
                bodyCol.addView(TextView(context).apply {
                    text = "Clipboard Vault is empty. Copy text or use Extract & Clip from the Floating Orb."
                    setTextColor(colorMuted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    setPadding(0, dp(4), 0, dp(8))
                })
            } else {
                entries.forEach { entry ->
                    val card = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        background = makeRoundDrawable(colorSurface, colorBorder, 12)
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = dp(8)
                        }
                    }
                    card.addView(TextView(context).apply {
                        text = "[${entry.kind}] ${entry.summary}"
                        setTextColor(colorWarning)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        typeface = Typeface.MONOSPACE
                    })
                    card.addView(TextView(context).apply {
                        text = entry.rawText.take(220)
                        setTextColor(colorText)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        maxLines = 3
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(0, dp(4), 0, dp(6))
                    })

                    // Structured extraction chips (URLs, Emails, Numbers)
                    val extracted = (entry.links.take(2).map { "🔗 $it" } +
                        entry.emails.take(2).map { "✉ $it" } +
                        entry.numbers.take(2).map { "# $it" })
                    if (extracted.isNotEmpty()) {
                        val hScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
                        val chipRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                        extracted.forEach { item ->
                            val rawVal = item.substringAfter(" ")
                            chipRow.addView(makeChip(item.take(36), colorCyan) {
                                onInsertPromptText(rawVal)
                                dismiss()
                            }, wrapEnd(6))
                        }
                        hScroll.addView(chipRow)
                        card.addView(hScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = dp(6)
                        })
                    }

                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.END
                    }
                    row.addView(makeChip("Insert", colorCyan) {
                        onInsertPromptText(entry.rawText)
                        dismiss()
                    }, wrapEnd(6))
                    row.addView(makeChip("Pin Fact", colorReasoning) {
                        store.upsertCoreFact(entry.rawText.take(180), category = "clip", pinned = true)
                        Toast.makeText(context, "Pinned clip to Core Brain", Toast.LENGTH_SHORT).show()
                        onRefreshChatHeader()
                    }, wrapEnd(6))
                    row.addView(makeDangerChip("Delete") {
                        store.deleteClipboardVaultEntry(entry.id)
                        openClipboardVaultSheet()
                    })
                    card.addView(row)
                    bodyCol.addView(card)
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // 3. QUICK OFFLINE SKILL PACKS SHEET
    // -------------------------------------------------------------------------

    fun openQuickSkillsSheet() {
        val packs = SkillPackRepository.loadAll(prefs)
        openSheet("Offline Skill Packs (${packs.count { it.enabled }} active)") { bodyCol ->
            val topBar = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(10)
                }
            }
            topBar.addView(makeChip("⚙ Edit Skill Packs", colorCyan) {
                dismiss()
                val act = context as? Activity
                if (act != null) {
                    SkillPackRepository.showEditorDialog(
                        activity = act,
                        prefs = prefs,
                        isDarkTheme = isDark,
                        onRunPack = { pack -> onExecuteSkillPack(pack) },
                        onUpdated = { openQuickSkillsSheet() }
                    )
                } else {
                    Toast.makeText(context, "Open Skill Pack Editor from Customize -> Agent", Toast.LENGTH_SHORT).show()
                }
            })
            bodyCol.addView(topBar)

            packs.forEach { pack ->
                val card = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = makeRoundDrawable(colorSurface, if (pack.enabled) colorBorder else colorCard, 12)
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(8)
                    }
                }
                val info = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(8)
                    }
                }
                info.addView(TextView(context).apply {
                    text = "${pack.icon} ${pack.name}  (/${pack.id})"
                    setTextColor(if (pack.enabled) colorText else colorMuted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    typeface = Typeface.DEFAULT_BOLD
                })
                info.addView(TextView(context).apply {
                    text = pack.description.ifBlank { "Offline compound routine" }
                    setTextColor(colorMuted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                })
                card.addView(info)
                card.addView(TextView(context).apply {
                    text = "Run"
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    minHeight = dp(48)
                    minWidth = dp(60)
                    setPadding(dp(14), dp(8), dp(14), dp(8))
                    background = makeRoundDrawable(colorAccent, colorAccent, 12)
                    setOnClickListener {
                        dismiss()
                        onExecuteSkillPack(pack)
                    }
                })
                bodyCol.addView(card)
            }
        }
    }

    // -------------------------------------------------------------------------
    // 4. LOCAL HYBRID RAG KNOWLEDGE SHEET (FTS5/FTS4/BM25 + Vector)
    // -------------------------------------------------------------------------

    fun openRagDocsSheet() {
        val docs = store.listRagDocuments()
        val snap = orchestrator.getSnapshot()
        val ragEnabled = isRagEnabledProvider()
        val ftsLabel = store.getFtsModeLabel()

        openSheet("Local Hybrid RAG Knowledge") { bodyCol ->
            val engineLabel = if (snap.embedderReady) {
                "Hybrid: $ftsLabel + ${snap.activeEmbedderName ?: "EmbeddingGemma 2"}"
            } else {
                "Lexical: $ftsLabel (Load Slot 2 for Vector)"
            }
            bodyCol.addView(TextView(context).apply {
                text = engineLabel
                setTextColor(if (snap.embedderReady) colorSuccess else colorCyan)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = makeRoundDrawable(colorSurface, if (snap.embedderReady) colorSuccess else colorCyan, 10)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(12)
                }
            })

            val topBtns = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(12)
                }
            }
            topBtns.addView(makeChip("+ Import .txt", colorCyan) {
                dismiss()
                onPickRagTxt()
            }, wrapEnd(8))
            topBtns.addView(makeChip("+ Index Sketch Notes", colorReasoning) {
                val sketchDir = java.io.File(context.filesDir, "sketch_projects")
                val entries = sketchDir.listFiles()?.filter { it.isDirectory }?.take(25).orEmpty()
                if (entries.isEmpty()) {
                    Toast.makeText(context, "No Sketch projects found to index", Toast.LENGTH_SHORT).show()
                } else {
                    val summary = buildString {
                        entries.forEach { proj ->
                            val metaFile = java.io.File(proj, "meta.json")
                            val rawMeta = if (metaFile.exists()) runCatching { metaFile.readText() }.getOrDefault("") else ""
                            appendLine("Sketch Project: ${proj.name}")
                            if (rawMeta.isNotBlank()) appendLine(rawMeta.take(400))
                        }
                    }
                    val doc = store.ingestTextDocument("Sketch Notes (${entries.size})", summary, null)
                    Toast.makeText(context, "Indexed ${doc.title} (${doc.chunkCount} ch)", Toast.LENGTH_SHORT).show()
                    openRagDocsSheet()
                }
            }, wrapEnd(8))
            topBtns.addView(makeChip(if (ragEnabled) "RAG Enabled ✓" else "Enable RAG", if (ragEnabled) colorSuccess else colorMutedBright) {
                onToggleRagEnabled()
                openRagDocsSheet()
            })
            bodyCol.addView(topBtns)

            if (docs.isEmpty()) {
                bodyCol.addView(TextView(context).apply {
                    text = "No local documents indexed yet. Import .txt files, Sketch notes, or Smart Screenshots."
                    setTextColor(colorMuted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                })
            } else {
                docs.forEach { doc ->
                    val card = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(10), dp(8), dp(10), dp(8))
                        background = makeRoundDrawable(colorSurface, colorBorder, 12)
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = dp(8)
                        }
                    }
                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = dp(48)
                    }
                    val cb = CheckBox(context).apply {
                        isChecked = doc.enabled
                        setOnCheckedChangeListener { _, checked ->
                            store.setDocumentEnabled(doc.id, checked)
                            onRefreshChatHeader()
                        }
                    }
                    val previewTv = TextView(context).apply {
                        val firstChunk = store.listChunksForDocumentExport(doc.id).firstOrNull()?.body.orEmpty()
                        text = if (firstChunk.isNotBlank()) firstChunk.take(220) else "(No snippet text available)"
                        setTextColor(colorMuted)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        setPadding(dp(8), dp(6), dp(8), dp(4))
                        visibility = View.GONE
                    }
                    val info = TextView(context).apply {
                        val icon = if (doc.docType == "image") "🖼 " else "📄 "
                        text = "$icon${doc.title} (${doc.chunkCount} ch)"
                        setTextColor(colorText)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = dp(8)
                        }
                        setOnClickListener {
                            previewTv.visibility = if (previewTv.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                        }
                    }
                    val btnDel = makeDangerChip("Remove") {
                        store.deleteRagDocument(doc.id)
                        onRefreshChatHeader()
                        openRagDocsSheet()
                    }
                    row.addView(cb)
                    row.addView(info)
                    row.addView(btnDel)
                    card.addView(row)
                    card.addView(previewTv)
                    bodyCol.addView(card)
                }
            }
        }
    }

    private fun openSheet(title: String, populate: (LinearLayout) -> Unit) {
        dismiss()
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = makeTopRoundedDrawable(colorCard, colorBorder, 20)
            setPadding(dp(16), dp(10), dp(16), dp(18))
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bottom = insets.getInsets(
                WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.ime()
            ).bottom
            v.setPadding(dp(16), dp(10), dp(16), dp(18) + bottom)
            insets
        }
        root.addView(View(context).apply {
            background = makeRoundDrawable(colorBorder, colorBorder, 4)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            }
        })
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        }
        header.addView(TextView(context).apply {
            text = title
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(TextView(context).apply {
            text = "✕"
            setTextColor(colorMutedBright)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            minWidth = dp(48)
            minHeight = dp(48)
            background = makeRoundDrawable(colorSurface, colorBorder, 12)
            setOnClickListener { dismiss() }
        })
        root.addView(header)

        val maxHeight = (context.resources.displayMetrics.heightPixels * 0.62f).toInt().coerceAtLeast(dp(240))
        val scroll = ScrollView(context).apply {
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        populate(body)
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxHeight))

        dialog.setContentView(root)
        dialog.setOnDismissListener {
            if (activeDialog == dialog) activeDialog = null
        }
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            FerritePlatformCompat.setSoftInputAdjustResizeCompat(this)
        }
        activeDialog = dialog
        dialog.show()
    }

    private fun makeChip(label: String, textColor: Int, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(40)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = makeRoundDrawable(colorCard, colorBorder, 10)
            setOnClickListener { onClick() }
        }

    private fun makeDangerChip(label: String, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            setTextColor(colorDangerText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(40)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = makeRoundDrawable(colorDangerBg, colorDangerBorder, 10)
            setOnClickListener { onClick() }
        }

    private fun wrapEnd(endDp: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(endDp)
        }

    private fun makeRoundDrawable(fillColor: Int, strokeColor: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun makeTopRoundedDrawable(fillColor: Int, strokeColor: Int, radiusDp: Int): GradientDrawable {
        val r = dp(radiusDp).toFloat()
        return GradientDrawable().apply {
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
}
