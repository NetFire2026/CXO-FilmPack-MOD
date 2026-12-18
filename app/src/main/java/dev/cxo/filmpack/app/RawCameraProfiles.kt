package dev.cxo.filmpack.app

import android.content.Context
import dev.cxo.filmpack.core.RawFidelityProfile
import dev.cxo.filmpack.core.RawLumaCurve
import dev.cxo.filmpack.core.RawOriginalLift
import dev.cxo.filmpack.core.RawToneStage
import dev.cxo.filmpack.core.RawWhiteBalance
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/** Camera calibration is selected explicitly, before any film provider is built. */
internal class RawCameraProfiles(context: Context) {
    private val context = context.applicationContext
    private val profiles = HashMap<String, Camera>()
    private data class Entry(val id: String, val fidelityAsset: String, val wbAsset: String)
    private data class Catalog(
        val byModel: Map<String, Entry>,
        val byId: Map<String, Entry>,
        val byModelCollapsed: Map<String, Entry>,
    )
    private val catalog: Catalog by lazy {
        val byModel = HashMap<String, Entry>()
        val byModelCollapsed = HashMap<String, Entry>()
        val byId = HashMap<String, Entry>()
        val ids = HashSet<String>()
        val bodyIds = HashSet<Int>()
        val catalogPaths = listOf("raw/cameras.json", "raw/batch-generated/cameras.json")
        for (path in catalogPaths) {
            val root = this.context.assets.open(path).bufferedReader().use { JSONObject(it.readText()) }
            require(root.getString("schema") == "CXOCAMERAS1")
            val rows = root.getJSONArray("cameras")
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val entry = Entry(row.getString("id"), row.getString("fidelity"), row.getString("whiteBalance"))
                require(ids.add(entry.id) && bodyIds.add(row.getInt("bodyId")))
                require(entry.id.matches(Regex("[A-Za-z0-9_.-]+")))
                require(listOf(entry.fidelityAsset, entry.wbAsset).all(::isSafeAssetPath))
                byId[entry.id] = entry
                val models = row.getJSONArray("models")
                require(models.length() > 0)
                for (j in 0 until models.length()) {
                    val model = models.getString(j).trim().lowercase(Locale.ROOT)
                    require(model.isNotEmpty() && byModel.put(model, entry) == null) { "Duplicate RAW model alias" }
                    // Secondary index over the same aliases with every space
                    // removed. Vendors write spaced and compact spellings
                    // interchangeably ("OM-5 Mark II" vs "OM-5MarkII"), and
                    // LibRaw only normalises some of them. First alias wins on
                    // a collapse collision; exact aliases are tried first so
                    // a collision can only shadow the compact spelling.
                    byModelCollapsed.putIfAbsent(model.replace(" ", ""), entry)
                }
            }
        }
        Catalog(byModel, byId, byModelCollapsed)
    }

    private fun isSafeAssetPath(path: String): Boolean = path.split('/').all { component ->
        component.isNotEmpty() && component != "." && component != ".." &&
            component.matches(Regex("[A-Za-z0-9_.-]+"))
    }

    data class Camera(
        val id: String,
        val fidelity: RawFidelityProfile,
        val whiteBalance: RawWhiteBalance,
        val exposureBiasEv: Float,
        val originalTone: RawToneStage,
        val filmTone: RawToneStage,
    )

    @Synchronized
    fun forModel(model: String, make: String = ""): Camera? {
        val key = model.trim().lowercase(Locale.ROOT)
        // LibRaw separates Nikon's make from its model (Z 6_2); the DxO
        // catalog keeps NIKON Z 6_2. Preserve both identities without guessing
        // a manufacturer from an otherwise ambiguous model string.
        val qualified = "${make.trim()} ${model.trim()}".trim().lowercase(Locale.ROOT)
        // LibRaw simplify_make_model also removes Fuji's FinePix prefix and
        // Leica's DIGITAL CAMERA suffix. Reverse only these documented,
        // manufacturer-specific rewrites when exact catalog lookup misses.
        val legacyModel = when (make.trim().lowercase(Locale.ROOT)) {
            "fujifilm" -> "finepix $key"
            "leica" -> "$key digital camera"
            else -> null
        }
        // Adobe DNG Converter writes UniqueCameraModel with spaces (e.g.
        // "Nikon Z 5 2" for the Z5_2), while LibRaw and the DxO catalog use the
        // compact form ("NIKON Z5_2"). DNGs carry no Model tag in our metadata,
        // so normalise here or body-specific exposure/WB lookup silently misses.
        val compactModel = Regex("""\bz\s+(\d)\s+(\d)\b""").replace(key) { match ->
            "z${match.groupValues[1]}_${match.groupValues[2]}"
        }
        // LibRaw names the body alone ("ILCE-7RM5"); a DNG's UniqueCameraModel
        // keeps the vendor word ("Sony ILCE-7RM5"). The catalog stores the bare
        // model, so drop a leading known vendor word and retry before falling
        // back to the vendor default (which zeroes body-specific exposure bias).
        val vendorlessModel = key.split(' ', limit = 2)
            .takeIf { it.size == 2 && it[0] in VENDOR_WORDS }?.get(1)
        // LibRaw appends Hasselblad's sensor/back designation to the body name
        // ("X2D II 100C" + "-100c", also "-50", "-39", …); the catalog stores
        // the body alone, so strip a trailing back suffix and retry.
        val hasselbladBody = if (make.trim().equals("hasselblad", ignoreCase = true))
            key.replace(Regex("""-\d+c?$"""), "") else null
        // Spaced vs compact spellings ("OM-5 Mark II" vs "OM-5MarkII"): match
        // against the space-free secondary index as the last alias attempt.
        val collapsedModel = key.replace(" ", "")
        // DxO has no fp2 module yet; the fp2 shares the fp's Foveon platform,
        // whose shipped calibration is the closest available response. Redirect
        // the bare model and retry once before the vendor fallback.
        val redirected = MODEL_REDIRECTS[key]
        val entry = catalog.byModel[key] ?: catalog.byModel[qualified]
            ?: legacyModel?.let(catalog.byModel::get)
            ?: catalog.byModel[compactModel]
            ?: vendorlessModel?.let(catalog.byModel::get)
            ?: hasselbladBody?.let(catalog.byModel::get)
            ?: catalog.byModelCollapsed[collapsedModel]
            ?: redirected?.let(catalog.byModel::get)
            ?: vendorFallback(make)
            ?: return null
        return profiles.getOrPut(entry.id) { load(entry) }
    }

    /** Google ships many Pixel bodies that share one container convention and a
     * near-universal camera-RGB -> working fidelity shape, so a per-body DxO
     * extraction adds nothing that exact model matching would need. Without a
     * fallback every new Pixel SKU fails with "暂不支持这台相机的 RAW：Google",
     * which reads like a vendor-level rejection even though only the alias is
     * missing. Any unlisted Google body therefore resolves to the generic
     * profile; listed bodies still win because exact aliases are tried first.
     * Xiaomi bodies shooting Google Camera DNGs keep Google's pipeline intent
     * (the sensor response differs, but the generic profile is the shipped
     * approximation) and resolve to the same generic entry. */
    private fun vendorFallback(make: String): Entry? =
        when (make.trim().lowercase(Locale.ROOT)) {
            "google", "xiaomi" -> catalog.byId[GENERIC_GOOGLE_ID]
            else -> null
        }

    private fun load(entry: Entry): Camera {
        val json = context.assets.open("raw/${entry.fidelityAsset}").bufferedReader().use { JSONObject(it.readText()) }
        fun matrix(name: String): FloatArray {
            val rows = json.getJSONArray(name)
            require(rows.length() == 3)
            return FloatArray(9) { i -> rows.getJSONArray(i / 3).getDouble(i % 3).toFloat() }
        }
        val fidelity = RawFidelityProfile(matrix("fidelityTungsten"), matrix("fidelityDaylight"),
            json.getDouble("tempLow").toFloat(), json.getDouble("tempHigh").toFloat())
        val bias = json.getDouble("exposureBiasEv").toFloat().also { require(it.isFinite()) }
        // Optional vendor tone-map substitute for the no-film path. A profile may
        // carry either an explicit monotone curve or the older single lift
        // exponent; the curve wins when both are present, and absent fields keep
        // the shared RAW tail unchanged for every other body.
        val originalTone = toneStage(json, "originalCurve", "originalLiftGamma", "originalLiftBlack", null)
        // Film renderers carry their own tone curve, so the no-film stage alone
        // does not reach them. A body may tune the film tail separately; when
        // absent it inherits the original stage so both paths stay consistent.
        val filmTone = toneStage(json, "filmCurve", "filmLiftGamma", "filmLiftBlack", originalTone)
        val buffer = ByteBuffer.wrap(context.assets.open("raw/${entry.wbAsset}").use { it.readBytes() })
            .order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(8).also(buffer::get)
        require(magic.contentEquals("CXOWBG01".toByteArray())) { "Unsupported RAW WB asset" }
        val nt = buffer.int; val ni = buffer.int; val ns = buffer.int
        require(nt in 2..128 && ni in 2..128 && ns == nt * ni * 3)
        val temperatures = FloatArray(nt) { buffer.float }
        val tints = FloatArray(ni) { buffer.float }
        val scales = FloatArray(ns) { buffer.float }
        require(!buffer.hasRemaining())
        return Camera(entry.id, fidelity, RawWhiteBalance(temperatures, tints, scales), bias, originalTone, filmTone)
    }

    /**
     * Tonal response for one RAW tail: an explicit curve when the profile has one,
     * otherwise the older lift exponent, otherwise [fallback] (identity at the root).
     */
    private fun toneStage(
        json: JSONObject,
        curveKey: String,
        gammaKey: String,
        blackKey: String,
        fallback: RawToneStage?,
    ): RawToneStage {
        json.optJSONObject(curveKey)?.let { curve ->
            val points = curve.getJSONArray("points")
            require(points.length() >= 2) { "$curveKey needs at least two points" }
            val xs = FloatArray(points.length())
            val ys = FloatArray(points.length())
            for (i in 0 until points.length()) {
                val point = points.getJSONArray(i)
                require(point.length() == 2) { "$curveKey points must be [x, y] pairs" }
                xs[i] = point.getDouble(0).toFloat()
                ys[i] = point.getDouble(1).toFloat()
            }
            return RawLumaCurve.fromPoints(xs, ys)
        }
        if (json.has(gammaKey)) {
            return RawOriginalLift(
                json.getDouble(gammaKey).toFloat(),
                json.optDouble(blackKey, 0.0).toFloat(),
            )
        }
        return fallback ?: RawOriginalLift()
    }

    private companion object {
        /** Vendor-generic Pixel entry in the main catalog; must match its `id`. */
        const val GENERIC_GOOGLE_ID = "google-generic"

        /** Bare-model redirects to an existing catalog alias (see forModel). */
        val MODEL_REDIRECTS = mapOf("fp2" to "sigma fp")

        /** Vendor words UniqueCameraModel may prepend to a bare body name. */
        val VENDOR_WORDS = setOf(
            "sony", "nikon", "canon", "leica", "fujifilm", "pentax", "olympus",
            "panasonic", "hasselblad", "sigma", "samsung", "ricoh", "dji",
            "apple", "google",
        )
    }
}
