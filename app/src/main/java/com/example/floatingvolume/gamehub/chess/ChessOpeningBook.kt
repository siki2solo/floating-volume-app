package com.example.floatingvolume.gamehub.chess

/**
 * Compact embedded public-domain ECO Opening Explorer (~40 major lines & traps).
 */
object ChessOpeningBook {

    data class Opening(
        val eco: String,
        val name: String,
        val moves: List<String>,
        val style: String,
        val trapNote: String = ""
    )

    val LINES: List<Opening> = listOf(
        Opening("C20", "King's Pawn Game", listOf("e4", "e5"), "Open"),
        Opening("C42", "Petrov's Defense", listOf("e4", "e5", "Nf3", "Nf6"), "Solid"),
        Opening("C44", "Scotch Game", listOf("e4", "e5", "Nf3", "Nc6", "d4"), "Dynamic"),
        Opening("C50", "Italian Game", listOf("e4", "e5", "Nf3", "Nc6", "Bc4"), "Classical"),
        Opening("C57", "Fried Liver Attack", listOf("e4", "e5", "Nf3", "Nc6", "Bc4", "Nf6", "Ng5"), "Sharp", "Targets f7 early"),
        Opening("C60", "Ruy Lopez", listOf("e4", "e5", "Nf3", "Nc6", "Bb5"), "Positional"),
        Opening("C25", "Vienna Game", listOf("e4", "e5", "Nc3"), "Flexible"),
        Opening("C30", "King's Gambit", listOf("e4", "e5", "f4"), "Gambit"),
        Opening("C41", "Philidor Defense", listOf("e4", "e5", "Nf3", "d6"), "Solid"),
        Opening("C24", "Scholar's Mate Trap", listOf("e4", "e5", "Bc4", "Nc6", "Qh5"), "Trap", "Defend with g6 or Nf6"),
        Opening("B20", "Sicilian Defense", listOf("e4", "c5"), "Fighting"),
        Opening("B50", "Open Sicilian", listOf("e4", "c5", "Nf3", "d6", "d4"), "Sharp"),
        Opening("B30", "Sicilian Rossolimo", listOf("e4", "c5", "Nf3", "Nc6", "Bb5"), "Positional"),
        Opening("B22", "Sicilian Alapin", listOf("e4", "c5", "c3"), "Solid"),
        Opening("B23", "Closed Sicilian", listOf("e4", "c5", "Nc3"), "Strategic"),
        Opening("C00", "French Defense", listOf("e4", "e6"), "Counterattack"),
        Opening("C02", "French Advance", listOf("e4", "e6", "d4", "d5", "e5"), "Closed"),
        Opening("C11", "French Classical", listOf("e4", "e6", "d4", "d5", "Nc3", "Nf6"), "Sharp"),
        Opening("B10", "Caro-Kann Defense", listOf("e4", "c6"), "Solid"),
        Opening("B12", "Caro-Kann Advance", listOf("e4", "c6", "d4", "d5", "e5"), "Positional"),
        Opening("B01", "Scandinavian Defense", listOf("e4", "d5"), "Direct"),
        Opening("B07", "Pirc Defense", listOf("e4", "d6", "d4", "Nf6"), "Hypermodern"),
        Opening("B02", "Alekhine Defense", listOf("e4", "Nf6"), "Provocative"),
        Opening("D00", "Queen's Pawn Game", listOf("d4", "d5"), "Classical"),
        Opening("D02", "London System", listOf("d4", "d5", "Nf3", "Nf6", "Bf4"), "System"),
        Opening("D06", "Queen's Gambit", listOf("d4", "d5", "c4"), "Classical"),
        Opening("D30", "Queen's Gambit Declined", listOf("d4", "d5", "c4", "e6"), "Solid"),
        Opening("D10", "Slav Defense", listOf("d4", "d5", "c4", "c6"), "Solid"),
        Opening("D20", "Queen's Gambit Accepted", listOf("d4", "d5", "c4", "dxc4"), "Active"),
        Opening("E60", "King's Indian Defense", listOf("d4", "Nf6", "c4", "g6"), "Dynamic"),
        Opening("E20", "Nimzo-Indian Defense", listOf("d4", "Nf6", "c4", "e6", "Nc3", "Bb4"), "Strategic"),
        Opening("E12", "Queen's Indian Defense", listOf("d4", "Nf6", "c4", "e6", "Nf3", "b6"), "Solid"),
        Opening("D80", "Grünfeld Defense", listOf("d4", "Nf6", "c4", "g6", "Nc3", "d5"), "Sharp"),
        Opening("A80", "Dutch Defense", listOf("d4", "f5"), "Unbalanced"),
        Opening("A10", "English Opening", listOf("c4"), "Hypermodern"),
        Opening("A04", "Réti Opening", listOf("Nf3"), "Flexible"),
        Opening("A00", "Bird's Opening", listOf("f4"), "Offbeat")
    )

    fun lookup(sanMoves: List<String>): Opening? {
        if (sanMoves.isEmpty()) return null
        val clean = sanMoves.map { it.replace("+", "").replace("#", "") }
        return LINES
            .filter { op -> op.moves.size <= clean.size && clean.take(op.moves.size) == op.moves }
            .maxByOrNull { it.moves.size }
    }

    fun nextCandidates(sanMoves: List<String>): List<String> {
        val clean = sanMoves.map { it.replace("+", "").replace("#", "") }
        return LINES
            .filter { op -> op.moves.size > clean.size && op.moves.take(clean.size) == clean }
            .map { it.moves[clean.size] }
            .distinct()
    }
}
