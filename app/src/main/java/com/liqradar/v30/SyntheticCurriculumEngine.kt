package com.liqradar.v30

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sqrt
import kotlin.random.Random

data class SyntheticArchetype(
    val id: String,
    val title: String,
    val isWin: Boolean
)

/**
 * Полігон ШІ (Synthetic Curriculum Engine) для фонової нейромережі Kotlin (22 -> 64 -> 32 -> 16 -> 1).
 * Замість зашумленого сирого графіка підсовує 12 контрастних ринкових сценаріїв
 * (6 еталонних чистих сетапів vs 6 типових пасток маркетмейкера), щоб ШІ ідеально розрізняв:
 * - Справжній пробій боковика з L/S-ривком vs хибний Upthrust/Spring
 * - Чистий відбій від FVG 50% EQ + стакан vs прошивання інверсного IFVG
 * - Засаджені (Sweep + FVG) vs ловля ножів проти тренду
 * - Синхронний злам HTF vs пила в мертвому флеті
 * - Альткоїн з підтримкою BTC / незалежний HYPE vs лонг проти обвалу BTC
 * - Здоровий відкат за трендом + 3m вхід vs FOMO-перегрів на піку
 */
object SyntheticCurriculumEngine {

    val ARCHETYPES = listOf(
        SyntheticArchetype("clean_break_ls",    "Пробій боковика + L/S ривок", true),
        SyntheticArchetype("trap_upthrust",     "Хибний пробій (Upthrust/Spring)", false),
        SyntheticArchetype("clean_fvg_eq",      "FVG 50% EQ + L/S + Стакан", true),
        SyntheticArchetype("trap_ifvg_pierce",  "Прошивання FVG (Інверсний IFVG)", false),
        SyntheticArchetype("clean_sweep_fvg",   "Засаджені (Sweep) + FVG викуп", true),
        SyntheticArchetype("trap_knife_catch",  "Ловля ножів проти тренду", false),
        SyntheticArchetype("clean_htf_choch",   "Злам структури ТФ + Старший ТФ", true),
        SyntheticArchetype("trap_chop_whipsaw", "Пила у мертвому флеті (Chop)", false),
        SyntheticArchetype("clean_btc_hype",    "Підтримка BTC / Незалежний HYPE", true),
        SyntheticArchetype("trap_vs_btc_crash", "Альткоїн проти обвалу BTC", false),
        SyntheticArchetype("clean_pullback_3m", "Відкат за трендом + 3m тригер", true),
        SyntheticArchetype("trap_fomo_top",     "FOMO-перегрів на піку", false),
        SyntheticArchetype("clean_range_2c",    "Боковик: Закол + 2 свічки (низ флету)", true),
        SyntheticArchetype("trap_late_2c",      "Запізнілий вхід 2 св. у стелю боковика", false),
        SyntheticArchetype("clean_squeeze_macd","BB Squeeze + MACD вихід зі стиснення", true),
        SyntheticArchetype("clean_oi_vol_cont", "Відкат EMA10 + OIΔ + VolΔ продовження", true),
        SyntheticArchetype("clean_climax_hl",   "Трендовий відкат EMA9/21 + VWAP + ER + CVD", true),
        SyntheticArchetype("trap_xrp_knife_oi", "Пастка XRP: ріст OI + стрибок L/S на зливі", false),
        SyntheticArchetype("trap_squeeze_exh",  "Шорт-сквіз без палива: ціна↑ а OI↓", false),
        SyntheticArchetype("trap_funding_div",  "Перегрів Funding + дивергенція VolΔ на піку", false)
    )

    private fun gauss(rnd: Random): Double {
        val u1 = rnd.nextDouble().coerceAtLeast(1e-7)
        val u2 = rnd.nextDouble()
        return sqrt(-2.0 * ln(u1)) * cos(2.0 * Math.PI * u2)
    }

    private fun nRange(rnd: Random, mean: Double, std: Double, lo: Double = -1.0, hi: Double = 1.0): Double {
        return (mean + gauss(rnd) * std).coerceIn(lo, hi)
    }

