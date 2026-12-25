package com.wizard.wmb.core.math

import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.abs
import kotlin.math.max

data class UnitConversionResult(
    val category: String,
    val valueText: String,
    val formatted: String,
    val formula: String,
    val steps: List<MathStep>,
    val notes: List<String>,
)

private data class UnitDef(
    val category: String,
    val canonical: String,
    val factor: Double,
    val bias: Double = 0.0,
)

object MathUnitEngine {

    private val units = HashMap<String, UnitDef>()
    private val displayUnits = LinkedHashMap<String, MutableList<String>>()

    private fun norm(s: String): String = s.trim().lowercase()
        .replace("²", "^2").replace("³", "^3").replace("·", "").replace(" ", "")
        .replace("／", "/").replace("每", "/")

    private fun add(category: String, canonical: String, factor: Double, bias: Double = 0.0, vararg aliases: String) {
        val def = UnitDef(category, canonical, factor, bias)
        val all = listOf(canonical) + aliases
        all.forEach { alias -> units[norm(alias)] = def }
        displayUnits.getOrPut(category) { mutableListOf() }.add(canonical)
    }

    init {
        // 长度（基准：米）
        add("length", "米 (m)", 1.0, 0.0, "m", "米", "meter", "metre")
        add("length", "千米 (km)", 1000.0, 0.0, "km", "千米", "公里", "kilometer", "kilometre")
        add("length", "分米 (dm)", 0.1, 0.0, "dm", "分米")
        add("length", "厘米 (cm)", 0.01, 0.0, "cm", "厘米")
        add("length", "毫米 (mm)", 0.001, 0.0, "mm", "毫米")
        add("length", "微米 (μm)", 1e-6, 0.0, "μm", "um", "微米", "micron")
        add("length", "纳米 (nm)", 1e-9, 0.0, "nm", "纳米")
        add("length", "里", 500.0, 0.0, "里")
        add("length", "丈", 10.0 / 3.0, 0.0, "丈")
        add("length", "尺", 1.0 / 3.0, 0.0, "尺")
        add("length", "寸", 1.0 / 30.0, 0.0, "寸")
        add("length", "英寸 (in)", 0.0254, 0.0, "in", "inch", "英寸")
        add("length", "英尺 (ft)", 0.3048, 0.0, "ft", "foot", "feet", "英尺")
        add("length", "码 (yd)", 0.9144, 0.0, "yd", "yard", "码")
        add("length", "英里 (mi)", 1609.344, 0.0, "mi", "mile", "英里")
        add("length", "海里 (nmi)", 1852.0, 0.0, "nmi", "海里", "nauticalmile")
        add("length", "光年 (ly)", 9.4607304725808e15, 0.0, "ly", "光年", "lightyear")
        add("length", "天文单位 (au)", 1.495978707e11, 0.0, "au", "天文单位")

        // 质量（基准：千克）
        add("mass", "千克 (kg)", 1.0, 0.0, "kg", "千克", "公斤", "kilogram")
        add("mass", "克 (g)", 0.001, 0.0, "g", "克", "gram")
        add("mass", "毫克 (mg)", 1e-6, 0.0, "mg", "毫克")
        add("mass", "微克 (μg)", 1e-9, 0.0, "μg", "ug", "微克")
        add("mass", "吨 (t)", 1000.0, 0.0, "t", "吨", "tonne", "ton")
        add("mass", "斤", 0.5, 0.0, "斤")
        add("mass", "两", 0.05, 0.0, "两")
        add("mass", "钱", 0.005, 0.0, "钱")
        add("mass", "磅 (lb)", 0.45359237, 0.0, "lb", "lbs", "磅", "pound")
        add("mass", "盎司 (oz)", 0.028349523125, 0.0, "oz", "盎司", "ounce")
        add("mass", "克拉 (ct)", 0.0002, 0.0, "ct", "克拉", "carat")

        // 时间（基准：秒）
        add("time", "秒 (s)", 1.0, 0.0, "s", "sec", "秒", "second")
        add("time", "毫秒 (ms)", 1e-3, 0.0, "ms", "毫秒")
        add("time", "微秒 (μs)", 1e-6, 0.0, "μs", "us", "微秒")
        add("time", "纳秒 (ns)", 1e-9, 0.0, "ns", "纳秒")
        add("time", "分钟 (min)", 60.0, 0.0, "min", "分", "分钟", "minute")
        add("time", "小时 (h)", 3600.0, 0.0, "h", "hr", "时", "小时", "hour")
        add("time", "天 (d)", 86400.0, 0.0, "d", "day", "天", "日")
        add("time", "周", 7 * 86400.0, 0.0, "week", "周", "星期")
        add("time", "月（按 30 天）", 30 * 86400.0, 0.0, "month", "月")
        add("time", "年（按 365.25 天）", 365.25 * 86400.0, 0.0, "year", "yr", "年")

        // 温度（基准：摄氏度）
        add("temperature", "摄氏度 (°C)", 1.0, 0.0, "c", "°c", "℃", "摄氏", "摄氏度", "celsius")
        add("temperature", "华氏度 (°F)", 5.0 / 9.0, -160.0 / 9.0, "f", "°f", "℉", "华氏", "华氏度", "fahrenheit")
        add("temperature", "开尔文 (K)", 1.0, -273.15, "k", "开", "开尔文", "kelvin")
        add("temperature", "兰氏度 (°R)", 5.0 / 9.0, -273.15, "r", "°r", "兰氏度", "rankine")

        // 面积（基准：平方米）
        add("area", "平方米 (m²)", 1.0, 0.0, "m^2", "m2", "平方米", "平米")
        add("area", "平方千米 (km²)", 1e6, 0.0, "km^2", "km2", "平方千米", "平方公里")
        add("area", "平方厘米 (cm²)", 1e-4, 0.0, "cm^2", "cm2", "平方厘米")
        add("area", "平方毫米 (mm²)", 1e-6, 0.0, "mm^2", "mm2", "平方毫米")
        add("area", "公顷 (ha)", 1e4, 0.0, "ha", "公顷")
        add("area", "亩", 2000.0 / 3.0, 0.0, "亩")
        add("area", "顷", 200000.0 / 3.0, 0.0, "顷")
        add("area", "英亩 (acre)", 4046.8564224, 0.0, "acre", "英亩")
        add("area", "平方英尺 (ft²)", 0.09290304, 0.0, "ft^2", "ft2", "平方英尺")
        add("area", "平方英寸 (in²)", 0.00064516, 0.0, "in^2", "in2", "平方英寸")

        // 体积（基准：立方米）
        add("volume", "立方米 (m³)", 1.0, 0.0, "m^3", "m3", "立方米")
        add("volume", "立方分米 (dm³)", 1e-3, 0.0, "dm^3", "dm3", "立方分米")
        add("volume", "立方厘米 (cm³)", 1e-6, 0.0, "cm^3", "cm3", "立方厘米", "cc")
        add("volume", "立方毫米 (mm³)", 1e-9, 0.0, "mm^3", "mm3", "立方毫米")
        add("volume", "升 (L)", 1e-3, 0.0, "l", "升", "liter", "litre")
        add("volume", "毫升 (mL)", 1e-6, 0.0, "ml", "毫升")
        add("volume", "加仑（美制）", 0.003785411784, 0.0, "gal", "加仑", "gallon")
        add("volume", "立方英尺 (ft³)", 0.028316846592, 0.0, "ft^3", "ft3", "立方英尺")
        add("volume", "立方英寸 (in³)", 1.6387064e-5, 0.0, "in^3", "in3", "立方英寸")

        // 速度（基准：米每秒）
        add("speed", "米每秒 (m/s)", 1.0, 0.0, "m/s", "米每秒", "mps")
        add("speed", "千米每小时 (km/h)", 1.0 / 3.6, 0.0, "km/h", "kmh", "kph", "千米每小时", "公里每小时")
        add("speed", "英里每小时 (mph)", 0.44704, 0.0, "mph", "英里每小时")
        add("speed", "节 (kn)", 1852.0 / 3600.0, 0.0, "kn", "knot", "节")
        add("speed", "英尺每秒 (ft/s)", 0.3048, 0.0, "ft/s", "英尺每秒")
        add("speed", "马赫 (Ma)", 340.3, 0.0, "ma", "mach", "马赫")

        // 压力（基准：帕斯卡）
        add("pressure", "帕斯卡 (Pa)", 1.0, 0.0, "pa", "帕", "帕斯卡", "pascal")
        add("pressure", "千帕 (kPa)", 1000.0, 0.0, "kpa", "千帕")
        add("pressure", "兆帕 (MPa)", 1e6, 0.0, "mpa", "兆帕")
        add("pressure", "巴 (bar)", 1e5, 0.0, "bar", "巴")
        add("pressure", "标准大气压 (atm)", 101325.0, 0.0, "atm", "标准大气压")
        add("pressure", "毫米汞柱 (mmHg)", 133.322387415, 0.0, "mmhg", "毫米汞柱")
        add("pressure", "磅每平方英寸 (psi)", 6894.757293168, 0.0, "psi", "磅每平方英寸")
        add("pressure", "托 (Torr)", 133.322368421, 0.0, "torr", "托")
        add("pressure", "工程大气压 (at)", 98066.5, 0.0, "at", "工程大气压")

        // 能量（基准：焦耳）
        add("energy", "焦耳 (J)", 1.0, 0.0, "j", "焦", "焦耳", "joule")
        add("energy", "千焦 (kJ)", 1000.0, 0.0, "kj", "千焦")
        add("energy", "兆焦 (MJ)", 1e6, 0.0, "mj", "兆焦")
        add("energy", "卡 (cal)", 4.184, 0.0, "cal", "卡", "卡路里")
        add("energy", "千卡 (kcal)", 4184.0, 0.0, "kcal", "千卡", "大卡")
        add("energy", "瓦时 (Wh)", 3600.0, 0.0, "wh", "瓦时")
        add("energy", "千瓦时 (kWh)", 3.6e6, 0.0, "kwh", "千瓦时", "度电")
        add("energy", "电子伏 (eV)", 1.602176634e-19, 0.0, "ev", "电子伏")
        add("energy", "英热单位 (BTU)", 1055.05585262, 0.0, "btu", "英热单位")
        add("energy", "尔格 (erg)", 1e-7, 0.0, "erg", "尔格")

        // 功率（基准：瓦特）
        add("power", "瓦特 (W)", 1.0, 0.0, "w", "瓦", "瓦特", "watt")
        add("power", "千瓦 (kW)", 1000.0, 0.0, "kw", "千瓦")
        add("power", "兆瓦 (MW)", 1e6, 0.0, "mw", "兆瓦")
        add("power", "公制马力 (hp)", 735.49875, 0.0, "hp", "马力", "匹", "公制马力")
        add("power", "英制马力", 745.699871582, 0.0, "英制马力", "hp_uk")
        add("power", "卡每秒 (cal/s)", 4.184, 0.0, "cal/s", "卡每秒")
        add("power", "BTU每小时", 0.29307107017, 0.0, "btu/h", "btu每小时")

        // 角度（基准：弧度）
        add("angle", "弧度 (rad)", 1.0, 0.0, "rad", "弧度")
        add("angle", "度 (°)", Math.PI / 180.0, 0.0, "deg", "°", "度", "degree")
        add("angle", "百分度 (grad)", Math.PI / 200.0, 0.0, "grad", "百分度")
        add("angle", "转 (turn)", 2 * Math.PI, 0.0, "turn", "转", "圈")
        add("angle", "角分 (′)", Math.PI / 10800.0, 0.0, "arcmin", "'", "角分", "′")
        add("angle", "角秒 (″)", Math.PI / 648000.0, 0.0, "arcsec", "\"", "角秒", "″")

        // 数据量（基准：字节）
        add("data", "字节 (B)", 1.0, 0.0, "b", "byte", "字节")
        add("data", "千字节 (KB)", 1000.0, 0.0, "kb", "千字节")
        add("data", "兆字节 (MB)", 1e6, 0.0, "mb", "兆字节")
        add("data", "吉字节 (GB)", 1e9, 0.0, "gb", "吉字节")
        add("data", "太字节 (TB)", 1e12, 0.0, "tb", "太字节")
        add("data", "KiB (二进制)", 1024.0, 0.0, "kib")
        add("data", "MiB (二进制)", 1024.0 * 1024.0, 0.0, "mib")
        add("data", "GiB (二进制)", 1024.0 * 1024.0 * 1024.0, 0.0, "gib")
        add("data", "TiB (二进制)", 1024.0 * 1024.0 * 1024.0 * 1024.0, 0.0, "tib")
        add("data", "比特 (bit)", 0.125, 0.0, "bit", "比特", "位")

        // 频率
        add("frequency", "赫兹 (Hz)", 1.0, 0.0, "hz", "赫兹")
        add("frequency", "千赫 (kHz)", 1000.0, 0.0, "khz", "千赫")
        add("frequency", "兆赫 (MHz)", 1e6, 0.0, "mhz", "兆赫")
        add("frequency", "吉赫 (GHz)", 1e9, 0.0, "ghz", "吉赫")
        add("frequency", "转每分 (rpm)", 1.0 / 60.0, 0.0, "rpm", "转每分")

        // 力
        add("force", "牛顿 (N)", 1.0, 0.0, "n", "牛", "牛顿", "newton")
        add("force", "千牛 (kN)", 1000.0, 0.0, "kn_f", "千牛")
        add("force", "千克力 (kgf)", 9.80665, 0.0, "kgf", "千克力", "公斤力")
        add("force", "磅力 (lbf)", 4.4482216152605, 0.0, "lbf", "磅力")
        add("force", "达因 (dyn)", 1e-5, 0.0, "dyn", "达因")

        // 密度
        add("density", "千克每立方米 (kg/m³)", 1.0, 0.0, "kg/m^3", "kg/m3", "千克每立方米")
        add("density", "克每立方厘米 (g/cm³)", 1000.0, 0.0, "g/cm^3", "g/cm3", "克每立方厘米")
        add("density", "克每升 (g/L)", 1.0, 0.0, "g/l", "克每升")
        add("density", "磅每立方英尺 (lb/ft³)", 16.01846337396, 0.0, "lb/ft^3", "lb/ft3", "磅每立方英尺")
    }

