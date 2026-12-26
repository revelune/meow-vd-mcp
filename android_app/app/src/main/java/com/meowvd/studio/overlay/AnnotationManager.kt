package com.meowvd.studio.overlay

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.UUID
import kotlin.math.min

/**
 * Supported transparent screen annotation primitives.
 */
enum class AnnotationType(val wireName: String) {
    CIRCLE("circle"),
    RECT("rect"),
    ARROW("arrow"),
    TEXT("text");

    companion object {
        fun fromWire(raw: String?): AnnotationType? {
            val normalized = raw?.trim()?.lowercase(Locale.ROOT) ?: return null
            return entries.firstOrNull { it.wireName == normalized }
        }
    }
}

/**
 * Immutable annotation descriptor rendered by [AnnotationOverlayView].
 * Pure Kotlin (no Android framework dependencies) for clean JVM unit testing.
 */
data class AnnotationItem(
    val id: String = UUID.randomUUID().toString(),
    val type: AnnotationType,
    val x: Float,
    val y: Float,
    val x2: Float = x,
    val y2: Float = y,
    val radius: Float = AnnotationManager.DEFAULT_RADIUS,
    val text: String = "",
    val colorHex: String = AnnotationManager.DEFAULT_COLOR_HEX,
    val strokeWidthPx: Float = AnnotationManager.DEFAULT_STROKE_WIDTH_PX,
    val normalized: Boolean = true,
    val ttlMs: Long = AnnotationManager.DEFAULT_TTL_MS,
    val createdAtMs: Long = System.currentTimeMillis(),
    val expiresAtMs: Long = createdAtMs + ttlMs.coerceIn(
        AnnotationManager.MIN_TTL_MS,
        AnnotationManager.MAX_TTL_MS
    )
)

/**
 * Thread-safe in-memory store for active transparent screen annotations.
 *
 * Caps active annotations at [MAX_ANNOTATIONS], clamps TTL to [MIN_TTL_MS]..[MAX_TTL_MS],
 * and prunes expired items automatically on mutations and [activeAnnotations] queries.
 */
object AnnotationManager {

    const val MAX_ANNOTATIONS: Int = 64
    const val DEFAULT_COLOR_HEX: String = "#FF4D6D"
    const val DEFAULT_STROKE_WIDTH_PX: Float = 6f
    const val MIN_STROKE_WIDTH_PX: Float = 1f
    const val MAX_STROKE_WIDTH_PX: Float = 64f
    const val DEFAULT_RADIUS: Float = 0.06f
    const val DEFAULT_TTL_MS: Long = 4_000L
    const val MIN_TTL_MS: Long = 300L
    const val MAX_TTL_MS: Long = 30_000L
    const val FADE_OUT_MS: Long = 600L
    const val MAX_TEXT_LENGTH: Int = 240

    private val lock = Any()
    private val _annotations = MutableStateFlow<List<AnnotationItem>>(emptyList())

    /**
     * Reactive stream of currently active (non-expired) annotations.
     */
    val annotations: StateFlow<List<AnnotationItem>> = _annotations.asStateFlow()

    /**
     * Adds or replaces a single annotation and returns the normalized item stored.
     */
    fun addAnnotation(
        type: AnnotationType,
        x: Float,
        y: Float,
        x2: Float = x,
        y2: Float = y,
        radius: Float = DEFAULT_RADIUS,
        text: String = "",
        colorHex: String = DEFAULT_COLOR_HEX,
        strokeWidthPx: Float = DEFAULT_STROKE_WIDTH_PX,
        normalized: Boolean = true,
        ttlMs: Long = DEFAULT_TTL_MS,
        id: String = UUID.randomUUID().toString(),
        nowMs: Long = System.currentTimeMillis()
    ): AnnotationItem {
        val raw = AnnotationItem(
            id = id,
            type = type,
            x = x,
            y = y,
            x2 = x2,
            y2 = y2,
            radius = radius,
            text = text,
            colorHex = colorHex,
            strokeWidthPx = strokeWidthPx,
            normalized = normalized,
            ttlMs = ttlMs,
            createdAtMs = nowMs
        )
        return addBatch(listOf(raw), nowMs).first()
    }

    /**
     * Adds or replaces a batch of annotations atomically, pruning expired items first
     * and keeping only the most recent [MAX_ANNOTATIONS] entries.
     */
    fun addBatch(
        items: List<AnnotationItem>,
        nowMs: Long = System.currentTimeMillis()
    ): List<AnnotationItem> {
        if (items.isEmpty()) {
            activeAnnotations(nowMs)
            return emptyList()
        }
        val normalizedMap = LinkedHashMap<String, AnnotationItem>(items.size)
        for (item in items) {
            val normalized = normalizeItem(item, nowMs)
            normalizedMap.remove(normalized.id)
            normalizedMap[normalized.id] = normalized
        }
        val normalizedItems = normalizedMap.values.toList()
        val incomingIds = normalizedMap.keys

        synchronized(lock) {
            val retained = _annotations.value
                .filter { it.expiresAtMs > nowMs && it.id !in incomingIds }
            val merged = (retained + normalizedItems)
                .filter { it.expiresAtMs > nowMs }
                .takeLast(MAX_ANNOTATIONS)
            _annotations.value = merged
        }
        return normalizedItems
    }

    /**
     * Clears a single annotation by [id], or clears all annotations when [id] is null/blank.
     * Returns the number of removed items.
     */
    fun clear(id: String? = null): Int {
        synchronized(lock) {
            val current = _annotations.value
            if (current.isEmpty()) return 0
            val next = if (id.isNullOrBlank()) {
                emptyList()
            } else {
                current.filterNot { it.id == id }
            }
            val removed = current.size - next.size
            if (removed > 0) {
                _annotations.value = next
            }
            return removed
        }
    }

