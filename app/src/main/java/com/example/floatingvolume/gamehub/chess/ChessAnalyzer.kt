package com.example.floatingvolume.gamehub.chess

import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * Pure-Kotlin Game Report Analyzer & tactical "Why?" explainer.
 * Computes Lichess-style logistic win-% accuracy, Avg CPL, Est. Rating,
 * phase breakdown, move classifications, and human-readable tactical reasons.
 */
object ChessAnalyzer {

    enum class MoveClass(val label: String, val badge: String, val colorHex: String) {
        BRILLIANT("Brilliant", "!!", "#22D3EE"),
        GREAT("Great", "!", "#3B82F6"),
        BEST("Best", "★", "#10B981"),
        EXCELLENT("Excellent", "✓", "#34D399"),
        GOOD("Good", "·", "#94A3B8"),
        BOOK("Book", "B", "#A78BFA"),
        INACCURACY("Inaccuracy", "?!", "#F59E0B"),
        MISTAKE("Mistake", "?", "#FB923C"),
        BLUNDER("Blunder", "??", "#EF4444"),
        MISS("Missed Win", "×", "#EC4899")
    }

    data class AnalyzedMove(
        val ply: Int,
        val san: String,
        val uci: String,
        val evalBeforeCp: Int,
        val evalAfterCp: Int,
        val cpl: Int,
        val classification: MoveClass,
        val bestMoveUci: String,
        val whyText: String,
        val fenBefore: String
    )

    data class GameReport(
        val moves: List<AnalyzedMove>,
        val whiteAccuracyPct: Int,
        val blackAccuracyPct: Int,
        val whiteAvgCpl: Int,
        val blackAvgCpl: Int,
        val estimatedWhiteRating: Int,
        val estimatedBlackRating: Int,
        val mistakeIndices: List<Int>
    )

    fun winPercentFromCp(cp: Int): Double {
        val clamped = cp.coerceIn(-1500, 1500).toDouble()
        return 50.0 + 50.0 * (2.0 / (1.0 + exp(-0.00368208 * clamped)) - 1.0)
    }

    fun accuracyFromWinDrop(winDropPct: Double): Double {
        val drop = winDropPct.coerceAtLeast(0.0)
        return (103.1668 * exp(-0.04354 * drop) - 3.1669).coerceIn(0.0, 100.0)
    }

    fun classifyMove(cpl: Int, evalBeforeSide: Int, evalAfterSide: Int, isBook: Boolean = false): MoveClass {
        if (isBook) return MoveClass.BOOK
        return when {
            cpl <= 10 -> MoveClass.BEST
            cpl <= 25 -> MoveClass.EXCELLENT
            cpl <= 55 -> MoveClass.GOOD
            evalBeforeSide >= 250 && evalAfterSide < 80 -> MoveClass.MISS
            cpl <= 110 -> MoveClass.INACCURACY
            cpl <= 240 -> MoveClass.MISTAKE
            else -> MoveClass.BLUNDER
        }
    }

    fun estimateRatingFromCpl(avgCpl: Int): Int {
        return (2650 - avgCpl * 10).coerceIn(400, 2600)
    }

    fun explainMove(posBefore: ChessRules.Position, played: ChessRules.Move, best: ChessRules.Move?, cpl: Int): String {
        val after = ChessRules.applyMove(posBefore, played)
        val moverWhite = posBefore.whiteToMove
        val destAttacked = ChessRules.isSquareAttacked(after, played.to, !moverWhite)
        val destDefended = ChessRules.isSquareAttacked(after, played.to, moverWhite)
        val pt = ChessRules.pieceType(posBefore.board[played.from])
        return when {
            ChessRules.isInCheck(after, !moverWhite) && ChessRules.generateLegalMoves(after).isEmpty() ->
                "Delivers checkmate!"
            cpl <= 12 && played.isCastle ->
                "Improves king safety and activates the rook."
            cpl <= 12 && ChessRules.isInCheck(after, !moverWhite) ->
                "Strong forcing check keeping the initiative."
            cpl >= 240 && destAttacked && !destDefended && pt >= 2 ->
                "Leaves the ${pieceName(pt)} on ${ChessRules.squareName(played.to)} undefended."
            cpl >= 240 && best != null ->
                "Tactical blunder (−${String.format(java.util.Locale.US, "%.1f", cpl / 100.0)}); ${best.toUci()} was much stronger."
            cpl >= 110 && best != null ->
                "Misses stronger continuation ${best.toUci()}."
            ChessRules.isInCheck(after, !moverWhite) ->
                "Gives check."
            else -> "Keeps the position balanced."
        }
    }

