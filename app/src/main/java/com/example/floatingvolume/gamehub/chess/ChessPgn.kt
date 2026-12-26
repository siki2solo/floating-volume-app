package com.example.floatingvolume.gamehub.chess

/**
 * Pure-Kotlin PGN parser & annotated exporter:
 * - Headers, NAGs (!!, !, ?!, ?, ??), comments { ... }, {[%eval +1.2]}, nested variations (...)
 * - Multi-game split & multi-username auto-flip helper
 */
object ChessPgn {

    data class MoveNode(
        val san: String,
        val uci: String = "",
        val fenAfter: String = "",
        val nag: String = "",
        val comment: String = "",
        val evalCp: Int? = null,
        val variations: List<List<MoveNode>> = emptyList()
    )

    data class ParsedGame(
        val headers: Map<String, String> = emptyMap(),
        val moves: List<MoveNode> = emptyList(),
        val result: String = "*"
    ) {
        fun startFen(): String = headers["FEN"]?.takeIf { it.isNotBlank() } ?: ChessRules.START_FEN
        fun whiteName(): String = headers["White"] ?: "White"
        fun blackName(): String = headers["Black"] ?: "Black"
        fun isChess960(): Boolean = headers["Variant"]?.contains("960", ignoreCase = true) == true
    }

    fun shouldFlipForUsernames(game: ParsedGame, savedUsernames: Collection<String>): Boolean {
        if (savedUsernames.isEmpty()) return false
        val black = game.blackName().trim().lowercase(java.util.Locale.US)
        val white = game.whiteName().trim().lowercase(java.util.Locale.US)
        val set = savedUsernames.map { it.trim().lowercase(java.util.Locale.US) }.filter { it.isNotEmpty() }.toSet()
        return black in set && white !in set
    }

    fun splitGames(rawPgn: String): List<String> {
        val trimmed = rawPgn.trim()
        if (trimmed.isEmpty()) return emptyList()
        val blocks = mutableListOf<String>()
        val cur = StringBuilder()
        var sawMoves = false
        for (line in trimmed.lineSequence()) {
            val l = line.trim()
            if (l.startsWith("[Event ") && sawMoves && cur.isNotBlank()) {
                blocks.add(cur.toString().trim())
                cur.setLength(0)
                sawMoves = false
            } else if (l.isNotEmpty() && !l.startsWith("[")) {
                sawMoves = true
            }
            cur.append(line).append('\n')
        }
        if (cur.isNotBlank()) blocks.add(cur.toString().trim())
        return blocks
    }

    fun parseGame(rawPgn: String): ParsedGame {
        val headers = LinkedHashMap<String, String>()
        val moveText = StringBuilder()
        val headerRegex = Regex("""^\[(\w+)\s+"([^"]*)"\]$""")
        for (line in rawPgn.lineSequence()) {
            val t = line.trim()
            val m = headerRegex.matchEntire(t)
            if (m != null) {
                headers[m.groupValues[1]] = m.groupValues[2]
            } else if (t.isNotEmpty()) {
                moveText.append(t).append(' ')
            }
        }
        val tokens = tokenize(moveText.toString())
        val parsed = parseSequence(tokens, intArrayOf(0))
        val res = parsed.second.ifBlank { headers["Result"] ?: "*" }
        return ParsedGame(headers = headers, moves = parsed.first, result = res)
    }

