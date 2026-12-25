package com.example.floatingvolume

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/**
 * Editable offline Skill Packs & Compound Routines (v6.0 Wave 1).
 * Persisted as JSON in SharedPreferences (included in JSON Backup/Restore).
 * Runs deterministic Tier-0 device controls (<5 ms, with Undo snapshot) and optional local prompts.
 */
object SkillPackRepository {

    const val KEY_SKILL_PACKS_JSON = "v60_skill_packs_json"

    data class SkillPack(
        val id: String,
        val name: String,
        val icon: String,
        val description: String,
        val enabled: Boolean = true,
        val builtIn: Boolean = false,
        val volumePct: Int? = null,
        val extraDimEnabled: Boolean? = null,
        val sleepTimerMin: Int? = null,
        val eqPreset: String? = null,
        val promptTemplate: String? = null,
        val requiresScreenRead: Boolean = false
    )

    data class SkillExecutionResult(
        val pack: SkillPack,
        val summary: String,
        val undoSnapshot: Tier0CommandRouter.ActionUndoSnapshot?,
        val followUpPrompt: String?,
        val requiresScreenRead: Boolean
    )

    fun defaultPacks(): List<SkillPack> = listOf(
        SkillPack(
            id = "night_study",
            name = "Night Study",
            icon = "🌙",
            description = "Extra Dim ON · Volume 25% · 30m Sleep Timer",
            enabled = true,
            builtIn = true,
            volumePct = 25,
            extraDimEnabled = true,
            sleepTimerMin = 30,
            eqPreset = "flat",
            promptTemplate = null,
            requiresScreenRead = false
        ),
        SkillPack(
            id = "commute_audio",
            name = "Commute Audio",
            icon = "🎧",
            description = "Volume 55% · Vocal EQ · Extra Dim OFF · Quick Briefing",
            enabled = true,
            builtIn = true,
            volumePct = 55,
            extraDimEnabled = false,
            sleepTimerMin = null,
            eqPreset = "vocal",
            promptTemplate = "Give me a crisp 3-bullet briefing from my saved notes and core memories.",
            requiresScreenRead = false
        ),
        SkillPack(
            id = "screen_digest",
            name = "Screen Digest",
            icon = "📄",
            description = "Inspect active screen & summarize key facts, links, and tasks",
            enabled = true,
            builtIn = true,
            volumePct = null,
            extraDimEnabled = null,
            sleepTimerMin = null,
            eqPreset = null,
            promptTemplate = "Summarize the key points, links, and action items on this screen in 3 bullets.",
            requiresScreenRead = true
        ),
        SkillPack(
            id = "focus_lockin",
            name = "Focus Lock-In",
            icon = "🎯",
            description = "Volume 15% · Extra Dim ON · 25m Focus Timer",
            enabled = true,
            builtIn = true,
            volumePct = 15,
            extraDimEnabled = true,
            sleepTimerMin = 25,
            eqPreset = "flat",
            promptTemplate = null,
            requiresScreenRead = false
        )
    )

    fun loadAll(prefs: SharedPreferences): List<SkillPack> {
        val raw = prefs.getString(KEY_SKILL_PACKS_JSON, null)
        if (raw.isNullOrBlank()) return defaultPacks()
        val parsed = parseJsonArray(raw)
        return if (parsed.isEmpty()) defaultPacks() else parsed
    }

    fun loadEnabled(prefs: SharedPreferences): List<SkillPack> =
        loadAll(prefs).filter { it.enabled }

    fun saveAll(prefs: SharedPreferences, packs: List<SkillPack>) {
        prefs.edit().putString(KEY_SKILL_PACKS_JSON, serializePacks(packs)).apply()
    }

    fun upsert(prefs: SharedPreferences, pack: SkillPack): List<SkillPack> {
        val current = loadAll(prefs).toMutableList()
        val idx = current.indexOfFirst { it.id == pack.id }
        if (idx >= 0) {
            current[idx] = pack
        } else {
            current.add(pack)
        }
        saveAll(prefs, current)
        return current
    }

