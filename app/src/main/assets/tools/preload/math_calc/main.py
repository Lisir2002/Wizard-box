# -*- coding: utf-8 -*-
"""math_calc 容器原生工具包：与 Kotlin MathTools.mathCalcTool 逐字段一致。"""
from __future__ import annotations

import json
import math
import sys
from typing import Any, Dict

from math_core import (
    MathFailure, MathStep, MathText, MathParser, compact_json, eval_expr, exact_eval,
    math_envelope, math_outcome, to_latex, to_plain, variables, wrap_math_tool,
)


def _opt_string(args: Dict[str, Any], key: str, default: str = "") -> str:
    if key not in args or args[key] is None:
        return default
    v = args[key]
    if isinstance(v, bool):
        return "true" if v else "false"
    return v if isinstance(v, str) else str(v)


def _opt_bool(args: Dict[str, Any], key: str, default: bool = False) -> bool:
    if key not in args or args[key] is None:
        return default
    v = args[key]
    if isinstance(v, bool):
        return v
    if isinstance(v, str):
        if v.lower() == "true":
            return True
        if v.lower() == "false":
            return False
    return default


def _raw_to_text(raw: Any) -> str:
    if isinstance(raw, str):
        return raw.strip()
    if raw is None:
        return "null"
    if isinstance(raw, bool):
        return "true" if raw else "false"
    return str(raw)


def run(args: Dict[str, Any]):
    text = _opt_string(args, "expression").strip()
    if text == "":
        raise MathFailure("expression 不能为空。")
    expr = MathParser.parse(text)
    env_obj = args.get("variables") if isinstance(args.get("variables"), dict) else None
    env: Dict[str, float] = {}
    exact_parts = []
    if env_obj is not None:
        for key, raw in env_obj.items():
            value_text = _raw_to_text(raw)
            value_expr = MathParser.parse(value_text)
            if variables(value_expr):
                raise MathFailure("variables.%s 必须是常数表达式，不能引用变量。" % key)
            env[key] = eval_expr(value_expr, {})
            exact_parts.append("%s=%s" % (key, MathText.number(env[key])))
    vars_list = variables(expr)
    missing = [v for v in vars_list if v not in env]
    if missing:
        raise MathFailure("表达式含有未赋值的变量：%s。math_calc 只做求值；请用 variables 赋值，或改用 math_solve / math_algebra。" % ", ".join(missing))
    value = eval_expr(expr, env)
    if not math.isfinite(value):
        raise MathFailure("结果不是有限实数（可能出现除以 0、负数开偶次方或溢出）。")
    exact_requested = _opt_bool(args, "exact", False)
    exact_frac = None
    if exact_requested and not vars_list:
        try:
            exact_frac = exact_eval(expr)
        except Exception:
            exact_frac = None
    exact_text = exact_frac.text() if exact_frac is not None else None
    exact_latex = exact_frac.latex() if exact_frac is not None else None
    plain_value = (exact_text if (exact_requested and exact_frac is not None and not exact_frac.is_integer())
                   else MathText.number(value))
    if exact_frac is not None and not exact_frac.is_integer():
        display = "%s ≈ %s" % (exact_text, MathText.number(value))
        latex = "%s \\approx %s" % (exact_latex, MathText.number_latex(value))
    else:
        display = plain_value
        latex = MathText.number_latex(value)
    data: Dict[str, Any] = {
        "value": value,
        "value_text": display,
        "expression": text,
        "variables": env,
    }
    if exact_text is not None:
        data["exact"] = exact_text
    verification = "双精度求值结果：%s" % MathText.number(value)
    if exact_frac is not None:
        diff = abs(exact_frac.to_double() - value)
        verification += "；精确有理数 %s 与浮点结果之差 = %s" % (exact_frac.text(), MathText.number(diff))
    envelope = math_envelope(
        "value",
        "%s = %s" % (text, display),
        latex=latex,
        data=data,
        steps=[MathStep("代入求值", to_latex(expr) + latex, "按运算符优先级与函数定义求值")],
        verification=verification,
    )
    parts = ["%s = %s" % (text, display)]
    if vars_list:
        parts.append("（代入 %s）" % "，".join(exact_parts))
    parts.append("\n表达式：%s" % to_plain(expr))
    if exact_text is not None:
        parts.append("\n精确值：%s" % exact_text)
    parts.append("\n近似值：%s" % MathText.number(value))
    return math_outcome("".join(parts), envelope)


def main() -> None:
    raw = sys.stdin.read()
    try:
        args = json.loads(raw) if raw.strip() else {}
    except Exception:
        args = {}
    if not isinstance(args, dict):
        args = {}
    outcome = wrap_math_tool("数值与精确计算", run, args)
    sys.stdout.write(compact_json({
        "ok": not outcome.is_error,
        "output": outcome.text,
        "isError": bool(outcome.is_error),
        "media": [],
        "artifact": outcome.artifact,
    }) + "\n")


if __name__ == "__main__":
    main()
