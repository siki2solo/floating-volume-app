package com.example.floatingvolume

/**
 * Pure-Kotlin immutable configuration snapshot, validators, and legacy migration helpers
 * for the 5-category Ferrite Files Settings experience (zero android.* dependencies).
 *
 * Categories: General, Interface, File list, Compression, Elevated Access.
 * Intentionally omits Plugins, Pro locks, .7z LZMA2/solid stubs, and su/SELinux options.
 */
data class FilesSettingsConfig(
    // ---- General ----
    val homeFolder: String = DEFAULT_HOME_FOLDER,
    val archiveOpenAction: ArchiveOpenAction = ArchiveOpenAction.SHOW_MENU,
    val externalArchiveOpenAction: ExternalArchiveAction = ExternalArchiveAction.SHOW_MENU,
    val fileOpenAction: FileOpenAction = FileOpenAction.SHOW_MENU,
    val confirmAbort: Boolean = true,
    val confirmOverwrite: Boolean = true,
    val backButtonAction: BackAction = BackAction.GO_PARENT,
    val deleteAfterCompression: Boolean = false,
    val interactivePaste: Boolean = true,
    val useCustomArchiveFolder: Boolean = false,
    val customArchiveFolder: String = DEFAULT_ARCHIVE_FOLDER,

    // ---- Interface ----
    val headerAccent: HeaderAccent = HeaderAccent.THEME,
    val folderIconColor: FolderColor = FolderColor.DEFAULT,
    val listItemSize: ItemSize = ItemSize.NORMAL,
    val fontSize: FontScale = FontScale.NORMAL,
    val showFab: Boolean = true,
    val semiTransparentFab: Boolean = true,
    val animationsEnabled: Boolean = true,
    val fastScrollThumb: Boolean = true,

    // ---- File list ----
    val sortBy: SortOption = SortOption.NAME,
    val sortAscending: Boolean = true,
    val showParentRow: Boolean = true,
    val showHiddenFiles: Boolean = false,
    val listMode: ListModeOption = ListModeOption.DETAILED,
    val showSize: Boolean = true,
    val showDate: Boolean = true,
    val showTime: Boolean = true,
    val thumbImages: Boolean = true,
    val thumbVideos: Boolean = true,
    val thumbAlbumArt: Boolean = true,
    val thumbPdf: Boolean = false,          // Default Off for device safety
    val thumbApkIcons: Boolean = true,
    val squareThumbnails: Boolean = false,

    // ---- Compression ----
    val directOpenFromArchive: Boolean = true,
    val zipCompressionLevel: Int = 6,       // 0, 1, 6, 7, 9
    val zipCharset: String = "UTF-8",
    val parallelismThreads: Int = 2,        // 1..min(4, cores)
    val pipeTarGz: Boolean = true,

    // ---- Elevated Access ----
    val elevatedMode: ElevatedAccessMode = ElevatedAccessMode.AUTO,
    val useElevatedForDataObb: Boolean = true,
    val elevatedFileOps: Boolean = true
) {
    enum class ArchiveOpenAction(val label: String) {
        SHOW_MENU("Show menu"),
        VIEW_CONTENTS("View contents"),
        EXTRACT_HERE("Extract here")
    }

    enum class ExternalArchiveAction(val label: String) {
        SHOW_MENU("Show menu"),
        VIEW_AND_RETURN("View & return"),
        EXTRACT_AND_FINISH("Extract & finish")
    }

    enum class FileOpenAction(val label: String) {
        SHOW_MENU("Show menu"),
        OPEN_WITH_APP("Open with app"),
        TEXT_VIEWER("Built-in text viewer")
    }

    enum class BackAction(val label: String) {
        GO_PARENT("Go to parent folder"),
        EXIT_TO_HOME_FIRST("Exit to Home root first")
    }

    enum class HeaderAccent(val label: String, val darkHex: String, val lightHex: String) {
        THEME("Dynamic / Theme", "#0A0A0D", "#FFFFFF"),
        CYAN("Cyan", "#0B242B", "#ECFEFF"),
        BLUE("Blue", "#0E1D33", "#EFF6FF"),
        EMERALD("Emerald", "#0B261E", "#ECFDF5"),
        NEUTRAL("Neutral", "#16161D", "#F1F5F9")
    }

    enum class FolderColor(val label: String, val darkFg: String, val lightFg: String, val stroke: String) {
        DEFAULT("Default", "#93C5FD", "#1D4ED8", "#2563EB"),
        CYAN("Cyan", "#67E8F9", "#0E7490", "#06B6D4"),
        AMBER("Amber", "#FCD34D", "#B45309", "#D97706"),
        BLUE("Blue", "#60A5FA", "#1E40AF", "#3B82F6"),
        EMERALD("Emerald", "#6EE7B7", "#047857", "#10B981"),
        SLATE("Slate", "#CBD5E1", "#334155", "#64748B")
    }

    enum class ItemSize(val label: String, val rowMinDp: Int, val badgeDp: Int) {
        COMPACT("Compact", 44, 28),
        NORMAL("Normal", 58, 36),
        LARGE("Large", 70, 44)
    }

    enum class FontScale(val label: String, val titleSp: Float, val metaSp: Float) {
        SMALL("Small", 12.5f, 10f),
        NORMAL("Normal", 14.5f, 11f),
        LARGE("Large", 16.5f, 12.5f)
    }

    enum class SortOption(val label: String) {
        NAME("Name"),
        SIZE("Size"),
        DATE("Date"),
        TYPE("Type")
    }

    enum class ListModeOption(val label: String) {
        DETAILED("Detailed"),
        COMPACT("Compact"),
        GRID("Grid")
    }

    enum class ElevatedAccessMode(val label: String) {
        AUTO("Auto"),
        SHELL_DAEMON("Ferrite Shell Daemon"),
        WIRELESS_ADB("Wireless ADB"),
        DISABLED("Disabled")
    }

    fun sanitized(availableCores: Int = 4): FilesSettingsConfig {
        val maxThreads = availableCores.coerceIn(1, 4)
        return copy(
            homeFolder = sanitizeFolderPath(homeFolder) ?: DEFAULT_HOME_FOLDER,
            customArchiveFolder = sanitizeFolderPath(customArchiveFolder) ?: DEFAULT_ARCHIVE_FOLDER,
            zipCompressionLevel = normalizeZipLevel(zipCompressionLevel),
            zipCharset = normalizeCharset(zipCharset),
            parallelismThreads = parallelismThreads.coerceIn(1, maxThreads)
        )
    }

    fun toMap(): Map<String, String> = mapOf(
        "homeFolder" to homeFolder,
        "archiveOpenAction" to archiveOpenAction.name,
        "externalArchiveOpenAction" to externalArchiveOpenAction.name,
        "fileOpenAction" to fileOpenAction.name,
        "confirmAbort" to confirmAbort.toString(),
        "confirmOverwrite" to confirmOverwrite.toString(),
        "backButtonAction" to backButtonAction.name,
        "deleteAfterCompression" to deleteAfterCompression.toString(),
        "interactivePaste" to interactivePaste.toString(),
        "useCustomArchiveFolder" to useCustomArchiveFolder.toString(),
        "customArchiveFolder" to customArchiveFolder,
        "headerAccent" to headerAccent.name,
        "folderIconColor" to folderIconColor.name,
        "listItemSize" to listItemSize.name,
        "fontSize" to fontSize.name,
        "showFab" to showFab.toString(),
        "semiTransparentFab" to semiTransparentFab.toString(),
        "animationsEnabled" to animationsEnabled.toString(),
        "fastScrollThumb" to fastScrollThumb.toString(),
        "sortBy" to sortBy.name,
        "sortAscending" to sortAscending.toString(),
        "showParentRow" to showParentRow.toString(),
        "showHiddenFiles" to showHiddenFiles.toString(),
        "listMode" to listMode.name,
        "showSize" to showSize.toString(),
        "showDate" to showDate.toString(),
        "showTime" to showTime.toString(),
        "thumbImages" to thumbImages.toString(),
        "thumbVideos" to thumbVideos.toString(),
        "thumbAlbumArt" to thumbAlbumArt.toString(),
        "thumbPdf" to thumbPdf.toString(),
        "thumbApkIcons" to thumbApkIcons.toString(),
        "squareThumbnails" to squareThumbnails.toString(),
        "directOpenFromArchive" to directOpenFromArchive.toString(),
        "zipCompressionLevel" to zipCompressionLevel.toString(),
        "zipCharset" to zipCharset,
        "parallelismThreads" to parallelismThreads.toString(),
        "pipeTarGz" to pipeTarGz.toString(),
        "elevatedMode" to elevatedMode.name,
        "useElevatedForDataObb" to useElevatedForDataObb.toString(),
        "elevatedFileOps" to elevatedFileOps.toString()
    )

    companion object {
        const val PREFS_NAME = "ferrite_files_settings"
        const val DEFAULT_HOME_FOLDER = "/storage/emulated/0"
        const val DEFAULT_ARCHIVE_FOLDER = "/storage/emulated/0/Archives"

        val ALLOWED_ZIP_LEVELS: List<Int> = listOf(0, 1, 6, 7, 9)
        val ALLOWED_CHARSETS: List<String> = listOf("UTF-8", "CP437", "ISO-8859-1", "Windows-1252")

        fun zipLevelLabel(level: Int): String = when (normalizeZipLevel(level)) {
            0 -> "Store (0)"
            1 -> "Fast (1)"
            6 -> "Default (6)"
            7 -> "Balanced (7)"
            9 -> "Best (9)"
            else -> "Default (6)"
        }

        fun normalizeZipLevel(raw: Int): Int {
            return if (raw in ALLOWED_ZIP_LEVELS) raw else raw.coerceIn(0, 9).let { c ->
                ALLOWED_ZIP_LEVELS.minByOrNull { kotlin.math.abs(it - c) } ?: 6
            }
        }

        fun normalizeCharset(raw: String?): String {
            val clean = raw?.trim().orEmpty()
            return ALLOWED_CHARSETS.firstOrNull { it.equals(clean, ignoreCase = true) } ?: "UTF-8"
        }

        /**
         * Validates folder path, normalizing duplicate slashes and rejecting traversal segments (.. / .).
         */
        fun sanitizeFolderPath(raw: String?): String? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty() || !trimmed.startsWith("/")) return null
            val parts = trimmed.replace('\\', '/').split('/')
            val out = mutableListOf<String>()
            for (p in parts) {
                if (p.isEmpty()) continue
                if (p == "." || p == "..") return null
                out.add(p)
            }
            return if (out.isEmpty()) "/" else "/" + out.joinToString("/")
        }

        fun fromMap(
            map: Map<String, String>,
            legacyViewMode: String? = null,
            legacySortField: String? = null,
            legacySortAsc: Boolean? = null,
            legacyShowHidden: Boolean? = null,
            availableCores: Int = 4
        ): FilesSettingsConfig {
            val def = FilesSettingsConfig()
            fun b(k: String, d: Boolean) = map[k]?.toBooleanStrictOrNull() ?: d
            fun i(k: String, d: Int) = map[k]?.toIntOrNull() ?: d
            val listModeRaw = map["listMode"] ?: legacyViewMode
            val sortRaw = map["sortBy"] ?: legacySortField
            return FilesSettingsConfig(
                homeFolder = sanitizeFolderPath(map["homeFolder"]) ?: def.homeFolder,
                archiveOpenAction = runCatching { ArchiveOpenAction.valueOf(map["archiveOpenAction"] ?: "") }.getOrDefault(def.archiveOpenAction),
                externalArchiveOpenAction = runCatching { ExternalArchiveAction.valueOf(map["externalArchiveOpenAction"] ?: "") }.getOrDefault(def.externalArchiveOpenAction),
                fileOpenAction = runCatching { FileOpenAction.valueOf(map["fileOpenAction"] ?: "") }.getOrDefault(def.fileOpenAction),
                confirmAbort = b("confirmAbort", def.confirmAbort),
                confirmOverwrite = b("confirmOverwrite", def.confirmOverwrite),
                backButtonAction = runCatching { BackAction.valueOf(map["backButtonAction"] ?: "") }.getOrDefault(def.backButtonAction),
                deleteAfterCompression = b("deleteAfterCompression", def.deleteAfterCompression),
                interactivePaste = b("interactivePaste", def.interactivePaste),
                useCustomArchiveFolder = b("useCustomArchiveFolder", def.useCustomArchiveFolder),
                customArchiveFolder = sanitizeFolderPath(map["customArchiveFolder"]) ?: def.customArchiveFolder,
                headerAccent = runCatching { HeaderAccent.valueOf(map["headerAccent"] ?: "") }.getOrDefault(def.headerAccent),
                folderIconColor = runCatching { FolderColor.valueOf(map["folderIconColor"] ?: "") }.getOrDefault(def.folderIconColor),
                listItemSize = runCatching { ItemSize.valueOf(map["listItemSize"] ?: "") }.getOrDefault(def.listItemSize),
                fontSize = runCatching { FontScale.valueOf(map["fontSize"] ?: "") }.getOrDefault(def.fontSize),
                showFab = b("showFab", def.showFab),
                semiTransparentFab = b("semiTransparentFab", def.semiTransparentFab),
                animationsEnabled = b("animationsEnabled", def.animationsEnabled),
                fastScrollThumb = b("fastScrollThumb", def.fastScrollThumb),
                sortBy = runCatching { SortOption.valueOf(sortRaw ?: "") }.getOrDefault(def.sortBy),
                sortAscending = map["sortAscending"]?.toBooleanStrictOrNull() ?: legacySortAsc ?: def.sortAscending,
                showParentRow = b("showParentRow", def.showParentRow),
                showHiddenFiles = map["showHiddenFiles"]?.toBooleanStrictOrNull() ?: legacyShowHidden ?: def.showHiddenFiles,
                listMode = runCatching { ListModeOption.valueOf(listModeRaw ?: "") }.getOrDefault(def.listMode),
                showSize = b("showSize", def.showSize),
                showDate = b("showDate", def.showDate),
                showTime = b("showTime", def.showTime),
                thumbImages = b("thumbImages", def.thumbImages),
                thumbVideos = b("thumbVideos", def.thumbVideos),
                thumbAlbumArt = b("thumbAlbumArt", def.thumbAlbumArt),
                thumbPdf = b("thumbPdf", def.thumbPdf),
                thumbApkIcons = b("thumbApkIcons", def.thumbApkIcons),
                squareThumbnails = b("squareThumbnails", def.squareThumbnails),
                directOpenFromArchive = b("directOpenFromArchive", def.directOpenFromArchive),
                zipCompressionLevel = normalizeZipLevel(i("zipCompressionLevel", def.zipCompressionLevel)),
                zipCharset = normalizeCharset(map["zipCharset"]),
                parallelismThreads = i("parallelismThreads", def.parallelismThreads),
                pipeTarGz = b("pipeTarGz", def.pipeTarGz),
                elevatedMode = runCatching { ElevatedAccessMode.valueOf(map["elevatedMode"] ?: "") }.getOrDefault(def.elevatedMode),
                useElevatedForDataObb = b("useElevatedForDataObb", def.useElevatedForDataObb),
                elevatedFileOps = b("elevatedFileOps", def.elevatedFileOps)
            ).sanitized(availableCores)
        }
    }
}