    fun toggleEnabled(prefs: SharedPreferences, id: String, enabled: Boolean): List<SkillPack> {
        val updated = loadAll(prefs).map { if (it.id == id) it.copy(enabled = enabled) else it }
        saveAll(prefs, updated)
        return updated
    }

    fun delete(prefs: SharedPreferences, id: String): List<SkillPack> {
        val updated = loadAll(prefs).filterNot { it.id == id }
        val finalList = if (updated.isEmpty()) defaultPacks() else updated
        saveAll(prefs, finalList)
        return finalList
    }

    fun resetDefaults(prefs: SharedPreferences): List<SkillPack> {
        val defaults = defaultPacks()
        saveAll(prefs, defaults)
        return defaults
    }

    fun exportJson(prefs: SharedPreferences): String = serializePacks(loadAll(prefs))

    fun exportPackSummaryJson(pack: SkillPack): String = serializePacks(listOf(pack))

    fun importJson(prefs: SharedPreferences, rawJson: String): Boolean {
        val parsed = parseJsonArray(rawJson)
        if (parsed.isEmpty()) return false
        saveAll(prefs, parsed)
        return true
    }

    fun findByCommand(prefs: SharedPreferences, rawInput: String): SkillPack? {
        val clean = rawInput.trim()
        if (clean.isBlank()) return null
        val lower = clean.lowercase(Locale.US)
        val query = when {
            lower.startsWith("/skill ") -> lower.substring(7).trim()
            lower.startsWith("run skill ") -> lower.substring(10).trim()
            lower.startsWith("skill ") -> lower.substring(6).trim()
            else -> return null
        }
        if (query.isBlank()) return null
        val enabled = loadEnabled(prefs)
        return enabled.firstOrNull { it.id.equals(query, ignoreCase = true) || it.name.equals(query, ignoreCase = true) }
            ?: enabled.firstOrNull { it.name.lowercase(Locale.US).contains(query) || it.id.lowercase(Locale.US).contains(query) }
    }

    fun executePack(
        context: Context,
        prefs: SharedPreferences,
        pack: SkillPack
    ): SkillExecutionResult {
        val fields = mutableSetOf<String>()
        if (pack.volumePct != null) fields.add(Tier0CommandRouter.FIELD_VOLUME_MUSIC)
        if (pack.extraDimEnabled != null) fields.add(Tier0CommandRouter.FIELD_EXTRA_DIM)
        if (pack.sleepTimerMin != null) fields.add(Tier0CommandRouter.FIELD_SLEEP_TIMER)
        if (!pack.eqPreset.isNullOrBlank()) fields.add(Tier0CommandRouter.FIELD_EQ)

        val snapshot = if (fields.isNotEmpty()) {
            Tier0CommandRouter.captureSnapshot(context, prefs, fields)
        } else null

        val logs = mutableListOf<String>()
        pack.volumePct?.let { pct ->
            val res = Tier0CommandRouter.executeToolWithSnapshot(
                context,
                prefs,
                "set_volume",
                mapOf("stream" to "music", "percent" to pct.coerceIn(0, 100).toString())
            )
            logs.add(res.summary)
        }
        pack.extraDimEnabled?.let { dimOn ->
            val res = Tier0CommandRouter.executeToolWithSnapshot(
                context,
                prefs,
                "set_extra_dim",
                mapOf("enabled" to if (dimOn) "true" else "false")
            )
            logs.add(res.summary)
        }
        pack.sleepTimerMin?.let { mins ->
            val res = Tier0CommandRouter.executeToolWithSnapshot(
                context,
                prefs,
                "set_sleep_timer",
                mapOf("minutes" to mins.coerceIn(1, 180).toString())
            )
            logs.add(res.summary)
        }
        pack.eqPreset?.takeIf { it.isNotBlank() }?.let { eq ->
            val res = Tier0CommandRouter.executeToolWithSnapshot(
                context,
                prefs,
                "apply_eq_preset",
                mapOf("preset" to eq)
            )
            logs.add(res.summary)
        }

        val summary = buildString {
            append("${pack.icon} ${pack.name}")
            if (logs.isNotEmpty()) {
                append(": ")
                append(logs.joinToString(" · "))
            } else if (pack.requiresScreenRead) {
                append(": Reading current screen…")
            } else if (!pack.promptTemplate.isNullOrBlank()) {
                append(": Running prompt…")
            }
        }
        return SkillExecutionResult(
            pack = pack,
            summary = summary,
            undoSnapshot = snapshot,
            followUpPrompt = pack.promptTemplate?.trim()?.takeIf { it.isNotBlank() },
            requiresScreenRead = pack.requiresScreenRead
        )
    }

