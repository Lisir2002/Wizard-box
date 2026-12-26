# -*- coding: utf-8 -*-
"""data_chart 容器原生工具包：与 Kotlin MathTools.mathChartTool 逐字段一致。"""
from __future__ import annotations

import json
import math
import sys
from typing import Any, Dict, List, Optional

from math_core import MathFailure, MathText, compact_json, math_envelope, math_outcome, wrap_math_tool
from chart_core import MathChartEngine, ChartSeries


def _java_double_str(v: float) -> str:
    if math.isnan(v):
        return "NaN"
    if math.isinf(v):
        return "Infinity" if v > 0 else "-Infinity"
    neg = math.copysign(1.0, v) < 0
    if v == 0.0:
        return "-0.0" if neg else "0.0"
    s = repr(abs(v)).lower()
    if "e" in s:
        mant, exp_part = s.split("e")
        e = int(exp_part)
    else:
        mant, e = s, 0
    if "." in mant:
        int_part, frac_part = mant.split(".")
    else:
        int_part, frac_part = mant, ""
    digits = int_part + frac_part
    point = len(int_part) + e
    first = 0
    while first < len(digits) - 1 and digits[first] == "0":
        first += 1
    digits = digits[first:]
    point -= first
    exp10 = point - 1
    digits = digits.rstrip("0") or "0"
    if -3 <= exp10 < 7:
        if point <= 0:
            text = "0." + "0" * (-point) + digits
        elif point >= len(digits):
            text = digits + "0" * (point - len(digits)) + ".0"
        else:
            text = digits[:point] + "." + digits[point:]
    else:
        tail = digits[1:] if len(digits) > 1 else "0"
        text = digits[0] + "." + tail + "E" + str(exp10)
    return ("-" if neg else "") + text


def _opt_string(o: Dict[str, Any], key: str, default: str = "") -> str:
    if key not in o:
        return default
    v = o[key]
    if v is None:
        return "null"
    if isinstance(v, bool):
        return "true" if v else "false"
    if isinstance(v, float):
        return _java_double_str(v)
    if isinstance(v, int):
        return str(v)
    if isinstance(v, (dict, list)):
        return compact_json(v)
    return v if isinstance(v, str) else str(v)


def _parse_java_double(s: str) -> float:
    try:
        return float(s.strip())
    except (ValueError, OverflowError):
        return math.nan


def _opt_double_value(v: Any, default: float) -> float:
    if v is None or isinstance(v, bool):
        return default
    if isinstance(v, (int, float)):
        return float(v)
    if isinstance(v, str):
        parsed = _parse_java_double(v)
        return default if math.isnan(parsed) else parsed
    return default


def _opt_double(o: Dict[str, Any], key: str, default: float = math.nan) -> float:
    if key not in o:
        return default
    return _opt_double_value(o[key], default)


def _java_double_to_int(v: float) -> int:
    if math.isnan(v):
        return 0
    if v >= 2147483647:
        return 2147483647
    if v <= -2147483648:
        return -2147483648
    return int(v)


def _opt_int(o: Dict[str, Any], key: str, default: int) -> int:
    if key not in o:
        return default
    v = o[key]
    if v is None or isinstance(v, bool):
        return default
    if isinstance(v, int):
        return v
    if isinstance(v, float):
        if math.isnan(v):
            return default
        return _java_double_to_int(v)
    if isinstance(v, str):
        s = v.strip()
        try:
            return int(s)
        except ValueError:
            parsed = _parse_java_double(s)
            return default if math.isnan(parsed) else _java_double_to_int(parsed)
    return default


def _opt_double_at(arr: List[Any], index: int, default: float = math.nan) -> float:
    if index < 0 or index >= len(arr):
        return default
    return _opt_double_value(arr[index], default)


def _double_list(arr: Optional[List[Any]]) -> List[float]:
    if arr is None:
        return []
    out: List[float] = []
    for i in range(len(arr)):
        v = _opt_double_at(arr, i, math.nan)
        if not math.isfinite(v):
            raise MathFailure("数组第 %d 项不是有效数字。" % (i + 1))
        out.append(v)
    return out


def _opt_json_array(o: Dict[str, Any], key: str) -> Optional[List[Any]]:
    if key not in o:
        return None
    v = o[key]
    return v if isinstance(v, list) else None


def _opt_json_object(o: Dict[str, Any], key: str) -> Optional[Dict[str, Any]]:
    if key not in o:
        return None
    v = o[key]
    return v if isinstance(v, dict) else None


def _opt_json_object_at(arr: List[Any], index: int) -> Optional[Dict[str, Any]]:
    if index < 0 or index >= len(arr):
        return None
    v = arr[index]
    return v if isinstance(v, dict) else None


def _opt_string_at(arr: List[Any], index: int) -> str:
    v = arr[index]
    if v is None:
        return ""
    if isinstance(v, bool):
        return "true" if v else "false"
    if isinstance(v, float):
        return _java_double_str(v)
    if isinstance(v, int):
        return str(v)
    if isinstance(v, (dict, list)):
        return compact_json(v)
    return v if isinstance(v, str) else str(v)


