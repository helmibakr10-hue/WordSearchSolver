package com.example.wordsearchsolver

data class GridCell(val row: Int, val col: Int)
data class WordMatch(val start: GridCell, val end: GridCell)

object WordSearchSolver {
    private val DIRECTIONS = listOf(
        0 to 1, 0 to -1, 1 to 0, -1 to 0,
        1 to 1, 1 to -1, -1 to 1, -1 to -1
    )

    fun toleranceFor(length: Int): Int = when {
        length <= 3 -> 0
        length <= 6 -> 1
        else -> 2
    }

    /**
     * Searches all requested words together. Trie traversal shares work across
     * words with common prefixes and returns exact matches in all 8 directions.
     */
    fun findWords(grid: List<List<Char>>, words: List<String>): Map<String, WordMatch> {
        if (grid.isEmpty() || grid[0].isEmpty()) return emptyMap()
        class Node {
            val children = HashMap<Char, Node>()
            var word: String? = null
        }
        val root = Node()
        words.map { it.uppercase().filter { ch -> ch in 'A'..'Z' } }
            .filter { it.length >= 2 }.distinct().forEach { word ->
                var node = root
                for (ch in word) node = node.children.getOrPut(ch) { Node() }
                node.word = word
            }

        val rows = grid.size
        val cols = grid[0].size
        val found = HashMap<String, WordMatch>()
        for (r in 0 until rows) for (c in 0 until cols) {
            val first = grid[r][c]
            if (first !in 'A'..'Z') continue
            val initial = root.children[first] ?: continue
            for ((dr, dc) in DIRECTIONS) {
                var node = initial
                var rr = r
                var cc = c
                var length = 1
                while (true) {
                    node.word?.let { word ->
                        found.putIfAbsent(word, WordMatch(GridCell(r, c), GridCell(rr, cc)))
                    }
                    rr += dr
                    cc += dc
                    if (rr !in 0 until rows || cc !in 0 until cols) break
                    val ch = grid[rr][cc]
                    if (ch !in 'A'..'Z') break
                    node = node.children[ch] ?: break
                    length++
                }
            }
        }
        // Preserve the existing OCR-tolerant fallback for words not exact-found.
        for (word in words) {
            val clean = word.uppercase().filter { it in 'A'..'Z' }
            if (clean.length >= 2 && clean !in found) {
                findWord(grid, clean)?.let { found[clean] = it }
            }
        }
        return found
    }

    fun findWord(grid: List<List<Char>>, word: String, maxMismatches: Int? = null): WordMatch? {
        val cleanWord = word.uppercase().filter { it in 'A'..'Z' }
        if (cleanWord.length < 2 || grid.isEmpty()) return null
        val rows = grid.size
        val cols = grid[0].size
        val wLen = cleanWord.length
        val tol = maxMismatches ?: toleranceFor(wLen)
        var bestScore = tol * 2 + 2
        var bestMatch: WordMatch? = null
        for (r in 0 until rows) for (c in 0 until cols) for ((dr, dc) in DIRECTIONS) {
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
        return bestMatch
    }
}