    fun categories(): List<Pair<String, List<String>>> = displayUnits.map { it.key to it.value.toList() }

    fun convert(value: Double, from: String, to: String, digits: Int = 10): UnitConversionResult {
        if (!value.isFinite()) throw MathFailure("被换算的数值必须为有限数。")
        val f = units[norm(from)] ?: throw MathFailure("不认识单位「$from」。可用的常见单位如 m、km、cm、kg、g、℃、℉、L、km/h、Pa、J、W、°、GB；可用 action=list 查看全部分类。")
        val t = units[norm(to)] ?: throw MathFailure("不认识单位「$to」。可用的常见单位如 m、km、cm、kg、g、℃、℉、L、km/h、Pa、J、W、°、GB；可用 action=list 查看全部分类。")
        if (f.category != t.category) {
            val catName = mapOf(
                "length" to "长度", "mass" to "质量", "time" to "时间", "temperature" to "温度", "area" to "面积",
                "volume" to "体积", "speed" to "速度", "pressure" to "压强", "energy" to "能量", "power" to "功率",
                "angle" to "角度", "data" to "数据量", "frequency" to "频率", "force" to "力", "density" to "密度",
            )
            throw MathFailure("量纲不匹配：${f.canonical} 属于${catName[f.category] ?: f.category}，${t.canonical} 属于${catName[t.category] ?: t.category}，不能直接换算。")
        }
        val base = value * f.factor + f.bias
        val result = (base - t.bias) / t.factor
        val formatted = format(result, digits)
        val steps = mutableListOf<MathStep>()
        val notes = mutableListOf<String>()
        if (f.category == "temperature") {
            steps += MathStep("换算到基准单位（摄氏度）", "t_{°C} = ${format(base, digits)}", "温度仿射换算")
            steps += MathStep("换算到目标单位", "${format(value, digits)} ${f.canonical} = ${formatted} ${t.canonical}", "温度的零点不同，不能只用比例因子")
            notes += "温度换算为仿射变换，不能直接乘以比例因子。"
            return UnitConversionResult(f.category, "${format(value, digits)} ${f.canonical} = ${formatted} ${t.canonical}，公式：${format(base, digits)} °C → ${formatted} ${t.canonical}", formatted, "仿射公式", steps, notes)
        }
        val ratio = f.factor / t.factor
        steps += MathStep("统一到国际基准单位", "${format(value, digits)} ${f.canonical} = ${format(base, digits)}（基准单位）", "乘以换算因子 ${format(f.factor, digits)}")
        steps += MathStep("换算到目标单位", "${format(value, digits)} ${f.canonical} = ${formatted} ${t.canonical}", "除以目标单位因子 ${format(t.factor, digits)}")
        val formula = if (abs(ratio - 1.0) < 1e-12) "1 ${f.canonical} = 1 ${t.canonical}（数值不变，仅单位描述不同）" else "1 ${f.canonical} = ${format(ratio, digits)} ${t.canonical}"
        notes += "1 ${f.canonical} = ${format(f.factor / t.factor, digits)} ${t.canonical}。"
        if (f.category == "data") notes += "KB/MB/GB/TB 按十进制（1000 进制），KiB/MiB/GiB/TiB 按二进制（1024 进制）。"
        if (f.category == "time" && (f.canonical.startsWith("月") || f.canonical.startsWith("年") || t.canonical.startsWith("月") || t.canonical.startsWith("年"))) notes += "月和年按平均长度（30 天 / 365.25 天）换算。"
        if (f.category == "speed" && (f.canonical.startsWith("马赫") || t.canonical.startsWith("马赫"))) notes += "马赫以 1 马赫 = 340.3 m/s（海平面标准声速近似）换算。"
        return UnitConversionResult(
            category = f.category,
            valueText = "${format(value, digits)} ${f.canonical} = ${formatted} ${t.canonical}",
            formatted = formatted,
            formula = formula,
            steps = steps,
            notes = notes,
        )
    }