    /**
     * Prunes any annotations expired at [nowMs] and returns the active snapshot.
     */
    fun activeAnnotations(nowMs: Long = System.currentTimeMillis()): List<AnnotationItem> {
        synchronized(lock) {
            val current = _annotations.value
            if (current.isEmpty()) return emptyList()
            val active = current.filter { it.expiresAtMs > nowMs }
            if (active.size != current.size) {
                _annotations.value = active
            }
            return active
        }
    }

    /**
     * Maps either normalized coordinates (`0f..1f`, clamped) or pixel coordinates
     * into view pixel space `(px, py)` for a surface of size [width] x [height].
     */
    fun resolvePoint(
        px: Float,
        py: Float,
        normalized: Boolean,
        width: Int,
        height: Int
    ): Pair<Float, Float> {
        if (width <= 0 || height <= 0) return 0f to 0f
        val safeX = if (px.isFinite()) px else 0f
        val safeY = if (py.isFinite()) py else 0f
        return if (normalized) {
            safeX.coerceIn(0f, 1f) * width.toFloat() to safeY.coerceIn(0f, 1f) * height.toFloat()
        } else {
            safeX to safeY
        }
    }

    /**
     * Resolves a circle radius into pixels. Normalized radii are scaled against
     * `min(width, height)` so circles stay circular across aspect ratios.
     */
    fun resolveRadius(
        radius: Float,
        normalized: Boolean,
        width: Int,
        height: Int
    ): Float {
        if (width <= 0 || height <= 0) return 0f
        val safeRadius = if (radius.isFinite()) radius.coerceAtLeast(0f) else 0f
        return if (normalized) {
            safeRadius * min(width, height).toFloat()
        } else {
            safeRadius
        }
    }

    /**
     * Computes the fade-out alpha multiplier (`0f..1f`) during the final [fadeDurationMs]
     * of an item's lifetime (capped to the item's total duration for short TTLs).
     */
    fun computeAlphaFactor(
        item: AnnotationItem,
        nowMs: Long,
        fadeDurationMs: Long = FADE_OUT_MS
    ): Float {
        val remaining = item.expiresAtMs - nowMs
        if (remaining <= 0L) return 0f
        if (fadeDurationMs <= 0L) return 1f
        val totalDuration = (item.expiresAtMs - item.createdAtMs).coerceAtLeast(1L)
        val effectiveFadeMs = min(fadeDurationMs, totalDuration)
        if (remaining >= effectiveFadeMs) return 1f
        return (remaining.toFloat() / effectiveFadeMs.toFloat()).coerceIn(0f, 1f)
    }

    /**
     * Validates and normalizes `#RRGGBB` or `#AARRGGBB` hex strings, falling back to
     * [DEFAULT_COLOR_HEX] when blank or malformed.
     */
    fun normalizeColorHex(raw: String?): String {
        val candidate = raw?.trim()?.uppercase(Locale.ROOT) ?: return DEFAULT_COLOR_HEX
        if ((candidate.length != 7 && candidate.length != 9) || candidate[0] != '#') {
            return DEFAULT_COLOR_HEX
        }
        for (i in 1 until candidate.length) {
            val ch = candidate[i]
            val isHex = (ch in '0'..'9') || (ch in 'A'..'F')
            if (!isHex) return DEFAULT_COLOR_HEX
        }
        return candidate
    }

    /**
     * Parses a `#RRGGBB` or `#AARRGGBB` hex string into an ARGB packed 32-bit int
     * without relying on `android.graphics.Color`.
     */
    fun parseColorArgb(hex: String?): Int {
        val normalized = normalizeColorHex(hex)
        val value = normalized.substring(1).toLong(16)
        return if (normalized.length == 7) {
            (0xFF000000L or value).toInt()
        } else {
            value.toInt()
        }
    }

    private fun normalizeItem(item: AnnotationItem, nowMs: Long): AnnotationItem {
        val safeId = item.id.trim().ifEmpty { UUID.randomUUID().toString() }
        val safeX = if (item.x.isFinite()) item.x else 0f
        val safeY = if (item.y.isFinite()) item.y else 0f
        val safeX2 = if (item.x2.isFinite()) item.x2 else safeX
        val safeY2 = if (item.y2.isFinite()) item.y2 else safeY
        val safeRadius = if (item.radius.isFinite()) item.radius.coerceAtLeast(0f) else DEFAULT_RADIUS
        val safeStroke = if (item.strokeWidthPx.isFinite()) {
            item.strokeWidthPx.coerceIn(MIN_STROKE_WIDTH_PX, MAX_STROKE_WIDTH_PX)
        } else {
            DEFAULT_STROKE_WIDTH_PX
        }
        val safeTtl = item.ttlMs.coerceIn(MIN_TTL_MS, MAX_TTL_MS)
        val safeCreatedAt = if (item.createdAtMs > 0L) item.createdAtMs else nowMs
        val safeExpiresAt = safeCreatedAt + safeTtl
        val safeText = item.text.take(MAX_TEXT_LENGTH)

        return AnnotationItem(
            id = safeId,
            type = item.type,
            x = safeX,
            y = safeY,
            x2 = safeX2,
            y2 = safeY2,
            radius = safeRadius,
            text = safeText,
            colorHex = normalizeColorHex(item.colorHex),
            strokeWidthPx = safeStroke,
            normalized = item.normalized,
            ttlMs = safeTtl,
            createdAtMs = safeCreatedAt,
            expiresAtMs = safeExpiresAt
        )
    }
}
