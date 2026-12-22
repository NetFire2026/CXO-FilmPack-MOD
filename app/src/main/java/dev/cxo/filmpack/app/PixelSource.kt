package dev.cxo.filmpack.app

import org.json.JSONObject

/**
 * Where the pixels on screen actually came from.
 *
 * This is deliberately *state*, not an event. The editor used to carry a
 * one-shot fallback-notice string: it was set inside the
 * decode, consumed by a single render callback and then nulled. Two
 * consequences, both wrong for the user:
 *
 *  - a cached base never enters the decode lambda at all, so the notice vanished
 *    on every reopen ([PreviewDiskCache.load] hit);
 *  - the same photo could alternate between "已回退" and silence depending on
 *    which render path finished last.
 *
 * So the source is modelled as a value that is decided once per decode, written
 * into both cache sidecars, and re-read on every open. The UI then renders it as
 * a persistent badge instead of a toast.
 *
 * [Kind.id] is persisted; never rename an id without a migration, and treat an
 * unknown id as "unknown" rather than as [Kind.CalibratedRaw] so a stale entry
 * cannot silently claim full support.
 */
internal data class PixelSource(
    val kind: Kind,
    /** Bits per channel as stored in the file; 0 when not applicable. */
    val bits: Int = 0,
    /** "jpeg" / "jxl" for lossy DNG, empty otherwise. */
    val codec: String = ""
) {
    enum class Kind(val id: String) {
        /** Calibrated camera RAW through the Bayer pipeline — the normal path. */
        CalibratedRaw("calibrated-raw"),

        /** Real RAW pixels, but the body has no calibration: generic sRGB bridge. */
        GenericRaw("generic-raw"),

        /** Monochrome DNG (colors==1): real RAW pixels, no camera calibration. */
        MonochromeRaw("monochrome-raw"),

        /** Three-channel linear DNG (JXL or uncompressed), no Bayer stage. */
        LinearRaw("linear-raw"),

        /** Lossy-compressed DNG: 8-bit JPEG (DNG 1.4) or 16-bit JPEG XL (1.7). */
        LossyRaw("lossy-raw"),

        /** Only the embedded preview was usable. */
        EmbeddedJpeg("embedded-jpeg"),

        /** Not a RAW at all: the platform decoded it as an ordinary image. */
        PlainImage("plain-image");

        companion object {
            fun fromId(id: String?): Kind? = entries.firstOrNull { it.id == id }
        }
    }

    /** True when the user deserves an explanation, i.e. anything but the normal path. */
    val needsNotice: Boolean get() = kind != Kind.CalibratedRaw

    /**
     * One line for the status badge, or null when nothing should be shown.
     *
     * Wording follows the product's existing phrasing (「按…处理」) so the badge
     * reads as a statement about this photo, not as an error.
     */
    fun notice(): String? = when (kind) {
        Kind.CalibratedRaw -> null
        Kind.GenericRaw -> "按通用 RAW 处理 · 该机型未标定"
        Kind.MonochromeRaw -> "黑白 DNG · 无相机标定"
        Kind.LinearRaw -> if (bits > 0) "线性 DNG ${bits} 位 · 无去马赛克" else "线性 DNG · 无去马赛克"
        Kind.LossyRaw -> {
            val depth = if (bits > 0) "有损压缩 $bits 位图片" else "有损压缩图片"
            // 8-bit lossy cannot hold highlight headroom; say so once, here,
            // rather than letting the user blame the film for clipped highlights.
            if (bits in 1..8 || codec == "jpeg") "$depth · 高光恢复受限" else depth
        }
        Kind.EmbeddedJpeg -> "按内嵌缩略图处理 · 原始 RAW 无法解码"
        Kind.PlainImage -> null
    }

    fun toJson(): JSONObject = JSONObject().put("id", kind.id).put("bits", bits).put("codec", codec)

    companion object {
        /** Null when the entry predates provenance tracking, or names an unknown kind. */
        fun fromJson(json: JSONObject?): PixelSource? {
            if (json == null) return null
            val kind = Kind.fromId(json.optString("id").takeIf { it.isNotEmpty() }) ?: return null
            return PixelSource(kind, json.optInt("bits", 0), json.optString("codec"))
        }

        /**
         * Classifies an already-decoded RAW from the metadata the native bridges
         * report. Falls back to [Kind.CalibratedRaw] when the shape is absent,
         * which is what a pre-provenance build produced.
         */
        fun fromRawMetadata(metadata: JSONObject?, genericBridge: Boolean): PixelSource {
            val bits = metadata?.optInt("dngBitsPerSample", 0) ?: 0
            val codec = metadata?.optString("dngLossyCodec").orEmpty()
            if (metadata?.optBoolean("monochrome") == true) return PixelSource(Kind.MonochromeRaw)
            // Trust the native probe's codec only. TIFF/DNG compression 7 is
            // "old-style JPEG" and covers BOTH lossless (SOF3/LJPEG — every
            // Sony ARW, many 14/16-bit CFA DNGs) and lossy streams; treating
            // `compression == 7 && bits > 8` as lossy mislabels ordinary RAW
            // files as "有损压缩 N 位图片". dng_shape::lossyCodec() already
            // returns non-empty only for the genuinely lossy classes (34892
            // 8-bit JPEG, 52546 JXL), so leave that decision there.
            if (codec.isNotEmpty()) return PixelSource(Kind.LossyRaw, bits, codec)
            if (genericBridge) return PixelSource(Kind.GenericRaw)
            return PixelSource(Kind.CalibratedRaw)
        }
    }
}
