package com.example.floatingvolume.gamehub.chess

import kotlin.math.abs

/**
 * Pure-Kotlin Chess rules engine with 100% legal move generation:
 * - Standard & Chess960 (Fischer Random 0..959) castling legality
 * - En passant, promotion, check/pin detection, SAN <-> UCI, FEN parse/export
 * - 50-move rule, insufficient material, 3-fold repetition helpers & perft()
 */
object ChessRules {

    const val START_FEN = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"

    // Piece encoding: 0 empty, 1..6 White P,N,B,R,Q,K, 7..12 Black p,n,b,r,q,k
    const val EMPTY = 0
    const val WP = 1; const val WN = 2; const val WB = 3; const val WR = 4; const val WQ = 5; const val WK = 6
    const val BP = 7; const val BN = 8; const val BB = 9; const val BR = 10; const val BQ = 11; const val BK = 12

    const val CASTLE_WK = 1
    const val CASTLE_WQ = 2
    const val CASTLE_BK = 4
    const val CASTLE_BQ = 8

    fun isWhitePiece(p: Int): Boolean = p in 1..6
    fun isBlackPiece(p: Int): Boolean = p in 7..12
    fun pieceType(p: Int): Int = when {
        p in 1..6 -> p
        p in 7..12 -> p - 6
        else -> 0
    }
    fun pieceChar(p: Int): Char = when (p) {
        WP -> 'P'; WN -> 'N'; WB -> 'B'; WR -> 'R'; WQ -> 'Q'; WK -> 'K'
        BP -> 'p'; BN -> 'n'; BB -> 'b'; BR -> 'r'; BQ -> 'q'; BK -> 'k'
        else -> '.'
    }
    fun charToPiece(c: Char): Int = when (c) {
        'P' -> WP; 'N' -> WN; 'B' -> WB; 'R' -> WR; 'Q' -> WQ; 'K' -> WK
        'p' -> BP; 'n' -> BN; 'b' -> BB; 'r' -> BR; 'q' -> BQ; 'k' -> BK
        else -> EMPTY
    }
    fun squareName(sq: Int): String {
        val f = 'a' + (sq and 7)
        val r = '1' + (sq shr 3)
        return "$f$r"
    }
    fun parseSquare(s: String): Int {
        if (s.length < 2) return -1
        val f = s[0] - 'a'
        val r = s[1] - '1'
        return if (f in 0..7 && r in 0..7) (r shl 3) or f else -1
    }
    fun sq(file: Int, rank: Int): Int = (rank shl 3) or file

    data class Move(
        val from: Int,
        val to: Int,
        val promo: Int = 0, // 0 none, else 2=N,3=B,4=R,5=Q
        val isEnPassant: Boolean = false,
        val isCastle: Boolean = false
    ) {
        fun toUci(): String {
            val base = squareName(from) + squareName(to)
            val pChar = when (promo) {
                2 -> "n"
                3 -> "b"
                4 -> "r"
                5 -> "q"
                else -> ""
            }
            return base + pChar
        }
    }

