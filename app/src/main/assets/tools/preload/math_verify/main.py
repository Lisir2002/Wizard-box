# -*- coding: utf-8 -*-
"""math_verify 容器原生工具包：与 Kotlin MathTools.mathVerifyTool 逐字段一致。"""
from __future__ import annotations

import json
import math
import sys
from typing import Any, Dict

from math_core import (
    MathFailure, MathParser, MathText, compact_json, eval_expr, math_envelope, math_outcome,
    to_plain, wrap_math_tool,
)
from verify_core import MathVerifyEngine


def _opt_string(args: Dict[str, Any], key: str, default: str = "") -> str:
    if key not in args or args[key] is None:
        return default
    v = args[key]
    if isinstance(v, bool):
        return "true" if v else "false"
    return v if isinstance(v, str) else str(v)


def _opt_double(args: Dict[str, Any], key: str, default: float) -> float:
    if key not in args or args[key] is None:
        return default
    v = args[key]
    if isinstance(v, bool):
        return math.nan
    if isinstance(v, (int, float)):
        return float(v)
    if isinstance(v, str):
        try:
            return float(v)
        except ValueError:
            return math.nan
    return math.nan


def run(args: Dict[str, Any]):
    action = _opt_string(args, "action").strip().lower()
    if action == "solution":
        eq = _opt_string(args, "equation").strip()
        if eq == "":
            eq = _opt_string(args, "relation").strip()
        if eq == "":
            raise MathFailure("solution 需要 equation。")
        assignments = _opt_string(args, "assignments").strip()
        if assignments == "":
            raise MathFailure("solution 需要 assignments，例如 x=2。")
        result = MathVerifyEngine.solution(eq, assignments)
    elif action == "identity":
        left = _opt_string(args, "left").strip()
        right = _opt_string(args, "right").strip()
        if left == "" or right == "":
            eq = _opt_string(args, "equation").strip()
            if eq == "":
                raise MathFailure("identity 需要 left/right 或 equation。")
            rel = MathText.relation(eq)
            if rel.op != "=":
                raise MathFailure("identity 需要等式。")
            left = to_plain(rel.lhs)
            right = to_plain(rel.rhs)
        result = MathVerifyEngine.identity(left, right)
    elif action == "truth":
        rel_text = _opt_string(args, "equation").strip()
        if rel_text == "":
            raise MathFailure("truth 需要 equation。")
        assignments = _opt_string(args, "assignments").strip()
        if assignments == "":
            raise MathFailure("truth 需要 assignments。")
        result = MathVerifyEngine.truth(rel_text, assignments)
    elif action == "derivative":
        expr = _opt_string(args, "expression").strip()
        if expr == "":
            raise MathFailure("derivative 需要 expression。")
        claimed = _opt_string(args, "claimed").strip()
        if claimed == "":
            raise MathFailure("derivative 需要 claimed 导数表达式。")
        result = MathVerifyEngine.derivative(expr, _opt_string(args, "variable", "x"), claimed)
    elif action == "integral":
        expr = _opt_string(args, "expression").strip()
        if expr == "":
            raise MathFailure("integral 需要 expression。")
        claimed_text = _opt_string(args, "claimed").strip()
        if claimed_text == "":
            raise MathFailure("integral 需要 claimed 数值。")
        claimed = eval_expr(MathParser.parse(claimed_text), {})
        lower = _opt_string(args, "lower").strip()
        if lower == "":
            raise MathFailure("integral 需要 lower。")
        upper = _opt_string(args, "upper").strip()
        if upper == "":
            raise MathFailure("integral 需要 upper。")
        result = MathVerifyEngine.integral(
            expr, _opt_string(args, "variable", "x"), lower, upper,
            claimed, _opt_double(args, "tolerance", 1e-4),
        )
    elif action == "limit":
        expr = _opt_string(args, "expression").strip()
        if expr == "":
            raise MathFailure("limit 需要 expression。")
        point = _opt_string(args, "point").strip()
        if point == "":
            raise MathFailure("limit 需要 point。")
        claimed = _opt_string(args, "claimed").strip()
        if claimed == "":
            raise MathFailure("limit 需要 claimed。")
        result = MathVerifyEngine.limit(
            expr, _opt_string(args, "variable", "x"), point,
            _opt_string(args, "direction", "both"), claimed,
        )
    else:
        raise MathFailure("不支持的 action：%s。可用 solution、identity、truth、derivative、integral、limit。" % action)

    data: Dict[str, Any] = {
        "passed": bool(result.passed),
        "method": result.method,
        "confidence": result.confidence,
        "details": list(result.details),
        "counterexample": result.counterexample if result.counterexample is not None else None,
    }
    envelope = math_envelope(
        "verify",
        ("✓ 校验通过：" if result.passed else "✗ 校验未通过：") + result.summary,
        data=data,
        verification="%s（置信度：%s）" % (result.method, result.confidence),
    )
    out = ("✓ 通过：" if result.passed else "✗ 未通过：") + result.summary
    if result.details:
        out += "\n依据：" + "；".join(result.details)
    if result.counterexample is not None:
        out += "\n反例/差异：" + result.counterexample
    out += "\n方法：" + result.method + "；置信度：" + result.confidence
    return math_outcome(out, envelope)


def main() -> None:
    raw = sys.stdin.read()
    try:
        args = json.loads(raw) if raw.strip() else {}
    except Exception:
        args = {}
    if not isinstance(args, dict):
        args = {}
    outcome = wrap_math_tool("可证伪校验", run, args)
    sys.stdout.write(compact_json({
        "ok": not outcome.is_error,
        "output": outcome.text,
        "isError": bool(outcome.is_error),
        "media": [],
        "artifact": outcome.artifact,
    }) + "\n")


if __name__ == "__main__":
    main()
