# -*- coding: utf-8 -*-
"""MathUnitsVerify.kt 中 MathUnitEngine 的完整 Python 移植（15 类单位）。"""
from __future__ import annotations

import math
from dataclasses import dataclass
from decimal import Decimal, ROUND_HALF_UP
from typing import Dict, List, Optional, Tuple

from math_core import MathFailure, MathStep


@dataclass
class UnitConversionResult:
    category: str
    value_text: str
    formatted: str
    formula: str
    steps: List[MathStep]
    notes: List[str]


@dataclass
class UnitDef:
    category: str
    canonical: str
    factor: float
    bias: float = 0.0


_UNITS: Dict[str, UnitDef] = {}
_DISPLAY_UNITS: Dict[str, List[str]] = {}


def _norm(s: str) -> str:
    return (s.strip().lower()
            .replace("²", "^2").replace("³", "^3").replace("·", "").replace(" ", "")
            .replace("／", "/").replace("每", "/"))


def _add(category: str, canonical: str, factor: float, bias: float = 0.0,
         *aliases: str) -> None:
    d = UnitDef(category, canonical, factor, bias)
    for alias in (canonical,) + aliases:
        _UNITS[_norm(alias)] = d
    _DISPLAY_UNITS.setdefault(category, []).append(canonical)