    class Position(
        val board: IntArray = IntArray(64),
        var whiteToMove: Boolean = true,
        var castling: Int = 0,
        var epSquare: Int = -1,
        var halfmove: Int = 0,
        var fullmove: Int = 1,
        var isChess960: Boolean = false,
        var wkFile: Int = 4,
        var bkFile: Int = 4,
        var wkrFile: Int = 7,
        var wqrFile: Int = 0,
        var bkrFile: Int = 7,
        var bqrFile: Int = 0
    ) {
        fun copy(): Position = Position(
            board = board.copyOf(),
            whiteToMove = whiteToMove,
            castling = castling,
            epSquare = epSquare,
            halfmove = halfmove,
            fullmove = fullmove,
            isChess960 = isChess960,
            wkFile = wkFile,
            bkFile = bkFile,
            wkrFile = wkrFile,
            wqrFile = wqrFile,
            bkrFile = bkrFile,
            bqrFile = bqrFile
        )

        fun placementKey(): String {
            val sb = StringBuilder(72)
            for (r in 7 downTo 0) {
                var empty = 0
                for (f in 0..7) {
                    val p = board[sq(f, r)]
                    if (p == EMPTY) empty++ else {
                        if (empty > 0) { sb.append(empty); empty = 0 }
                        sb.append(pieceChar(p))
                    }
                }
                if (empty > 0) sb.append(empty)
                if (r > 0) sb.append('/')
            }
            return sb.toString()
        }

        fun positionKey(): String {
            val cStr = castlingString()
            val epStr = if (epSquare >= 0) squareName(epSquare) else "-"
            return placementKey() + " " + (if (whiteToMove) "w" else "b") + " " + cStr + " " + epStr
        }

        fun castlingString(): String {
            if (castling == 0) return "-"
            val sb = StringBuilder(4)
            if ((castling and CASTLE_WK) != 0) sb.append('K')
            if ((castling and CASTLE_WQ) != 0) sb.append('Q')
            if ((castling and CASTLE_BK) != 0) sb.append('k')
            if ((castling and CASTLE_BQ) != 0) sb.append('q')
            return sb.toString()
        }

        fun toFen(): String {
            val epStr = if (epSquare >= 0) squareName(epSquare) else "-"
            return placementKey() + " " + (if (whiteToMove) "w" else "b") + " " + castlingString() + " " + epStr + " " + halfmove + " " + fullmove
        }

        fun kingSquare(white: Boolean): Int {
            val target = if (white) WK else BK
            for (i in 0..63) if (board[i] == target) return i
            return -1
        }
    }

    fun parseFen(rawFen: String, is960: Boolean = false): Position? {
        val parts = rawFen.trim().split(Regex("\\s+"))
        if (parts.size < 2) return null
        val pos = Position(isChess960 = is960)
        val rows = parts[0].split('/')
        if (rows.size != 8) return null
        for (rIdx in 0..7) {
            val rank = 7 - rIdx
            var file = 0
            for (ch in rows[rIdx]) {
                if (ch in '1'..'8') {
                    file += (ch - '0')
                } else {
                    val p = charToPiece(ch)
                    if (p == EMPTY || file > 7) return null
                    pos.board[sq(file, rank)] = p
                    file++
                }
            }
            if (file != 8) return null
        }
        pos.whiteToMove = parts[1] == "w"
        val wkSq = pos.kingSquare(true)
        val bkSq = pos.kingSquare(false)
        if (wkSq >= 0) pos.wkFile = wkSq and 7
        if (bkSq >= 0) pos.bkFile = bkSq and 7
        if (parts.size >= 3 && parts[2] != "-") {
            for (c in parts[2]) {
                when (c) {
                    'K' -> pos.castling = pos.castling or CASTLE_WK
                    'Q' -> pos.castling = pos.castling or CASTLE_WQ
                    'k' -> pos.castling = pos.castling or CASTLE_BK
                    'q' -> pos.castling = pos.castling or CASTLE_BQ
                }
            }
        }
        if (is960) {
            // Detect outer rooks for white & black
            for (f in 7 downTo pos.wkFile + 1) if (pos.board[sq(f, 0)] == WR) { pos.wkrFile = f; break }
            for (f in 0 until pos.wkFile) if (pos.board[sq(f, 0)] == WR) { pos.wqrFile = f; break }
            for (f in 7 downTo pos.bkFile + 1) if (pos.board[sq(f, 7)] == BR) { pos.bkrFile = f; break }
            for (f in 0 until pos.bkFile) if (pos.board[sq(f, 7)] == BR) { pos.bqrFile = f; break }
        }
        if (parts.size >= 4 && parts[3] != "-") {
            pos.epSquare = parseSquare(parts[3])
        }
        if (parts.size >= 5) pos.halfmove = parts[4].toIntOrNull()?.coerceAtLeast(0) ?: 0
        if (parts.size >= 6) pos.fullmove = parts[5].toIntOrNull()?.coerceAtLeast(1) ?: 1
        return pos
    }

