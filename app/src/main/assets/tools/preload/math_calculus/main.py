# -*- coding: utf-8 -*-
"""math_calculus 容器原生工具包：与 Kotlin MathTools.mathCalculusTool 逐字段一致。"""
from __future__ import annotations

import json
import math
import sys
from typing import Any, Dict, List

from math_core import MathFailure, MathParser, MathStep, MathText, compact_json, eval_expr, math_envelope, math_outcome, to_latex, to_plain, wrap_math_tool
from calculus_core import MathCalculusEngine, MathVerifyEngine


def _opt_string(args: Dict[str, Any], key: str, default: str = "") -> str:
    if key not in args or args[key] is None:
        return default
    v = args[key]
    if isinstance(v, bool):
        return "true" if v else "false"
    if isinstance(v, float):
        return _k_double(v)
    return v if isinstance(v, str) else str(v)


def _k_double(v: float) -> str:
    if math.isnan(v):
        return "NaN"
    if math.isinf(v):
        return "Infinity" if v > 0 else "-Infinity"
    if v == int(v) and abs(v) < 1e7:
        return "%.1f" % v
    return str(v)


def _opt_double(args: Dict[str, Any], key: str, default: float) -> float:
    if key not in args or args[key] is None:
        return default
    v = args[key]
    if isinstance(v, bool):
        return default
    if isinstance(v, (int, float)):
        return float(v)
    if isinstance(v, str):
        try:
            return float(v.strip())
        except ValueError:
            return default
    return default


def _opt_int(args: Dict[str, Any], key: str, default: int) -> int:
    if key not in args or args[key] is None:
        return default
    v = args[key]
    if isinstance(v, bool):
        return default
    if isinstance(v, int):
        return v
    if isinstance(v, float):
        return int(v)
    if isinstance(v, str):
        try:
            return int(v.strip())
        except ValueError:
            return default
    return default