def _init_units() -> None:
    # 长度（基准：米）
    _add("length", "米 (m)", 1.0, 0.0, "m", "米", "meter", "metre")
    _add("length", "千米 (km)", 1000.0, 0.0, "km", "千米", "公里", "kilometer", "kilometre")
    _add("length", "分米 (dm)", 0.1, 0.0, "dm", "分米")
    _add("length", "厘米 (cm)", 0.01, 0.0, "cm", "厘米")
    _add("length", "毫米 (mm)", 0.001, 0.0, "mm", "毫米")
    _add("length", "微米 (μm)", 1e-6, 0.0, "μm", "um", "微米", "micron")
    _add("length", "纳米 (nm)", 1e-9, 0.0, "nm", "纳米")
    _add("length", "里", 500.0, 0.0, "里")
    _add("length", "丈", 10.0 / 3.0, 0.0, "丈")
    _add("length", "尺", 1.0 / 3.0, 0.0, "尺")
    _add("length", "寸", 1.0 / 30.0, 0.0, "寸")
    _add("length", "英寸 (in)", 0.0254, 0.0, "in", "inch", "英寸")
    _add("length", "英尺 (ft)", 0.3048, 0.0, "ft", "foot", "feet", "英尺")
    _add("length", "码 (yd)", 0.9144, 0.0, "yd", "yard", "码")
    _add("length", "英里 (mi)", 1609.344, 0.0, "mi", "mile", "英里")
    _add("length", "海里 (nmi)", 1852.0, 0.0, "nmi", "海里", "nauticalmile")
    _add("length", "光年 (ly)", 9.4607304725808e15, 0.0, "ly", "光年", "lightyear")
    _add("length", "天文单位 (au)", 1.495978707e11, 0.0, "au", "天文单位")

    # 质量（基准：千克）
    _add("mass", "千克 (kg)", 1.0, 0.0, "kg", "千克", "公斤", "kilogram")
    _add("mass", "克 (g)", 0.001, 0.0, "g", "克", "gram")
    _add("mass", "毫克 (mg)", 1e-6, 0.0, "mg", "毫克")
    _add("mass", "微克 (μg)", 1e-9, 0.0, "μg", "ug", "微克")
    _add("mass", "吨 (t)", 1000.0, 0.0, "t", "吨", "tonne", "ton")
    _add("mass", "斤", 0.5, 0.0, "斤")
    _add("mass", "两", 0.05, 0.0, "两")
    _add("mass", "钱", 0.005, 0.0, "钱")
    _add("mass", "磅 (lb)", 0.45359237, 0.0, "lb", "lbs", "磅", "pound")
    _add("mass", "盎司 (oz)", 0.028349523125, 0.0, "oz", "盎司", "ounce")
    _add("mass", "克拉 (ct)", 0.0002, 0.0, "ct", "克拉", "carat")

    # 时间（基准：秒）
    _add("time", "秒 (s)", 1.0, 0.0, "s", "sec", "秒", "second")
    _add("time", "毫秒 (ms)", 1e-3, 0.0, "ms", "毫秒")
    _add("time", "微秒 (μs)", 1e-6, 0.0, "μs", "us", "微秒")
    _add("time", "纳秒 (ns)", 1e-9, 0.0, "ns", "纳秒")
    _add("time", "分钟 (min)", 60.0, 0.0, "min", "分", "分钟", "minute")
    _add("time", "小时 (h)", 3600.0, 0.0, "h", "hr", "时", "小时", "hour")
    _add("time", "天 (d)", 86400.0, 0.0, "d", "day", "天", "日")
    _add("time", "周", 7 * 86400.0, 0.0, "week", "周", "星期")
    _add("time", "月（按 30 天）", 30 * 86400.0, 0.0, "month", "月")
    _add("time", "年（按 365.25 天）", 365.25 * 86400.0, 0.0, "year", "yr", "年")

    # 温度（基准：摄氏度）
    _add("temperature", "摄氏度 (°C)", 1.0, 0.0, "c", "°c", "℃", "摄氏", "摄氏度", "celsius")
    _add("temperature", "华氏度 (°F)", 5.0 / 9.0, -160.0 / 9.0, "f", "°f", "℉", "华氏", "华氏度", "fahrenheit")
    _add("temperature", "开尔文 (K)", 1.0, -273.15, "k", "开", "开尔文", "kelvin")
    _add("temperature", "兰氏度 (°R)", 5.0 / 9.0, -273.15, "r", "°r", "兰氏度", "rankine")

    # 面积（基准：平方米）
    _add("area", "平方米 (m²)", 1.0, 0.0, "m^2", "m2", "平方米", "平米")
    _add("area", "平方千米 (km²)", 1e6, 0.0, "km^2", "km2", "平方千米", "平方公里")
    _add("area", "平方厘米 (cm²)", 1e-4, 0.0, "cm^2", "cm2", "平方厘米")
    _add("area", "平方毫米 (mm²)", 1e-6, 0.0, "mm^2", "mm2", "平方毫米")
    _add("area", "公顷 (ha)", 1e4, 0.0, "ha", "公顷")
    _add("area", "亩", 2000.0 / 3.0, 0.0, "亩")
    _add("area", "顷", 200000.0 / 3.0, 0.0, "顷")
    _add("area", "英亩 (acre)", 4046.8564224, 0.0, "acre", "英亩")
    _add("area", "平方英尺 (ft²)", 0.09290304, 0.0, "ft^2", "ft2", "平方英尺")
    _add("area", "平方英寸 (in²)", 0.00064516, 0.0, "in^2", "in2", "平方英寸")

    # 体积（基准：立方米）
    _add("volume", "立方米 (m³)", 1.0, 0.0, "m^3", "m3", "立方米")
    _add("volume", "立方分米 (dm³)", 1e-3, 0.0, "dm^3", "dm3", "立方分米")
    _add("volume", "立方厘米 (cm³)", 1e-6, 0.0, "cm^3", "cm3", "立方厘米", "cc")
    _add("volume", "立方毫米 (mm³)", 1e-9, 0.0, "mm^3", "mm3", "立方毫米")
    _add("volume", "升 (L)", 1e-3, 0.0, "l", "升", "liter", "litre")
    _add("volume", "毫升 (mL)", 1e-6, 0.0, "ml", "毫升")
    _add("volume", "加仑（美制）", 0.003785411784, 0.0, "gal", "加仑", "gallon")
    _add("volume", "立方英尺 (ft³)", 0.028316846592, 0.0, "ft^3", "ft3", "立方英尺")
    _add("volume", "立方英寸 (in³)", 1.6387064e-5, 0.0, "in^3", "in3", "立方英寸")

    # 速度（基准：米每秒）
    _add("speed", "米每秒 (m/s)", 1.0, 0.0, "m/s", "米每秒", "mps")
    _add("speed", "千米每小时 (km/h)", 1.0 / 3.6, 0.0, "km/h", "kmh", "kph", "千米每小时", "公里每小时")
    _add("speed", "英里每小时 (mph)", 0.44704, 0.0, "mph", "英里每小时")
    _add("speed", "节 (kn)", 1852.0 / 3600.0, 0.0, "kn", "knot", "节")
    _add("speed", "英尺每秒 (ft/s)", 0.3048, 0.0, "ft/s", "英尺每秒")
    _add("speed", "马赫 (Ma)", 340.3, 0.0, "ma", "mach", "马赫")

    # 压力（基准：帕斯卡）
    _add("pressure", "帕斯卡 (Pa)", 1.0, 0.0, "pa", "帕", "帕斯卡", "pascal")
    _add("pressure", "千帕 (kPa)", 1000.0, 0.0, "kpa", "千帕")
    _add("pressure", "兆帕 (MPa)", 1e6, 0.0, "mpa", "兆帕")
    _add("pressure", "巴 (bar)", 1e5, 0.0, "bar", "巴")
    _add("pressure", "标准大气压 (atm)", 101325.0, 0.0, "atm", "标准大气压")
    _add("pressure", "毫米汞柱 (mmHg)", 133.322387415, 0.0, "mmhg", "毫米汞柱")
    _add("pressure", "磅每平方英寸 (psi)", 6894.757293168, 0.0, "psi", "磅每平方英寸")
    _add("pressure", "托 (Torr)", 133.322368421, 0.0, "torr", "托")
    _add("pressure", "工程大气压 (at)", 98066.5, 0.0, "at", "工程大气压")

    # 能量（基准：焦耳）
    _add("energy", "焦耳 (J)", 1.0, 0.0, "j", "焦", "焦耳", "joule")
    _add("energy", "千焦 (kJ)", 1000.0, 0.0, "kj", "千焦")
    _add("energy", "兆焦 (MJ)", 1e6, 0.0, "mj", "兆焦")
    _add("energy", "卡 (cal)", 4.184, 0.0, "cal", "卡", "卡路里")
    _add("energy", "千卡 (kcal)", 4184.0, 0.0, "kcal", "千卡", "大卡")
    _add("energy", "瓦时 (Wh)", 3600.0, 0.0, "wh", "瓦时")
    _add("energy", "千瓦时 (kWh)", 3.6e6, 0.0, "kwh", "千瓦时", "度电")
    _add("energy", "电子伏 (eV)", 1.602176634e-19, 0.0, "ev", "电子伏")
    _add("energy", "英热单位 (BTU)", 1055.05585262, 0.0, "btu", "英热单位")
    _add("energy", "尔格 (erg)", 1e-7, 0.0, "erg", "尔格")

    # 功率（基准：瓦特）
    _add("power", "瓦特 (W)", 1.0, 0.0, "w", "瓦", "瓦特", "watt")
    _add("power", "千瓦 (kW)", 1000.0, 0.0, "kw", "千瓦")
    _add("power", "兆瓦 (MW)", 1e6, 0.0, "mw", "兆瓦")
    _add("power", "公制马力 (hp)", 735.49875, 0.0, "hp", "马力", "匹", "公制马力")
    _add("power", "英制马力", 745.699871582, 0.0, "英制马力", "hp_uk")
    _add("power", "卡每秒 (cal/s)", 4.184, 0.0, "cal/s", "卡每秒")
    _add("power", "BTU每小时", 0.29307107017, 0.0, "btu/h", "btu每小时")

    # 角度（基准：弧度）
    _add("angle", "弧度 (rad)", 1.0, 0.0, "rad", "弧度")
    _add("angle", "度 (°)", math.pi / 180.0, 0.0, "deg", "°", "度", "degree")
    _add("angle", "百分度 (grad)", math.pi / 200.0, 0.0, "grad", "百分度")
    _add("angle", "转 (turn)", 2 * math.pi, 0.0, "turn", "转", "圈")
    _add("angle", "角分 (′)", math.pi / 10800.0, 0.0, "arcmin", "'", "角分", "′")
    _add("angle", "角秒 (″)", math.pi / 648000.0, 0.0, "arcsec", "\"", "角秒", "″")

    # 数据量（基准：字节）
    _add("data", "字节 (B)", 1.0, 0.0, "b", "byte", "字节")
    _add("data", "千字节 (KB)", 1000.0, 0.0, "kb", "千字节")
    _add("data", "兆字节 (MB)", 1e6, 0.0, "mb", "兆字节")
    _add("data", "吉字节 (GB)", 1e9, 0.0, "gb", "吉字节")
    _add("data", "太字节 (TB)", 1e12, 0.0, "tb", "太字节")
    _add("data", "KiB (二进制)", 1024.0, 0.0, "kib")
    _add("data", "MiB (二进制)", 1024.0 * 1024.0, 0.0, "mib")
    _add("data", "GiB (二进制)", 1024.0 * 1024.0 * 1024.0, 0.0, "gib")
    _add("data", "TiB (二进制)", 1024.0 * 1024.0 * 1024.0 * 1024.0, 0.0, "tib")
    _add("data", "比特 (bit)", 0.125, 0.0, "bit", "比特", "位")

    # 频率
    _add("frequency", "赫兹 (Hz)", 1.0, 0.0, "hz", "赫兹")
    _add("frequency", "千赫 (kHz)", 1000.0, 0.0, "khz", "千赫")
    _add("frequency", "兆赫 (MHz)", 1e6, 0.0, "mhz", "兆赫")
    _add("frequency", "吉赫 (GHz)", 1e9, 0.0, "ghz", "吉赫")
    _add("frequency", "转每分 (rpm)", 1.0 / 60.0, 0.0, "rpm", "转每分")

    # 力
    _add("force", "牛顿 (N)", 1.0, 0.0, "n", "牛", "牛顿", "newton")
    _add("force", "千牛 (kN)", 1000.0, 0.0, "kn_f", "千牛")
    _add("force", "千克力 (kgf)", 9.80665, 0.0, "kgf", "千克力", "公斤力")
    _add("force", "磅力 (lbf)", 4.4482216152605, 0.0, "lbf", "磅力")
    _add("force", "达因 (dyn)", 1e-5, 0.0, "dyn", "达因")

    # 密度
    _add("density", "千克每立方米 (kg/m³)", 1.0, 0.0, "kg/m^3", "kg/m3", "千克每立方米")
    _add("density", "克每立方厘米 (g/cm³)", 1000.0, 0.0, "g/cm^3", "g/cm3", "克每立方厘米")
    _add("density", "克每升 (g/L)", 1.0, 0.0, "g/l", "克每升")
    _add("density", "磅每立方英尺 (lb/ft³)", 16.01846337396, 0.0, "lb/ft^3", "lb/ft3", "磅每立方英尺")