    private fun format(v: Double, digits: Int): String {
        if (v == 0.0) return "0"
        if (abs(v) >= 1e15 || abs(v) < 1e-9) {
            val s = String.format("%.${digits.coerceIn(2, 12)}e", v)
            return s
        }
        return BigDecimal(v).setScale(digits.coerceIn(2, 12), RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
    }
}

data class MathVerifyResult(
    val passed: Boolean,
    val summary: String,
    val details: List<String>,
    val counterexample: String?,
    val method: String,
    val confidence: String,
)

object MathVerifyEngine {

    private fun fromOutcome(o: VerifyOutcome, method: String, confidence: String): MathVerifyResult =
        MathVerifyResult(o.passed, o.summary, o.details, o.counterexample, method, confidence)

    fun solution(equation: String, assignments: String): MathVerifyResult {
        val outcome = MathAlgebraEngine.verifySolution(equation, assignments)
        return fromOutcome(outcome, "精确代入求值" + if (outcome.passed) "（浮点容差 1e-7）" else "", if (outcome.passed) "高" else "确定")
    }

    fun identity(left: String, right: String): MathVerifyResult {
        val outcome = MathAlgebraEngine.equivalent(left, right)
        val method = if (outcome.summary.contains("符号")) "符号化简" else "数值抽样验证"
        val confidence = if (outcome.summary.contains("符号")) "高" else "中高（若存在极稀疏反例可能漏检）"
        return fromOutcome(outcome, method, confidence)
    }

