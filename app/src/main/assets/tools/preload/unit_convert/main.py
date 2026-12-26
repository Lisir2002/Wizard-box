# -*- coding: utf-8 -*-
"""unit_convert 容器原生工具包：与 Kotlin MathTools.mathUnitTool 逐字段一致。"""
from __future__ import annotations

import json
import math
import sys
from typing import Any, Dict

from math_core import MathFailure, MathText, compact_json, math_envelope, math_outcome, wrap_math_tool
from unit_core import MathUnitEngine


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


def _opt_int(args: Dict[str, Any], key: str, default: int) -> int:
    if key not in args or args[key] is None:
        return default
    v = args[key]
    if isinstance(v, bool):
        return default
    if isinstance(v, (int, float)):
        try:
            return int(v)
        except (ValueError, OverflowError):
            return default
    if isinstance(v, str):
        try:
            return int(v.strip())
        except ValueError:
            try:
                return int(float(v.strip()))
            except (ValueError, OverflowError):
                return default
    return default


def run(args: Dict[str, Any]):
    action = _opt_string(args, "action", "convert").strip().lower()
    if action == "list":
        category = _opt_string(args, "category").strip().lower()
        category_names = MathUnitEngine.category_names()
        all_cats = MathUnitEngine.categories()
        if category == "":
            selected = all_cats
        else:
            selected = [it for it in all_cats if it[0] == category or category_names.get(it[0]) == category or category in it[0]]
        if not selected:
            available = "、".join("%s(%s)" % (category_names.get(cat, cat), cat) for cat, _ in all_cats)
            raise MathFailure("没有分类「%s」，可用：%s" % (category, available))
        data: Dict[str, Any] = {}
        text = "单位分类（共 %d 类）：" % len(selected)
        for cat, units in selected:
            cn = category_names.get(cat, cat)
            data[cat] = list(units)
            text += "\n【%s】%s" % (cn, "、".join(units))
        envelope = math_envelope(
            "value", "列出 %d 个单位分类" % len(selected), "", data, None,
            [], "", [], "直接读取内置换算表。",
        )
        return math_outcome(text, envelope)
    if action != "convert":
        raise MathFailure("action 只能是 convert 或 list。")
    value = _opt_double(args, "value", math.nan)
    if not math.isfinite(value):
        raise MathFailure("convert 需要有限数值 value。")
    from_unit = _opt_string(args, "from").strip()
    if from_unit == "":
        raise MathFailure("convert 需要 from 单位。")
    to_unit = _opt_string(args, "to").strip()
    if to_unit == "":
        raise MathFailure("convert 需要 to 单位。")
    digits = max(2, min(12, _opt_int(args, "digits", 10)))
    result = MathUnitEngine.convert(value, from_unit, to_unit, digits)
    try:
        parsed = float(result.formatted)
    except (ValueError, OverflowError):
        parsed = None
    reverse_check = None
    if parsed is not None:
        try:
            back = MathUnitEngine.convert(parsed, to_unit, from_unit, digits + 2)
            back_value = float(back.formatted)
            reverse_check = abs(back_value - value) / max(1.0, abs(value))
        except Exception:
            reverse_check = None
    if reverse_check is not None and math.isfinite(reverse_check):
        verification = "正向换算：%s；反向换算回原值的相对误差 = %s%s" % (
            result.formula, MathText.number(reverse_check),
            "（一致）" if reverse_check < 1e-8 else "（请检查精度）",
        )
    else:
        verification = "正向换算：%s；反向换算未能验证。" % result.formula
    data = {
        "category": result.category,
        "formatted": result.formatted,
        "from": from_unit,
        "to": to_unit,
        "input": value,
        "formula": result.formula,
    }
    envelope = math_envelope(
        "value",
        result.value_text,
        result.formula,
        data,
        None,
        result.steps,
        "温度为仿射换算，零点不同" if result.category == "temperature" else "",
        result.notes,
        verification,
    )
    out = result.value_text
    out += "\n换算因子：" + result.formula
    out += "\n步骤：" + "；".join(s.title + " → " + s.latex for s in result.steps)
    if result.notes:
        out += "\n说明：" + "；".join(result.notes)
    out += "\n校验：" + verification
    return math_outcome(out, envelope)


def main() -> None:
    raw = sys.stdin.read()
    try:
        args = json.loads(raw) if raw.strip() else {}
    except Exception:
        args = {}
    if not isinstance(args, dict):
        args = {}
    outcome = wrap_math_tool("单位换算", run, args)
    sys.stdout.write(compact_json({
        "ok": not outcome.is_error,
        "output": outcome.text,
        "isError": bool(outcome.is_error),
        "media": [],
        "artifact": outcome.artifact,
    }) + "\n")


if __name__ == "__main__":
    main()
