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
        's' to listOf("sk-", "sk_", "sg.", "shpat_"),
        'g' to listOf("gh", "glpat-", "github_pat", "gocspx-", "gsk_"),
        'a' to listOf("AIza", "AKIA", "ASIA"),
        'h' to listOf("hf_"),
        'x' to listOf("x-minis", "xox", "xapp-", "xai-"),
        'y' to listOf("ya29."),
        'n' to listOf("npm_"),
        'p' to listOf("pypi-", "pplx-"),
        'd' to listOf("dop_v1_"),
        'e' to listOf("eyj"),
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

    // Minis' own debug-server token, in header / JSON / key=value spellings.
    // The key itself is kept (grep-ability), only the value is masked; an
    // optional opening quote before the value is consumed and the closing
    // quote survives.
    private val XMINIS = Regex("""(?i)(x-minis-token["']?\s*[:=]\s*["']?)([A-Za-z0-9._-]+)""")

    // [P-23] Additional high-confidence credential formats used by providers
    // and developer tooling. Each prefix is distinctive enough to avoid normal
    // diagnostic prose.
    private val GOOGLE_ACCESS = Regex("""(?<![A-Za-z0-9])ya29\.[A-Za-z0-9_-]{20,}""")
    private val SENDGRID = Regex("""(?<![A-Za-z0-9])SG\.[A-Za-z0-9_-]{16,}\.[A-Za-z0-9_-]{16,}""")
    private val SLACK_APP = Regex("""(?<![A-Za-z0-9])xapp-[A-Za-z0-9-]{10,}""")
    private val NPM = Regex("""(?<![A-Za-z0-9])npm_[A-Za-z0-9]{20,}""")
    private val PYPI = Regex("""(?<![A-Za-z0-9])pypi-[A-Za-z0-9_-]{20,}""")
    private val PPLX = Regex("""(?<![A-Za-z0-9])pplx-[A-Za-z0-9]{20,}""")
    private val GROQ = Regex("""(?<![A-Za-z0-9])gsk_[A-Za-z0-9]{20,}""")
    private val XAI = Regex("""(?<![A-Za-z0-9])xai-[A-Za-z0-9_-]{20,}""")
    private val DIGITALOCEAN = Regex("""(?<![A-Za-z0-9])dop_v1_[A-Za-z0-9]{20,}""")
    private val SHOPIFY = Regex("""(?<![A-Za-z0-9])shpat_[A-Za-z0-9]{20,}""")
    private val AWS_TEMP = Regex("""(?<![A-Z0-9])ASIA[0-9A-Z]{16}(?![A-Z0-9])""")
    private val JWT = Regex("""(?<![A-Za-z0-9])eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}""")
    private const val MIN_EXPLICIT_SECRET_LEN = 8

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

    /**
     * Mask known credential formats and any request-owned secret values in
     * [secrets] (allowlist supplied by the request/log context — tokens,
     * API keys, cookies). Explicit values are replaced literally after
     * longest-first sorting, so a non-standard secret shape still cannot
     * survive a log line.
     */
    fun mask(input: String, secrets: Collection<String> = emptyList()): String {
        val explicit = secrets
            .asSequence()
            .filter { it.length >= MIN_EXPLICIT_SECRET_LEN }
            .distinct()
            .sortedByDescending { it.length }
            .toList()
        val hasExplicit = explicit.any { input.contains(it) }
        if (!hasExplicit && (input.length < 12 || !couldContainSecret(input))) return input
        var out = input
        for (secret in explicit) {
            if (out.contains(secret)) out = out.replace(secret, MASK)
        }
        out = BEARER.replace(out) { m ->
            if (m.groupValues[2].any { it.isDigit() }) m.groupValues[1] + MASK else m.value
        }
        out = SK.replace(out, MASK)
        out = STRIPE.replace(out, MASK)
        out = GH.replace(out, MASK)
        out = AWS.replace(out, MASK)
        out = AWS_TEMP.replace(out, MASK)
        out = GOOGLE.replace(out, MASK)
        out = GOOGLE_OAUTH.replace(out, MASK)
        out = GOOGLE_ACCESS.replace(out, MASK)
        out = SLACK.replace(out, MASK)
        out = SLACK_APP.replace(out, MASK)
        out = GITLAB.replace(out, MASK)
        out = HF.replace(out, MASK)
        out = NPM.replace(out, MASK)
        out = PYPI.replace(out, MASK)
        out = PPLX.replace(out, MASK)
        out = GROQ.replace(out, MASK)
        out = XAI.replace(out, MASK)
        out = DIGITALOCEAN.replace(out, MASK)
        out = SHOPIFY.replace(out, MASK)
        out = SENDGRID.replace(out, MASK)
        out = JWT.replace(out, MASK)
        out = XMINIS.replace(out) { m -> m.groupValues[1] + MASK }
        out = PRIVATE_KEY_MARKER.replace(out, MASK)
        return out
    }
}