def run(args: Dict[str, Any]):
    action = _opt_string(args, "action", "derivative").strip().lower()
    expression = _opt_string(args, "expression").strip()
    if expression == "":
        raise MathFailure("expression 不能为空。")
    variable = _opt_string(args, "variable", "x").strip() or "x"
    headline = ""
    latex = ""
    steps: List[MathStep] = []
    warnings: List[str] = []
    verification = ""
    assumptions = ""
    data: Dict[str, Any] = {}
    if action == "derivative":
        derivative = MathCalculusEngine.derivative(expression, variable)
        latex = to_latex(derivative)
        headline = "导数：d/d%s (%s) = %s" % (variable, expression, to_plain(derivative))
        assumptions = "对 %s 求导，其余字母视为常数参数" % variable
        steps = [
            MathStep("原函数", to_latex(MathParser.parse(expression)), "读取表达式"),
            MathStep("求导结果", latex, "和差、乘积、链式法则与基本导数表"),
        ]
        try:
            verified = MathVerifyEngine.derivative(expression, variable, to_plain(derivative))
        except Exception:
            verified = None
        if verified is not None:
            if verified.passed:
                verification = "求导结果通过符号/数值抽查校验：%s" % verified.summary
            else:
                verification = "校验警告：%s" % verified.summary
        else:
            verification = ""
        data["derivative"] = to_plain(derivative)
        data["derivative_latex"] = to_latex(derivative)
    elif action == "integrate":
        lower = _opt_string(args, "lower").strip() or None
        upper = _opt_string(args, "upper").strip() or None
        outcome = MathCalculusEngine.integrate(expression, variable, lower, upper)
        steps = list(outcome.steps)
        warnings = list(outcome.warnings)
        if outcome.definite_value is not None:
            val = outcome.definite_value
            headline = "定积分：∫_%s^%s (%s) d%s = %s" % (lower, upper, expression, variable, MathText.number(val))
            latex = "\\int_{%s}^{%s} %s\\,d%s = %s" % (
                lower if lower is not None else "a", upper if upper is not None else "b",
                to_latex(MathParser.parse(expression)), variable, MathText.number_latex(val))
            verification = "定积分值由%s给出；已与自适应辛普森数值交叉核对。" % outcome.method
            data["value"] = val
            data["method"] = outcome.method
        else:
            anti = outcome.antiderivative
            headline = "不定积分：∫ (%s) d%s = %s + C" % (expression, variable, to_plain(anti))
            latex = "%s + C" % to_latex(anti)
            try:
                vr = MathVerifyEngine.derivative(to_plain(anti), variable, expression)
                vs = vr.summary
            except Exception:
                vs = None
            verification = "对原函数求导并与被积函数比较：" + (vs if vs is not None else "未校验")
            data["antiderivative"] = to_plain(anti)
        if outcome.antiderivative is not None:
            data["antiderivative_latex"] = to_latex(outcome.antiderivative)
        if outcome.definite_value is not None:
            data["definite"] = True
    elif action == "limit":
        point = _opt_string(args, "point").strip()
        if point == "":
            raise MathFailure("limit 需要 point。")
        outcome = MathCalculusEngine.limit(expression, variable, point, _opt_string(args, "direction", "both"))
        headline = "极限：lim_{%s→%s} (%s) = %s" % (variable, point, expression, outcome.value_text)
        if point.lower() == "inf":
            point_latex = "\\infty"
        elif point.lower() == "-inf":
            point_latex = "-\\infty"
        else:
            point_latex = MathText.number_latex(eval_expr(MathParser.parse(point), {}))
        latex = "\\lim_{%s \\to %s} %s = %s" % (variable, point_latex, to_latex(MathParser.parse(expression)), outcome.value_latex)
        warnings = list(outcome.warnings)
        verification = "方法：%s；数值结果不等同于严格证明。" % outcome.method
        steps = [MathStep("极限判断", latex, outcome.method)]
        if outcome.numeric is not None:
            data["value"] = outcome.numeric
        data["value_text"] = outcome.value_text
        data["method"] = outcome.method
    elif action == "taylor":
        center = _opt_string(args, "center", "0").strip() or "0"
        order = _opt_int(args, "order", 4)
        outcome = MathCalculusEngine.taylor(expression, variable, center, order)
        headline = "%d 阶泰勒展开：%s + O((%s-%s)^%d)" % (order, to_plain(outcome.polynomial), variable, center, order + 1)
        latex = outcome.latex
        verification = "系数 a_k = f^(k)(a)/k! 逐阶由符号求导计算。"
        steps = [MathStep("泰勒多项式", latex, "麦克劳林/泰勒公式", detail="中心 a=%s，阶数 %d。" % (center, order))]
        data["coefficients"] = [_args_round(c) for c in outcome.coefficients]
        data["polynomial"] = to_plain(outcome.polynomial)
    elif action == "analyze":
        x_min = _opt_double(args, "x_min", -10.0)
        x_max = _opt_double(args, "x_max", 10.0)
        outcome = MathCalculusEngine.curve_analysis(expression, variable, x_min, x_max)
        warnings = list(outcome.warnings)
        headline = "曲线分析（%s∈[%s, %s]）：一阶导数 %s；" % (
            variable, _k_double(x_min), _k_double(x_max), outcome.derivative_latex)
        if outcome.monotonic_intervals:
            headline += "单调区间 %s；" % "，".join(outcome.monotonic_intervals)
        if outcome.extrema:
            headline += "极值 %s；" % "，".join(outcome.extrema)
        else:
            headline += "无驻点极值；"
        if outcome.inflections:
            headline += "拐点 %s" % "，".join(outcome.inflections)
        else:
            headline += "未检出拐点"
        latex = "f'(%s) = %s,\\quad f''(%s) = %s" % (
            variable, outcome.derivative_latex, variable, outcome.second_derivative_latex)
        verification = "极值与拐点由一阶/二阶导数的数值求根与符号变化判定。"
        steps = [
            MathStep("一阶导数", outcome.derivative_latex, "求导"),
            MathStep("二阶导数", outcome.second_derivative_latex, "再次求导"),
        ]
        data["derivative_latex"] = outcome.derivative_latex
        data["second_derivative_latex"] = outcome.second_derivative_latex
        data["monotonic"] = list(outcome.monotonic_intervals)
        data["extrema"] = list(outcome.extrema)
        data["inflections"] = list(outcome.inflections)
        data["asymptotes"] = list(outcome.asymptotes)
    else:
        raise MathFailure("不支持的 action：%s。可用 derivative、integrate、limit、taylor、analyze。" % action)

    envelope = math_envelope("steps", headline, latex, data, None, steps, assumptions, warnings, verification)
    out = [headline]
    if action == "integrate":
        anti_latex = data.get("antiderivative_latex")
        if anti_latex is not None and str(anti_latex).strip() != "":
            out.append("\n原函数：%s" % anti_latex)
        if "value" in data and data["value"] is not None:
            try:
                vnum = float(data["value"])
            except Exception:
                vnum = 0.0
            out.append("\n数值：%s" % MathText.number(vnum))
        out.append("\n方法：%s" % (data.get("method") if isinstance(data.get("method"), str) else "符号积分"))
    if action == "taylor":
        out.append("\n多项式：%s" % (data.get("polynomial") or ""))
    if action == "analyze":
        asymptotes = data.get("asymptotes") or []
        if asymptotes:
            out.append("\n渐近线：%s" % "，".join(str(x) for x in asymptotes))
    if verification.strip() != "":
        out.append("\n校验：%s" % verification)
    if warnings:
        out.append("\n注意：%s" % "；".join(warnings))
    return math_outcome("".join(out), envelope)


def _args_round(v: float, digits: int = 8) -> float:
    # Java/Kotlin Math.round: floor(x * 10^d + 0.5) / 10^d
    scale = 10.0 ** digits
    if not math.isfinite(v):
        return v
    return math.floor(v * scale + 0.5) / scale


def main() -> None:
    raw = sys.stdin.read()
    try:
        args = json.loads(raw) if raw.strip() else {}
    except Exception:
        args = {}
    if not isinstance(args, dict):
        args = {}
    outcome = wrap_math_tool("微积分与函数分析", run, args)
    sys.stdout.write(compact_json({
        "ok": not outcome.is_error,
        "output": outcome.text,
        "isError": bool(outcome.is_error),
        "media": [],
        "artifact": outcome.artifact,
    }) + "\n")


if __name__ == "__main__":
    main()
