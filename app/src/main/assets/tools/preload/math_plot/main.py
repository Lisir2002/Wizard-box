# -*- coding: utf-8 -*-
"""math_plot 容器原生工具包：与 Kotlin MathTools.mathPlotTool 逐字段一致。"""
from __future__ import annotations

import json
import math
import sys
from typing import Any, Dict, List, Optional, Tuple

from math_core import MathFailure, MathParser, MathText, compact_json, math_envelope, math_outcome, to_latex, wrap_math_tool
from plot_chart_core import MathPlotEngine, PlotCurve, PlotSlider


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


def _opt_bool(o: Dict[str, Any], key: str, default: bool) -> bool:
    if key not in o:
        return default
    v = o[key]
    if isinstance(v, bool):
        return v
    if isinstance(v, str):
        low = v.lower()
        if low == "true":
            return True
        if low == "false":
            return False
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


def _coerce_in(v: float, low: float, high: float) -> float:
    if low > high:
        raise ValueError("Cannot coerce value to an empty range: maximum %s is less than minimum %s." % (high, low))
    if v < low:
        return low
    if v > high:
        return high
    return v


def _is_blank(s: str) -> bool:
    return s.strip() == ""


def _parse_plot_object(o: Dict[str, Any]) -> List[PlotCurve]:
    kind = _opt_string(o, "kind", "explicit").strip().lower()
    label = _opt_string(o, "label")
    range_arr = _opt_json_array(o, "range")
    if kind == "explicit":
        expr = _opt_string(o, "expr").strip()
        if expr == "":
            raise MathFailure("plot explicit 曲线需要 expr。")
        if range_arr is not None:
            rng: Optional[List[float]] = _double_list(range_arr)
        elif "x_min" in o and "x_max" in o:
            rng = [_opt_double(o, "x_min", math.nan), _opt_double(o, "x_max", math.nan)]
        else:
            rng = None
        var_name = _opt_string(o, "var", "x")
        if _is_blank(var_name):
            var_name = "x"
        return [PlotCurve("explicit", expr=expr, var_name=var_name, label=label, range=rng, color=_opt_int(o, "color", 0))]
    if kind == "parametric":
        x_expr = _opt_string(o, "x_expr", _opt_string(o, "x")).strip()
        y_expr = _opt_string(o, "y_expr", _opt_string(o, "y")).strip()
        var_name = _opt_string(o, "var", "t")
        if _is_blank(var_name):
            var_name = "t"
        rng = _double_list(range_arr) if range_arr is not None else [
            _opt_double(o, "t_min", 0.0), _opt_double(o, "t_max", 2 * math.pi),
        ]
        return [PlotCurve("parametric", x_expr=x_expr, y_expr=y_expr, var_name=var_name, label=label,
                          range=rng, color=_opt_int(o, "color", 0))]
    if kind == "polar":
        expr = _opt_string(o, "r").strip()
        var_name = _opt_string(o, "var", "theta")
        if _is_blank(var_name):
            var_name = "theta"
        rng = _double_list(range_arr) if range_arr is not None else [
            _opt_double(o, "theta_min", 0.0), _opt_double(o, "theta_max", 2 * math.pi),
        ]
        return [PlotCurve("polar", expr=expr, var_name=var_name, label=label, range=rng,
                          color=_opt_int(o, "color", 0))]
    if kind == "implicit":
        return [PlotCurve("implicit", expr=_opt_string(o, "expr").strip(), label=label,
                          color=_opt_int(o, "color", 0))]
    if kind == "inequality":
        return [PlotCurve("inequality", expr=_opt_string(o, "expr").strip(), label=label,
                          color=_opt_int(o, "color", 0))]
    raise MathFailure("plot 曲线 kind 需为 explicit、parametric、polar、implicit 或 inequality。")


