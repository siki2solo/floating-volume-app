package com.example.floatingvolume.gamehub.chess

/**
 * Bundled classic tactical puzzle library (Mate-in-1/2, Forks, Pins, Back-Rank, Endgames)
 * plus "My Mistakes" spaced-repetition puzzle model extracted from Game Reports.
 */
object ChessPuzzleLibrary {

    data class Puzzle(
        val id: String,
        val title: String,
        val theme: String,
        val rating: Int,
        val fen: String,
        val solutionUci: List<String>,
        val hint: String,
        val fromMistake: Boolean = false
    )

    val BUILT_IN: List<Puzzle> = listOf(
        Puzzle("p01", "Scholar's Mate", "Mate in 1", 600, "r1bqkb1r/pppp1ppp/2n2n2/4p2Q/2B1P3/8/PPPP1PPP/RNB1K1NR w KQkq - 4 4", listOf("h5f7"), "Attack the f7 pawn next to the king."),
        Puzzle("p02", "Back-Rank Finish", "Back-Rank", 750, "6k1/5ppp/8/8/8/8/5PPP/4R1K1 w - - 0 1", listOf("e1e8"), "The Black king has no escape square."),
        Puzzle("p03", "Royal Knight Fork", "Fork", 850, "r1bqkbnr/pppp1ppp/2n5/4p3/4P3/5N2/PPPP1PPP/RNBQKB1R w KQkq - 0 1", listOf("f3e5"), "Eye the central square and check threats."),
        Puzzle("p04", "Queen Back-Rank", "Mate in 1", 700, "6k1/5ppp/8/8/8/8/4QPPP/6K1 w - - 0 1", listOf("e2e8"), "Deliver mate along the 8th rank."),
        Puzzle("p05", "Smothered Check", "Mate in 1", 900, "6rk/6pp/7N/8/8/8/8/6K1 w - - 0 1", listOf("h6f7"), "The knight jumps over Black's own pieces."),
        Puzzle("p06", "Corner Queen Mate", "Mate in 1", 650, "7k/5Q2/6K1/8/8/8/8/8 w - - 0 1", listOf("f7g7"), "Cut off the corner square with support."),
        Puzzle("p07", "Two-Rook Ladder", "Mate in 1", 600, "7k/R7/1R6/8/8/8/8/6K1 w - - 0 1", listOf("b6b8"), "Slide the second rook to the back rank."),
        Puzzle("p08", "Pin & Win", "Pin", 950, "r3k2r/ppp2ppp/2n5/3q4/3P4/8/PPP2PPP/R2QR1K1 w kq - 0 1", listOf("d1e2"), "Check the king on the open e-file."),
        Puzzle("p09", "Bishop Mate", "Mate in 1", 800, "6k1/5ppp/5Q2/8/8/8/2B2PPP/6K1 w - - 0 1", listOf("f6d8"), "Deflect along the back rank."),
        Puzzle("p10", "Pawn Promotion", "Endgame", 720, "8/4P3/4k3/8/8/4K3/8/8 w - - 0 1", listOf("e7e8q"), "Crown a new queen!")
    )

    fun extractFromReport(report: ChessAnalyzer.GameReport, gameId: String): List<Puzzle> {
        return report.mistakeIndices.mapNotNull { idx ->
            val m = report.moves.getOrNull(idx) ?: return@mapNotNull null
            Puzzle(
                id = "mistake_${gameId}_$idx",
                title = "Retry Move ${(idx / 2) + 1}",
                theme = m.classification.label,
                rating = 1100,
                fen = m.fenBefore,
                solutionUci = listOf(m.bestMoveUci),
                hint = m.whyText,
                fromMistake = true
            )
        }
    }
}
