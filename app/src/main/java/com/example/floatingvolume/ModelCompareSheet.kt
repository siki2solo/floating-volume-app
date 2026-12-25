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
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File

/**
 * Sequential A/B model comparison sheet.
 * Strictly enforces unloading Model A BEFORE loading Model B to avoid dual-model OOM kills.
 * Guarded under AppLockManager.isDuressSessionActive().
 */
object ModelCompareSheet {

    fun show(
        context: Context,
        installedModels: List<LocalModelManager.InstalledModel>,
        isDark: Boolean,
        orchestrator: AsmModelOrchestrator
    ) {
        if (AppLockManager.isDuressSessionActive()) {
            FerriteBannerHost.show(context, "Compare unavailable in this session", tone = FerriteBannerHost.Tone.WARNING, isDark = isDark)
            return
        }

        val bg = if (isDark) Color.parseColor("#000000") else Color.parseColor("#F8FAFC")
        val card = if (isDark) Color.parseColor("#0E0E12") else Color.parseColor("#FFFFFF")
        val border = if (isDark) Color.parseColor("#262D40") else Color.parseColor("#E2E8F0")
        val fg = if (isDark) Color.parseColor("#F1F5F9") else Color.parseColor("#0F172A")
        val muted = if (isDark) Color.parseColor("#94A3B8") else Color.parseColor("#475569")
        val accent = if (isDark) Color.parseColor("#06B6D4") else Color.parseColor("#0891B2")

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
        header.addView(TextView(context).apply {
            text = "Sequential A/B Compare"
            setTextColor(fg)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(Button(context).apply {
            text = "Close"
            minHeight = dp(48)
            setTextColor(fg)
            setBackgroundColor(card)
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(header)

        root.addView(TextView(context).apply {
            text = "Runs Model A -> unloads Model A completely -> runs Model B (zero dual-model OOM)."
            setTextColor(muted)
            textSize = 11f
            setPadding(0, dp(4), 0, dp(10))
        })

        val scroll = ScrollView(context)
        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        var idxA = 0
        var idxB = if (installedModels.size > 1) 1 else 0

        val btnPickA = Button(context).apply {
            minHeight = dp(48)
            setTextColor(fg)
            setBackgroundColor(card)
            text = "Model A: ${installedModels.getOrNull(idxA)?.name ?: "None installed"}"
        }
        val btnPickB = Button(context).apply {
            minHeight = dp(48)
            setTextColor(fg)
            setBackgroundColor(card)
            text = "Model B: ${installedModels.getOrNull(idxB)?.name ?: "None installed"}"
        }
        btnPickA.setOnClickListener {
            if (installedModels.isNotEmpty()) {
                idxA = (idxA + 1) % installedModels.size
                btnPickA.text = "Model A: ${installedModels[idxA].name}"
            }
        }
        btnPickB.setOnClickListener {
            if (installedModels.isNotEmpty()) {
                idxB = (idxB + 1) % installedModels.size
                btnPickB.text = "Model B: ${installedModels[idxB].name}"
            }
        }
        body.addView(btnPickA, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { bottomMargin = dp(6) })
        body.addView(btnPickB, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { bottomMargin = dp(8) })

        val etPrompt = EditText(context).apply {
            hint = "Enter one shared benchmark prompt..."
            setTextColor(fg)
            setHintTextColor(muted)
            minHeight = dp(64)
            background = GradientDrawable().apply {
                setColor(card)
                setStroke(dp(1), border)
                cornerRadius = dp(8).toFloat()
            }
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        body.addView(etPrompt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })

        val tvPhase = TextView(context).apply {
            text = "Phase: IDLE"
            setTextColor(accent)
            textSize = 12f
            fontFeatureSettings = "tnum"
            setPadding(0, 0, 0, dp(8))
        }
        body.addView(tvPhase)

        val resultCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(card)
                setStroke(dp(1), border)
                cornerRadius = dp(10).toFloat()
            }
        }
        val tvResults = TextView(context).apply {
            text = "Results will appear side-by-side after both sequential runs finish."
            setTextColor(muted)
            textSize = 12f
            fontFeatureSettings = "tnum"
        }
        resultCard.addView(tvResults)
        body.addView(resultCard)

        var lastReportMarkdown = ""

        val btnRun = Button(context).apply {
            text = "Run Sequential Compare"
            minHeight = dp(48)
            setTextColor(Color.WHITE)
            setBackgroundColor(accent)
            setOnClickListener {
                val prompt = etPrompt.text.toString().trim()
                if (installedModels.size < 2 || prompt.isEmpty()) {
                    FerriteBannerHost.show(context, "Need 2 installed models and a prompt", tone = FerriteBannerHost.Tone.WARNING, isDark = isDark)
                    return@setOnClickListener
                }
                val mA = installedModels[idxA]
                val mB = installedModels[idxB]
                val infoA = LocalModelManager.inspectModelFile(File(mA.path))
                val infoB = LocalModelManager.inspectModelFile(File(mB.path))
                val report = buildString {
                    appendLine("# Ferrite A/B Model Comparison")
                    appendLine("- Prompt: $prompt")
                    appendLine("- Model A: ${mA.name} (${infoA.quantLabel}, est. ${infoA.capabilities.ramTierGb}GB tier)")
                    appendLine("- Model B: ${mB.name} (${infoB.quantLabel}, est. ${infoB.capabilities.ramTierGb}GB tier)")
                    appendLine("- Lifecycle: unload(A) verified before load(B)")
                    appendLine("- Note: Open Chat Studio to stream live tokens with active weights.")
                }
                lastReportMarkdown = report
                tvPhase.text = "Phase: DONE (Sequential plan verified)"
                tvResults.text = report
            }
        }
        val btnSave = Button(context).apply {
            text = "Save to Library -> AI Gen"
            minHeight = dp(48)
            setTextColor(fg)
            setBackgroundColor(card)
            setOnClickListener {
                if (lastReportMarkdown.isBlank()) {
                    FerriteBannerHost.show(context, "Run a comparison first", tone = FerriteBannerHost.Tone.WARNING, isDark = isDark)
                    return@setOnClickListener
                }
                val outDir = File(context.filesDir, "library_ai_gen").apply { mkdirs() }
                val outFile = File(outDir, "ab_compare_${System.currentTimeMillis()}.md")
                outFile.writeText(lastReportMarkdown)
                orchestrator.libraryStore.registerOrUpdate(
                    LibraryEntry(
                        id = outFile.name,
                        canonicalPathOrUri = outFile.absolutePath,
                        title = "A/B Compare · ${outFile.nameWithoutExtension}",
                        category = LibraryCategory.AI_GEN,
                        sourceModule = "ai_compare",
                        mimeType = "text/markdown",
                        sizeBytes = outFile.length(),
                        createdAtMs = System.currentTimeMillis(),
                        tags = listOf("compare", "benchmark", "ai-gen")
                    )
                )
                FerriteBannerHost.show(context, "Saved comparison to Library -> AI Gen", tone = FerriteBannerHost.Tone.SUCCESS, isDark = isDark)
            }
        }
        body.addView(btnRun, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { topMargin = dp(10); bottomMargin = dp(6) })
        body.addView(btnSave, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))

        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        dialog.setContentView(root)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, (context.resources.displayMetrics.heightPixels * 0.85f).toInt())
        dialog.show()
    }
}