    private fun tokenize(text: String): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c.isWhitespace() -> i++
                c == '(' || c == ')' -> { out.add(c.toString()); i++ }
                c == '{' -> {
                    val end = text.indexOf('}', i + 1)
                    if (end >= 0) {
                        out.add(text.substring(i, end + 1))
                        i = end + 1
                    } else {
                        out.add(text.substring(i) + "}")
                        i = text.length
                    }
                }
                else -> {
                    val start = i
                    while (i < text.length && !text[i].isWhitespace() && text[i] != '(' && text[i] != ')' && text[i] != '{') i++
                    out.add(text.substring(start, i))
                }
            }
        }
        return out
    }

    private fun parseSequence(tokens: List<String>, cursor: IntArray): Pair<List<MoveNode>, String> {
        val list = mutableListOf<MoveNode>()
        var result = ""
        val evalRegex = Regex("""\[%eval\s+([+-]?[0-9]+(?:\.[0-9]+)?|#[-+]?[0-9]+)\]""")
        while (cursor[0] < tokens.size) {
            val tok = tokens[cursor[0]++]
            when {
                tok == ")" -> break
                tok == "(" -> {
                    val sub = parseSequence(tokens, cursor)
                    if (list.isNotEmpty() && sub.first.isNotEmpty()) {
                        val last = list.removeAt(list.lastIndex)
                        list.add(last.copy(variations = last.variations + listOf(sub.first)))
                    }
                }
                tok.startsWith("{") -> {
                    val body = tok.removePrefix("{").removeSuffix("}").trim()
                    if (list.isNotEmpty()) {
                        val evalMatch = evalRegex.find(body)
                        val evalCp = evalMatch?.groupValues?.get(1)?.let { parseEvalToken(it) }
                        val cleaned = body.replace(evalRegex, "").trim()
                        val last = list.removeAt(list.lastIndex)
                        list.add(last.copy(
                            comment = listOf(last.comment, cleaned).filter { it.isNotBlank() }.joinToString(" "),
                            evalCp = evalCp ?: last.evalCp
                        ))
                    }
                }
                tok.startsWith("$") -> {
                    if (list.isNotEmpty()) {
                        val last = list.removeAt(list.lastIndex)
                        val nag = when (tok) {
                            "$1" -> "!"
                            "$2" -> "?"
                            "$3" -> "!!"
                            "$4" -> "??"
                            "$5" -> "!?"
                            "$6" -> "?!"
                            else -> tok
                        }
                        list.add(last.copy(nag = nag))
                    }
                }
                tok == "1-0" || tok == "0-1" || tok == "1/2-1/2" || tok == "*" -> result = tok
                tok.matches(Regex("^\\d+\\.+.*$")) -> {
                    val afterDots = tok.substringAfterLast(".")
                    if (afterDots.isNotBlank()) list.add(MoveNode(san = afterDots))
                }
                else -> list.add(MoveNode(san = tok))
            }
        }
        return list to result
    }

    private fun parseEvalToken(raw: String): Int? {
        return if (raw.startsWith("#")) {
            val m = raw.substring(1).toIntOrNull() ?: return null
            if (m >= 0) 30000 - m * 10 else -30000 - m * 10
        } else {
            val d = raw.toDoubleOrNull() ?: return null
            (d * 100.0).toInt()
        }
    }

    fun exportAnnotatedPgn(game: ParsedGame): String {
        val sb = StringBuilder()
        val ordered = LinkedHashMap<String, String>()
        ordered["Event"] = game.headers["Event"] ?: "Ferrite Chess Studio"
        ordered["Site"] = game.headers["Site"] ?: "Offline"
        ordered["Date"] = game.headers["Date"] ?: "2026.12.26"
        ordered["White"] = game.whiteName()
        ordered["Black"] = game.blackName()
        ordered["Result"] = game.result
        game.headers.forEach { (k, v) -> if (!ordered.containsKey(k)) ordered[k] = v }
        ordered.forEach { (k, v) -> sb.append("[").append(k).append(" \"").append(v.replace("\"", "'")).append("\"]\n") }
        sb.append('\n')
        writeMoves(game.moves, 1, sb)
        sb.append(game.result)
        return sb.toString().trim()
    }

    private fun writeMoves(nodes: List<MoveNode>, startFullmove: Int, sb: StringBuilder) {
        var ply = 0
        for (n in nodes) {
            val moveNo = startFullmove + (ply / 2)
            if (ply % 2 == 0) sb.append(moveNo).append(". ")
            sb.append(n.san)
            if (n.nag.isNotBlank()) {
                val nagTok = when (n.nag) {
                    "!" -> " $1"
                    "?" -> " $2"
                    "!!" -> " $3"
                    "??" -> " $4"
                    "!?" -> " $5"
                    "?!" -> " $6"
                    else -> " " + n.nag
                }
                sb.append(nagTok)
            }
            val metaParts = mutableListOf<String>()
            if (n.evalCp != null) {
                val eStr = String.format(java.util.Locale.US, "%+.2f", n.evalCp / 100.0)
                metaParts.add("[%eval $eStr]")
            }
            if (n.comment.isNotBlank()) metaParts.add(n.comment)
            if (metaParts.isNotEmpty()) sb.append(" {").append(metaParts.joinToString(" ")).append("}")
            sb.append(' ')
            for (v in n.variations) {
                sb.append("( ")
                writeMoves(v, moveNo, sb)
                sb.append(") ")
            }
            ply++
        }
    }
}