def _string_list(value: Any) -> List[str]:
    if value is None:
        return []
    if isinstance(value, list):
        return [s for s in (_opt_string_at(value, i) for i in range(len(value))) if s.strip() != ""]
    if isinstance(value, str):
        parts: List[str] = []
        cur: List[str] = []
        for ch in value:
            if ch == "," or ch == "，" or ch == "\n":
                parts.append("".join(cur))
                cur = []
            else:
                cur.append(ch)
        parts.append("".join(cur))
        return [p.strip() for p in parts if p.strip() != ""]
    if isinstance(value, bool):
        return ["true" if value else "false"]
    if isinstance(value, (dict, list)):
        return [compact_json(value)]
    return [str(value)]


def _opt_string_list(o: Dict[str, Any], key: str) -> List[str]:
    if key not in o:
        return []
    return _string_list(o[key])


def run(args: Dict[str, Any]):
    kind = _opt_string(args, "kind", "bar").strip().lower()
    title = _opt_string(args, "title").strip()
    categories = _opt_string_list(args, "categories")
    if len(categories) == 0:
        categories = _opt_string_list(args, "labels")
    series: List[ChartSeries] = []
    series_arr = _opt_json_array(args, "series")
    if series_arr is not None:
        for i in range(len(series_arr)):
            o = _opt_json_object_at(series_arr, i)
            if o is None:
                raise MathFailure('series 第 %d 项需要 {"name":...,"values":[...]}。' % (i + 1))
            values_arr = _opt_json_array(o, "values")
            if values_arr is None:
                raise MathFailure("series 第 %d 项缺少 values。" % (i + 1))
            values = _double_list(values_arr)
            series.append(ChartSeries(_opt_string(o, "name", "序列%d" % (i + 1)), values))
    else:
        simple = _opt_json_array(args, "values")
        if simple is None:
            simple = _opt_json_array(args, "data")
        if simple is not None:
            series.append(ChartSeries("数据", _double_list(simple)))
    if len(series) == 0:
        raise MathFailure("需要 series（或 values）数据。")
    result = MathChartEngine.build(
        kind, title, categories, series,
        _opt_string(args, "x_label"), _opt_string(args, "y_label"), _opt_int(args, "bins", 8),
    )
    spec = {
        "type": "chart",
        "kind": result.kind,
        "title": result.title,
        "categories": list(result.categories),
        "series": [{"name": s.name, "values": list(s.values)} for s in result.series],
        "x_label": result.x_label,
        "y_label": result.y_label,
        "insights": list(result.insights),
        "histogram_bin_width": result.histogram_bin_width if result.histogram_bin_width is not None else None,
        "histogram_bins": list(result.histogram_bins),
    }
    data = {
        "kind": result.kind,
        "point_count": len(result.categories),
        "series_count": len(result.series),
    }
    verification = "数据结构检查：%d 个序列 × %d 个分类" % (len(result.series), len(result.categories))
    if result.kind == "pie":
        total = 0.0
        for v in result.series[0].values:
            total += v
        verification += "；各扇区求和 = %s，非负校验通过" % MathText.number(total)
    if result.kind == "histogram":
        freq_total = 0.0
        for v in result.series[0].values:
            freq_total += v
        width = result.histogram_bin_width if result.histogram_bin_width is not None else 0.0
        verification += "；分箱数 = %d，组距 = %s，频数总和 = %s" % (
            len(result.series[0].values), MathText.number(width), MathText.number(freq_total),
        )
    envelope = math_envelope(
        "chart", result.summary, "", data, spec, [], "", result.warnings, verification,
    )
    out = [result.summary]
    if result.insights:
        out.append("\n洞察：" + "；".join(result.insights))
    out.append("\n校验：" + verification)
    return math_outcome("".join(out), envelope)



def _nonfinite_token(v: Any) -> Optional[str]:
    if isinstance(v, bool):
        return None
    if isinstance(v, float) and not math.isfinite(v):
        if math.isnan(v):
            return "NaN"
        return "Infinity" if v > 0 else "-Infinity"
    if isinstance(v, dict):
        for item in v.values():
            found = _nonfinite_token(item)
            if found is not None:
                return found
    elif isinstance(v, list):
        for item in v:
            found = _nonfinite_token(item)
            if found is not None:
                return found
    return None


def _reject_nonfinite(title: str, outcome):
    if outcome.is_error or not outcome.artifact:
        return outcome
    try:
        parsed = json.loads(outcome.artifact)
    except Exception:
        return outcome
    token = _nonfinite_token(parsed)
    if token is None:
        return outcome
    return outcome.__class__("%s 内部错误：Forbidden numeric value: %s" % (title, token), True, "")

def main() -> None:
    raw = sys.stdin.read()
    try:
        args = json.loads(raw) if raw.strip() else {}
    except Exception:
        args = {}
    if not isinstance(args, dict):
        args = {}
    outcome = wrap_math_tool("数据图表", run, args)
    outcome = _reject_nonfinite("数据图表", outcome)
    sys.stdout.write(compact_json({
        "ok": not outcome.is_error,
        "output": outcome.text,
        "isError": bool(outcome.is_error),
        "media": [],
        "artifact": outcome.artifact,
    }) + "\n")


if __name__ == "__main__":
    main()