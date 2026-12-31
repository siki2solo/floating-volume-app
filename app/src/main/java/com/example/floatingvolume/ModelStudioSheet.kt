package com.example.floatingvolume

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView

/**
 * Dynamic per-model AI Studio sheet. Renders ONLY controls supported by the active model's
 * metadata and runtime format (.litertlm vs .gguf), isolating every setting inside ModelStudioProfileStore.
 */
object ModelStudioSheet {

    fun show(
        context: Context,
        modelTitle: String,
        modelKey: String,
        format: ModelContainerFormat,
        capabilities: ModelCapabilities,
        isDark: Boolean,
        orchestrator: AsmModelOrchestrator,
        onApplied: (ModelStudioProfile) -> Unit = {}
    ) {
        if (AppLockManager.isDuressSessionActive()) {
            FerriteBannerHost.show(context, "AI Studio unavailable in this session", tone = FerriteBannerHost.Tone.WARNING, isDark = isDark)
            return
        }

        val bg = if (isDark) Color.parseColor("#000000") else Color.parseColor("#F8FAFC")
        val card = if (isDark) Color.parseColor("#0E0E12") else Color.parseColor("#FFFFFF")
        val border = if (isDark) Color.parseColor("#262D40") else Color.parseColor("#E2E8F0")
        val fg = if (isDark) Color.parseColor("#F1F5F9") else Color.parseColor("#0F172A")
        val muted = if (isDark) Color.parseColor("#94A3B8") else Color.parseColor("#475569")
        val accent = if (isDark) Color.parseColor("#06B6D4") else Color.parseColor("#0891B2")

        val soc = orchestrator.getSocTopology()
        var working = orchestrator.studioProfileStore.getProfile(modelKey, soc.recommendedThreads)
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(context).apply {
            text = "AI Studio · $modelTitle"
            setTextColor(fg)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
        })
        titleCol.addView(TextView(context).apply {
            text = "${format.label} · ${soc.socName} (${soc.bigCoreCount}B/${soc.littleCoreCount}L · ${soc.thermalStatusLabel})"
            setTextColor(muted)
            textSize = 11f
            fontFeatureSettings = "tnum"
        })
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val btnClose = Button(context).apply {
            text = "Close"
            minHeight = dp(48)
            minWidth = dp(48)
            setTextColor(fg)
            setBackgroundColor(card)
            setOnClickListener { dialog.dismiss() }
        }
        header.addView(btnClose)
        root.addView(header)

