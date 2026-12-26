# -*- coding: utf-8 -*-
"""math_solve 容器原生工具包：与 Kotlin MathTools.mathSolveTool 逐字段一致。"""
from __future__ import annotations

import json
import math
import sys
from typing import Any, Dict, List, Optional

from math_core import MathFailure, compact_json, math_envelope, math_outcome, wrap_math_tool
from algebra_core import MathAlgebraEngine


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
        return v.lower() == "true"
    return default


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


def run(args: Dict[str, Any]):
    action = _opt_string(args, "action", "equation").strip().lower()
    variable = _opt_string(args, "variable").strip()
    with_steps = _opt_bool(args, "with_steps", True)
    if action == "equation":
        eq = _opt_string(args, "equation").strip()
        if eq == "":
            raise MathFailure("equation 不能为空。")
        raw_domain = _opt_string(args, "domain", "real").strip().lower()
        domain = raw_domain if raw_domain != "" else "real"
        outcome = MathAlgebraEngine.solve_equation(
            equation=eq,
            variable_hint=variable if variable != "" else None,
            domain=domain,
            with_steps=with_steps,
            x_min=_opt_double(args, "x_min", -20.0),
            x_max=_opt_double(args, "x_max", 20.0),
        )
    elif action == "inequality":
        ineq = _opt_string(args, "inequality").strip()
        if ineq == "":
            ineq = _opt_string(args, "equation").strip()
        if ineq == "":
            raise MathFailure("inequality 不能为空。")
        outcome = MathAlgebraEngine.solve_inequality(ineq, variable if variable != "" else None, with_steps)
    elif action == "system":
        raw_eqs = args.get("equations")
        if not isinstance(raw_eqs, list):
            raise MathFailure("system 需要 equations 数组。")
        eqs: List[str] = []
        for item in raw_eqs:
            text = _raw_to_text(item).strip()
            if text != "":
                eqs.append(text)
        if not eqs:
            raise MathFailure("equations 不能为空。")
        vars_hint: Optional[List[str]] = None
        raw_vars = args.get("variables")
        if isinstance(raw_vars, list):
            cleaned = []
            for item in raw_vars:
                text = _raw_to_text(item).strip()
                if text != "":
                    cleaned.append(text)
            vars_hint = cleaned
        outcome = MathAlgebraEngine.solve_system(eqs, vars_hint, with_steps)
    else:
        raise MathFailure("不支持的 action：%s。可用 equation、inequality、system。" % action)

    data: Dict[str, Any] = {
        "action": action,
        "headline": outcome.headline,
        "solution": outcome.solution_plain,
        "solution_latex": outcome.solution_latex,
        "kind": outcome.kind,
    }
    default_assumption = ""
    if outcome.assumptions.strip() == "" and action == "equation":
        default_assumption = "变量取实数（complex 域请显式指定 domain=complex）"
    envelope = math_envelope(
        kind="steps",
        summary=outcome.headline,
        latex=outcome.solution_latex,
        data=data,
        steps=outcome.steps,
        assumptions=outcome.assumptions if outcome.assumptions.strip() != "" else default_assumption,
        warnings=outcome.warnings,
        verification=outcome.verification,
    )
    out = [outcome.headline]
    if outcome.solution_plain.strip() != "":
        out.append("\n" + outcome.solution_plain)
    if outcome.steps and with_steps:
        out.append("\n步骤：")
        for i, s in enumerate(outcome.steps):
            rule = "（%s）" % s.rule if s.rule != "" else ""
            out.append("\n%d. %s：%s%s" % (i + 1, s.title, s.latex, rule))
    if outcome.verification.strip() != "":
        out.append("\n验根：" + outcome.verification)
    if outcome.warnings:
        out.append("\n注意：" + "；".join(outcome.warnings))
    return math_outcome("".join(out), envelope)


def _raw_to_text(raw: Any) -> str:
    if isinstance(raw, str):
        return raw
    if raw is None:
        return ""
    if isinstance(raw, bool):
        return "true" if raw else "false"
    return str(raw)


def main() -> None:
    raw = sys.stdin.read()
    try:
        args = json.loads(raw) if raw.strip() else {}
    except Exception:
        args = {}
    if not isinstance(args, dict):
        args = {}
    outcome = wrap_math_tool("解方程与不等式", run, args)
    sys.stdout.write(compact_json({
        "ok": not outcome.is_error,
        "output": outcome.text,
        "isError": bool(outcome.is_error),
        "media": [],
        "artifact": outcome.artifact,
    }) + "\n")


if __name__ == "__main__":
    main()
