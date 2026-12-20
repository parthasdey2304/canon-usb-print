package com.canonusbprint.pdl

object PageRangeParser {
    /**
     * Parses a human-entered page range such as "1-5, 8, 10-12" into 0-based sorted distinct indices.
     * Blank input selects all pages [0, totalPages).
     */
    fun parse(input: String, totalPages: Int): Result<List<Int>> {
        if (totalPages <= 0) return Result.failure(IllegalArgumentException("Document has no pages."))
        val trimmed = input.trim()
        if (trimmed.isEmpty() || trimmed.equals("all", ignoreCase = true)) {
            return Result.success((0 until totalPages).toList())
        }

        val indices = linkedSetOf<Int>()
        val parts = trimmed.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) {
            return Result.failure(IllegalArgumentException("Enter a valid page range (e.g. 1-4, 6)."))
        }

        for (part in parts) {
            if (part.contains("-")) {
                val bounds = part.split("-").map { it.trim() }
                if (bounds.size != 2) {
                    return Result.failure(IllegalArgumentException("Invalid range '$part'."))
                }
                val start = bounds[0].toIntOrNull()
                    ?: return Result.failure(IllegalArgumentException("Invalid start page in '$part'."))
                val end = bounds[1].toIntOrNull()
                    ?: return Result.failure(IllegalArgumentException("Invalid end page in '$part'."))
                if (start < 1 || end < start || end > totalPages) {
                    return Result.failure(
                        IllegalArgumentException("Range '$part' must be within 1–$totalPages.")
                    )
                }
                for (p in start..end) indices.add(p - 1)
            } else {
                val page = part.toIntOrNull()
                    ?: return Result.failure(IllegalArgumentException("Invalid page '$part'."))
                if (page < 1 || page > totalPages) {
                    return Result.failure(
                        IllegalArgumentException("Page $page must be within 1–$totalPages.")
                    )
                }
                indices.add(page - 1)
            }
        }
        return Result.success(indices.toList().sorted())
    }
}