def run(args: Dict[str, Any]):
    curves: List[PlotCurve] = []
    color = 0

    def next_color() -> int:
        nonlocal color
        c = color
        color += 1
        return c

    expressions = _opt_json_array(args, "expressions")
    if expressions is not None:
        for i in range(len(expressions)):
            item = expressions[i]
            if isinstance(item, dict):
                for c in _parse_plot_object(item):
                    c.color = next_color()
                    curves.append(c)
            elif isinstance(item, str):
                if not _is_blank(item):
                    trimmed = item.strip()
                    curves.append(PlotCurve("explicit", expr=trimmed, var_name="x", label="y=" + trimmed,
                                            color=next_color()))
            else:
                raise MathFailure("expressions 第 %d 项格式不正确。" % (i + 1))
    parametric = _opt_json_array(args, "parametric")
    if parametric is not None:
        for i in range(len(parametric)):
            o = _opt_json_object_at(parametric, i)
            if o is None:
                raise MathFailure("parametric 第 %d 项需要对象。" % (i + 1))
            o = dict(o)
            if "kind" not in o:
                o["kind"] = "parametric"
            for c in _parse_plot_object(o):
                c.color = next_color()
                curves.append(c)
    polar = _opt_json_array(args, "polar")
    if polar is not None:
        for i in range(len(polar)):
            o = _opt_json_object_at(polar, i)
            if o is None:
                raise MathFailure("polar 第 %d 项需要对象。" % (i + 1))
            o = dict(o)
            if "kind" not in o:
                o["kind"] = "polar"
            for c in _parse_plot_object(o):
                c.color = next_color()
                curves.append(c)
    for eq in _opt_string_list(args, "implicit"):
        curves.append(PlotCurve("implicit", expr=eq, label=eq, color=next_color()))
    for rel in _opt_string_list(args, "inequalities"):
        curves.append(PlotCurve("inequality", expr=rel, label=rel, color=next_color()))
    if len(curves) == 0:
        raise MathFailure("至少需要一条曲线：请提供 expressions、parametric、polar、implicit 或 inequalities 之一。")

    params: Dict[str, float] = {}
    slider_arr = _opt_json_array(args, "sliders")
    sliders: List[PlotSlider] = []
    args_params = _opt_json_object(args, "params")
    if slider_arr is not None:
        for i in range(len(slider_arr)):
            o = _opt_json_object_at(slider_arr, i)
            if o is None:
                continue
            name = _opt_string(o, "name").strip()
            if name == "":
                raise MathFailure("sliders 第 %d 项缺少 name。" % (i + 1))
            min_v = _opt_double(o, "min", -5.0)
            max_v = _opt_double(o, "max", 5.0)
            if max_v <= min_v:
                raise MathFailure("slider %s 需要 max > min。" % name)
            if name in params:
                default_value = params[name]
            elif args_params is not None:
                default_value = _opt_double(args_params, name, (min_v + max_v) / 2)
            else:
                default_value = 1.0
            value = _coerce_in(_opt_double(o, "value", default_value), min_v, max_v)
            sliders.append(PlotSlider(name, min_v, max_v, value))
            params[name] = value
    if args_params is not None:
        for k in args_params.keys():
            params[k] = _opt_double(args_params, k, math.nan)
    for s in sliders:
        params[s.name] = s.value

    view: Optional[List[float]] = None
    view_arr = _opt_json_array(args, "view")
    if view_arr is not None:
        v = _double_list(view_arr)
        if len(v) != 4:
            raise MathFailure("view 需要 [x_min,x_max,y_min,y_max] 四个数。")
        view = v

    tangent_requests: List[Tuple[int, float]] = []
    tangents_arr = _opt_json_array(args, "tangents")
    if tangents_arr is not None:
        for i in range(len(tangents_arr)):
            o = _opt_json_object_at(tangents_arr, i)
            if o is None:
                raise MathFailure("tangents 第 %d 项需要对象。" % (i + 1))
            x = _opt_double(o, "x", math.nan)
            if not math.isfinite(x):
                raise MathFailure("tangents 第 %d 项需要 x。" % (i + 1))
            tangent_requests.append((_opt_int(o, "curve_index", 0), x))

    shading_requests: List[Tuple[int, float, float]] = []
    shading_arr = _opt_json_array(args, "shading")
    if shading_arr is not None:
        for i in range(len(shading_arr)):
            o = _opt_json_object_at(shading_arr, i)
            if o is None:
                raise MathFailure("shading 第 %d 项需要对象。" % (i + 1))
            a = _opt_double(o, "a", math.nan)
            b = _opt_double(o, "b", math.nan)
            if not math.isfinite(a) or not math.isfinite(b):
                raise MathFailure("shading 第 %d 项需要 a 与 b。" % (i + 1))
            shading_requests.append((_opt_int(o, "curve_index", 0), a, b))

    result = MathPlotEngine.build(
        title=_opt_string(args, "title"),
        curves_input=curves,
        requested_view=view,
        params=params,
        sliders=sliders,
        tangent_requests=tangent_requests,
        shading_requests=shading_requests,
        compute_features=_opt_bool(args, "features", True),
    )
    spec = {
        "type": "plot",
        "title": result.title,
        "view": list(result.view),
        "params": dict(result.params),
        "sliders": [
            {"name": s.name, "min": s.min, "max": s.max, "value": s.value} for s in result.sliders
        ],
        "curves": [
            {
                "kind": c.kind, "expr": c.expr, "x_expr": c.x_expr, "y_expr": c.y_expr,
                "var": c.var_name, "label": c.label, "color": c.color,
                "range": list(c.range) if c.range is not None else None,
            }
            for c in result.curves
        ],
        "features": [
            {"x": f.x, "y": f.y, "label": f.label, "kind": f.kind} for f in result.features
        ],
        "tangents": [
            {"curve_index": t.curve_index, "x": t.x, "y": t.y, "slope": t.slope} for t in result.tangents
        ],
        "shading": [
            {"curve_index": s.curve_index, "a": s.a, "b": s.b, "area": s.area} for s in result.shading
        ],
    }
    latex_parts: List[str] = []
    for c in result.curves:
        if c.kind == "explicit":
            try:
                rendered = to_latex(MathParser.parse(c.expr))
            except Exception:
                rendered = c.expr
            latex_parts.append("y = " + rendered)
        elif c.kind == "parametric":
            latex_parts.append("\\begin{cases}x=%s\\\\ y=%s\\end{cases}" % (c.x_expr, c.y_expr))
        elif c.kind == "polar":
            latex_parts.append("r = " + c.expr)
        else:
            latex_parts.append(c.expr)
    latex_list = ",\\quad ".join(latex_parts)
    data = {"curves": len(result.curves), "features": len(result.features), "view": list(result.view)}
    verification = "已采样 %d 条曲线并生成 %d 个特征点" % (len(result.curves), len(result.features))
    if result.tangents:
        verification += "、%d 条切线" % len(result.tangents)
    if result.shading:
        verification += "、%d 块积分阴影" % len(result.shading)
    verification += "；特征点与阴影面积由数值方法求得，与全屏画布共享同一求值器。"
    envelope = math_envelope(
        "plot", result.summary, latex_list, data, spec, [],
        "三角函数使用弧度制；隐函数/不等式为数值网格绘制。", result.warnings, verification,
    )
    out = ["已生成可交互函数图象：" + result.summary]
    out.append("\n视窗：x∈[%s, %s]，y∈[%s, %s]" % (
        MathText.number(result.view[0]), MathText.number(result.view[1]),
        MathText.number(result.view[2]), MathText.number(result.view[3]),
    ))
    if result.features:
        out.append("\n特征点：" + "；".join(f.label for f in result.features[:8]))
    if result.tangents:
        out.append("\n切线：" + "；".join(
            "x=%s 处斜率 %s" % (MathText.number(t.x), MathText.number(t.slope)) for t in result.tangents
        ))
    if result.shading:
        out.append("\n积分阴影：" + "；".join(
            "∫[%s,%s] f dx = %s" % (MathText.number(s.a), MathText.number(s.b), MathText.number(s.area))
            for s in result.shading
        ))
    if result.warnings:
        out.append("\n注意：" + "；".join(result.warnings))
    return math_outcome("".join(out), envelope)


def _opt_json_object_at(arr: List[Any], index: int) -> Optional[Dict[str, Any]]:
    if index < 0 or index >= len(arr):
        return None
    v = arr[index]
    return v if isinstance(v, dict) else None


def _main_entry(args: Dict[str, Any]):
    return run(args)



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
    outcome = wrap_math_tool("函数与区域绘图", _main_entry, args)
    outcome = _reject_nonfinite("函数与区域绘图", outcome)
    sys.stdout.write(compact_json({
        "ok": not outcome.is_error,
        "output": outcome.text,
        "isError": bool(outcome.is_error),
        "media": [],
        "artifact": outcome.artifact,
    }) + "\n")


if __name__ == "__main__":
    main()