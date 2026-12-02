package com.custom.hyundai.data.remote

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.tan

/**
 * Fetches and stitches live Google Maps street tiles around the parked car's coordinates,
 * crops them with the car pin positioned on the right side (`x = 76%`), applies a dark
 * slate color matrix in Dark mode, and draws a crisp car location pin at the exact GPS pixel.
 */
class MapPreviewLoader(
    private val httpClient: OkHttpClient = OkHttpClient(),
) {
    private data class CacheKey(val latRounded: String, val lonRounded: String, val isNight: Boolean)

    private val lock = Any()
    private var cachedKey: CacheKey? = null
    private var cachedBitmap: Bitmap? = null

    suspend fun loadPreview(
        lat: Double,
        lon: Double,
        isNight: Boolean,
        widthPx: Int = 760,
        heightPx: Int = 284,
    ): Bitmap? = withContext(Dispatchers.IO) {
        val key = CacheKey(
            latRounded = String.format(Locale.US, "%.4f", lat),
            lonRounded = String.format(Locale.US, "%.4f", lon),
            isNight = isNight,
        )
        synchronized(lock) {
            if (cachedKey == key && cachedBitmap != null && !cachedBitmap!!.isRecycled) {
                return@withContext cachedBitmap
            }
        }

        val zoom = 16
        val tileSize = 256
        val n = 1 shl zoom

        val worldX = ((lon + 180.0) / 360.0) * n * tileSize
        val latRad = Math.toRadians(lat.coerceIn(-85.0, 85.0))
        val worldY = ((1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0) * n * tileSize

        // Place car pin at x = 76%, y = 50% of the preview banner so left text never covers it
        val cropLeftWorld = worldX - widthPx * 0.76
        val cropTopWorld = worldY - heightPx * 0.50

        val minTileX = floor(cropLeftWorld / tileSize).toInt()
        val maxTileX = floor((cropLeftWorld + widthPx) / tileSize).toInt()
        val minTileY = floor(cropTopWorld / tileSize).toInt().coerceIn(0, n - 1)
        val maxTileY = floor((cropTopWorld + heightPx) / tileSize).toInt().coerceIn(0, n - 1)

        val fetchedTiles: Map<Pair<Int, Int>, Bitmap?> = coroutineScope {
            val coords = buildList {
                for (ty in minTileY..maxTileY) {
                    for (tx in minTileX..maxTileX) {
                        add(tx to ty)
                    }
                }
            }
            coords.map { (tx, ty) ->
                async {
                    val wrappedTx = ((tx % n) + n) % n
                    val url = "https://mt1.google.com/vt/lyrs=m&x=$wrappedTx&y=$ty&z=$zoom"
                    (tx to ty) to fetchTileBitmap(url)
                }
            }.awaitAll().toMap()
        }

        if (fetchedTiles.values.all { it == null }) {
            return@withContext null
        }

        val out = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(if (isNight) Color.parseColor("#0D1015") else Color.parseColor("#F8F5EE"))

        val tilePaint = if (isNight) {
            Paint().apply {
                colorFilter = ColorMatrixColorFilter(
                    ColorMatrix(
                        floatArrayOf(
                            -0.88f, 0f, 0f, 0f, 232f,
                            0f, -0.86f, 0f, 0f, 236f,
                            0f, 0f, -0.78f, 0f, 244f,
                            0f, 0f, 0f, 1f, 0f,
                        )
                    )
                )
            }
        } else {
            // Boost road & building contrast in Light mode so streets pop over pastel surface
            Paint().apply {
                colorFilter = ColorMatrixColorFilter(
                    ColorMatrix(
                        floatArrayOf(
                            1.34f, 0f, 0f, 0f, -72f,
                            0f, 1.34f, 0f, 0f, -72f,
                            0f, 0f, 1.32f, 0f, -64f,
                            0f, 0f, 0f, 1f, 0f,
                        )
                    )
                )
            }
        }

        for ((coord, tileBmp) in fetchedTiles) {
            if (tileBmp == null) continue
            val (tx, ty) = coord
            val drawX = (tx * tileSize - cropLeftWorld).toFloat()
            val drawY = (ty * tileSize - cropTopWorld).toFloat()
            canvas.drawBitmap(tileBmp, drawX, drawY, tilePaint)
        }

        val pinX = (worldX - cropLeftWorld).toFloat()
        val pinY = (worldY - cropTopWorld).toFloat()
        drawCarPin(canvas, pinX, pinY, isNight)

        synchronized(lock) {
            cachedKey = key
            cachedBitmap = out
        }
        out
    }

    private fun drawCarPin(canvas: Canvas, x: Float, y: Float, isNight: Boolean) {
        val accentColor = if (isNight) Color.parseColor("#74C0FC") else Color.parseColor("#1E60A3")
        val haloColor = if (isNight) Color.argb(72, 116, 192, 252) else Color.argb(60, 30, 96, 163)

        val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = haloColor
            style = Paint.Style.FILL
        }
        canvas.drawCircle(x, y, 26f, haloPaint)

        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
            setShadowLayer(6f, 0f, 2f, Color.argb(100, 0, 0, 0))
        }
        canvas.drawCircle(x, y, 13.5f, ringPaint)

        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentColor
            style = Paint.Style.FILL
        }
        canvas.drawCircle(x, y, 8.5f, dotPaint)
    }

    private fun fetchTileBitmap(url: String): Bitmap? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0")
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val bytes = resp.body?.bytes() ?: return@use null
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }
    }.getOrNull()
}