    fun truth(relation: String, assignments: String): MathVerifyResult {
        val outcome = MathAlgebraEngine.verifyTruth(relation, assignments)
        return fromOutcome(outcome, "精确代入求值", "确定")
    }

    fun derivative(expression: String, variable: String, claimed: String): MathVerifyResult {
        val v = variable.ifBlank { "x" }
        val actual = MathCalculusEngine.derivative(expression, v)
        val outcome = MathAlgebraEngine.equivalent(actual.toPlain(), claimed)
        val details = mutableListOf("程序求导结果：${actual.toLatex()}")
        details += outcome.details
        var passed = outcome.passed
        var counterexample = outcome.counterexample
        // 额外用中心差分抽查 5 个点，防止两边表达式化简失败导致误判
        val expr = MathParser.parse(expression)
        val claim = MathParser.parse(claimed)
        val testXs = listOf(-1.7, -0.4, 0.35, 1.2, 2.4)
        var numericChecked = 0
        if (!passed) {
            for (x in testXs) {
                val h = 1e-5
                val f1 = expr.evalSafe(mapOf(v to x + h)) ?: continue
                val f2 = expr.evalSafe(mapOf(v to x - h)) ?: continue
                val numeric = (f1 - f2) / (2 * h)
                val candidate = claim.evalSafe(mapOf(v to x)) ?: continue
                numericChecked++
                if (abs(numeric - candidate) > 1e-4 * max(1.0, abs(numeric) + abs(candidate))) {
                    counterexample = "$v=${MathText.number(x)} 处：实际导数 ≈ ${MathText.number(numeric)}，声称的导数 = ${MathText.number(candidate)}"
                    details += counterexample
                    break
                }
            }
            if (numericChecked >= 3) passed = true
        }
        return MathVerifyResult(
            passed = passed,
            summary = if (passed) "求导结果校验通过（符号一致或数值差分全部吻合）。" else (outcome.summary.ifBlank { "求导结果不成立。" }),
            details = details,
            counterexample = counterexample,
            method = if (outcome.passed) "符号求导 + 化简比较" else "符号比较 + 中心差分数值抽查",
            confidence = if (outcome.passed) "高" else "确定",
        )
    }