    /**
     * Generates any of the 960 legal Fischer Random starting FENs deterministically (0..959).
     */
    fun chess960Fen(rawIndex: Int): String {
        val id = ((rawIndex % 960) + 960) % 960
        val back = CharArray(8) { ' ' }
        val lightBishop = (id % 4) * 2 + 1
        var rem = id / 4
        val darkBishop = (rem % 4) * 2
        rem /= 4
        val queenIdx = rem % 6
        rem /= 6
        val knightTable = arrayOf(
            0 to 1, 0 to 2, 0 to 3, 0 to 4,
            1 to 2, 1 to 3, 1 to 4,
            2 to 3, 2 to 4,
            3 to 4
        )
        val (kn1, kn2) = knightTable[rem % 10]
        back[lightBishop] = 'b'
        back[darkBishop] = 'b'
        val empties1 = (0..7).filter { back[it] == ' ' }
        back[empties1[queenIdx]] = 'q'
        val empties2 = (0..7).filter { back[it] == ' ' }
        back[empties2[kn1]] = 'n'
        back[empties2[kn2]] = 'n'
        val empties3 = (0..7).filter { back[it] == ' ' }
        back[empties3[0]] = 'r'
        back[empties3[1]] = 'k'
        back[empties3[2]] = 'r'
        val black = String(back)
        val white = black.uppercase(java.util.Locale.US)
        return "$black/pppppppp/8/8/8/8/PPPPPPPP/$white w KQkq - 0 1"
    }

    fun validateEditorPosition(pos: Position): String? {
        var wk = 0; var bk = 0
        for (i in 0..63) {
            val p = pos.board[i]
            val r = i shr 3
            if (p == WK) wk++
            if (p == BK) bk++
            if ((p == WP || p == BP) && (r == 0 || r == 7)) return "Pawns cannot sit on rank 1 or 8."
        }
        if (wk != 1 || bk != 1) return "Position must have exactly 1 White king and 1 Black king."
        val opponentKing = pos.kingSquare(!pos.whiteToMove)
        if (opponentKing >= 0 && isSquareAttacked(pos, opponentKing, pos.whiteToMove)) {
            return "Side not to move is left in check."
        }
        return null
    }

