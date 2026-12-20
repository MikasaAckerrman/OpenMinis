package com.openminis.app.logging

/**
 * [B14-secret-redaction] Central secret masking for the AppLogger file
 * sinks. Before this, redaction existed only as point-fixes
 * (OAuthManager.sanitizeBody for token-exchange bodies); any other line —
 * a provider echoing an Authorization header, a shell tool printing a
 * copy-pasted curl command, a stack trace carrying a credential in its
 * message, framework output captured by the logcat tailer — landed
 * verbatim in minis-YYYY-MM-DD.log, which the user can export from
 * LogManagementScreen.
 *
 * Conservative by design: only patterns that are (a) high-confidence
 * credentials and (b) practically immune to false positives on normal
 * diagnostic text. Deliberately NO generic key=value / query-string net —
 * it mangles ids, paths and diagnostic content without catching anything
 * the specific patterns miss (a secret with no recognizable prefix is not
 * detectable in the first place). Widen the pattern list only with a
 * reproducing log line in hand.
 *
 * Pure JVM (no Android imports) — unit-testable in isolation.
 */
object SecretRedaction {

    private const val MASK = "***"

    // First-character buckets for the cheap prefilter. Kept lowercase; the
    // scan lowercases the current char and checks each marker with
    // ignoreCase, so marker case in a log line never affects recall.
    private val PREFILTER_MARKERS: Map<Char, List<String>> = mapOf(
        'b' to listOf("bearer"),
        's' to listOf("sk-", "sk_"),
        'g' to listOf("gh", "glpat-", "github_pat", "gocspx-"),
        'a' to listOf("AIza", "AKIA"),
        'h' to listOf("hf_"),
        'x' to listOf("x-minis", "xox"),
        '-' to listOf("-----begin", "-----end"),
    )

    // Bearer scheme (Authorization headers, copy-pasted curl lines). The
    // payload must be ≥12 chars AND contain at least one digit — real
    // tokens (JWT, hex, base64url of random bytes) satisfy both with
    // overwhelming probability, while English phrases like "bearer token
    // rotation" or "Bearer authentication" survive untouched (letters only,
    // or short).
    private val BEARER = Regex("""(?i)(\bbearer\s+)([A-Za-z0-9._~+/=-]{12,})""")

    // OpenAI-family keys ("sk-...", covers "sk-ant-api03-..." and
    // "sk-proj-..." too — the payload charset includes '-' and '_', or the
    // hyphenated/underscored spellings break the run). The lookbehind keeps
    // words that merely CONTAIN "sk-" ("task-<20 chars>") from matching: an
    // alphanumeric char before "sk-" disqualifies the match.
    private val SK = Regex("""(?<![A-Za-z0-9])sk-[A-Za-z0-9_-]{20,}""")

    // Stripe secret keys use an underscore instead of the sk- hyphen.
    private val STRIPE = Regex("""(?<![A-Za-z0-9])sk_(?:live|test)_[A-Za-z0-9]{16,}""")

    // GitHub token family: ghp_ (PAT), gho_ (OAuth), ghu_ (user-to-server),
    // ghs_ (server-to-server), ghr_ (refresh), plus fine-grained github_pat_.
    private val GH = Regex("""(?<![A-Za-z0-9])(?:gh[pousr]|github_pat)_[A-Za-z0-9_]{20,}""")

    // Cloud/API prefixes with fixed, distinctive shapes.
    private val AWS = Regex("""(?<![A-Z0-9])AKIA[0-9A-Z]{16}(?![A-Z0-9])""")
    private val GOOGLE = Regex("""(?<![A-Za-z0-9])AIza[0-9A-Za-z_-]{35}(?![A-Za-z0-9])""")
    private val GOOGLE_OAUTH = Regex("""(?<![A-Za-z0-9])GOCSPX-[A-Za-z0-9_-]{20,}""")
    private val SLACK = Regex("""(?<![A-Za-z0-9])xox[baprs]-[A-Za-z0-9-]{10,}""")
    private val GITLAB = Regex("""(?<![A-Za-z0-9])glpat-[A-Za-z0-9_-]{20,}""")
    private val HF = Regex("""(?<![A-Za-z0-9])hf_[A-Za-z0-9]{20,}""")
    private val PRIVATE_KEY_MARKER =
        Regex("""-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----|-----END [A-Z0-9 ]*PRIVATE KEY-----""")

    // Minis' own debug-server token, in header or key=value spellings.
    // The key itself is kept (grep-ability), only the value is masked.
    private val XMINIS = Regex("""(?i)(x-minis-token["']?\s*[:=]\s*)([A-Za-z0-9._-]+)""")

    /**
     * [W1-redaction-prefilter] Cheap gate BEFORE the regex passes: a
     * secret value can only appear in a line that mentions one of the
     * marker substrings (case handled per pattern below). The logcat tailer
     * feeds EVERY framework line the process emits (14,927+ lines in one
     * incident) — full-regex scans per line were the residual hot cost after
     * the flush/TLS work. A marker miss skips masking entirely; a marker hit
     * pays the regexes as before, so recall is unchanged — the false-negative
     * risk is a secret whose LINE never mentions its marker word, which the
     * patterns themselves could not find either (they match the marker +
     * value together, except prefix-style markers checked here).
     */
    fun couldContainSecret(line: String): Boolean {
        var i = 0
        val n = line.length
        while (i < n) {
            val c = line[i]
            if (c == '"') return true  // token-ish JSON keys carry quotes; cheap bail to the regexes
            val markers = PREFILTER_MARKERS[c.lowercaseChar()]
            if (markers != null && markers.any { line.regionMatches(i, it, 0, it.length, true) }) {
                return true
            }
            i++
        }
        return false
    }

    fun mask(input: String): String {
        if (!couldContainSecret(input)) return input
        if (input.length < 12) return input
        var out = BEARER.replace(input) { m ->
            if (m.groupValues[2].any { it.isDigit() }) m.groupValues[1] + MASK else m.value
        }
        out = SK.replace(out, MASK)
        out = STRIPE.replace(out, MASK)
        out = GH.replace(out, MASK)
        out = AWS.replace(out, MASK)
        out = GOOGLE.replace(out, MASK)
        out = GOOGLE_OAUTH.replace(out, MASK)
        out = SLACK.replace(out, MASK)
        out = GITLAB.replace(out, MASK)
        out = HF.replace(out, MASK)
        out = XMINIS.replace(out) { m -> m.groupValues[1] + MASK }
        out = PRIVATE_KEY_MARKER.replace(out, MASK)
        return out
    }
}