    /**
     * Генерує 22-факторний вектор, 100% сумісний із QuantEngine.buildFeatureVector().
     * Кожен сценарій дзеркалиться випадково в LONG (+1) або SHORT (-1).
     */
    fun generateSample22(arch: SyntheticArchetype, rnd: Random): Pair<DoubleArray, Double> {
        val d = if (rnd.nextBoolean()) 1.0 else -1.0 // +1 LONG, -1 SHORT
        val tfCodes = doubleArrayOf(-0.5, -0.25, 0.25, 0.75)
        val tfCode = tfCodes[rnd.nextInt(tfCodes.size)] // 5m, 15m, 1h, 4h
        val f = DoubleArray(22)

        // Базовий шум
        f[4] = nRange(rnd, -0.35, 0.35)        // real spot-futures spread distribution
        f[5] = nRange(rnd, -0.05 * d, 0.18)    // funding
        f[6] = nRange(rnd, 0.0, 0.25)          // pocDistAtr
        f[7] = nRange(rnd, 0.1 * d, 0.25)      // macroSent
        f[8] = d                               // directionSign
        f[10] = nRange(rnd, 0.10, 0.08, 0.0, 1.0) // maxDiv
        f[12] = tfCode                         // tfCode

        when (arch.id) {
            "clean_break_ls" -> {
                f[0] = nRange(rnd, 0.24 * d, 0.14)    // healthy RSI 56-68 for L / 32-44 for S
                f[1] = nRange(rnd, 0.58 * d, 0.18)    // strong taker delta
                f[2] = nRange(rnd, 0.12, 0.24, -0.4, 1.0) // realistic live vol ratio
                f[3] = nRange(rnd, 0.45 * d, 0.18)    // obImbalance aligned
                f[9] = 0.0                            // RANGE_BREAK_TRAP
                f[11] = nRange(rnd, 0.72 * d, 0.18)   // strong breakout body
                f[13] = nRange(rnd, 0.58 * d, 0.20)   // 1h aligned
                f[14] = nRange(rnd, 0.52 * d, 0.22)   // 4h aligned
                f[15] = nRange(rnd, 0.40 * d, 0.25)   // 1d aligned
                f[16] = nRange(rnd, 0.65 * d, 0.18)   // 3m aligned
                f[17] = nRange(rnd, 0.62, 0.18)       // htfAlign
                f[18] = nRange(rnd, 0.22, 0.30)       // contrarian normalized aggLsRatio
                f[19] = nRange(rnd, 0.72, 0.18)       // sharp ΔL/S surge!
                f[20] = nRange(rnd, 0.15, 0.20, 0.0, 1.0)
                f[21] = nRange(rnd, 0.55, 0.22)       // BTC aligned
            }
            "trap_upthrust" -> {
                f[0] = nRange(rnd, 0.42 * d, 0.18)    // stretched RSI
                f[1] = nRange(rnd, -0.45 * d, 0.22)   // CVD divergence AGAINST breakout!
                f[2] = nRange(rnd, -0.25, 0.22)       // weak volume
                f[3] = nRange(rnd, -0.42 * d, 0.20)   // opposing orderbook wall
                f[9] = 0.0
                f[11] = nRange(rnd, -0.20 * d, 0.24)  // weak/wicky close
                f[13] = nRange(rnd, -0.40 * d, 0.24)  // 1h against
                f[14] = nRange(rnd, -0.45 * d, 0.24)
                f[15] = nRange(rnd, -0.25 * d, 0.28)
                f[16] = nRange(rnd, -0.55 * d, 0.20)  // 3m already reversing
                f[17] = nRange(rnd, -0.48, 0.20)
                f[18] = nRange(rnd, -0.35, 0.20)      // L/S against
                f[19] = nRange(rnd, -0.62, 0.20)      // ΔL/S pulling opposite!
                f[20] = 0.0
                f[21] = nRange(rnd, -0.28, 0.28)
            }
            "clean_fvg_eq" -> {
                f[0] = nRange(rnd, -0.10 * d, 0.16)   // pullback RSI cooled
                f[1] = nRange(rnd, 0.52 * d, 0.18)    // buying/selling resumes
                f[2] = nRange(rnd, 0.35, 0.20)
                f[3] = nRange(rnd, 0.62 * d, 0.16)    // strong orderbook support
                f[9] = 0.67                           // FVG_IMBALANCE
                f[11] = nRange(rnd, 0.50 * d, 0.18)
                f[13] = nRange(rnd, 0.55 * d, 0.20)
                f[14] = nRange(rnd, 0.48 * d, 0.22)
                f[15] = nRange(rnd, 0.35 * d, 0.25)
                f[16] = nRange(rnd, 0.72 * d, 0.16)   // sharp 3m bounce at EQ
                f[17] = nRange(rnd, 0.58, 0.18)
                f[18] = nRange(rnd, 0.20, 0.30)       // contrarian normalized aggLsRatio
                f[19] = nRange(rnd, 0.78, 0.16)       // sharp ΔL/S trigger at FVG!
                f[20] = nRange(rnd, 0.92, 0.08, 0.5, 1.0) // inside FVG 50% EQ
                f[21] = nRange(rnd, 0.45, 0.25)
            }
            "trap_ifvg_pierce" -> {
                f[0] = nRange(rnd, -0.35 * d, 0.20)
                f[1] = nRange(rnd, -0.68 * d, 0.18)   // heavy flow piercing through FVG
                f[2] = nRange(rnd, 0.48, 0.22)        // high volume breakdown
                f[3] = nRange(rnd, -0.60 * d, 0.18)   // orderbook against
                f[9] = 0.67
                f[11] = nRange(rnd, -0.70 * d, 0.18)  // full body breaking FVG
                f[13] = nRange(rnd, -0.50 * d, 0.22)
                f[14] = nRange(rnd, -0.40 * d, 0.24)
                f[15] = nRange(rnd, -0.25 * d, 0.28)
                f[16] = nRange(rnd, -0.78 * d, 0.16)  // 3m dumping through FVG
                f[17] = nRange(rnd, -0.52, 0.22)
                f[18] = nRange(rnd, -0.55, 0.20)
                f[19] = nRange(rnd, -0.75, 0.18)      // ΔL/S ripping against!
                f[20] = nRange(rnd, 0.85, 0.12, 0.4, 1.0) // price IS in FVG, teaching AI that FVG alone != buy!
                f[21] = nRange(rnd, -0.45, 0.25)
            }
            "clean_sweep_fvg" -> {
                f[0] = nRange(rnd, -0.28 * d, 0.16)   // oversold sweep for L / overbought for S
                f[1] = nRange(rnd, 0.60 * d, 0.18)    // aggressive absorption
                f[2] = nRange(rnd, 0.65, 0.20)        // liquidation volume spike
                f[3] = nRange(rnd, 0.55 * d, 0.18)
                f[9] = 0.33                           // TRAPPED_SWEEP
                f[11] = nRange(rnd, 0.48 * d, 0.20)   // strong rejection close
                f[13] = nRange(rnd, 0.35 * d, 0.25)
                f[14] = nRange(rnd, 0.30 * d, 0.26)
                f[15] = nRange(rnd, 0.22 * d, 0.28)
                f[16] = nRange(rnd, 0.68 * d, 0.18)
                f[17] = nRange(rnd, 0.42, 0.22)
                f[18] = nRange(rnd, 0.42, 0.20)
                f[19] = nRange(rnd, 0.68, 0.18)       // L/S snaps back after sweep
                f[20] = nRange(rnd, 0.82, 0.15, 0.3, 1.0) // FVG confluence
                f[21] = nRange(rnd, 0.38, 0.26)
            }
            "trap_knife_catch" -> {
                f[0] = nRange(rnd, -0.62 * d, 0.15)   // extreme panic RSI (looks "cheap")
                f[1] = nRange(rnd, -0.72 * d, 0.16)   // sellers still dominating
                f[2] = nRange(rnd, 0.55, 0.22)        // panic volume
                f[3] = nRange(rnd, -0.58 * d, 0.18)
                f[9] = 0.33
                f[11] = nRange(rnd, -0.60 * d, 0.20)
                f[13] = nRange(rnd, -0.78 * d, 0.16)  // 1h strong crash
                f[14] = nRange(rnd, -0.75 * d, 0.16)  // 4h strong crash
                f[15] = nRange(rnd, -0.65 * d, 0.20)  // 1d bearish
                f[16] = nRange(rnd, -0.70 * d, 0.18)
                f[17] = nRange(rnd, -0.78, 0.15)      // strongly against HTF
                f[18] = nRange(rnd, -0.45, 0.22)
                f[19] = nRange(rnd, -0.65, 0.20)
                f[20] = nRange(rnd, 0.20, 0.20, 0.0, 1.0)
                f[21] = nRange(rnd, -0.72, 0.18)      // BTC crashing
            }
            "clean_htf_choch" -> {
                f[0] = nRange(rnd, 0.18 * d, 0.16)
                f[1] = nRange(rnd, 0.55 * d, 0.18)
                f[2] = nRange(rnd, 0.45, 0.20)
                f[3] = nRange(rnd, 0.48 * d, 0.18)
                f[9] = 0.0
                f[11] = nRange(rnd, 0.65 * d, 0.18)
                f[13] = nRange(rnd, 0.72 * d, 0.16)   // fresh 1h trend flip
                f[14] = nRange(rnd, 0.65 * d, 0.18)   // 4h aligned
                f[15] = nRange(rnd, 0.45 * d, 0.24)
                f[16] = nRange(rnd, 0.62 * d, 0.18)
                f[17] = nRange(rnd, 0.76, 0.14)       // strong HTF alignment
                f[18] = nRange(rnd, 0.45, 0.20)
                f[19] = nRange(rnd, 0.62, 0.18)
                f[20] = nRange(rnd, 0.35, 0.25, 0.0, 1.0)
                f[21] = nRange(rnd, 0.52, 0.22)
            }
            "trap_chop_whipsaw" -> {
                f[0] = nRange(rnd, 0.0, 0.12)         // dead 50 RSI
                f[1] = nRange(rnd, 0.0, 0.14)         // flat CVD
                f[2] = nRange(rnd, -0.45, 0.18)       // dead low volume
                f[3] = nRange(rnd, 0.0, 0.15)         // balanced dead orderbook
                f[9] = if (rnd.nextBoolean()) 0.0 else 0.33
                f[11] = nRange(rnd, 0.05 * d, 0.15)   // tiny doji body
                f[13] = nRange(rnd, 0.0, 0.15)        // flat 1h
                f[14] = nRange(rnd, 0.0, 0.18)        // flat 4h
                f[15] = nRange(rnd, 0.0, 0.22)
                f[16] = nRange(rnd, -0.10 * d, 0.20)  // noisy 3m
                f[17] = nRange(rnd, -0.05, 0.16)
                f[18] = nRange(rnd, 0.0, 0.14)        // neutral L/S
                f[19] = nRange(rnd, -0.05, 0.15)      // no ΔL/S impulse
                f[20] = nRange(rnd, 0.10, 0.15, 0.0, 1.0)
                f[21] = nRange(rnd, 0.0, 0.20)
            }
            "clean_btc_hype" -> {
                val isHype = rnd.nextBoolean()
                f[0] = nRange(rnd, 0.20 * d, 0.16)
                f[1] = nRange(rnd, 0.62 * d, 0.16)
                f[2] = nRange(rnd, 0.55, 0.18)
                f[3] = nRange(rnd, 0.52 * d, 0.18)
                f[9] = if (rnd.nextBoolean()) 0.0 else 0.67
                f[11] = nRange(rnd, 0.62 * d, 0.18)
                f[13] = nRange(rnd, 0.60 * d, 0.18)
                f[14] = nRange(rnd, 0.55 * d, 0.20)
                f[15] = nRange(rnd, 0.45 * d, 0.22)
                f[16] = nRange(rnd, 0.65 * d, 0.16)
                f[17] = nRange(rnd, 0.65, 0.16)
                f[18] = nRange(rnd, 0.52, 0.18)
                f[19] = nRange(rnd, 0.70, 0.18)
                f[20] = nRange(rnd, 0.50, 0.30, 0.0, 1.0)
                f[21] = if (isHype) 0.0 else nRange(rnd, 0.80, 0.14) // either independent HYPE or strong BTC tailwind
            }
            "trap_vs_btc_crash" -> {
                // Local altcoin indicators look "okay", but BTC is crashing hard against it!
                f[0] = nRange(rnd, 0.10 * d, 0.18)
                f[1] = nRange(rnd, 0.12 * d, 0.20)
                f[2] = nRange(rnd, 0.10, 0.22)
                f[3] = nRange(rnd, -0.15 * d, 0.22)
                f[9] = 0.0
                f[11] = nRange(rnd, 0.22 * d, 0.20)
                f[13] = nRange(rnd, -0.25 * d, 0.22)
                f[14] = nRange(rnd, -0.35 * d, 0.22)
                f[15] = nRange(rnd, -0.30 * d, 0.25)
                f[16] = nRange(rnd, -0.25 * d, 0.22)
                f[17] = nRange(rnd, -0.30, 0.20)
                f[18] = nRange(rnd, -0.15, 0.20)
                f[19] = nRange(rnd, -0.32, 0.22)
                f[20] = nRange(rnd, 0.15, 0.20, 0.0, 1.0)
                f[21] = nRange(rnd, -0.88, 0.10)      // SEVERE BTC headwind!
            }
            "clean_pullback_3m" -> {
                f[0] = nRange(rnd, -0.05 * d, 0.14)   // cooled RSI in trend
                f[1] = nRange(rnd, 0.48 * d, 0.18)
                f[2] = nRange(rnd, 0.30, 0.18)
                f[3] = nRange(rnd, 0.45 * d, 0.18)
                f[9] = 0.33
                f[11] = nRange(rnd, 0.46 * d, 0.18)
                f[13] = nRange(rnd, 0.65 * d, 0.18)   // strong 1h trend
                f[14] = nRange(rnd, 0.68 * d, 0.16)   // strong 4h trend
                f[15] = nRange(rnd, 0.55 * d, 0.20)   // strong 1d trend
                f[16] = nRange(rnd, 0.78 * d, 0.14)   // crisp 3m entry trigger!
                f[17] = nRange(rnd, 0.70, 0.15)
                f[18] = nRange(rnd, 0.40, 0.18)
                f[19] = nRange(rnd, 0.58, 0.18)
                f[20] = nRange(rnd, 0.60, 0.25, 0.0, 1.0)
                f[21] = nRange(rnd, 0.50, 0.20)
            }
            "clean_range_2c" -> {
                f[0] = nRange(rnd, -0.15 * d, 0.14)
                f[1] = nRange(rnd, 0.56 * d, 0.16)
                f[2] = nRange(rnd, 0.58, 0.18)
                f[3] = nRange(rnd, 0.48 * d, 0.18)
                f[9] = 1.0 // RANGE_2C_SWEEP
                f[11] = nRange(rnd, 0.58 * d, 0.16)
                f[13] = nRange(rnd, 0.25 * d, 0.25)
                f[14] = nRange(rnd, 0.20 * d, 0.25)
                f[15] = nRange(rnd, 0.15 * d, 0.25)
                f[16] = nRange(rnd, 0.72 * d, 0.14)
                f[17] = nRange(rnd, 0.35, 0.22)
                f[18] = nRange(rnd, 0.46, 0.18)
                f[19] = nRange(rnd, 0.66, 0.18)
                f[20] = nRange(rnd, 0.45, 0.25, 0.0, 1.0)
                f[21] = nRange(rnd, 0.38, 0.22)
            }
            "trap_late_2c" -> {
                f[0] = nRange(rnd, 0.62 * d, 0.14)
                f[1] = nRange(rnd, -0.18 * d, 0.20)
                f[2] = nRange(rnd, -0.10, 0.22)
                f[3] = nRange(rnd, -0.42 * d, 0.20)
                f[9] = 1.0
                f[11] = nRange(rnd, 0.12 * d, 0.20)
                f[13] = nRange(rnd, -0.35 * d, 0.22)
                f[14] = nRange(rnd, -0.30 * d, 0.24)
                f[15] = nRange(rnd, -0.20 * d, 0.26)
                f[16] = nRange(rnd, -0.45 * d, 0.20)
                f[17] = nRange(rnd, -0.35, 0.20)
                f[18] = nRange(rnd, 0.30, 0.22)
                f[19] = nRange(rnd, -0.52, 0.18)
                f[20] = 0.0
                f[21] = nRange(rnd, -0.42, 0.22)
            }
            "clean_squeeze_macd" -> {
                f[0] = nRange(rnd, 0.22 * d, 0.14)
                f[1] = nRange(rnd, 0.54 * d, 0.16)
                f[2] = nRange(rnd, 0.35, 0.18) // помірний старт об'єму як на SOL 1h
                f[3] = nRange(rnd, 0.42 * d, 0.18)
                f[9] = 0.0
                f[11] = nRange(rnd, 0.65 * d, 0.16)
                f[13] = nRange(rnd, 0.50 * d, 0.20)
                f[14] = nRange(rnd, 0.45 * d, 0.22)
                f[15] = nRange(rnd, 0.35 * d, 0.24)
                f[16] = nRange(rnd, 0.62 * d, 0.16)
                f[17] = nRange(rnd, 0.55, 0.18)
                f[18] = nRange(rnd, 0.40, 0.18)
                f[19] = nRange(rnd, 0.55, 0.18)
                f[20] = nRange(rnd, 0.30, 0.25, 0.0, 1.0)
                f[21] = nRange(rnd, 0.50, 0.20)
            }
            "clean_oi_vol_cont" -> {
                f[0] = nRange(rnd, 0.18 * d, 0.14)
                f[1] = nRange(rnd, 0.66 * d, 0.15) // сильна Volume Delta
                f[2] = nRange(rnd, 0.50, 0.18)
                f[3] = nRange(rnd, 0.50 * d, 0.18)
                f[5] = nRange(rnd, 0.04 * d, 0.10) // здоровий низький Funding
                f[9] = 0.0
                f[11] = nRange(rnd, 0.58 * d, 0.16)
                f[13] = nRange(rnd, 0.65 * d, 0.16)
                f[14] = nRange(rnd, 0.60 * d, 0.18)
                f[15] = nRange(rnd, 0.50 * d, 0.20)
                f[16] = nRange(rnd, 0.70 * d, 0.14)
                f[17] = nRange(rnd, 0.68, 0.15)
                f[18] = nRange(rnd, 0.42, 0.18)
                f[19] = nRange(rnd, 0.65, 0.16)
                f[20] = nRange(rnd, 0.65, 0.25, 0.0, 1.0) // магніт 4H FVG попереду
                f[21] = nRange(rnd, 0.60, 0.18)
            }
            "clean_climax_hl" -> {
                f[0] = nRange(rnd, -0.18 * d, 0.16)
                f[1] = nRange(rnd, 0.48 * d, 0.18)
                f[2] = nRange(rnd, 0.42, 0.20)
                f[3] = nRange(rnd, 0.44 * d, 0.18)
                f[5] = nRange(rnd, -0.55 * d, 0.16) // контр-фандінг (мінус при LONG = шорти натовпу)
                f[9] = 0.33
                f[11] = nRange(rnd, 0.45 * d, 0.18)
                f[13] = nRange(rnd, 0.30 * d, 0.24)
                f[14] = nRange(rnd, 0.25 * d, 0.26)
                f[15] = nRange(rnd, 0.20 * d, 0.28)
                f[16] = nRange(rnd, 0.66 * d, 0.16)
                f[17] = nRange(rnd, 0.40, 0.22)
                f[18] = nRange(rnd, 0.35, 0.20)
                f[19] = nRange(rnd, 0.58, 0.18)
                f[20] = nRange(rnd, 0.55, 0.25, 0.0, 1.0)
                f[21] = nRange(rnd, 0.30, 0.24)
            }
            "trap_xrp_knife_oi" -> {
                f[0] = nRange(rnd, -0.25 * d, 0.18)
                f[1] = nRange(rnd, -0.52 * d, 0.18) // червона Vol Delta (продавці тиснуть)
                f[2] = nRange(rnd, 0.20, 0.22)
                f[3] = nRange(rnd, -0.35 * d, 0.20)
                f[9] = 0.67
                f[11] = nRange(rnd, -0.45 * d, 0.20)
                f[13] = nRange(rnd, -0.20 * d, 0.24)
                f[14] = nRange(rnd, -0.15 * d, 0.26)
                f[15] = nRange(rnd, 0.0, 0.26)
                f[16] = nRange(rnd, -0.65 * d, 0.16)
                f[17] = nRange(rnd, -0.28, 0.22)
                f[18] = nRange(rnd, 0.68, 0.16)      // натовп стрибнув у L/S (2.23) на падінні!
                f[19] = nRange(rnd, -0.48, 0.18)
                f[20] = nRange(rnd, 0.70, 0.20, 0.3, 1.0) // виглядає як FVG, але це пастка до збору стопів!
                f[21] = nRange(rnd, -0.20, 0.24)
            }
            "trap_squeeze_exh" -> {
                f[0] = nRange(rnd, 0.65 * d, 0.14)
                f[1] = nRange(rnd, -0.20 * d, 0.20) // Vol Delta вже згасає
                f[2] = nRange(rnd, 0.35, 0.22)
                f[3] = nRange(rnd, -0.40 * d, 0.20)
                f[9] = 0.0
                f[11] = nRange(rnd, 0.25 * d, 0.22)
                f[13] = nRange(rnd, 0.15 * d, 0.26)
                f[14] = nRange(rnd, 0.10 * d, 0.26)
                f[15] = nRange(rnd, 0.0, 0.26)
                f[16] = nRange(rnd, -0.52 * d, 0.18)
                f[17] = nRange(rnd, -0.20, 0.22)
                f[18] = nRange(rnd, -0.35, 0.20)
                f[19] = nRange(rnd, -0.70, 0.16)     // вихід OI (шорти закрились, нового палива нема)
                f[20] = 0.0
                f[21] = nRange(rnd, -0.15, 0.24)
            }
            "trap_funding_div" -> {
                f[0] = nRange(rnd, 0.72 * d, 0.14)
                f[1] = nRange(rnd, -0.58 * d, 0.16) // жорстка дивергенція VolΔ на піку
                f[2] = nRange(rnd, 0.15, 0.22)
                f[3] = nRange(rnd, -0.55 * d, 0.18)
                f[5] = nRange(rnd, 0.82 * d, 0.12)  // сильно перегрітий Funding!
                f[9] = 0.0
                f[11] = nRange(rnd, -0.10 * d, 0.22)
                f[13] = nRange(rnd, 0.20 * d, 0.26)
                f[14] = nRange(rnd, 0.15 * d, 0.26)
                f[15] = nRange(rnd, 0.10 * d, 0.26)
                f[16] = nRange(rnd, -0.60 * d, 0.18)
                f[17] = nRange(rnd, -0.30, 0.22)
                f[18] = nRange(rnd, 0.72, 0.16)
                f[19] = nRange(rnd, -0.65, 0.18)
                f[20] = 0.0
                f[21] = nRange(rnd, -0.25, 0.24)
            }
            else -> { // trap_fomo_top
                f[0] = nRange(rnd, 0.76 * d, 0.12)    // overheated RSI > 82 / < 18!
                f[1] = nRange(rnd, -0.25 * d, 0.22)   // CVD stalling/diverging
                f[2] = nRange(rnd, 0.20, 0.24)
                f[3] = nRange(rnd, -0.45 * d, 0.20)   // supply wall overhead
                f[9] = 0.0
                f[11] = nRange(rnd, 0.15 * d, 0.22)   // exhaustion candle
                f[13] = nRange(rnd, 0.30 * d, 0.25)   // late in trend
                f[14] = nRange(rnd, 0.20 * d, 0.28)
                f[15] = nRange(rnd, 0.15 * d, 0.28)
                f[16] = nRange(rnd, -0.45 * d, 0.20)  // 3m already rolling over
                f[17] = nRange(rnd, 0.10, 0.25)
                f[18] = nRange(rnd, 0.65, 0.20)       // crowded FOMO longs
                f[19] = nRange(rnd, -0.55, 0.20)      // ΔL/S dropping sharply!
                f[20] = 0.0
                f[21] = nRange(rnd, -0.10, 0.25)
            }
        }

        // Smooth calibrated targets (0.94 / 0.06) to prevent saturated overconfident 99%/1% outputs
        val target = if (arch.isWin) 0.94 else 0.06
        return Pair(f, target)
    }

