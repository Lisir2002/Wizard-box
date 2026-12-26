# -*- coding: utf-8 -*-
"""math_algebra 容器原生工具包：与 Kotlin MathTools.mathAlgebraTool 逐字段一致。"""
from __future__ import annotations

import json
import sys
from typing import Any, Dict, List

from math_core import (
    MathFailure, MathParser, MathStep, MathText, compact_json, math_envelope, math_outcome,
    to_latex, to_plain, wrap_math_tool,
)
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


def run(args: Dict[str, Any]):
    action = _opt_string(args, "action", "simplify").strip().lower()
    text = _opt_string(args, "expression").strip()
    if text == "":
        raise MathFailure("expression 不能为空。")
    variable = _opt_string(args, "variable").strip()
    with_steps = _opt_bool(args, "with_steps", True)
    steps: List[MathStep] = []
    note = ""
    if action == "simplify":
        simplified = MathAlgebraEngine.simplify(text)
        result_expr = simplified
        headline = "化简结果：%s" % to_plain(simplified)
        steps.append(MathStep("原式", to_latex(MathParser.parse(text)), "读取表达式"))
        steps.append(MathStep("化简", to_latex(simplified), "合并同类项、约分与化简"))
    elif action == "expand":
        expanded, expand_steps = MathAlgebraEngine.expand(text)
        result_expr = expanded
        headline = "展开结果：%s" % to_plain(expanded)
        if with_steps:
            steps.extend(expand_steps)
    elif action == "factor":
        outcome = MathAlgebraEngine.factor(text)
        result_expr = outcome.expr
        headline = outcome.latex
        note = outcome.note
        if with_steps:
            steps.extend(outcome.steps)
    elif action == "complete_square":
        v = variable if variable != "" else "x"
        result_expr, cs_steps = MathAlgebraEngine.complete_square(text, v)
        headline = "配方结果：%s" % to_plain(result_expr)
        if with_steps:
            steps.extend(cs_steps)
    elif action == "substitute":
        if variable == "":
            raise MathFailure("substitute 需要 variable 指定被替换的变量。")
        value_text = _opt_string(args, "value").strip()
        if value_text == "":
            raise MathFailure("substitute 需要 value 指定替换表达式。")
        result_expr = MathAlgebraEngine.substitute(text, variable, value_text)
        headline = "代入结果：%s" % to_plain(result_expr)
        steps.append(MathStep("原式", to_latex(MathParser.parse(text)), "读取表达式"))
        steps.append(MathStep("代入 %s = %s" % (variable, value_text), to_latex(result_expr), "表达式替换"))
    else:
        raise MathFailure("不支持的 action：%s。可用 simplify、expand、factor、complete_square、substitute。" % action)

    try:
        verify = MathAlgebraEngine.equivalent(text, to_plain(result_expr))
    except Exception:
        verify = None
    if verify is not None:
        if verify.passed:
            verification = "恒等校验通过：%s" % verify.summary
        else:
            verification = "恒等校验未通过：%s" % verify.summary
            if verify.counterexample is not None:
                verification += "（%s）" % verify.counterexample
    else:
        verification = ""
    plain_result = to_plain(result_expr).replace("+ -", "- ").replace("- +", "- ")
    data: Dict[str, Any] = {
        "action": action,
        "input": text,
        "result": plain_result,
        "result_latex": to_latex(result_expr),
    }
    envelope = math_envelope(
        kind="steps",
        summary=headline,
        latex=to_latex(result_expr),
        data=data,
        steps=steps,
        warnings=[note] if note.strip() != "" else [],
        verification=verification,
        assumptions="有理数域内因式分解；复杂代数扩域因式可能保留为不可约因式。" if action == "factor" else "",
    )
    out = [headline]
    if note.strip() != "":
        out.append("\n说明：%s" % note)
    if steps and with_steps:
        out.append("\n步骤：")
        for i, s in enumerate(steps):
            rule = "（%s）" % s.rule if s.rule != "" else ""
            out.append("\n%d. %s%s：%s" % (i + 1, s.title, rule, s.latex))
    if verification != "":
        out.append("\n校验：%s" % verification)
    return math_outcome("".join(out), envelope)


def main() -> None:
    raw = sys.stdin.read()
    try:
        args = json.loads(raw) if raw.strip() else {}
    except Exception:
        args = {}
    if not isinstance(args, dict):
        args = {}
    outcome = wrap_math_tool("代数化简与变形", run, args)
    sys.stdout.write(compact_json({
        "ok": not outcome.is_error,
        "output": outcome.text,
        "isError": bool(outcome.is_error),
        "media": [],
        "artifact": outcome.artifact,
    }) + "\n")


if __name__ == "__main__":
    main()