        // Capability badge strip
        val badgeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, dp(8))
        }
        capabilities.toBadges().take(6).forEach { badge ->
            badgeRow.addView(TextView(context).apply {
                text = badge.label
                textSize = 10f
                setTextColor(accent)
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = GradientDrawable().apply {
                    setColor(card)
                    setStroke(dp(1), border)
                    cornerRadius = dp(6).toFloat()
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(4)
            })
        }
        root.addView(badgeRow)

        val scroll = ScrollView(context)
        val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        fun sectionCard(label: String): LinearLayout {
            val box = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    setColor(card)
                    setStroke(dp(1), border)
                    cornerRadius = dp(10).toFloat()
                }
            }
            box.addView(TextView(context).apply {
                text = label
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(accent)
                setPadding(0, 0, 0, dp(6))
            })
            content.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            })
            return box
        }

        // One-tap presets
        val presetCard = sectionCard("One-Tap Studio Presets")
        val presetRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val statusHint = TextView(context).apply {
            text = "Active preset: ${working.preset.label} · Est. KV RAM: ${working.estimateKvRamMb()} MB"
            textSize = 11f
            setTextColor(muted)
            fontFeatureSettings = "tnum"
            setPadding(0, dp(6), 0, 0)
        }
        StudioPreset.values().take(3).forEach { p ->
            presetRow.addView(Button(context).apply {
                text = p.label
                textSize = 11f
                minHeight = dp(48)
                setTextColor(fg)
                setBackgroundColor(bg)
                setOnClickListener {
                    working = orchestrator.studioProfileStore.applyPreset(modelKey, p, soc.recommendedThreads)
                    statusHint.text = "Preset applied: ${p.label} · temp=${working.temperature} · KV ${working.estimateKvRamMb()} MB"
                }
            }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(4) })
        }
        val presetRow2 = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        StudioPreset.values().drop(3).forEach { p ->
            presetRow2.addView(Button(context).apply {
                text = p.label
                textSize = 11f
                minHeight = dp(48)
                setTextColor(fg)
                setBackgroundColor(bg)
                setOnClickListener {
                    working = orchestrator.studioProfileStore.applyPreset(modelKey, p, soc.recommendedThreads)
                    statusHint.text = "Preset applied: ${p.label} · ctx=${working.contextWindow} · KV ${working.estimateKvRamMb()} MB"
                }
            }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(4) })
        }
        presetCard.addView(presetRow)
        presetCard.addView(presetRow2)
        presetCard.addView(statusHint)

        // Core Sampling Controls (all text/chat models)
        val samplingCard = sectionCard("Sampling & Context")
        val etSystemPrompt = EditText(context).apply {
            hint = "System prompt template"
            setText(working.systemPrompt)
            setTextColor(fg)
            setHintTextColor(muted)
            textSize = 12f
            minHeight = dp(48)
        }
        samplingCard.addView(etSystemPrompt)

        val tvTemp = TextView(context).apply {
            text = "Temperature: ${"%.2f".format(working.temperature)}"
            setTextColor(fg); textSize = 12f; fontFeatureSettings = "tnum"
        }
        val sbTemp = SeekBar(context).apply {
            max = 200
            progress = (working.temperature * 100).toInt().coerceIn(0, 200)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = p / 100f
                    working = working.copy(temperature = v)
                    tvTemp.text = "Temperature: ${"%.2f".format(v)}"
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        samplingCard.addView(tvTemp)
        samplingCard.addView(sbTemp)

        val tvMinP = TextView(context).apply {
            text = "Min-P: ${"%.2f".format(working.minP)} · Top-P: ${"%.2f".format(working.topP)} · Top-K: ${working.topK}"
            setTextColor(fg); textSize = 12f; fontFeatureSettings = "tnum"
        }
        val sbMinP = SeekBar(context).apply {
            max = 100
            progress = (working.minP * 100).toInt().coerceIn(0, 100)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = p / 100f
                    working = working.copy(minP = v)
                    tvMinP.text = "Min-P: ${"%.2f".format(v)} · Top-P: ${"%.2f".format(working.topP)} · Top-K: ${working.topK}"
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        samplingCard.addView(tvMinP)
        samplingCard.addView(sbMinP)

        val tvCtx = TextView(context).apply {
            text = "Context Window: ${working.contextWindow} tok (Est. KV: ${working.estimateKvRamMb()} MB)"
            setTextColor(fg); textSize = 12f; fontFeatureSettings = "tnum"
        }
        val sbCtx = SeekBar(context).apply {
            max = 15 // steps of 512 from 512..8192
            progress = ((working.contextWindow - 512) / 512).coerceIn(0, 15)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, p: Int, fromUser: Boolean) {
                    val ctx = 512 + p * 512
                    working = working.copy(contextWindow = ctx)
                    tvCtx.text = "Context Window: $ctx tok (Est. KV: ${working.estimateKvRamMb()} MB)"
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        samplingCard.addView(tvCtx)
        samplingCard.addView(sbCtx)

        val etSeed = EditText(context).apply {
            hint = "Seed (-1 = random)"
            setText(working.seed.toString())
            setTextColor(fg)
            setHintTextColor(muted)
            minHeight = dp(48)
            textSize = 12f
        }
        val etStops = EditText(context).apply {
            hint = "Stop sequences (comma-separated)"
            setText(working.stopSequences.joinToString(", "))
            setTextColor(fg)
            setHintTextColor(muted)
            minHeight = dp(48)
            textSize = 12f
        }
        samplingCard.addView(etSeed)
        samplingCard.addView(etStops)

        // Thinking controls (rendered ONLY when model supports thinking)
        if (capabilities.supportsThinking) {
            val thinkCard = sectionCard("Thinking Trace Controls")
            val cbThink = CheckBox(context).apply {
                text = "Enable Thinking"
                isChecked = working.thinkingEnabled
                setTextColor(fg)
                minHeight = dp(48)
                setOnCheckedChangeListener { _, c -> working = working.copy(thinkingEnabled = c) }
            }
            val cbCollapse = CheckBox(context).apply {
                text = "Collapse / Hide <think> Trace"
                isChecked = working.collapseThinkTrace
                setTextColor(fg)
                minHeight = dp(48)
                setOnCheckedChangeListener { _, c -> working = working.copy(collapseThinkTrace = c) }
            }
            thinkCard.addView(cbThink)
            thinkCard.addView(cbCollapse)
        }

        // Vision / Audio controls (rendered ONLY when supported)
        if (capabilities.supportsVision || capabilities.supportsAudio) {
            val mmCard = sectionCard("Multimodal Controls")
            if (capabilities.supportsVision) {
                val tvVis = TextView(context).apply {
                    text = "Vision Max Edge: ${working.visionMaxEdgePx} px"
                    setTextColor(fg); textSize = 12f; fontFeatureSettings = "tnum"
                }
                val sbVis = SeekBar(context).apply {
                    max = 4
                    progress = ((working.visionMaxEdgePx - 256) / 128).coerceIn(0, 4)
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(seekBar: SeekBar?, p: Int, fromUser: Boolean) {
                            val px = 256 + p * 128
                            working = working.copy(visionMaxEdgePx = px)
                            tvVis.text = "Vision Max Edge: $px px"
                        }
                        override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                        override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                    })
                }
                mmCard.addView(tvVis)
                mmCard.addView(sbVis)
            }
            if (capabilities.supportsAudio) {
                mmCard.addView(CheckBox(context).apply {
                    text = "Enable Native Audio Input"
                    isChecked = working.nativeAudioEnabled
                    setTextColor(fg)
                    minHeight = dp(48)
                    setOnCheckedChangeListener { _, c -> working = working.copy(nativeAudioEnabled = c) }
                })
            }
        }

        // Engine-specific controls
        if (format == ModelContainerFormat.LITERT_LM) {
            val rtCard = sectionCard("LiteRT-LM 0.19.1 Engine Controls")
            val delegateRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            StudioDelegateMode.values().forEach { mode ->
                delegateRow.addView(Button(context).apply {
                    text = mode.label
                    textSize = 11f
                    minHeight = dp(48)
                    setTextColor(if (working.delegateMode == mode) bg else fg)
                    setBackgroundColor(if (working.delegateMode == mode) accent else bg)
                    setOnClickListener {
                        working = working.copy(delegateMode = mode)
                        statusHint.text = "Delegate queued: ${mode.label} (Auto fallback NPU->GPU->CPU)"
                    }
                }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(4) })
            }
            rtCard.addView(delegateRow)
            rtCard.addView(CheckBox(context).apply {
                text = "Experimental YNNPACK CPU (guarded on 0.19.1)"
                isChecked = working.ynnpackExperimental
                setTextColor(fg)
                minHeight = dp(48)
                setOnCheckedChangeListener { _, c -> working = working.copy(ynnpackExperimental = c) }
            })
            rtCard.addView(CheckBox(context).apply {
                text = "Recreate Engine on New Chat (LFM3 safety)"
                isChecked = working.recreateEngineOnNewChat
                setTextColor(fg)
                minHeight = dp(48)
                setOnCheckedChangeListener { _, c -> working = working.copy(recreateEngineOnNewChat = c) }
            })
        } else {
            val llamaCard = sectionCard("llama.cpp GGUF Engine Controls (Guarded JNI+)")
            val tvThr = TextView(context).apply {
                text = "Threads: ${working.nThreads} (SoC Rec: ${soc.recommendedThreads} · ${soc.recommendedPinMode.label})"
                setTextColor(fg); textSize = 12f; fontFeatureSettings = "tnum"
            }
            val sbThr = SeekBar(context).apply {
                max = 7
                progress = (working.nThreads - 1).coerceIn(0, 7)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, p: Int, fromUser: Boolean) {
                        val t = p + 1
                        working = working.copy(nThreads = t)
                        tvThr.text = "Threads: $t (SoC Rec: ${soc.recommendedThreads})"
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
            }
            llamaCard.addView(tvThr)
            llamaCard.addView(sbThr)

            val kvRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            KvCachePrecision.values().forEach { kv ->
                kvRow.addView(Button(context).apply {
                    text = kv.label
                    textSize = 11f
                    minHeight = dp(48)
                    setTextColor(fg)
                    setBackgroundColor(bg)
                    setOnClickListener {
                        working = working.copy(kvCachePrecision = kv)
                        tvCtx.text = "Context Window: ${working.contextWindow} tok (Est. KV: ${working.estimateKvRamMb()} MB)"
                    }
                }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(4) })
            }
            llamaCard.addView(kvRow)

            llamaCard.addView(CheckBox(context).apply {
                text = "Flash Attention (guarded)"
                isChecked = working.flashAttention
                setTextColor(fg)
                minHeight = dp(48)
                setOnCheckedChangeListener { _, c -> working = working.copy(flashAttention = c) }
            })
            val loadRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            ModelLoadMode.values().forEach { lm ->
                loadRow.addView(Button(context).apply {
                    text = lm.label
                    textSize = 11f
                    minHeight = dp(48)
                    setTextColor(fg)
                    setBackgroundColor(bg)
                    setOnClickListener { working = working.copy(loadMode = lm) }
                }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(4) })
            }
            llamaCard.addView(loadRow)

            val etLora = EditText(context).apply {
                hint = "LoRA adapter path (Pending native support)"
                setText(working.loraAdapterPath)
                setTextColor(muted)
                setHintTextColor(muted)
                isEnabled = false
                isFocusable = false
                isFocusableInTouchMode = false
                alpha = 0.65f
                minHeight = dp(48)
                textSize = 12f
            }
            val etDraft = EditText(context).apply {
                hint = "Draft model path (Pending native support)"
                setText(working.draftModelPath)
                setTextColor(muted)
                setHintTextColor(muted)
                isEnabled = false
                isFocusable = false
                isFocusableInTouchMode = false
                alpha = 0.65f
                minHeight = dp(48)
                textSize = 12f
            }
            val tvPending = TextView(context).apply {
                text = "Pending native support: LoRA, Draft Model, Chat Template override, and CPU core pinning."
                textSize = 11f
                setTextColor(muted)
                setPadding(0, dp(4), 0, 0)
            }
            llamaCard.addView(etLora)
            llamaCard.addView(etDraft)
            llamaCard.addView(tvPending)
        }

        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Footer Actions
        val footer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        val btnReset = Button(context).apply {
            text = "Reset Rec"
            minHeight = dp(48)
            setTextColor(fg)
            setBackgroundColor(card)
            setOnClickListener {
                working = orchestrator.studioProfileStore.resetToRecommended(modelKey, soc.recommendedThreads)
                onApplied(working)
                FerriteBannerHost.show(context, "Reset to recommended defaults", tone = FerriteBannerHost.Tone.INFO, isDark = isDark)
                dialog.dismiss()
            }
        }
        val btnSave = Button(context).apply {
            text = "Save Profile"
            minHeight = dp(48)
            setTextColor(Color.WHITE)
            setBackgroundColor(accent)
            setOnClickListener {
                val seedVal = etSeed.text.toString().trim().toIntOrNull() ?: -1
                val stops = etStops.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() }
                val saved = orchestrator.saveStudioProfile(
                    working.copy(
                        systemPrompt = etSystemPrompt.text.toString().trim().ifEmpty { working.systemPrompt },
                        seed = seedVal,
                        stopSequences = stops
                    )
                )
                onApplied(saved)
                FerriteBannerHost.show(context, "Saved AI Studio profile for $modelTitle", tone = FerriteBannerHost.Tone.SUCCESS, isDark = isDark)
                dialog.dismiss()
            }
        }
        footer.addView(btnReset, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) })
        footer.addView(btnSave, LinearLayout.LayoutParams(0, dp(48), 1f))
        root.addView(footer)

        dialog.setContentView(root)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, (context.resources.displayMetrics.heightPixels * 0.88f).toInt())
        dialog.show()
    }
}