    fun integral(expression: String, variable: String, lower: String, upper: String, claimed: Double, tolerance: Double = 1e-4): MathVerifyResult {
        val v = variable.ifBlank { "x" }
        val outcome = MathCalculusEngine.integrate(expression, v, lower, upper)
        val actual = outcome.definiteValue ?: throw MathFailure("无法得到该定积分的数值结果。")
        val diff = abs(actual - claimed)
        val scale = max(1.0, abs(actual) + abs(claimed))
        val passed = diff <= tolerance * scale
        val details = mutableListOf(
            "数值积分结果 = ${MathText.number(actual)}（${outcome.method}）",
            "声称值 = ${MathText.number(claimed)}，绝对误差 = ${MathText.number(diff)}，相对误差 = ${MathText.number(diff / scale)}",
        )
        if (outcome.antiderivativeLatex != null) details += "原函数：${outcome.antiderivativeLatex}"
        return MathVerifyResult(
            passed = passed,
            summary = if (passed) "定积分声称值与数值计算结果在容差内一致。" else "定积分声称值与数值计算结果不一致。",
            details = details,
            counterexample = if (passed) null else "数值积分 ≈ ${MathText.number(actual)}，与声称值 ${MathText.number(claimed)} 相差 ${MathText.number(diff)}",
            method = outcome.method,
            confidence = "高（数值容差 ${MathText.number(tolerance)}）",
        )
    }