    /**
     * Тренує фонову нейромережу на збалансованому синтетичному полігоні
     * та проводить незалежний сліпий екзамен (600 нових сценаріїв).
     */
    fun trainCurriculum(nn: NeuralNet, totalScenarios: Int = 6000): JSONObject {
        val count = totalScenarios.coerceIn(1200, 12000)
        val rnd = Random(System.currentTimeMillis())
        val trainSamples = ArrayList<Pair<DoubleArray, Double>>(count)
        val perArch = (count / ARCHETYPES.size).coerceAtLeast(50)

        for (arch in ARCHETYPES) {
            for (k in 0 until perArch) {
                trainSamples.add(generateSample22(arch, rnd))
            }
        }

        // 3 проходи зі спадним кроком Adam
        val lrs = doubleArrayOf(0.0038, 0.0024, 0.0014)
        for ((epIdx, lr) in lrs.withIndex()) {
            trainSamples.shuffle(rnd)
            for ((idx, sample) in trainSamples.withIndex()) {
                // Зберігаємо в буфері симуляції тільки на останній епосі (щоб не дублювати якір)
                if (epIdx == lrs.lastIndex && idx % 2 == 0) {
                    nn.trainOnOutcome(sample.first, sample.second, lr = lr, countLive = false)
                } else {
                    nn.trainStepOnly(sample.first, sample.second, lr = lr)
                }
            }
        }
        nn.reinforceRealExperience(lr = 0.0020)
        nn.pretrainCompleted = true

        // Незалежний сліпий екзамен на 600 нових сценаріях (по 50 на кожен архетип)
        return runExam(nn, perArchExam = 50, trainedCount = trainSamples.size)
    }

