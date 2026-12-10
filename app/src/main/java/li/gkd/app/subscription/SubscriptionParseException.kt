package li.gkd.app.subscription

// Adapted from GKD v1.13.2 (301e7e0), GPL-3.0-only, without GKD UI resources.
class SubscriptionParseException(
    val path: String,
    val detail: String,
    cause: Throwable? = null,
) : IllegalArgumentException("$path: $detail", cause)
