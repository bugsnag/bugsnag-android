package com.bugsnag.android

import com.bugsnag.android.RemoteConfig.Companion.DISCARD_RULE_ALL
import com.bugsnag.android.RemoteConfig.Companion.DISCARD_RULE_ALL_HANDLED
import com.bugsnag.android.RemoteConfig.Companion.DISCARD_RULE_HASH
import com.bugsnag.android.RemoteConfig.Companion.KEY_HASH
import com.bugsnag.android.RemoteConfig.Companion.KEY_MATCH_TYPE
import com.bugsnag.android.internal.DateUtils
import com.bugsnag.android.internal.JsonCollectionParser
import com.bugsnag.android.internal.remoteconfig.TimeAnchor
import com.bugsnag.android.internal.toHexString
import java.security.MessageDigest
import java.util.Date

internal class RemoteConfig(
    val configurationTag: String?,
    val configurationExpiry: Date,
    val discardRules: List<DiscardRule>,
    /**
     * How long this config was granted for when it was fetched or last renewed, in ms. Reused when
     * a 304 carries no max-age, and bounds how far ahead the expiry may be (a config further ahead
     * than its lifetime means the device clock moved back). `null` for configs stored by SDK
     * versions that did not record it.
     */
    val configurationLifetimeMs: Long? = null,
    /**
     * Which API key, release stage and config endpoint the stored config was fetched for (see
     * `remoteConfigScope`). Written to disk only; a stored config with a different scope is not
     * used. `null` in memory and for configs stored by SDK versions that did not record it.
     */
    val configurationScope: String? = null,
    /**
     * When [configurationExpiry] was set (wall time, uptime and boot count), so that in the same
     * boot the time since then is measured with the uptime clock and changing the device date has
     * no effect. `null` for configs saved by SDK versions that did not record it.
     */
    val expiryAnchor: TimeAnchor? = null
) : JsonStream.Streamable {

    /** This config stamped with [scope], for writing to disk. */
    fun withScope(scope: String?): RemoteConfig =
        RemoteConfig(configurationTag, configurationExpiry, discardRules, configurationLifetimeMs, scope, expiryAnchor)

    override fun toStream(writer: JsonStream) {
        writer.beginObject()
        if (configurationTag != null) {
            writer.name(KEY_CONFIG_TAG).value(configurationTag)
        }

        writer.name(KEY_CONFIG_EXPIRY).value(DateUtils.toIso8601(configurationExpiry))
        if (configurationLifetimeMs != null) {
            writer.name(KEY_CONFIG_LIFETIME).value(configurationLifetimeMs)
        }
        if (configurationScope != null) {
            writer.name(KEY_CONFIG_SCOPE).value(configurationScope)
        }
        if (expiryAnchor != null) {
            writer.name(KEY_EXPIRY_ANCHOR).beginObject()
            writer.name(KEY_ANCHOR_WALL).value(expiryAnchor.wallMs)
            expiryAnchor.elapsedMs?.let { writer.name(KEY_ANCHOR_UPTIME).value(it) }
            expiryAnchor.bootCount?.let { writer.name(KEY_ANCHOR_BOOT_COUNT).value(it.toLong()) }
            writer.endObject()
        }
        writer.name(KEY_DISCARD_RULES).value(discardRules)
        writer.endObject()
    }

    internal companion object {
        internal const val KEY_CONFIG_TAG = "configurationTag"
        internal const val KEY_CONFIG_EXPIRY = "configurationExpiry"
        internal const val KEY_CONFIG_LIFETIME = "configurationLifetime"
        internal const val KEY_CONFIG_SCOPE = "configurationScope"
        internal const val KEY_EXPIRY_ANCHOR = "expiryAnchor"
        internal const val KEY_ANCHOR_WALL = "wallMs"
        internal const val KEY_ANCHOR_UPTIME = "uptimeMs"
        internal const val KEY_ANCHOR_BOOT_COUNT = "bootCount"
        internal const val KEY_DISCARD_RULES = "discardRules"
        internal const val KEY_MATCH_TYPE = "matchType"
        internal const val KEY_HASH = "hash"

        internal const val DISCARD_RULE_ALL = "ALL"
        internal const val DISCARD_RULE_HASH = "HASH"
        internal const val DISCARD_RULE_ALL_HANDLED = "ALL_HANDLED"

        fun fromJsonMap(json: Map<String, *>): RemoteConfig? {
            val configurationTag = json[KEY_CONFIG_TAG] as? String
            val configurationExpiry = json[KEY_CONFIG_EXPIRY] as? String
                ?: return null

            val lifetimeMs = (json[KEY_CONFIG_LIFETIME] as? Number)?.toLong()?.takeIf { it >= 0L }
            val scope = json[KEY_CONFIG_SCOPE] as? String
            val anchor = (json[KEY_EXPIRY_ANCHOR] as? Map<*, *>)?.let { anchorJson ->
                (anchorJson[KEY_ANCHOR_WALL] as? Number)?.toLong()?.let { wallMs ->
                    TimeAnchor(
                        wallMs,
                        (anchorJson[KEY_ANCHOR_UPTIME] as? Number)?.toLong(),
                        (anchorJson[KEY_ANCHOR_BOOT_COUNT] as? Number)?.toInt()
                    )
                }
            }

            return try {
                fromJsonMap(
                    configurationTag,
                    DateUtils.fromIso8601(configurationExpiry),
                    json,
                    lifetimeMs,
                    scope,
                    anchor
                )
            } catch (_: Exception) {
                null
            }
        }

        @Suppress("LongParameterList")
        fun fromJsonMap(
            configurationTag: String?,
            configurationExpiry: Date,
            json: Map<String, *>,
            configurationLifetimeMs: Long? = null,
            configurationScope: String? = null,
            expiryAnchor: TimeAnchor? = null
        ): RemoteConfig {
            // Each rule is parsed on its own: an entry that is not an object, has an unknown
            // matchType or is malformed is skipped, and the other rules still apply
            val discardRules = (json[KEY_DISCARD_RULES] as? List<*>)
                .orEmpty()
                .mapNotNull { entry ->
                    @Suppress("UNCHECKED_CAST")
                    val ruleJson = entry as? Map<String, *>
                    ruleJson?.let { runCatching { DiscardRule.fromJsonMap(it) }.getOrNull() }
                }

            return RemoteConfig(
                configurationTag,
                configurationExpiry,
                discardRules,
                configurationLifetimeMs,
                configurationScope,
                expiryAnchor
            )
        }
    }
}

