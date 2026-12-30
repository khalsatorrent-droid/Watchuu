package com.watchuu.popupblocker

/**
 * The words that come with the extension, all lower case. They were taken from the popups of every
 * extension in the CNC, Phisher, AllForU and Desi repositories: each repository opens one donation
 * popup from nearly all of its extensions.
 *
 * Whole phrases on purpose. A plain "support" is also in ordinary settings windows ("not supported").
 */
object Prebuilt {
    val BLOCK = listOf(
        // any repository
        "maybe later",
        "not affiliated with cloudstream",
        "not affiliated with the cloudstream",
        "monthly goal",
        "monthly support goal",
        "goal achieved",
        "no paywalls",
        "buy me a coffee",
        "become a supporter",
        "donate",
        "pay with upi",
        // Phisher
        "support phisher repo",
        "monthly maintenance goal",
        // CNC
        "keep cncverse alive",
        "support the repo",
        "your support powers",
        "watch an ad to help",
        // AllForU
        "support allforu",
        "premium streaming plugins",
        // Desi
        "support desi repo",
        "join desi repo",
        "desi repo community",
    )

    val KEEP = listOf(
        "cloudflare",
        "captcha",
        "verify you are human",
        "security check",
        "verification",
        "sign in",
        "restart required",
        "plugin ratings",
        "choose your donation option",
    )

    /** Human checks. A popup with one of these is never closed, whatever the user's words are. */
    val SOLVER_TEXT = listOf(
        "cloudflare",
        "turnstile",
        "captcha",
        "verify you are human",
        "are you human",
        "not a robot",
        "security check",
        "just a moment",
        "checking your browser",
        "anti-bot",
        "cf_clearance",
    )

    /** The same, by the name of the code that opened the popup, for checks that have no text yet. */
    private val SOLVER_CODE = Regex(
        "(?i:cloudflare|turnstile|captcha|cfwebview|cfdialog|cfbypass|cfkiller|challenge|verify|logindialog|cookiecapture)" +
            "|\\.cf\\.|C[fF](?![a-z])|Gate(?![a-z])"
    )

    fun isSolverCode(className: String): Boolean = SOLVER_CODE.containsMatchIn(className)
}