    /**
     * Compact native AMOLED / Light-Mode modal sheet for managing offline Skill Packs
     * without adding any UI bloat to MainActivity.
     */
    fun showEditorDialog(
        activity: Activity,
        prefs: SharedPreferences,
        isDarkTheme: Boolean,
        onRunPack: ((SkillPack) -> Unit)? = null,
        onUpdated: (() -> Unit)? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val dp = { v: Int ->
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), activity.resources.displayMetrics).toInt()
        }
        val bgColor = Color.parseColor(if (isDarkTheme) "#0A0A0D" else "#FFFFFF")
        val cardColor = Color.parseColor(if (isDarkTheme) "#14141C" else "#F1F5F9")
        val strokeColor = Color.parseColor(if (isDarkTheme) "#242432" else "#CBD5E1")
        val textPrimary = Color.parseColor(if (isDarkTheme) "#F2F2F5" else "#0F172A")
        val textMuted = Color.parseColor(if (isDarkTheme) "#8A8A98" else "#475569")
        val accent = Color.parseColor(if (isDarkTheme) "#00E5FF" else "#0284C7")

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgColor)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val listHost = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scroll = ScrollView(activity).apply {
            addView(listHost)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(320)
            )
        }
        container.addView(scroll)

        var dialogRef: Dialog? = null

        fun renderList() {
            listHost.removeAllViews()
            val packs = loadAll(prefs)
            packs.forEachIndexed { idx, pack ->
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10), dp(9), dp(10), dp(9))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(12).toFloat()
                        setColor(cardColor)
                        setStroke(dp(1), strokeColor)
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { if (idx > 0) topMargin = dp(8) }
                }

                val topRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val tvName = TextView(activity).apply {
                    text = "${pack.icon} ${pack.name}"
                    textSize = 13.5f
                    setTextColor(textPrimary)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val sw = Switch(activity).apply {
                    isChecked = pack.enabled
                    setOnCheckedChangeListener { _, checked ->
                        toggleEnabled(prefs, pack.id, checked)
                        onUpdated?.invoke()
                    }
                }
                topRow.addView(tvName)
                topRow.addView(sw)

                val tvDesc = TextView(activity).apply {
                    text = pack.description.ifBlank { buildSummaryDescription(pack) }
                    textSize = 11f
                    setTextColor(textMuted)
                    setPadding(0, dp(2), 0, dp(6))
                }

                val actionsRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                fun pillBtn(label: String, color: Int, onClick: () -> Unit): TextView {
                    return TextView(activity).apply {
                        text = label
                        textSize = 11f
                        setTextColor(color)
                        setPadding(dp(9), dp(4), dp(9), dp(4))
                        background = GradientDrawable().apply {
                            cornerRadius = dp(8).toFloat()
                            setColor(Color.argb(30, Color.red(color), Color.green(color), Color.blue(color)))
                            setStroke(dp(1), Color.argb(95, Color.red(color), Color.green(color), Color.blue(color)))
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { marginEnd = dp(6) }
                        setOnClickListener { onClick() }
                    }
                }

                actionsRow.addView(pillBtn("▶ Run", accent) {
                    val res = executePack(activity, prefs, pack)
                    Toast.makeText(activity, res.summary, Toast.LENGTH_SHORT).show()
                    onRunPack?.invoke(pack)
                })
                actionsRow.addView(pillBtn("✎ Edit", textPrimary) {
                    showEditSinglePackDialog(activity, prefs, pack, isDarkTheme) {
                        renderList()
                        onUpdated?.invoke()
                    }
                })
                actionsRow.addView(pillBtn("⤴ JSON", accent) {
                    val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("SkillPack JSON", exportPackSummaryJson(pack)))
                    Toast.makeText(activity, "Copied ${pack.name} JSON & summary", Toast.LENGTH_SHORT).show()
                })
                if (!pack.builtIn) {
                    actionsRow.addView(pillBtn("✕ Delete", Color.parseColor("#EF4444")) {
                        delete(prefs, pack.id)
                        renderList()
                        onUpdated?.invoke()
                    })
                }

                card.addView(topRow)
                card.addView(tvDesc)
                card.addView(actionsRow)
                listHost.addView(card)
            }
        }

        renderList()

        var keepOpenOnNew = false
        val rootDialog = FerriteDialogCompat.showDialog(
            context = activity,
            title = "Offline Skill Packs",
            customView = container,
            neutralText = "Reset Defaults",
            onNeutral = {
                resetDefaults(prefs)
                Toast.makeText(activity, "Skill Packs reset to defaults", Toast.LENGTH_SHORT).show()
                onUpdated?.invoke()
            },
            negativeText = "Close",
            positiveText = "+ New Pack",
            onPositive = {
                keepOpenOnNew = true
                showEditSinglePackDialog(activity, prefs, null, isDarkTheme) {
                    renderList()
                    onUpdated?.invoke()
                    showEditorDialog(activity, prefs, isDarkTheme, onRunPack, onUpdated)
                }
            },
            isDark = isDarkTheme
        )
        if (rootDialog != null) {
            dialogRef = rootDialog
        }
        if (keepOpenOnNew) return
    }

    private fun showEditSinglePackDialog(
        activity: Activity,
        prefs: SharedPreferences,
        existing: SkillPack?,
        isDarkTheme: Boolean,
        onSaved: () -> Unit
    ) {
        val dp = { v: Int -> FerriteUiHelpers.dpI(activity, v) }
        val textPrimary = Color.parseColor(if (isDarkTheme) "#F2F2F5" else "#0F172A")
        val hintColor = Color.parseColor(if (isDarkTheme) "#64748B" else "#94A3B8")

        val form = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        fun field(hint: String, initial: String): EditText {
            return EditText(activity).apply {
                this.hint = hint
                setText(initial)
                setTextColor(textPrimary)
                setHintTextColor(hintColor)
                textSize = 13f
                minHeight = dp(48)
            }
        }
        val etName = field("Pack name (e.g. Gym Mode)", existing?.name.orEmpty())
        val etIcon = field("Emoji icon (e.g. ⚡)", existing?.icon ?: "⚡")
        val etVol = field("Media Volume % (optional 0-100)", existing?.volumePct?.toString().orEmpty())
        val etTimer = field("Sleep Timer min (optional 1-180)", existing?.sleepTimerMin?.toString().orEmpty())
        val etEq = field("EQ preset (flat / bass / vocal / treble)", existing?.eqPreset.orEmpty())
        val etPrompt = field("Optional offline AI prompt", existing?.promptTemplate.orEmpty())

        val swDim = Switch(activity).apply {
            text = "Enable Extra Dim"
            setTextColor(textPrimary)
            minHeight = dp(48)
            isChecked = existing?.extraDimEnabled == true
        }
        val swReadScreen = Switch(activity).apply {
            text = "Capture & read active screen"
            setTextColor(textPrimary)
            minHeight = dp(48)
            isChecked = existing?.requiresScreenRead == true
        }

        listOf<View>(etName, etIcon, etVol, etTimer, etEq, swDim, swReadScreen, etPrompt).forEach {
            form.addView(it)
        }

        val scroll = ScrollView(activity).apply { addView(form) }

        FerriteDialogCompat.showDialog(
            context = activity,
            title = if (existing == null) "New Skill Pack" else "Edit Skill Pack",
            customView = scroll,
            positiveText = "Save",
            onPositive = {
                val name = etName.text.toString().trim().ifBlank { "Custom Pack" }.take(32)
                val icon = etIcon.text.toString().trim().ifBlank { "⚡" }.take(4)
                val vol = etVol.text.toString().trim().toIntOrNull()?.coerceIn(0, 100)
                val timer = etTimer.text.toString().trim().toIntOrNull()?.coerceIn(1, 180)
                val eq = etEq.text.toString().trim().lowercase(Locale.US)
                    .takeIf { it in setOf("flat", "bass", "vocal", "treble") }
                val prompt = etPrompt.text.toString().trim().take(240).ifBlank { null }
                val dimOpt: Boolean? = if (swDim.isChecked) true else existing?.extraDimEnabled?.let { false }
                val draft = SkillPack(
                    id = existing?.id ?: ("custom_" + UUID.randomUUID().toString().take(8)),
                    name = name,
                    icon = icon,
                    description = "",
                    enabled = existing?.enabled ?: true,
                    builtIn = existing?.builtIn ?: false,
                    volumePct = vol,
                    extraDimEnabled = dimOpt,
                    sleepTimerMin = timer,
                    eqPreset = eq,
                    promptTemplate = prompt,
                    requiresScreenRead = swReadScreen.isChecked
                )
                upsert(prefs, draft.copy(description = buildSummaryDescription(draft)))
                onSaved()
            },
            negativeText = "Cancel",
            isDark = isDarkTheme
        )
    }

    private fun buildSummaryDescription(pack: SkillPack): String {
        val parts = mutableListOf<String>()
        pack.volumePct?.let { parts.add("Vol $it%") }
        pack.extraDimEnabled?.let { parts.add(if (it) "Dim ON" else "Dim OFF") }
        pack.sleepTimerMin?.let { parts.add("${it}m Timer") }
        pack.eqPreset?.let { parts.add("${it.replaceFirstChar { c -> c.uppercase() }} EQ") }
        if (pack.requiresScreenRead) parts.add("Read Screen")
        if (!pack.promptTemplate.isNullOrBlank()) parts.add("AI Prompt")
        return if (parts.isEmpty()) "Custom offline routine" else parts.joinToString(" · ")
    }

    private fun serializePacks(packs: List<SkillPack>): String {
        val arr = JSONArray()
        for (p in packs) {
            arr.put(
                JSONObject().apply {
                    put("id", p.id)
                    put("name", p.name)
                    put("icon", p.icon)
                    put("description", p.description)
                    put("enabled", p.enabled)
                    put("builtIn", p.builtIn)
                    if (p.volumePct != null) put("volumePct", p.volumePct)
                    if (p.extraDimEnabled != null) put("extraDimEnabled", p.extraDimEnabled)
                    if (p.sleepTimerMin != null) put("sleepTimerMin", p.sleepTimerMin)
                    if (p.eqPreset != null) put("eqPreset", p.eqPreset)
                    if (p.promptTemplate != null) put("promptTemplate", p.promptTemplate)
                    put("requiresScreenRead", p.requiresScreenRead)
                }
            )
        }
        return arr.toString()
    }

    private fun parseJsonArray(raw: String): List<SkillPack> {
        return runCatching {
            val arr = JSONArray(raw)
            val out = mutableListOf<SkillPack>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id").trim()
                val name = o.optString("name").trim()
                if (id.isBlank() || name.isBlank()) continue
                out.add(
                    SkillPack(
                        id = id,
                        name = name,
                        icon = o.optString("icon", "⚡").ifBlank { "⚡" },
                        description = o.optString("description", ""),
                        enabled = o.optBoolean("enabled", true),
                        builtIn = o.optBoolean("builtIn", false),
                        volumePct = if (o.has("volumePct") && !o.isNull("volumePct")) o.optInt("volumePct").coerceIn(0, 100) else null,
                        extraDimEnabled = if (o.has("extraDimEnabled") && !o.isNull("extraDimEnabled")) o.optBoolean("extraDimEnabled") else null,
                        sleepTimerMin = if (o.has("sleepTimerMin") && !o.isNull("sleepTimerMin")) o.optInt("sleepTimerMin").coerceIn(1, 180) else null,
                        eqPreset = o.optString("eqPreset", "").ifBlank { null },
                        promptTemplate = o.optString("promptTemplate", "").ifBlank { null },
                        requiresScreenRead = o.optBoolean("requiresScreenRead", false)
                    )
                )
            }
            out
        }.getOrDefault(emptyList())
    }
}