internal sealed class DiscardRule : JsonStream.Streamable {

    abstract fun shouldDiscard(payload: EventPayload): Boolean

    companion object {
        fun fromJsonMap(json: Map<String, *>): DiscardRule? {
            val matchType = json[KEY_MATCH_TYPE] as? String

            return when (matchType) {
                DISCARD_RULE_ALL -> All
                DISCARD_RULE_ALL_HANDLED -> AllHandled
                DISCARD_RULE_HASH -> {
                    @Suppress("UNCHECKED_CAST")
                    val hashConfig = json[KEY_HASH] as? Map<String, *>
                    hashConfig?.let { Hash.fromJsonMap(it) }
                }

                else -> null
            }
        }
    }

    object All : DiscardRule() {
        override fun shouldDiscard(payload: EventPayload): Boolean = true
        override fun toStream(writer: JsonStream) {
            writer.beginObject()
            writer.name(KEY_MATCH_TYPE).value(DISCARD_RULE_ALL)
            writer.endObject()
        }

        override fun toString(): String = DISCARD_RULE_ALL
    }

    object AllHandled : DiscardRule() {
        override fun shouldDiscard(payload: EventPayload): Boolean {
            return !(payload.event?.isUnhandled ?: true)
        }

        override fun toStream(writer: JsonStream) {
            writer.beginObject()
            writer.name(KEY_MATCH_TYPE).value(DISCARD_RULE_ALL_HANDLED)
            writer.endObject()
        }

        override fun toString(): String = DISCARD_RULE_ALL_HANDLED
    }

    data class Hash(
        private val unparsedPaths: List<*>,
        private val matches: Set<String>
    ) : DiscardRule() {
        internal val paths: List<JsonDataExtractor>? by lazy {
            JsonDataExtractor.fromJsonList(unparsedPaths)
                // avoid possible false-positives when some of the paths cannot be parsed
                .takeIf { it.size == unparsedPaths.size }
        }

        override fun shouldDiscard(payload: EventPayload): Boolean {
            try {
                val jsonParser = JsonCollectionParser(payload.toByteArray().inputStream())

                @Suppress("UNCHECKED_CAST")
                val json = jsonParser.parse() as? Map<String, Any?>
                    ?: return false

                val eventsJson = json[KEY_EVENTS] as? List<*>
                    ?: return false

                @Suppress("UNCHECKED_CAST")
                val eventJson = eventsJson.singleOrNull() as? Map<String, Any?>
                    ?: return false

                return shouldDiscardJson(eventJson)
            } catch (_: Exception) {
                return false
            }
        }

        internal fun shouldDiscardJson(json: Map<String, Any?>): Boolean {
            val lPaths = paths ?: return false
            val hashString = calculatePayloadHash(lPaths, json)
            return matches.contains(hashString)
        }

        override fun toStream(writer: JsonStream) {
            writer.beginObject()
            writer.name(KEY_MATCH_TYPE).value(DISCARD_RULE_HASH)

            writer.name(KEY_HASH).beginObject()
            writer.name(KEY_PATHS).value(unparsedPaths)
            writer.name(KEY_MATCHES).value(matches)
            writer.endObject() // "hash"

            writer.endObject()
        }

        override fun toString(): String {
            return "Hash$matches"
        }

        companion object {
            const val KEY_PATHS = "paths"
            const val KEY_MATCHES = "matches"
            const val KEY_EVENTS = "events"

            internal fun calculatePayloadHash(
                paths: List<JsonDataExtractor>,
                json: Map<String, Any?>
            ): String {
                val output = PathOutputHasher()
                paths.forEach { path -> path.extract(json, output) }
                val hashString = output.hashString()
                return hashString
            }

            fun fromJsonMap(json: Map<String, *>): Hash? {
                @Suppress("UNCHECKED_CAST")
                val paths = json[KEY_PATHS] as? List<Map<String, *>>
                    ?: return null

                @Suppress("UNCHECKED_CAST")
                val matches = json[KEY_MATCHES] as? List<String>
                    ?: return null

                return Hash(
                    paths,
                    matches.filterIsInstanceTo(HashSet())
                )
            }
        }
    }
}

internal class PathOutputHasher : (String) -> Unit {
    private val separator = ';'.code.toByte()
    private val digest = MessageDigest.getInstance("SHA-1")

    private var firstItem = true

    private var completeHashString: String? = null

    fun hashString(): String {
        var hash = completeHashString
        if (hash == null) {
            hash = digest.digest().toHexString()
            completeHashString = hash
        }

        return hash
    }

    override fun invoke(item: String) {
        if (!firstItem) {
            digest.update(separator)
        }

        digest.update(item.toByteArray(Charsets.UTF_8))
        firstItem = false
    }

    override fun toString(): String {
        return hashString()
    }
}