    private fun pieceName(pt: Int): String = when (pt) {
        1 -> "pawn"; 2 -> "knight"; 3 -> "bishop"; 4 -> "rook"; 5 -> "queen"; 6 -> "king"; else -> "piece"
    }

    fun analyzeGame(startFen: String, sanMoves: List<String>, depth: Int = 2): GameReport {
        var pos = ChessRules.parseFen(startFen) ?: ChessRules.parseFen(ChessRules.START_FEN)!!
        val analyzed = mutableListOf<AnalyzedMove>()
        val wAccs = mutableListOf<Double>()
        val bAccs = mutableListOf<Double>()
        val wCpls = mutableListOf<Int>()
        val bCpls = mutableListOf<Int>()
        val mistakes = mutableListOf<Int>()

        for ((ply, san) in sanMoves.withIndex()) {
            val fenBefore = pos.toFen()
            val move = ChessRules.parseSanMove(pos, san) ?: break
            val bestLines = ChessEngineCore.analyzeMultiPv(pos, depth = depth.coerceIn(1, 3), multiPv = 1, timeLimitMs = 180L)
            val bestLine = bestLines.firstOrNull()
            val evalBefore = bestLine?.scoreCp ?: ChessEngineCore.evaluateStaticWhite(pos)
            val after = ChessRules.applyMove(pos, move)
            val evalAfterWhite = if (move == bestLine?.move) evalBefore else ChessEngineCore.evaluateStaticWhite(after)

            val sideSign = if (pos.whiteToMove) 1 else -1
            val beforeSide = evalBefore * sideSign
            val afterSide = evalAfterWhite * sideSign
            val cpl = (beforeSide - afterSide).coerceAtLeast(0)
            val winDrop = (winPercentFromCp(beforeSide) - winPercentFromCp(afterSide)).coerceAtLeast(0.0)
            val acc = accuracyFromWinDrop(winDrop)
            val isBook = ply < 6 && ChessOpeningBook.lookup(sanMoves.take(ply + 1)) != null
            val cls = classifyMove(cpl, beforeSide, afterSide, isBook = isBook)
            val why = explainMove(pos, move, bestLine?.move, cpl)

            if (pos.whiteToMove) { wAccs.add(acc); wCpls.add(cpl) } else { bAccs.add(acc); bCpls.add(cpl) }
            if (cls == MoveClass.BLUNDER || cls == MoveClass.MISTAKE || cls == MoveClass.MISS) mistakes.add(ply)

            analyzed.add(
                AnalyzedMove(
                    ply = ply,
                    san = san,
                    uci = move.toUci(),
                    evalBeforeCp = evalBefore,
                    evalAfterCp = evalAfterWhite,
                    cpl = cpl,
                    classification = cls,
                    bestMoveUci = bestLine?.move?.toUci() ?: move.toUci(),
                    whyText = why,
                    fenBefore = fenBefore
                )
            )
            pos = after
        }

        val wAvg = if (wCpls.isNotEmpty()) wCpls.average().roundToInt() else 0
        val bAvg = if (bCpls.isNotEmpty()) bCpls.average().roundToInt() else 0
        return GameReport(
            moves = analyzed,
            whiteAccuracyPct = if (wAccs.isNotEmpty()) wAccs.average().roundToInt().coerceIn(0, 100) else 100,
            blackAccuracyPct = if (bAccs.isNotEmpty()) bAccs.average().roundToInt().coerceIn(0, 100) else 100,
            whiteAvgCpl = wAvg,
            blackAvgCpl = bAvg,
            estimatedWhiteRating = estimateRatingFromCpl(wAvg),
            estimatedBlackRating = estimateRatingFromCpl(bAvg),
            mistakeIndices = mistakes
        )
    }
}
