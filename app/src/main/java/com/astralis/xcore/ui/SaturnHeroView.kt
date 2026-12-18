package com.astralis.xcore.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Native ultra-low-power Android Canvas port of the Saturn VPN hero animation.
 *
 * Power invariants:
 * - Pre-renders planet + multi-ring color & cool-slate dim textures ONCE as lean Bitmaps (~2 MB RAM).
 * - Disconnected idle state runs at **0 FPS** (stops scheduling frames completely once settled).
 * - Connected orbital drift runs gently at ~30 FPS only while Dashboard is visible and screen is on.
 * - Zero Bitmap/Shader allocations during steady-state orbital particle loops.
 */
class SaturnHeroView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class VisualState { DISCONNECTED, CONNECTING, CONNECTED }

    private var state: VisualState = VisualState.DISCONNECTED
    private var hostActive: Boolean = true

    private var energy = 0f
    private var targetEnergy = 0f
    private var orbitSpeed = 0f
    private var targetOrbitSpeed = 0f
    private var orbitPhase = 0.0
    private var pulseWave = 0f
    private var pulseActive = false
    private var lastFrameMs = 0L
    private var animScheduled = false

    private var vw = 0f
    private var vh = 0f
    private var cx = 0f
    private var cy = 0f
    private var planetR = 110f

    private var offPlanetColor: Bitmap? = null
    private var offPlanetDim: Bitmap? = null
    private var offRingColor: Bitmap? = null
    private var offRingDim: Bitmap? = null
    private var texturesBuilt = false

    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pathTmp = Path()
    private val rectTmp = RectF()
    private val dashEffect = DashPathEffect(floatArrayOf(8f, 16f), 0f)
    private val ptTmp = DoubleArray(3)

    // Deterministic PRNG matching HTML mulberry32(20261218)
    private class Mulberry32(seed: Int) {
        private var a = seed
        fun next(): Double {
            a += 0x6d2b79f5
            var t = (a xor (a ushr 15)) * (1 or a)
            t = (t + ((t xor (t ushr 7)) * (61 or t))) xor t
            return ((t xor (t ushr 14)).toLong() and 0xffffffffL) / 4294967296.0
        }
    }

    private data class BgStar(
        val x: Float, val y: Float, val r: Float, val baseAlpha: Float,
        val twinkleSpeed: Float, val phase: Float, val rCol: Int, val gCol: Int, val bCol: Int,
        val flare: Boolean
    )

    private data class DustParticle(
        val orbit: Int, val theta: Double, val jitterR: Double, val jitterY: Double,
        val size: Float, val alpha: Float, val twinkle: Double, val speedMult: Double, val warm: Boolean
    )

    private data class FlareStar(
        val orbit: Int, val theta: Double, val size: Float, val warm: Boolean, val twinkle: Double
    )

    private data class HeroStar(
        val dx: Float, val dy: Float, val size: Float, val warm: Boolean, val phase: Float
    )

    private data class OrbitDef(
        val rx: Double, val ry: Double, val rotZ: Double, val tiltX: Double, val tiltY: Double, val speed: Double
    )

    private val bgStars: List<BgStar>
    private val dustParticles: List<DustParticle>
    private val flareStars: List<FlareStar>
    private val heroStars: List<HeroStar>
    private val orbits = Array(3) { OrbitDef(0.0, 0.0, 0.0, 0.0, 0.0, 0.0) }

    init {
        val rand = Mulberry32(20261218)
        bgStars = List(140) {
            val tint = rand.next()
            val (cr, cg, cb) = when {
                tint > 0.78 -> Triple(255, 232, 186)
                tint > 0.56 -> Triple(204, 224, 255)
                else -> Triple(255, 255, 255)
            }
            BgStar(
                x = rand.next().toFloat(),
                y = rand.next().toFloat(),
                r = (rand.next().pow(2.2) * 1.7 + 0.35).toFloat(),
                baseAlpha = (0.2 + rand.next() * 0.72).toFloat(),
                twinkleSpeed = (0.6 + rand.next() * 2.1).toFloat(),
                phase = (rand.next() * PI * 2.0).toFloat(),
                rCol = cr, gCol = cg, bCol = cb,
                flare = rand.next() > 0.94
            )
        }

        val dust = ArrayList<DustParticle>(320)
        repeat(105) {
            dust.add(
                DustParticle(
                    orbit = 0,
                    theta = rand.next() * PI * 2.0,
                    jitterR = (rand.next() - 0.5) * 0.09,
                    jitterY = (rand.next() - 0.5) * 0.08,
                    size = (rand.next().pow(2.4) * 1.9 + 0.55).toFloat(),
                    alpha = (0.25 + rand.next() * 0.72).toFloat(),
                    twinkle = rand.next() * PI * 2.0,
                    speedMult = 0.85 + rand.next() * 0.3,
                    warm = rand.next() > 0.65
                )
            )
        }
        repeat(150) {
            dust.add(
                DustParticle(
                    orbit = 1,
                    theta = rand.next() * PI * 2.0,
                    jitterR = (rand.next() - 0.5) * 0.075,
                    jitterY = (rand.next() - 0.5) * 0.07,
                    size = (rand.next().pow(2.3) * 1.7 + 0.45).toFloat(),
                    alpha = (0.22 + rand.next() * 0.74).toFloat(),
                    twinkle = rand.next() * PI * 2.0,
                    speedMult = 0.78 + rand.next() * 0.34,
                    warm = rand.next() > 0.72
                )
            )
        }
        repeat(65) {
            dust.add(
                DustParticle(
                    orbit = 2,
                    theta = rand.next() * PI * 2.0,
                    jitterR = (rand.next() - 0.5) * 0.06,
                    jitterY = (rand.next() - 0.5) * 0.06,
                    size = (rand.next().pow(2.2) * 1.5 + 0.5).toFloat(),
                    alpha = (0.24 + rand.next() * 0.68).toFloat(),
                    twinkle = rand.next() * PI * 2.0,
                    speedMult = 0.9 + rand.next() * 0.2,
                    warm = true
                )
            )
        }
        dustParticles = dust

        flareStars = listOf(
            FlareStar(0, -2.28, 12.5f, true, 0.4),
            FlareStar(0, 0.68, 11.2f, true, 2.1),
            FlareStar(1, 2.86, 8.8f, false, 1.3),
            FlareStar(0, 1.96, 9.2f, true, 3.7),
            FlareStar(2, -0.64, 9.5f, true, 0.9),
            FlareStar(1, -0.35, 7.2f, false, 4.5),
            FlareStar(0, 3.32, 6.2f, true, 2.9)
        )

        heroStars = listOf(
            HeroStar(-1.72f, -1.05f, 6.5f, true, 1.1f),
            HeroStar(1.48f, -1.16f, 8.5f, true, 2.4f),
            HeroStar(-1.82f, 0.16f, 4.8f, false, 0.6f),
            HeroStar(1.76f, 0.78f, 7.2f, true, 3.2f),
            HeroStar(-1.26f, 1.18f, 7.2f, true, 4.1f),
            HeroStar(1.22f, 1.20f, 4.5f, false, 1.9f)
        )
    }

    private val frameRunnable = Runnable {
        animScheduled = false
        invalidate()
    }

    fun getPlanetDiameterPx(): Int = (planetR * 2f).toInt()

    fun setVisualState(next: VisualState) {
        if (state == next && !needsAnimation()) return
        state = next
        when (next) {
            VisualState.DISCONNECTED -> {
                targetEnergy = 0f
                targetOrbitSpeed = 0f
                pulseActive = false
            }
            VisualState.CONNECTING -> {
                targetEnergy = 0.62f
                targetOrbitSpeed = 0.45f
                pulseWave = 0f
                pulseActive = true
            }
            VisualState.CONNECTED -> {
                targetEnergy = 1f
                targetOrbitSpeed = 1f
                pulseActive = false
            }
        }
        lastFrameMs = SystemClock.uptimeMillis()
        scheduleNextFrameIfNeeded(immediate = true)
    }

    fun setHostActive(active: Boolean) {
        if (hostActive == active) return
        hostActive = active
        if (active) {
            lastFrameMs = SystemClock.uptimeMillis()
            scheduleNextFrameIfNeeded(immediate = true)
        } else {
            removeCallbacks(frameRunnable)
            animScheduled = false
        }
    }

    private fun needsAnimation(): Boolean {
        if (pulseActive) return true
        if (abs(targetEnergy - energy) > 0.002f) return true
        if (abs(targetOrbitSpeed - orbitSpeed) > 0.002f) return true
        return state == VisualState.CONNECTED
    }

    private fun scheduleNextFrameIfNeeded(immediate: Boolean = false) {
        if (!hostActive || !isAttachedToWindow || visibility != VISIBLE) return
        if (!needsAnimation()) return
        if (animScheduled) return
        animScheduled = true
        when {
            immediate -> {
                removeCallbacks(frameRunnable)
                postOnAnimation(frameRunnable)
            }
            pulseActive || abs(targetEnergy - energy) > 0.004f -> {
                // Smooth 60 FPS only during connect pulse / state fade
                postOnAnimation(frameRunnable)
            }
            else -> {
                // Gentle ~30 FPS orbital drift while connected (50% less GPU/CPU power)
                postDelayed(frameRunnable, 33L)
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ensureTextures()
        lastFrameMs = SystemClock.uptimeMillis()
        scheduleNextFrameIfNeeded(immediate = true)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(frameRunnable)
        animScheduled = false
        offPlanetColor?.recycle(); offPlanetColor = null
        offPlanetDim?.recycle(); offPlanetDim = null
        offRingColor?.recycle(); offRingColor = null
        offRingDim?.recycle(); offRingDim = null
        texturesBuilt = false
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        vw = w.toFloat()
        vh = h.toFloat()
        cx = vw / 2f
        cy = vh / 2f
        planetR = max(68f, min(vw * 0.255f, vh * 0.34f))
        updateOrbits()
        ensureTextures()
        invalidate()
    }

    private fun updateOrbits() {
        val r = planetR.toDouble()
        orbits[0] = OrbitDef(r * 1.44, r * 1.32, -0.25, 0.34, 0.14, 0.055)
        orbits[1] = OrbitDef(r * 2.28, r * 0.86, -0.34, 0.24, -0.10, -0.042)
        orbits[2] = OrbitDef(r * 1.88, r * 1.18, 0.22, 0.32, 0.08, 0.032)
    }

    private fun ensureTextures() {
        if (texturesBuilt) return
        texturesBuilt = true
        buildPlanetTextures()
        buildRingTextures()
    }

    private fun createDimVariant(src: Bitmap, brightness: Float, contrast: Float): Bitmap {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        for (i in px.indices) {
            val c = px[i]
            val a = c ushr 24
            if (a == 0) continue
            val r = (c shr 16) and 0xff
            val g = (c shr 8) and 0xff
            val b = c and 0xff
            var lum = 0.299f * r + 0.587f * g + 0.114f * b
            lum = (lum - 118f) * contrast + 118f
            lum = max(0f, min(255f, lum * brightness))
            val nr = min(255, (lum * 0.84f + 6f).toInt())
            val ng = min(255, (lum * 0.94f + 10f).toInt())
            val nb = min(255, (lum * 1.12f + 18f).toInt())
            px[i] = (a shl 24) or (nr shl 16) or (ng shl 8) or nb
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun buildPlanetTextures() {
        val bmp = Bitmap.createBitmap(PLANET_TEX, PLANET_TEX, Bitmap.Config.ARGB_8888)
        val pctx = Canvas(bmp)
        val r = PLANET_TEX * 0.45f
        val mx = PLANET_TEX / 2f
        val my = PLANET_TEX / 2f
        val p = Paint(Paint.ANTI_ALIAS_FLAG)

        pctx.save()
        val clip = Path().apply { addCircle(mx, my, r, Path.Direction.CW) }
        pctx.clipPath(clip)

        p.shader = LinearGradient(
            mx - r, my - r, mx + r, my + r,
            intArrayOf(0xFFF4DDAE.toInt(), 0xFFDEB67A.toInt(), 0xFFB0824F.toInt(), 0xFF5C3F29.toInt()),
            floatArrayOf(0f, 0.32f, 0.68f, 1f),
            Shader.TileMode.CLAMP
        )
        pctx.drawRect(0f, 0f, PLANET_TEX.toFloat(), PLANET_TEX.toFloat(), p)
        p.shader = null

        pctx.save()
        pctx.translate(mx, my)
        pctx.rotate(Math.toDegrees(RING_TILT.toDouble()).toFloat())

        val bands = arrayOf(
            floatArrayOf(-0.95f, 0.14f) to 0xAD96B676.toInt(),
            floatArrayOf(-0.82f, 0.11f) to 0x94DABA8E.toInt(),
            floatArrayOf(-0.71f, 0.10f) to 0x8F9C7656.toInt(),
            floatArrayOf(-0.60f, 0.13f) to 0xB8E8CA98.toInt(),
            floatArrayOf(-0.47f, 0.08f) to 0x85CDA472.toInt(),
            floatArrayOf(-0.39f, 0.12f) to 0xC7F8E0AE.toInt(),
            floatArrayOf(-0.27f, 0.07f) to 0x94B07A4A.toInt(),
            floatArrayOf(-0.20f, 0.14f) to 0xD1FFE8B6.toInt(),
            floatArrayOf(-0.06f, 0.09f) to 0xADDCA462.toInt(),
            floatArrayOf(0.03f, 0.12f) to 0x9EB67640.toInt(),
            floatArrayOf(0.15f, 0.08f) to 0xADEEE484.toInt(),
            floatArrayOf(0.23f, 0.11f) to 0x94A47244.toInt(),
            floatArrayOf(0.34f, 0.13f) to 0xA8E0B67E.toInt(),
            floatArrayOf(0.47f, 0.09f) to 0x8F946844.toInt(),
            floatArrayOf(0.56f, 0.14f) to 0xA3CAA274.toInt(),
            floatArrayOf(0.70f, 0.12f) to 0x9E80604A.toInt(),
            floatArrayOf(0.82f, 0.20f) to 0xAD624A3A.toInt()
        )
        // Fix warm band colors cleanly matching HTML RGBA values
        val bandColors = intArrayOf(
            Color.argb(173, 182, 150, 118),
            Color.argb(148, 218, 186, 142),
            Color.argb(143, 156, 118, 86),
            Color.argb(184, 232, 202, 152),
            Color.argb(133, 205, 164, 114),
            Color.argb(199, 248, 224, 174),
            Color.argb(148, 176, 122, 74),
            Color.argb(209, 255, 232, 182),
            Color.argb(173, 220, 164, 98),
            Color.argb(158, 182, 118, 64),
            Color.argb(173, 238, 196, 132),
            Color.argb(148, 164, 114, 68),
            Color.argb(168, 224, 182, 126),
            Color.argb(143, 148, 104, 68),
            Color.argb(163, 202, 162, 116),
            Color.argb(158, 128, 96, 74),
            Color.argb(173, 98, 74, 58)
        )

        val bandPath = Path()
        val streakPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        for (idx in bands.indices) {
            val y0 = bands[idx].first[0] * r
            val bh = bands[idx].first[1] * r
            val curve = bands[idx].first[0] * 0.11f * r
            bandPath.reset()
            bandPath.moveTo(-r * 1.25f, y0)
            bandPath.quadTo(0f, y0 - curve, r * 1.25f, y0)
            bandPath.lineTo(r * 1.25f, y0 + bh)
            bandPath.quadTo(0f, y0 + bh - curve, -r * 1.25f, y0 + bh)
            bandPath.close()
            p.style = Paint.Style.FILL
            p.color = bandColors[idx]
            pctx.drawPath(bandPath, p)

            val sy = y0 + bh * 0.45f
            bandPath.reset()
            bandPath.moveTo(-r * 1.2f, sy)
            bandPath.quadTo(if (idx % 2 == 0) -0.18f * r else 0.18f * r, sy - curve * 0.9f, r * 1.2f, sy)
            streakPaint.color = if (idx % 2 == 0) Color.argb(56, 255, 240, 206) else Color.argb(46, 116, 74, 42)
            streakPaint.strokeWidth = max(1.2f, bh * 0.22f)
            pctx.drawPath(bandPath, streakPaint)
        }

        // Polar darkening
        p.shader = RadialGradient(
            0f, -r * 0.92f, r * 0.75f,
            intArrayOf(Color.argb(107, 88, 72, 62), Color.argb(0, 88, 72, 62)),
            null, Shader.TileMode.CLAMP
        )
        pctx.drawRect(-r * 1.2f, -r * 1.2f, r * 1.2f, r * 1.2f, p)
        p.shader = null

        // Subtle ring shadow across lower equator
        bandPath.reset()
        bandPath.moveTo(-r * 1.2f, r * 0.22f)
        bandPath.quadTo(0f, r * 0.06f, r * 1.2f, r * 0.22f)
        bandPath.lineTo(r * 1.2f, r * 0.31f)
        bandPath.quadTo(0f, r * 0.14f, -r * 1.2f, r * 0.31f)
        bandPath.close()
        p.color = Color.argb(66, 28, 18, 12)
        pctx.drawPath(bandPath, p)
        pctx.restore()

        // Warm upper-left sunlight gradient
        p.shader = RadialGradient(
            mx - r * 0.46f, my - r * 0.34f, r * 1.32f,
            intArrayOf(
                Color.argb(118, 255, 248, 224),
                Color.argb(36, 255, 222, 160),
                Color.argb(20, 38, 24, 16),
                Color.argb(143, 18, 12, 10),
                Color.argb(220, 8, 6, 8)
            ),
            floatArrayOf(0f, 0.35f, 0.62f, 0.84f, 1f),
            Shader.TileMode.CLAMP
        )
        pctx.drawRect(0f, 0f, PLANET_TEX.toFloat(), PLANET_TEX.toFloat(), p)

        // Rim illumination on sunlit edge
        p.shader = RadialGradient(
            mx, my, r,
            intArrayOf(
                Color.argb(0, 255, 232, 182),
                Color.argb(41, 255, 226, 174),
                Color.argb(112, 255, 238, 204)
            ),
            floatArrayOf(0.84f, 0.96f, 1f),
            Shader.TileMode.CLAMP
        )
        pctx.drawCircle(mx, my, r, p)

        // Terminator darkening
        p.shader = LinearGradient(
            mx - r * 0.4f, my - r * 0.2f, mx + r * 0.96f, my + r * 0.35f,
            intArrayOf(Color.TRANSPARENT, Color.argb(31, 10, 8, 10), Color.argb(163, 6, 5, 8)),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        pctx.drawRect(0f, 0f, PLANET_TEX.toFloat(), PLANET_TEX.toFloat(), p)
        pctx.restore()

        // Outer warm atmospheric halo
        p.shader = RadialGradient(
            mx, my, r * 1.11f,
            intArrayOf(
                Color.argb(0, 255, 228, 174),
                Color.argb(86, 255, 228, 174),
                Color.argb(31, 244, 198, 122),
                Color.argb(0, 244, 198, 122)
            ),
            floatArrayOf(0.84f, 0.90f, 0.95f, 1f),
            Shader.TileMode.CLAMP
        )
        pctx.drawCircle(mx, my, r * 1.11f, p)

        offPlanetColor = bmp
        offPlanetDim = createDimVariant(bmp, 0.54f, 0.90f)
    }

    private fun buildRingTextures() {
        val bmp = Bitmap.createBitmap(RING_TEX_W, RING_TEX_H, Bitmap.Config.ARGB_8888)
        val rctx = Canvas(bmp)
        val mx = RING_TEX_W / 2f
        val my = RING_TEX_H / 2f
        val outerRx = RING_TEX_W * 0.485f
        val outerRy = RING_TEX_H * 0.445f
        val rRand = Mulberry32(88421)

        val rp = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        val steps = 180
        val oval = RectF()
        for (i in 0 until steps) {
            val t = i / (steps - 1).toDouble()
            val frac = (0.42 + t * 0.58).toFloat()
            val rx = outerRx * frac
            val ry = outerRy * frac

            var alpha = 0.0
            var cr = 220.0; var cg = 194.0; var cb = 154.0
            when {
                t < 0.18 -> {
                    alpha = (0.04 + (t / 0.18) * 0.18) * (0.7 + rRand.next() * 0.5)
                    cr = 178.0; cg = 156.0; cb = 136.0
                }
                t < 0.58 -> {
                    val pp = (t - 0.18) / 0.4
                    val wave = sin(pp * PI * 13.0) * 0.18 + sin(pp * PI * 31.0) * 0.1
                    alpha = max(0.18, min(0.92, 0.58 + wave + (rRand.next() - 0.5) * 0.24))
                    if (pp in 0.28..0.72) {
                        cr = 238 + rRand.next() * 14
                        cg = 212 + rRand.next() * 14
                        cb = 170 + rRand.next() * 18
                    } else {
                        cr = 212 + rRand.next() * 20
                        cg = 180 + rRand.next() * 18
                        cb = 138 + rRand.next() * 18
                    }
                }
                t < 0.648 -> {
                    // Cassini division
                    alpha = 0.03 + rRand.next() * 0.04
                    cr = 110.0; cg = 104.0; cb = 102.0
                }
                t < 0.915 -> {
                    val pp = (t - 0.648) / 0.267
                    if (t in 0.836..0.854) {
                        alpha = 0.05 // Encke gap
                    } else {
                        val wave = sin(pp * PI * 11.0) * 0.14
                        alpha = max(0.22, min(0.84, 0.54 + wave + (rRand.next() - 0.5) * 0.2))
                        cr = 214 + rRand.next() * 22
                        cg = 196 + rRand.next() * 20
                        cb = 172 + rRand.next() * 22
                    }
                }
                t in 0.945..0.972 -> {
                    alpha = 0.36 + rRand.next() * 0.24
                    cr = 236.0; cg = 222.0; cb = 196.0
                }
            }
            if (alpha <= 0.01) continue
            oval.set(mx - rx, my - ry, mx + rx, my + ry)
            rp.color = Color.argb((alpha * 255).toInt().coerceIn(0, 255), cr.toInt(), cg.toInt(), cb.toInt())
            rp.strokeWidth = (outerRx * 0.58f) / steps + 1.0f
            rctx.drawOval(oval, rp)
        }

        // Source-atop sunlight amplification + planet shadow cast on upper-right back side
        val save = rctx.saveLayer(0f, 0f, RING_TEX_W.toFloat(), RING_TEX_H.toFloat(), null)
        val fp = Paint(Paint.ANTI_ALIAS_FLAG)
        rctx.drawBitmap(bmp, 0f, 0f, fp)
        fp.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
        fp.shader = LinearGradient(
            0f, my, RING_TEX_W.toFloat(), my,
            intArrayOf(
                Color.argb(86, 255, 240, 206),
                Color.argb(20, 255, 224, 172),
                Color.argb(36, 24, 18, 16),
                Color.argb(31, 220, 212, 198)
            ),
            floatArrayOf(0f, 0.45f, 0.74f, 1f),
            Shader.TileMode.CLAMP
        )
        rctx.drawRect(0f, 0f, RING_TEX_W.toFloat(), RING_TEX_H.toFloat(), fp)

        val shPath = Path().apply {
            moveTo(mx + outerRx * 0.18f, my - outerRy * 0.18f)
            lineTo(mx + outerRx * 0.72f, my - outerRy * 0.85f)
            lineTo(mx + outerRx * 0.96f, my - outerRy * 0.42f)
            lineTo(mx + outerRx * 0.32f, my - outerRy * 0.04f)
            close()
        }
        fp.shader = LinearGradient(
            mx + outerRx * 0.2f, my, mx + outerRx * 0.65f, my - outerRy * 0.55f,
            intArrayOf(Color.argb(199, 6, 5, 8), Color.argb(72, 6, 5, 8)),
            null, Shader.TileMode.CLAMP
        )
        rctx.drawPath(shPath, fp)
        fp.xfermode = null
        rctx.restoreToCount(save)

        offRingColor = bmp
        offRingDim = createDimVariant(bmp, 0.48f, 0.92f)
    }

    private fun projectOrbitPoint(theta: Double, rx: Double, ry: Double, rotZ: Double, tiltX: Double, tiltY: Double) {
        val x0 = cos(theta) * rx
        val y0 = sin(theta) * ry
        val cosX = cos(tiltX); val sinX = sin(tiltX)
        val y1 = y0 * cosX
        val z1 = y0 * sinX
        val cosY = cos(tiltY); val sinY = sin(tiltY)
        val x2 = x0 * cosY + z1 * sinY
        val z2 = -x0 * sinY + z1 * cosY
        val cosZ = cos(rotZ); val sinZ = sin(rotZ)
        ptTmp[0] = x2 * cosZ - y1 * sinZ
        ptTmp[1] = x2 * sinZ + y1 * cosZ
        ptTmp[2] = z2
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val pColor = offPlanetColor ?: return
        val pDim = offPlanetDim ?: return
        val rColor = offRingColor ?: return
        val rDim = offRingDim ?: return

        val nowMs = SystemClock.uptimeMillis()
        val dt = if (lastFrameMs == 0L) 0.016f else ((nowMs - lastFrameMs) / 1000f).coerceIn(0.001f, 0.05f)
        lastFrameMs = nowMs
        val timeSec = nowMs * 0.001

        val eLerp = (1.0 - exp(-dt * 3.1)).toFloat()
        energy += (targetEnergy - energy) * eLerp
        if (abs(targetEnergy - energy) < 0.002f) energy = targetEnergy

        val sLerp = (1.0 - exp(-dt * 2.1)).toFloat()
        orbitSpeed += (targetOrbitSpeed - orbitSpeed) * sLerp
        if (abs(targetOrbitSpeed - orbitSpeed) < 0.002f) orbitSpeed = targetOrbitSpeed

        orbitPhase += (dt * orbitSpeed).toDouble()
        if (pulseActive) {
            pulseWave = (pulseWave + dt * 1.45f) % 1f
        }

        // 1) Deep-space nebula aura behind Saturn
        val auraR = planetR * (2.4f + energy * 0.45f)
        if (energy < 0.99f) {
            val coolA = (1f - energy) * 0.16f
            auraPaint.shader = RadialGradient(
                cx, cy, auraR,
                intArrayOf(
                    Color.argb((coolA * 1.1f * 255).toInt(), 116, 146, 198),
                    Color.argb((coolA * 0.55f * 255).toInt(), 48, 66, 108),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0.15f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, auraR, auraPaint)
        }
        if (energy > 0.01f) {
            auraPaint.shader = RadialGradient(
                cx - planetR * 0.22f, cy - planetR * 0.1f, auraR,
                intArrayOf(
                    Color.argb((energy * 0.26f * 255).toInt(), 255, 208, 128),
                    Color.argb((energy * 0.11f * 255).toInt(), 210, 146, 72),
                    Color.argb((energy * 0.05f * 255).toInt(), 88, 108, 168),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0.1f, 0.42f, 0.78f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, auraR, auraPaint)
        }

        // 2) Twinkling starfield
        for (i in bgStars.indices) {
            val s = bgStars[i]
            val tw = if (orbitSpeed <= 0.01f && !pulseActive) 0.85f
            else (0.62 + 0.38 * sin(timeSec * (s.twinkleSpeed * (0.45 + energy * 0.85)) + s.phase)).toFloat()
            val alpha = (s.baseAlpha * tw * (0.46f + energy * 0.54f)).coerceIn(0f, 1f)
            val sx = s.x * vw
            val sy = s.y * vh
            fillPaint.color = Color.argb((alpha * 255).toInt(), s.rCol, s.gCol, s.bCol)
            canvas.drawCircle(sx, sy, s.r, fillPaint)
            if (s.flare && energy > 0.3f) {
                drawFourPointStar(canvas, sx, sy, s.r * 3.1f, s.rCol, s.gCol, s.bCol, alpha * 0.55f, 0f)
            }
        }

        for (hs in heroStars) {
            val hx = cx + hs.dx * planetR
            val hy = cy + hs.dy * planetR
            val tw = if (orbitSpeed <= 0.01f && !pulseActive) 0.9f
            else (0.72 + 0.28 * sin(timeSec * 1.4 + hs.phase)).toFloat()
            val alpha = (0.18f + energy * 0.72f) * tw
            if (hs.warm) {
                drawFourPointStar(canvas, hx, hy, hs.size * (0.78f + energy * 0.28f), 255, 224, 158, alpha, 0f)
            } else {
                drawFourPointStar(canvas, hx, hy, hs.size * (0.78f + energy * 0.28f), 188, 214, 255, alpha, 0f)
            }
        }

        val trailBase = 0.16f + energy * 0.44f
        val dimAlpha = (1f - energy).coerceIn(0f, 1f)
        val colorAlpha = energy.coerceIn(0f, 1f)

        // 3) BACK orbits + dust + flare stars
        drawOrbitPath(canvas, false, orbits[0], orbitPhase * orbits[0].speed, 214, 228, 255, trailBase * 0.85f, true, 2.2f)
        drawOrbitPath(canvas, false, orbits[1], orbitPhase * orbits[1].speed, 184, 206, 250, trailBase * 0.52f, false, 1.5f)
        drawOrbitalDust(canvas, false, timeSec)

        // 4) BACK ring half
        drawRingHalf(canvas, false, rDim, rColor, dimAlpha, colorAlpha)

        // 5) Connecting pulse corona wave
        if (pulseActive) {
            val pr = planetR * (1.02f + pulseWave * 0.62f)
            val pa = (1f - pulseWave) * 0.55f
            strokePaint.pathEffect = null
            strokePaint.strokeWidth = 3.5f
            strokePaint.color = Color.argb((pa * 255).toInt(), 255, 220, 148)
            canvas.drawCircle(cx, cy, pr, strokePaint)
        }

        // 6) Saturn sphere crossfade
        val pSize = planetR / 0.45f
        rectTmp.set(cx - pSize / 2f, cy - pSize / 2f, cx + pSize / 2f, cy + pSize / 2f)
        if (dimAlpha > 0.005f) {
            bmpPaint.alpha = (dimAlpha * 255).toInt()
            canvas.drawBitmap(pDim, null, rectTmp, bmpPaint)
        }
        if (colorAlpha > 0.005f) {
            bmpPaint.alpha = (colorAlpha * 255).toInt()
            canvas.drawBitmap(pColor, null, rectTmp, bmpPaint)
        }
        bmpPaint.alpha = 255

        // 7) FRONT ring half
        drawRingHalf(canvas, true, rDim, rColor, dimAlpha, colorAlpha)

        // 8) FRONT orbits + dust + flare stars
        drawOrbitPath(canvas, true, orbits[0], orbitPhase * orbits[0].speed, 222, 234, 255, trailBase * 0.95f, true, 2.3f)
        drawOrbitPath(canvas, true, orbits[1], orbitPhase * orbits[1].speed, 194, 214, 255, trailBase * 0.62f, false, 1.7f)
        drawOrbitalDust(canvas, true, timeSec)

        scheduleNextFrameIfNeeded(immediate = false)
    }

    private fun drawRingHalf(canvas: Canvas, front: Boolean, rDim: Bitmap, rColor: Bitmap, dimA: Float, colA: Float) {
        val rxScale = (planetR * 2.40f) / (RING_TEX_W * 0.485f)
        val drawW = RING_TEX_W * rxScale
        val drawH = RING_TEX_H * rxScale * 1.06f

        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(Math.toDegrees(RING_TILT.toDouble()).toFloat())
        if (front) {
            canvas.clipRect(-drawW, 0f, drawW, drawH)
        } else {
            canvas.clipRect(-drawW, -drawH, drawW, 0f)
        }
        rectTmp.set(-drawW / 2f, -drawH / 2f, drawW / 2f, drawH / 2f)
        if (dimA > 0.005f) {
            bmpPaint.alpha = (dimA * 255).toInt()
            canvas.drawBitmap(rDim, null, rectTmp, bmpPaint)
        }
        if (colA > 0.005f) {
            bmpPaint.alpha = (colA * 255).toInt()
            canvas.drawBitmap(rColor, null, rectTmp, bmpPaint)
        }
        bmpPaint.alpha = 255
        canvas.restore()
    }

    private fun drawOrbitPath(
        canvas: Canvas, front: Boolean, orb: OrbitDef, phaseOffset: Double,
        rCol: Int, gCol: Int, bCol: Int, alpha: Float, dashed: Boolean, width: Float
    ) {
        val segs = 96
        pathTmp.reset()
        var drawing = false
        for (i in 0..segs) {
            val theta = (i.toDouble() / segs) * PI * 2.0 + phaseOffset
            projectOrbitPoint(theta, orb.rx, orb.ry, orb.rotZ, orb.tiltX, orb.tiltY)
            val isFront = ptTmp[2] >= 0.0
            if (isFront == front) {
                val px = (cx + ptTmp[0]).toFloat()
                val py = (cy + ptTmp[1]).toFloat()
                if (!drawing) {
                    pathTmp.moveTo(px, py)
                    drawing = true
                } else {
                    pathTmp.lineTo(px, py)
                }
            } else {
                drawing = false
            }
        }
        strokePaint.pathEffect = if (dashed) dashEffect else null
        strokePaint.strokeWidth = width
        strokePaint.color = Color.argb((alpha.coerceIn(0f, 1f) * 255).toInt(), rCol, gCol, bCol)
        canvas.drawPath(pathTmp, strokePaint)
    }

    private fun drawOrbitalDust(canvas: Canvas, front: Boolean, timeSec: Double) {
        val moving = orbitSpeed > 0.01f || pulseActive
        for (i in dustParticles.indices) {
            val p = dustParticles[i]
            val orb = orbits[p.orbit]
            val theta = p.theta + orbitPhase * orb.speed * p.speedMult * 1.45
            projectOrbitPoint(theta, orb.rx * (1.0 + p.jitterR), orb.ry * (1.0 + p.jitterY), orb.rotZ, orb.tiltX, orb.tiltY)
            if ((ptTmp[2] >= 0.0) != front) continue

            val tw = if (moving) (0.58 + 0.42 * sin(timeSec * (1.2 + energy * 1.8) + p.twinkle)).toFloat() else 0.8f
            val a = p.alpha * tw * (0.16f + energy * 0.78f) * if (front) 1f else 0.65f
            if (a < 0.015f) continue
            fillPaint.color = if (p.warm) {
                Color.argb((a.coerceIn(0f, 1f) * 255).toInt(), 255, 226, 174)
            } else {
                Color.argb((a.coerceIn(0f, 1f) * 255).toInt(), 196, 220, 255)
            }
            canvas.drawCircle((cx + ptTmp[0]).toFloat(), (cy + ptTmp[1]).toFloat(), p.size * (0.85f + energy * 0.2f), fillPaint)
        }

        for (fs in flareStars) {
            val orb = orbits[fs.orbit]
            val theta = fs.theta + orbitPhase * orb.speed * 1.45
            projectOrbitPoint(theta, orb.rx, orb.ry, orb.rotZ, orb.tiltX, orb.tiltY)
            if ((ptTmp[2] >= 0.0) != front) continue
            val tw = if (moving) (0.72 + 0.28 * sin(timeSec * (1.5 + energy * 1.3) + fs.twinkle)).toFloat() else 0.92f
            val a = (0.2f + energy * 0.8f) * tw * if (front) 1f else 0.76f
            val rot = Math.toDegrees(orbitPhase * 0.14).toFloat()
            if (fs.warm) {
                drawFourPointStar(canvas, (cx + ptTmp[0]).toFloat(), (cy + ptTmp[1]).toFloat(), fs.size * (0.76f + energy * 0.34f), 255, 226, 162, a, rot)
            } else {
                drawFourPointStar(canvas, (cx + ptTmp[0]).toFloat(), (cy + ptTmp[1]).toFloat(), fs.size * (0.76f + energy * 0.34f), 186, 220, 255, a, rot)
            }
        }
    }

    private fun drawFourPointStar(
        canvas: Canvas, x: Float, y: Float, radius: Float,
        rCol: Int, gCol: Int, bCol: Int, alpha: Float, rotDeg: Float
    ) {
        if (alpha <= 0.01f) return
        val a = alpha.coerceIn(0f, 1f)
        canvas.save()
        canvas.translate(x, y)
        if (rotDeg != 0f) canvas.rotate(rotDeg)

        fillPaint.color = Color.argb((a * 0.22f * 255).toInt(), rCol, gCol, bCol)
        canvas.drawCircle(0f, 0f, radius * 1.25f, fillPaint)

        val inner = radius * 0.16f
        pathTmp.reset()
        pathTmp.moveTo(0f, -radius)
        pathTmp.quadTo(inner * 0.6f, -inner * 0.6f, inner, 0f)
        pathTmp.quadTo(inner * 0.6f, inner * 0.6f, 0f, radius)
        pathTmp.quadTo(-inner * 0.6f, inner * 0.6f, -inner, 0f)
        pathTmp.quadTo(-inner * 0.6f, -inner * 0.6f, 0f, -radius)
        pathTmp.close()
        fillPaint.color = Color.argb((a * 0.94f * 255).toInt(), 255, 255, 255)
        canvas.drawPath(pathTmp, fillPaint)

        pathTmp.reset()
        pathTmp.moveTo(-radius, 0f)
        pathTmp.quadTo(-inner * 0.6f, -inner * 0.6f, 0f, -inner)
        pathTmp.quadTo(inner * 0.6f, -inner * 0.6f, radius, 0f)
        pathTmp.quadTo(inner * 0.6f, inner * 0.6f, 0f, inner)
        pathTmp.quadTo(-inner * 0.6f, inner * 0.6f, -radius, 0f)
        pathTmp.close()
        fillPaint.color = Color.argb((a * 0.88f * 255).toInt(), rCol, gCol, bCol)
        canvas.drawPath(pathTmp, fillPaint)
        canvas.restore()
    }

    companion object {
        private const val PLANET_TEX = 384
        private const val RING_TEX_W = 888
        private const val RING_TEX_H = 324
        private const val RING_TILT = -0.225f
    }
}