    fun runExam(nn: NeuralNet, perArchExam: Int = 50, trainedCount: Int = 0): JSONObject {
        val examRnd = Random(System.currentTimeMillis() + 7777L)
        var correct = 0
        var total = 0
        var cleanSum = 0.0; var cleanCnt = 0
        var trapSum = 0.0; var trapCnt = 0
        val perArr = JSONArray()

        for (arch in ARCHETYPES) {
            var aOk = 0
            var aProbSum = 0.0
            for (k in 0 until perArchExam) {
                val (feat, _) = generateSample22(arch, examRnd)
                val p = nn.predict(feat)
                aProbSum += p
                val hit = if (arch.isWin) p >= 0.55 else p <= 0.45
                if (hit) { aOk++; correct++ }
                total++
                if (arch.isWin) { cleanSum += p; cleanCnt++ } else { trapSum += p; trapCnt++ }
            }
            perArr.put(JSONObject().apply {
                put("id", arch.id)
                put("title", arch.title)
                put("isWin", arch.isWin)
                put("accPct", (aOk * 100.0) / perArchExam)
                put("avgProbPct", (aProbSum / perArchExam) * 100.0)
            })
        }

        return JSONObject().apply {
            put("ok", true)
            put("trainedCount", trainedCount)
            put("examTotal", total)
            put("examAccPct", if (total > 0) (correct * 100.0) / total else 0.0)
            put("cleanAvgPct", if (cleanCnt > 0) (cleanSum / cleanCnt) * 100.0 else 0.0)
            put("trapAvgPct", if (trapCnt > 0) (trapSum / trapCnt) * 100.0 else 0.0)
            put("perScenario", perArr)
        }
    }
}