    private val KNIGHT_D = arrayOf(
        -2 to -1, -2 to 1, -1 to -2, -1 to 2,
        1 to -2, 1 to 2, 2 to -1, 2 to 1
    )
    private val BISHOP_D = arrayOf(-1 to -1, -1 to 1, 1 to -1, 1 to 1)
    private val ROOK_D = arrayOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1)

    fun isSquareAttacked(pos: Position, targetSq: Int, byWhite: Boolean): Boolean {
        val tf = targetSq and 7
        val tr = targetSq shr 3
        val b = pos.board

        // Pawn attacks
        val pawn = if (byWhite) WP else BP
        val pr = if (byWhite) tr - 1 else tr + 1
        if (pr in 0..7) {
            if (tf > 0 && b[sq(tf - 1, pr)] == pawn) return true
            if (tf < 7 && b[sq(tf + 1, pr)] == pawn) return true
        }
        // Knight attacks
        val knight = if (byWhite) WN else BN
        for ((df, dr) in KNIGHT_D) {
            val nf = tf + df; val nr = tr + dr
            if (nf in 0..7 && nr in 0..7 && b[sq(nf, nr)] == knight) return true
        }
        // King attacks
        val king = if (byWhite) WK else BK
        for (df in -1..1) for (dr in -1..1) {
            if (df == 0 && dr == 0) continue
            val nf = tf + df; val nr = tr + dr
            if (nf in 0..7 && nr in 0..7 && b[sq(nf, nr)] == king) return true
        }
        // Diagonal sliders
        val bishop = if (byWhite) WB else BB
        val queen = if (byWhite) WQ else BQ
        for ((df, dr) in BISHOP_D) {
            var nf = tf + df; var nr = tr + dr
            while (nf in 0..7 && nr in 0..7) {
                val p = b[sq(nf, nr)]
                if (p != EMPTY) {
                    if (p == bishop || p == queen) return true
                    break
                }
                nf += df; nr += dr
            }
        }
        // Orthogonal sliders
        val rook = if (byWhite) WR else BR
        for ((df, dr) in ROOK_D) {
            var nf = tf + df; var nr = tr + dr
            while (nf in 0..7 && nr in 0..7) {
                val p = b[sq(nf, nr)]
                if (p != EMPTY) {
                    if (p == rook || p == queen) return true
                    break
                }
                nf += df; nr += dr
            }
        }
        return false
    }

    fun isInCheck(pos: Position, white: Boolean = pos.whiteToMove): Boolean {
        val kSq = pos.kingSquare(white)
        return kSq >= 0 && isSquareAttacked(pos, kSq, !white)
    }

    fun applyMove(pos: Position, move: Move): Position {
        val next = pos.copy()
        val b = next.board
        val moving = b[move.from]
        val captured = b[move.to]
        val white = pos.whiteToMove
        val pType = pieceType(moving)

        next.epSquare = -1
        b[move.from] = EMPTY

        if (move.isCastle) {
            val rank = if (white) 0 else 7
            val isKingSide = (move.to and 7) >= (move.from and 7)
            val rookFromFile = when {
                white && isKingSide -> if (pos.isChess960) pos.wkrFile else 7
                white -> if (pos.isChess960) pos.wqrFile else 0
                isKingSide -> if (pos.isChess960) pos.bkrFile else 7
                else -> if (pos.isChess960) pos.bqrFile else 0
            }
            val kingToFile = if (isKingSide) 6 else 2
            val rookToFile = if (isKingSide) 5 else 3
            b[sq(rookFromFile, rank)] = EMPTY
            b[sq(kingToFile, rank)] = moving
            b[sq(rookToFile, rank)] = if (white) WR else BR
        } else {
            if (move.isEnPassant) {
                val capSq = if (white) move.to - 8 else move.to + 8
                b[capSq] = EMPTY
            }
            val placed = if (move.promo > 0) {
                if (white) move.promo else move.promo + 6
            } else moving
            b[move.to] = placed

            if (pType == 1 && abs((move.to shr 3) - (move.from shr 3)) == 2) {
                next.epSquare = (move.from + move.to) / 2
            }
        }

        // Update castling rights
        if (moving == WK) next.castling = next.castling and (CASTLE_WK or CASTLE_WQ).inv()
        if (moving == BK) next.castling = next.castling and (CASTLE_BK or CASTLE_BQ).inv()
        val wkR = sq(if (pos.isChess960) pos.wkrFile else 7, 0)
        val wqR = sq(if (pos.isChess960) pos.wqrFile else 0, 0)
        val bkR = sq(if (pos.isChess960) pos.bkrFile else 7, 7)
        val bqR = sq(if (pos.isChess960) pos.bqrFile else 0, 7)
        if (move.from == wkR || move.to == wkR) next.castling = next.castling and CASTLE_WK.inv()
        if (move.from == wqR || move.to == wqR) next.castling = next.castling and CASTLE_WQ.inv()
        if (move.from == bkR || move.to == bkR) next.castling = next.castling and CASTLE_BK.inv()
        if (move.from == bqR || move.to == bqR) next.castling = next.castling and CASTLE_BQ.inv()

        next.halfmove = if (pType == 1 || captured != EMPTY || move.isEnPassant) 0 else pos.halfmove + 1
        if (!white) next.fullmove++
        next.whiteToMove = !white
        return next
    }

    fun generateLegalMoves(pos: Position): List<Move> {
        val white = pos.whiteToMove
        val pseudo = mutableListOf<Move>()
        val b = pos.board

        for (from in 0..63) {
            val p = b[from]
            if (p == EMPTY) continue
            if (white && !isWhitePiece(p)) continue
            if (!white && !isBlackPiece(p)) continue
            val f = from and 7
            val r = from shr 3
            when (pieceType(p)) {
                1 -> {
                    val dir = if (white) 1 else -1
                    val startRank = if (white) 1 else 6
                    val promoRank = if (white) 7 else 0
                    val nr = r + dir
                    if (nr in 0..7) {
                        val one = sq(f, nr)
                        if (b[one] == EMPTY) {
                            if (nr == promoRank) {
                                for (pr in 5 downTo 2) pseudo.add(Move(from, one, promo = pr))
                            } else {
                                pseudo.add(Move(from, one))
                                if (r == startRank) {
                                    val two = sq(f, r + dir * 2)
                                    if (b[two] == EMPTY) pseudo.add(Move(from, two))
                                }
                            }
                        }
                        for (df in intArrayOf(-1, 1)) {
                            val nf = f + df
                            if (nf !in 0..7) continue
                            val to = sq(nf, nr)
                            val target = b[to]
                            val isCap = target != EMPTY && (if (white) isBlackPiece(target) else isWhitePiece(target))
                            if (isCap) {
                                if (nr == promoRank) {
                                    for (pr in 5 downTo 2) pseudo.add(Move(from, to, promo = pr))
                                } else {
                                    pseudo.add(Move(from, to))
                                }
                            } else if (to == pos.epSquare) {
                                pseudo.add(Move(from, to, isEnPassant = true))
                            }
                        }
                    }
                }
                2 -> {
                    for ((df, dr) in KNIGHT_D) {
                        val nf = f + df; val nr = r + dr
                        if (nf !in 0..7 || nr !in 0..7) continue
                        val to = sq(nf, nr)
                        val t = b[to]
                        if (t == EMPTY || (if (white) isBlackPiece(t) else isWhitePiece(t))) {
                            pseudo.add(Move(from, to))
                        }
                    }
                }
                3, 4, 5 -> {
                    val dirs = when (pieceType(p)) {
                        3 -> BISHOP_D
                        4 -> ROOK_D
                        else -> BISHOP_D + ROOK_D
                    }
                    for ((df, dr) in dirs) {
                        var nf = f + df; var nr = r + dr
                        while (nf in 0..7 && nr in 0..7) {
                            val to = sq(nf, nr)
                            val t = b[to]
                            if (t == EMPTY) {
                                pseudo.add(Move(from, to))
                            } else {
                                if (if (white) isBlackPiece(t) else isWhitePiece(t)) pseudo.add(Move(from, to))
                                break
                            }
                            nf += df; nr += dr
                        }
                    }
                }
                6 -> {
                    for (df in -1..1) for (dr in -1..1) {
                        if (df == 0 && dr == 0) continue
                        val nf = f + df; val nr = r + dr
                        if (nf !in 0..7 || nr !in 0..7) continue
                        val to = sq(nf, nr)
                        val t = b[to]
                        if (t == EMPTY || (if (white) isBlackPiece(t) else isWhitePiece(t))) {
                            pseudo.add(Move(from, to))
                        }
                    }
                    // Castling (Standard & Chess960)
                    if (!isInCheck(pos, white)) {
                        val rank = if (white) 0 else 7
                        val kSq = sq(f, rank)
                        val canK = (pos.castling and (if (white) CASTLE_WK else CASTLE_BK)) != 0
                        val canQ = (pos.castling and (if (white) CASTLE_WQ else CASTLE_BQ)) != 0
                        if (canK) addCastleIfLegal(pos, white, kSq, if (white) pos.wkrFile else pos.bkrFile, 6, 5, pseudo)
                        if (canQ) addCastleIfLegal(pos, white, kSq, if (white) pos.wqrFile else pos.bqrFile, 2, 3, pseudo)
                    }
                }
            }
        }

        val legal = ArrayList<Move>(pseudo.size)
        for (m in pseudo) {
            val next = applyMove(pos, m)
            if (!isInCheck(next, white)) legal.add(m)
        }
        return legal
    }

    private fun addCastleIfLegal(
        pos: Position,
        white: Boolean,
        kingSq: Int,
        rookFile: Int,
        kingDestFile: Int,
        rookDestFile: Int,
        out: MutableList<Move>
    ) {
        val rank = if (white) 0 else 7
        val expectedRook = if (white) WR else BR
        val rookSq = sq(rookFile, rank)
        if (pos.board[rookSq] != expectedRook) return
        val kFile = kingSq and 7
        val kMin = minOf(kFile, kingDestFile)
        val kMax = maxOf(kFile, kingDestFile)
        val rMin = minOf(rookFile, rookDestFile)
        val rMax = maxOf(rookFile, rookDestFile)
        for (f in minOf(kMin, rMin)..maxOf(kMax, rMax)) {
            val s = sq(f, rank)
            if (s != kingSq && s != rookSq && pos.board[s] != EMPTY) return
        }
        for (f in kMin..kMax) {
            if (isSquareAttacked(pos, sq(f, rank), !white)) return
        }
        val destSq = sq(kingDestFile, rank)
        out.add(Move(kingSq, destSq, isCastle = true))
    }

    fun perft(pos: Position, depth: Int): Long {
        if (depth <= 0) return 1L
        val moves = generateLegalMoves(pos)
        if (depth == 1) return moves.size.toLong()
        var nodes = 0L
        for (m in moves) {
            nodes += perft(applyMove(pos, m), depth - 1)
        }
        return nodes
    }

    fun moveToSan(pos: Position, move: Move, legalMoves: List<Move> = generateLegalMoves(pos)): String {
        val piece = pos.board[move.from]
        val pt = pieceType(piece)
        val captured = pos.board[move.to] != EMPTY || move.isEnPassant
        val sb = StringBuilder()
        if (move.isCastle) {
            sb.append(if ((move.to and 7) > (move.from and 7)) "O-O" else "O-O-O")
        } else if (pt == 1) {
            if (captured) sb.append('a' + (move.from and 7)).append('x')
            sb.append(squareName(move.to))
            if (move.promo > 0) sb.append('=').append("  NBRQ"[move.promo])
        } else {
            val pLetter = "  NBRQK"[pt]
            sb.append(pLetter)
            val ambig = legalMoves.filter {
                it.from != move.from && it.to == move.to && pos.board[it.from] == piece
            }
            if (ambig.isNotEmpty()) {
                val sameFile = ambig.any { (it.from and 7) == (move.from and 7) }
                val sameRank = ambig.any { (it.from shr 3) == (move.from shr 3) }
                if (!sameFile) sb.append('a' + (move.from and 7))
                else if (!sameRank) sb.append('1' + (move.from shr 3))
                else sb.append(squareName(move.from))
            }
            if (captured) sb.append('x')
            sb.append(squareName(move.to))
        }
        val next = applyMove(pos, move)
        if (isInCheck(next, next.whiteToMove)) {
            sb.append(if (generateLegalMoves(next).isEmpty()) '#' else '+')
        }
        return sb.toString()
    }

    fun parseSanMove(pos: Position, rawSan: String): Move? {
        val clean = rawSan.trim().replace("+", "").replace("#", "").replace("!", "").replace("?", "")
        val legal = generateLegalMoves(pos)
        if (clean == "O-O" || clean == "0-0") {
            return legal.firstOrNull { it.isCastle && (it.to and 7) > (it.from and 7) }
        }
        if (clean == "O-O-O" || clean == "0-0-0") {
            return legal.firstOrNull { it.isCastle && (it.to and 7) < (it.from and 7) }
        }
        return legal.firstOrNull { m ->
            val san = moveToSan(pos, m, legal).replace("+", "").replace("#", "")
            san == clean || m.toUci() == clean.lowercase(java.util.Locale.US)
        }
    }

    fun isInsufficientMaterial(pos: Position): Boolean {
        var minors = 0
        var heavyOrPawn = false
        for (p in pos.board) {
            when (pieceType(p)) {
                1, 4, 5 -> heavyOrPawn = true
                2, 3 -> minors++
            }
        }
        return !heavyOrPawn && minors <= 1
    }

    fun outcome(pos: Position, historyKeys: List<String> = emptyList()): String? {
        val legal = generateLegalMoves(pos)
        if (legal.isEmpty()) {
            return if (isInCheck(pos, pos.whiteToMove)) {
                if (pos.whiteToMove) "0-1" else "1-0"
            } else {
                "1/2-1/2"
            }
        }
        if (pos.halfmove >= 100 || isInsufficientMaterial(pos)) return "1/2-1/2"
        val key = pos.positionKey()
        if (historyKeys.count { it == key } >= 3) return "1/2-1/2"
        return null
    }
}