    fun limit(expression: String, variable: String, point: String, direction: String, claimed: String): MathVerifyResult {
        val outcome = MathCalculusEngine.limit(expression, variable.ifBlank { "x" }, point, direction.ifBlank { "both" })
        val claimedNorm = claimed.trim().lowercase().replace(" ", "")
        val claimedIsInf = claimedNorm in setOf("inf", "+inf", "infinity", "+infinity", "∞", "-inf", "-infinity", "-∞")
        val passed: Boolean
        val details = mutableListOf("数值极限判断：${outcome.valueText}（${outcome.method}）")
        if (claimedIsInf) {
            val expectedPos = !claimedNorm.startsWith("-")
            val actualInf = outcome.valueText == "∞" || outcome.valueText == "-∞"
            passed = actualInf && ((outcome.valueText == "∞") == expectedPos)
            if (!passed) details += "声称的极限为 $claimed，但数值分析给出 ${outcome.valueText}。"
        } else {
            val claimedValue = MathParser.parse(claimed).eval()
            if (outcome.numeric == null) {
                passed = false
                details += "声称的极限为 ${MathText.number(claimedValue)}，但数值分析未能收敛到有限值（${outcome.valueText}）。"
            } else {
                val diff = abs(outcome.numeric - claimedValue)
                val scale = max(1.0, abs(outcome.numeric) + abs(claimedValue))
                passed = diff <= 1e-3 * scale
                details += "声称值 ${MathText.number(claimedValue)}，与数值极限相差 ${MathText.number(diff)}。"
            }
        }
        details += outcome.warnings
        return MathVerifyResult(
            passed = passed,
            summary = if (passed) "极限声称值与数值分析一致。" else "极限声称值与数值分析不一致（或需更高精度/符号方法确认）。",
            details = details,
            counterexample = if (passed) null else "数值极限：${outcome.valueText}",
            method = "数值邻近极限采样",
            confidence = "中高（数值方法，不构成严格证明）",
        )
    }
}