_init_units()

_CATEGORY_NAMES = {
    "length": "长度", "mass": "质量", "time": "时间", "temperature": "温度", "area": "面积",
    "volume": "体积", "speed": "速度", "pressure": "压强", "energy": "能量", "power": "功率",
    "angle": "角度", "data": "数据量", "frequency": "频率", "force": "力", "density": "密度",
}


class MathUnitEngine:
    @staticmethod
    def categories() -> List[Tuple[str, List[str]]]:
        return [(k, list(v)) for k, v in _DISPLAY_UNITS.items()]

    @staticmethod
    def category_names() -> Dict[str, str]:
        return dict(_CATEGORY_NAMES)

    @staticmethod
    def convert(value: float, from_unit: str, to_unit: str, digits: int = 10) -> UnitConversionResult:
        if not math.isfinite(value):
            raise MathFailure("被换算的数值必须为有限数。")
        f = _UNITS.get(_norm(from_unit))
        if f is None:
            raise MathFailure("不认识单位「%s」。可用的常见单位如 m、km、cm、kg、g、℃、℉、L、km/h、Pa、J、W、°、GB；可用 action=list 查看全部分类。" % from_unit)
        t = _UNITS.get(_norm(to_unit))
        if t is None:
            raise MathFailure("不认识单位「%s」。可用的常见单位如 m、km、cm、kg、g、℃、℉、L、km/h、Pa、J、W、°、GB；可用 action=list 查看全部分类。" % to_unit)
        if f.category != t.category:
            raise MathFailure("量纲不匹配：%s 属于%s，%s 属于%s，不能直接换算。" % (
                f.canonical, _CATEGORY_NAMES.get(f.category, f.category),
                t.canonical, _CATEGORY_NAMES.get(t.category, t.category)))
        base = value * f.factor + f.bias
        result = (base - t.bias) / t.factor
        formatted = MathUnitEngine.format(result, digits)
        steps: List[MathStep] = []
        notes: List[str] = []
        if f.category == "temperature":
            steps.append(MathStep("换算到基准单位（摄氏度）", "t_{°C} = %s" % MathUnitEngine.format(base, digits), "温度仿射换算"))
            steps.append(MathStep(
                "换算到目标单位",
                "%s %s = %s %s" % (MathUnitEngine.format(value, digits), f.canonical, formatted, t.canonical),
                "温度的零点不同，不能只用比例因子",
            ))
            notes.append("温度换算为仿射变换，不能直接乘以比例因子。")
            return UnitConversionResult(
                f.category,
                "%s %s = %s %s，公式：%s °C → %s %s" % (
                    MathUnitEngine.format(value, digits), f.canonical, formatted, t.canonical,
                    MathUnitEngine.format(base, digits), formatted, t.canonical),
                formatted,
                "仿射公式",
                steps,
                notes,
            )
        ratio = f.factor / t.factor
        steps.append(MathStep(
            "统一到国际基准单位",
            "%s %s = %s（基准单位）" % (MathUnitEngine.format(value, digits), f.canonical, MathUnitEngine.format(base, digits)),
            "乘以换算因子 %s" % MathUnitEngine.format(f.factor, digits),
        ))
        steps.append(MathStep(
            "换算到目标单位",
            "%s %s = %s %s" % (MathUnitEngine.format(value, digits), f.canonical, formatted, t.canonical),
            "除以目标单位因子 %s" % MathUnitEngine.format(t.factor, digits),
        ))
        if abs(ratio - 1.0) < 1e-12:
            formula = "1 %s = 1 %s（数值不变，仅单位描述不同）" % (f.canonical, t.canonical)
        else:
            formula = "1 %s = %s %s" % (f.canonical, MathUnitEngine.format(ratio, digits), t.canonical)
        notes.append("1 %s = %s %s。" % (f.canonical, MathUnitEngine.format(f.factor / t.factor, digits), t.canonical))
        if f.category == "data":
            notes.append("KB/MB/GB/TB 按十进制（1000 进制），KiB/MiB/GiB/TiB 按二进制（1024 进制）。")
        if f.category == "time" and (f.canonical.startswith("月") or f.canonical.startswith("年") or t.canonical.startswith("月") or t.canonical.startswith("年")):
            notes.append("月和年按平均长度（30 天 / 365.25 天）换算。")
        if f.category == "speed" and (f.canonical.startswith("马赫") or t.canonical.startswith("马赫")):
            notes.append("马赫以 1 马赫 = 340.3 m/s（海平面标准声速近似）换算。")
        return UnitConversionResult(
            f.category,
            "%s %s = %s %s" % (MathUnitEngine.format(value, digits), f.canonical, formatted, t.canonical),
            formatted,
            formula,
            steps,
            notes,
        )

    @staticmethod
    def format(v: float, digits: int) -> str:
        d = max(2, min(12, digits))
        if v == 0.0:
            return "0"
        if math.isnan(v):
            return "NaN"
        if math.isinf(v):
            return "Infinity" if v > 0 else "-Infinity"
        if abs(v) >= 1e15 or abs(v) < 1e-9:
            dec = Decimal.from_float(v)
            exp = dec.adjusted()
            mant = dec.scaleb(-exp).quantize(Decimal(1).scaleb(-d), rounding=ROUND_HALF_UP)
            if abs(mant) >= Decimal(10):
                mant = mant.scaleb(-1).quantize(Decimal(1).scaleb(-d), rounding=ROUND_HALF_UP)
                exp += 1
            return "%se%s%02d" % (format(mant, "f"), "+" if exp >= 0 else "-", abs(exp))
        dec = Decimal.from_float(v).quantize(Decimal(1).scaleb(-d), rounding=ROUND_HALF_UP)
        sign, digits_t, exp_t = dec.as_tuple()
        if all(x == 0 for x in digits_t):
            return "0"
        dec = dec.normalize()
        # normalize 后按固定小数输出，避免科学计数法
        return format(dec, "f")
