package com.samikrc.smsrelay.core

/**
 * Derives candidate OTP detection regexes from user-pasted sample messages
 * (spec §4.4).
 *
 * Deterministic and Android-free: builds candidates strictest-first — literal
 * phrase anchor, then keyword + exact code length, then keyword + length range,
 * then a loose digits-only fallback — and accepts only a candidate that matches
 * 100% of positive samples and 0 negative samples.
 */
object RegexGenerator {

    /**
     * One candidate pattern plus its validation statistics against the samples.
     *
     * @property pattern the regex source text
     * @property strategy human-readable description of how it was derived
     * @property positivesMatched number of positive samples the pattern matches
     * @property positivesTotal total number of positive samples
     * @property falsePositives number of negative samples the pattern wrongly matches
     * @property negativesTotal total number of negative samples
     */
    data class Candidate(
        val pattern: String,
        val strategy: String,
        val positivesMatched: Int,
        val positivesTotal: Int,
        val falsePositives: Int,
        val negativesTotal: Int,
    ) {
        /** True when every positive matches and no negative does. */
        val passes: Boolean get() = positivesMatched == positivesTotal && falsePositives == 0
    }

    /**
     * Outcome of a generation run.
     *
     * @property selected the strictest passing candidate, or null if none passed
     * @property attempted all candidates tried, strictest first, with statistics
     * @property warnings human-readable notes — failures, fallbacks, empty input
     */
    data class Result(
        val selected: Candidate?,
        val attempted: List<Candidate>,
        val warnings: List<String>,
    )

    private val CURATED_KEYWORDS =
        listOf("otp", "verification", "code", "passcode", "pin", "password", "one-time")

    private val STOPWORDS = setOf(
        "the", "is", "of", "at", "on", "for", "to", "your", "you", "and", "a", "an",
        "in", "with", "do", "not", "share", "this", "valid", "till", "reasons",
        "security", "please", "use", "below", "here", "from", "has", "been", "will",
        "be", "are", "by", "as", "if", "it", "or", "was", "that", "was", "any",
    )

    private val TOKEN = Regex("[a-z0-9]+")
    private val DIGIT_RUN = Regex("\\b\\d{4,8}\\b")

    /**
     * Generates and validates candidates from the pasted samples.
     *
     * @param positives sample OTP messages — one message per list entry; blanks ignored
     * @param negatives messages that must not match — one per list entry; blanks ignored
     * @return the selected pattern (or null) plus all attempted candidates and warnings
     */
    fun generate(positives: List<String>, negatives: List<String> = emptyList()): Result {
        val pos = positives.map { it.trim() }.filter { it.isNotEmpty() }
        val neg = negatives.map { it.trim() }.filter { it.isNotEmpty() }
        val warnings = mutableListOf<String>()

        if (pos.isEmpty()) {
            return Result(null, emptyList(), listOf("Paste at least one sample OTP message."))
        }

        val candidates = mutableListOf<Pair<String, String>>()

        literalAnchorPattern(pos)?.let { candidates += it }

        val keywords = curatedKeywordsCommonToAll(pos).ifEmpty { commonAlphabeticWords(pos) }
        val codeLengths = commonCodeLengths(pos)
        if (keywords.isNotEmpty() && codeLengths.size == 1) {
            val length = codeLengths.first()
            candidates += keywordLookahead(keywords) +
                "(?=.*\\b\\d{$length}\\b).*" to "Keyword + exact code length ($length)"
        }
        if (keywords.isNotEmpty()) {
            digitRange(pos)?.let { (lo, hi) ->
                candidates += keywordLookahead(keywords) +
                    "(?=.*\\b\\d{$lo,$hi}\\b).*" to "Keyword + code length range ($lo-$hi)"
            }
        }
        digitRange(pos)?.let { (lo, hi) ->
            warnings += "Digits-only fallback offered: it matches any message containing a $lo-$hi " +
                "digit number, so expect false positives. Prefer samples that share wording."
            candidates += "(?i)(?=.*\\b\\d{$lo,$hi}\\b).*" to "Digits only (loose fallback)"
        }

        if (candidates.isEmpty()) {
            warnings += "No 4-8 digit code found in the samples — cannot derive a pattern."
            return Result(null, emptyList(), warnings)
        }

        val attempted = candidates.distinctBy { it.first }.map { (pattern, strategy) ->
            validate(pattern, strategy, pos, neg)
        }
        val selected = attempted.firstOrNull { it.passes }
        if (selected == null) {
            warnings += "No candidate matched every sample without matching a negative. " +
                "Add more representative samples or edit the pattern manually."
        }
        return Result(selected, attempted, warnings)
    }

