herepackage com.example.wordsearchsolver

data class GridCell(val row: Int, val col: Int)
data class WordMatch(val start: GridCell, val end: GridCell)

object WordSearchSolver {

    private val DIRECTIONS = listOf(
        0 to 1, 0 to -1, 1 to 0, -1 to 0,
        1 to 1, 1 to -1, -1 to 1, -1 to -1
    )

    /** Short words must match exactly; longer ones tolerate OCR mistakes. */
    fun toleranceFor(length: Int): Int = when {
        length <= 3 -> 0
        length <= 6 -> 1
        else -> 2
    }

    /**
     * '?' marks an unreadable cell: it costs 1, a wrong letter costs 2.
     * The best (lowest cost) placement within the tolerance is returned.
     */
    fun findWord(grid: List<List<Char>>, word: String, maxMismatches: Int? = null): WordMatch? {
        val cleanWord = word.uppercase().filter { it in 'A'..'Z' }
        if (cleanWord.length < 2 || grid.isEmpty()) return null

        val rows = grid.size
        val cols = grid[0].size
        val wLen = cleanWord.length
        val tol = maxMismatches ?: toleranceFor(wLen)

        var bestScore = tol * 2 + 2   // anything below this is acceptable
        var bestMatch: WordMatch? = null

        for (r in 0 until rows) {
            for (c in 0 until cols) {
                for ((dr, dc) in DIRECTIONS) {
                    val endR = r + dr * (wLen - 1)
                    val endC = c + dc * (wLen - 1)
                    if (endR !in 0 until rows || endC !in 0 until cols) continue

                    var score = 0
                    for (i in 0 until wLen) {
                        val ch = grid[r + dr * i][c + dc * i]
                        if (ch == '?') score += 1 else if (ch != cleanWord[i]) score += 2
                        if (score >= bestScore) break
                    }

                    if (score < bestScore) {
                        bestScore = score
                        bestMatch = WordMatch(GridCell(r, c), GridCell(endR, endC))
                        if (score == 0) return bestMatch
                    }
                }
            }
        }
        return bestMatch
    }
}