    /**
     * Builds the literal-anchor candidate: the longest contiguous word sequence
     * (≥ 3 tokens, at least one alphabetic) common to every positive sample,
     * with digit tokens generalized to fixed-width digit runs.
     *
     * @param positives non-blank sample messages
     * @return the candidate pattern and strategy label, or null if no usable anchor exists
     */
    private fun literalAnchorPattern(positives: List<String>): Pair<String, String>? {
        val tokenized = positives.map { TOKEN.findAll(it.lowercase()).map { m -> m.value }.toList() }
        val shortest = tokenized.minOf { it.size }
        for (n in minOf(shortest, 10) downTo 3) {
            for (start in 0..tokenized.first().size - n) {
                val anchor = tokenized.first().subList(start, start + n)
                if (anchor.none { tok -> tok.any { it.isLetter() } }) continue
                val inAll = tokenized.all { toks -> toks.windowed(n).any { it == anchor } }
                if (!inAll) continue
                // \W+ (not \s+) so punctuation between tokens — e.g. "8089. Valid" —
                // does not break the anchor.
                val pattern = "(?i)" + anchor.joinToString("\\W+") { tok ->
                    if (tok.all { it.isDigit() }) "\\d{${tok.length}}" else Regex.escape(tok)
                }
                return pattern to "Literal phrase shared by all samples"
            }
        }
        return null
    }

    /**
     * Intersects the curated keyword list with the words present in every
     * positive sample.
     *
     * @param positives non-blank sample messages
     * @return curated keywords that appear in all samples, empty if none
     */
    private fun curatedKeywordsCommonToAll(positives: List<String>): List<String> {
        val wordSets = positives.map { TOKEN.findAll(it.lowercase()).map { m -> m.value }.toSet() }
        return CURATED_KEYWORDS.filter { kw -> wordSets.all { kw in it } }
    }

    /**
     * Fallback keyword extraction when no curated keyword is shared: alphabetic
     * words (≥ 3 chars, non-stopword) present in every positive sample.
     *
     * @param positives non-blank sample messages
     * @return up to two common words, longest first; empty if none
     */
    private fun commonAlphabeticWords(positives: List<String>): List<String> {
        val wordSets = positives.map { TOKEN.findAll(it.lowercase()).map { m -> m.value }.toSet() }
        val common = wordSets.reduce { acc, set -> acc intersect set }
        return common
            .filter { w -> w.length >= 3 && w.any { it.isLetter() } && w !in STOPWORDS }
            .sortedByDescending { it.length }
            .take(2)
    }

    /**
     * Builds the shared prefix of keyword-based candidates: a case-insensitive
     * lookahead requiring at least one of the given words as a whole word.
     *
     * @param keywords words to require (any one of them)
     * @return regex prefix ending just before the digit lookahead
     */
    private fun keywordLookahead(keywords: List<String>): String {
        val alternatives = keywords.joinToString("|") { Regex.escape(it) }
        return "(?i)(?=.*\\b($alternatives)\\b)"
    }

    /**
     * Computes the set of code lengths common to every positive sample.
     *
     * @param positives non-blank sample messages
     * @return intersection of per-sample code lengths (4-8 digits, amounts/times
     *         excluded); empty when samples disagree
     */
    private fun commonCodeLengths(positives: List<String>): Set<Int> {
        val perSample = positives.map { codeLengthsIn(it) }
        if (perSample.any { it.isEmpty() }) return emptySet()
        return perSample.reduce { acc, set -> acc intersect set }
    }

    /**
     * Computes the min-max digit-run length observed across all positive samples.
     *
     * @param positives non-blank sample messages
     * @return min and max code length, or null when no sample contains a code-length run
     */
    private fun digitRange(positives: List<String>): Pair<Int, Int>? {
        val all = positives.flatMap { codeLengthsIn(it) }
        if (all.isEmpty()) return null
        return all.min() to all.max()
    }

    /**
     * Extracts plausible code-run lengths from one message, excluding obvious
     * non-code digits: currency amounts, clock times, and decimal fractions.
     *
     * @param sample one message
     * @return set of candidate code lengths in 4..8 digits
     */
    private fun codeLengthsIn(sample: String): Set<Int> {
        val lower = sample.lowercase()
        val lengths = mutableSetOf<Int>()
        for (match in DIGIT_RUN.findAll(sample)) {
            val start = match.range.first
            val end = match.range.last
            val before = lower.substring(0, start).trimEnd()
            val after = sample.substring(end + 1)
            val isAmount = before.endsWith("inr") || before.endsWith("rs") ||
                before.endsWith("₹") || before.endsWith("$") || before.endsWith("usd")
            val isTime = before.endsWith(":") || after.startsWith(":")
            val isDecimal = after.startsWith(".") && after.getOrNull(1)?.isDigit() == true
            if (isAmount || isTime || isDecimal) continue
            lengths += match.value.length
        }
        return lengths
    }

    /**
     * Validates one candidate pattern against all samples.
     *
     * @param pattern regex source text
     * @param strategy strategy label carried into the result
     * @param positives sample messages that must all match
     * @param negatives messages that must not match
     * @return candidate with match statistics; an uncompilable pattern counts as
     *         zero matches rather than throwing
     */
    private fun validate(
        pattern: String,
        strategy: String,
        positives: List<String>,
        negatives: List<String>,
    ): Candidate {
        val regex = runCatching { Regex(pattern) }.getOrNull()
            ?: return Candidate(pattern, strategy, 0, positives.size, negatives.size, negatives.size)
        return Candidate(
            pattern = pattern,
            strategy = strategy,
            positivesMatched = positives.count { regex.containsMatchIn(it) },
            positivesTotal = positives.size,
            falsePositives = negatives.count { regex.containsMatchIn(it) },
            negativesTotal = negatives.size,
        )
    }
}
