# -*- coding: utf-8 -*-
"""math_geometry2d 容器原生工具包：与 Kotlin MathTools.mathGeometry2dTool 逐字段一致。"""
from __future__ import annotations

import json
import math
import sys
from typing import Any, Dict, List, Optional, Tuple

from math_core import (MathFailure, MathStep, MathText, compact_json, math_envelope,
                        math_outcome, wrap_math_tool)
from geometry2d_core import (GeoMeasure, GeoObject, GeoPoint, Geometry2DResult,
                             Line2D, MathGeometry2DEngine)

Pair = Tuple[float, float]


def _opt_string(args: Dict[str, Any], key: str, default: str = "") -> str:
    if key not in args or args[key] is None:
        return default
    v = args[key]
    if isinstance(v, bool):
        return "true" if v else "false"
    if isinstance(v, (dict, list)):
        return compact_json(v)
    return v if isinstance(v, str) else str(v)


def _opt_double_value(v: Any, default: float = math.nan) -> float:
    if v is None or isinstance(v, bool):
        return default
    if isinstance(v, (int, float)):
        return float(v)
    if isinstance(v, str):
        try:
            return float(v.strip())
        except ValueError:
            return default
    return default


def _opt_double(args: Dict[str, Any], key: str, default: float) -> float:
    if key not in args or args[key] is None:
        return default
    return _opt_double_value(args[key], default)


def _opt_int(args: Dict[str, Any], key: str, default: int) -> int:
    if key not in args or args[key] is None:
        return default
    v = args[key]
    if isinstance(v, bool):
        return default
    if isinstance(v, int):
        return v
    if isinstance(v, float):
        if not math.isfinite(v):
            return default
        return int(math.floor(v)) if v >= 0 else int(math.ceil(v))
    if isinstance(v, str):
        s = v.strip()
        try:
            return int(s)
        except ValueError:
            try:
                return int(float(s))
            except ValueError:
                return default
    return default


def _opt_double_at(arr: List[Any], index: int, default: float = math.nan) -> float:
    if index < 0 or index >= len(arr):
        return default
    return _opt_double_value(arr[index], default)


def _args_round(v: float, digits: int = 8) -> float:
    if not math.isfinite(v):
        return v
    scale = 10.0 ** digits
    scaled = v * scale
    if math.isnan(scaled):
        rounded = 0.0
    elif math.isinf(scaled):
        rounded = 9223372036854775807.0 if scaled > 0 else -9223372036854775808.0
    else:
        rounded = float(math.floor(scaled + 0.5))
        if rounded > 9223372036854775807.0:
            rounded = 9223372036854775807.0
        elif rounded < -9223372036854775808.0:
            rounded = -9223372036854775808.0
    return rounded / scale


def _double_list(arr: List[Any]) -> List[float]:
    out: List[float] = []
    for i in range(len(arr)):
        v = _opt_double_at(arr, i, math.nan)
        if not math.isfinite(v):
            raise MathFailure("数组第 %d 项不是有效数字。" % (i + 1))
        out.append(v)
    return out


def _opt_double_list(args: Dict[str, Any], key: str) -> Optional[List[float]]:
    v = args.get(key)
    if not isinstance(v, list):
        return None
    return _double_list(v)


def _json_object_double_map(raw: Any) -> Dict[str, float]:
    if not isinstance(raw, dict):
        return {}
    out: Dict[str, float] = {}
    for k, v in raw.items():
        d = _opt_double_value(v, math.nan)
        if math.isfinite(d):
            out[str(k)] = d
    return out


def _parse_points(value: Any) -> List[Pair]:
    if not isinstance(value, list):
        raise MathFailure("需要点坐标数组，例如 [[1,2],[3,4]]。")
    out: List[Pair] = []
    for i, item in enumerate(value):
        if isinstance(item, list):
            if len(item) < 2:
                raise MathFailure("第 %d 个点需要两个坐标。" % (i + 1))
            out.append((_opt_double_at(item, 0), _opt_double_at(item, 1)))
        elif isinstance(item, dict):
            out.append((_opt_double_value(item.get("x")), _opt_double_value(item.get("y"))))
        else:
            raise MathFailure("第 %d 个点格式不正确。" % (i + 1))
    return out


def _opt_points(args: Dict[str, Any], key: str) -> Optional[List[Pair]]:
    v = args.get(key)
    if not isinstance(v, list):
        return None
    return _parse_points(v)


def _parse_point_arg(obj: Dict[str, Any], key: str) -> Pair:
    item = obj.get(key)
    if isinstance(item, list):
        if len(item) < 2:
            raise MathFailure("%s 需要 [x,y]。" % key)
        return _opt_double_at(item, 0), _opt_double_at(item, 1)
    if isinstance(item, dict):
        return _opt_double_value(item.get("x")), _opt_double_value(item.get("y"))
    if isinstance(item, str):
        parts = [t.strip() for t in item.split(",")]
        coords: List[float] = []
        for t in parts:
            try:
                coords.append(float(t))
            except ValueError:
                raise MathFailure("%s 格式应为 \"x,y\"。" % key)
        if len(coords) < 2:
            raise MathFailure("%s 需要两个坐标。" % key)
        return coords[0], coords[1]
    raise MathFailure("需要点 %s，例如 [1,2]。" % key)


def _line_from_object(o: Dict[str, Any]) -> Tuple[Optional[List[float]], Optional[List[Pair]]]:
    coeffs_arr = o.get("coefficients")
    if isinstance(coeffs_arr, list):
        return _double_list(coeffs_arr), None
    if "a" in o and "b" in o and "c" in o:
        return [_opt_double_value(o.get("a")), _opt_double_value(o.get("b")), _opt_double_value(o.get("c"))], None
    pts_arr = o.get("points") if isinstance(o.get("points"), list) else o.get("line_points")
    if isinstance(pts_arr, list):
        return None, _parse_points(pts_arr)
    return None, None


def _parse_line_args(args: Dict[str, Any], prefix: str = "") -> Tuple[Optional[List[float]], Optional[List[Pair]]]:
    nested = args.get(prefix if prefix else "line")
    if isinstance(nested, dict):
        c, p = _line_from_object(nested)
        if c is not None or p is not None:
            return c, p
    coeffs = args.get(prefix + "line_coefficients")
    if coeffs is None:
        coeffs = args.get("coefficients")
    if isinstance(coeffs, list):
        return _double_list(coeffs), None
    pts = args.get(prefix + "line_points")
    if pts is None:
        pts = args.get("line_points")
    if isinstance(pts, list):
        return None, _parse_points(pts)
    raise MathFailure("直线需要 line 对象 {\"coefficients\":[a,b,c]} 或 {\"points\":[[x1,y1],[x2,y2]]}。")


def _parse_circle(obj: Optional[Dict[str, Any]], label: str) -> Tuple[float, float, float]:
    if obj is None:
        raise MathFailure("%s 需要圆对象 {cx,cy,r} 或 {center:[x,y], r}。" % label)
    r = _opt_double_value(obj.get("r"), _opt_double_value(obj.get("radius"), math.nan))
    if not math.isfinite(r) or r <= 0:
        raise MathFailure("%s 需要正半径 r。" % label)
    if "cx" in obj and "cy" in obj:
        cx = _opt_double_value(obj.get("cx"))
        cy = _opt_double_value(obj.get("cy"))
    elif isinstance(obj.get("center"), list):
        c = obj["center"]
        cx = _opt_double_at(c, 0)
        cy = _opt_double_at(c, 1)
    else:
        cx = _opt_double_value(obj.get("x"))
        cy = _opt_double_value(obj.get("y"))
    if not math.isfinite(cx) or not math.isfinite(cy):
        raise MathFailure("%s 的圆心坐标无效。" % label)
    return cx, cy, r


def _geo_object_json(o: GeoObject) -> Dict[str, Any]:
    data: Dict[str, Any] = {}
    for k, v in o.data.items():
        data[k] = _args_round(v, 10)
    return {
        "type": o.type,
        "label": o.label,
        "name": o.name,
        "style": o.style,
        "data": data,
        "points": [{"x": p.x, "y": p.y, "label": p.label, "role": p.role} for p in o.points],
    }


def _geo_outcome(result: Geometry2DResult, headline_override: Optional[str] = None):
    spec = {
        "type": "geometry2d",
        "view": result.view,
        "equation": result.equation_latex,
        "objects": [_geo_object_json(o) for o in result.objects],
        "measurements": [{"title": m.title, "plain": m.plain, "latex": m.latex}
                         for m in result.measurements],
    }
    nonblank = [m for m in result.measurements if m.plain.strip() != ""]
    summary = headline_override or "；".join(
        "%s %s" % (m.title, m.plain) for m in nonblank[:3]) or "二维几何场景"
    data = {"measurements": {m.title: m.plain for m in result.measurements if m.plain.strip() != ""}}
    envelope = math_envelope("geometry2d", summary, result.equation_latex, data, spec,
                             result.steps, "", result.warnings, result.verification)
    out: List[str] = [summary]
    if len(result.measurements) > 3:
        out.append("\n其余：" + "；".join(
            "%s %s" % (m.title, m.plain) for m in result.measurements[3:8]))
    if result.steps:
        out.append("\n步骤：" + "；".join("%s %s" % (s.title, s.latex) for s in result.steps))
    if result.verification.strip() != "":
        out.append("\n校验：" + result.verification)
    if result.warnings:
        out.append("\n注意：" + "；".join(result.warnings))
    return math_outcome("".join(out), envelope)


def _first_plain(measures: List[GeoMeasure], title: str) -> str:
    for m in measures:
        if m.title == title:
            return m.plain
    return ""


def run(args: Dict[str, Any]):
    action = _opt_string(args, "action").strip().lower()
    if action == "triangle":
        pts = _opt_points(args, "points")
        if pts is None:
            sides = _opt_double_list(args, "sides")
            if sides is not None and len(sides) == 3:
                a, b, c = sides[0], sides[1], sides[2]
                if a <= 0 or b <= 0 or c <= 0 or a + b <= c or a + c <= b or b + c <= a:
                    raise MathFailure("三边长度不满足三角形不等式或存在非正边。")
                A = (0.0, 0.0)
                B = (c, 0.0)
                x = (b * b + c * c - a * a) / (2 * c)
                y = math.sqrt(max(0.0, b * b - x * x))
                pts = [A, B, (x, y)]
            else:
                raise MathFailure("triangle 需要 points（3 个点）或 sides（3 条边长）。")
        if len(pts) != 3:
            raise MathFailure("triangle 的 points 必须恰好 3 个点。")
        result = MathGeometry2DEngine.triangle(pts)
        area = _first_plain(result.measurements, "面积")
        peri = _first_plain(result.measurements, "周长")
        r = _first_plain(result.measurements, "外接圆半径 R")
        headline = "△ABC：面积 %s，周长 %s，外接圆半径 R=%s（含外心、内心、垂心、重心与内外接圆）" % (area, peri, r)
        return _geo_outcome(result, headline)
    if action == "conic":
        kind = _opt_string(args, "kind").strip()
        if kind == "":
            kind = _opt_string(args, "type").strip()
        params = _json_object_double_map(args.get("params"))
        result = MathGeometry2DEngine.conic(kind, params)
        eq_measure = "；".join(
            "%s %s" % (m.title, m.plain) for m in result.measurements if m.plain.strip() != "")
        first_name = result.objects[0].name if result.objects else kind
        headline = "圆锥曲线 %s：%s" % (first_name or kind, eq_measure)
        return _geo_outcome(result, headline)
    if action == "line_conic":
        coeffs, pts = _parse_line_args(args)
        kind = _opt_string(args, "kind").strip() or None
        params = _json_object_double_map(args.get("params"))
        quad = _opt_double_list(args, "quadratic")
        result = MathGeometry2DEngine.line_conic(coeffs, pts, kind, params, quad)
        count = _first_plain(result.measurements, "交点个数")
        pts_text = "；".join(
            "%s %s" % (m.title, m.plain) for m in result.measurements
            if m.title.startswith("交点") or m.title == "切点")
        headline = "直线与圆锥曲线：%s%s" % (count, ("；" + pts_text) if pts_text.strip() != "" else "")
        return _geo_outcome(result, headline)
    if action == "line_line":
        l1 = None
        if isinstance(args.get("line1"), dict):
            l1 = _line_from_object(args["line1"])
        if l1 is None:
            l1 = _line_from_object(args)
        l2 = None
        if isinstance(args.get("line2"), dict):
            l2 = _line_from_object(args["line2"])
        if l2 is None:
            raise MathFailure("line_line 需要 line2 对象。")
        line1 = MathGeometry2DEngine.build_line(l1[0], l1[1])
        line2 = MathGeometry2DEngine.build_line(l2[0], l2[1])
        result = MathGeometry2DEngine.line_line(line1, line2)
        headline = "两直线：" + "；".join("%s %s" % (m.title, m.plain) for m in result.measurements)
        return _geo_outcome(result, headline)
    if action == "circle_circle":
        c1 = _parse_circle(args.get("circle1"), "circle1")
        c2 = _parse_circle(args.get("circle2"), "circle2")
        result = MathGeometry2DEngine.circle_circle(c1, c2)
        headline = "两圆：" + "；".join(
            "%s %s" % (m.title, m.plain) for m in result.measurements[:3])
        return _geo_outcome(result, headline)
    if action == "tangent":
        kind = _opt_string(args, "kind").strip() or None
        params = _json_object_double_map(args.get("params"))
        quad = _opt_double_list(args, "quadratic")
        point = _parse_point_arg(args, "point")
        mode = _opt_string(args, "mode", "at").strip().lower()
        result = MathGeometry2DEngine.tangent(kind, params, quad, point, mode)
        headline = "切线：" + "；".join("%s %s" % (m.title, m.plain) for m in result.measurements)
        return _geo_outcome(result, headline)
    if action == "polygon":
        regular_n = _opt_int(args, "regular_n", -1) if "regular_n" in args and args["regular_n"] is not None else None
        points = _opt_points(args, "points")
        center_raw = _opt_double_list(args, "center")
        if center_raw is not None:
            if len(center_raw) < 2:
                raise MathFailure("center 需要 [x,y]。")
            center: Pair = (center_raw[0], center_raw[1])
        else:
            center = (0.0, 0.0)
        radius = _opt_double(args, "radius", math.nan) if "radius" in args and args["radius"] is not None else None
        if radius is not None and not math.isfinite(radius):
            radius = None
        result = MathGeometry2DEngine.polygon(points, regular_n, center, radius,
                                              _opt_double(args, "rotation_deg", 0.0))
        headline = "多边形：周长 %s，面积 %s，%s" % (
            _first_plain(result.measurements, "周长"), _first_plain(result.measurements, "面积"),
            _first_plain(result.measurements, "凸性"))
        return _geo_outcome(result, headline)
    if action == "transform":
        pts = _opt_points(args, "points")
        if pts is None:
            raise MathFailure("transform 需要 points。")
        op = _opt_string(args, "operation").strip().lower()
        center_raw = _opt_double_list(args, "center")
        if center_raw is not None and len(center_raw) >= 2:
            center: Pair = (center_raw[0], center_raw[1])
        else:
            center = (0.0, 0.0)
        translate = _opt_double_list(args, "translate")
        dx = translate[0] if translate is not None else _opt_double(args, "dx", 0.0)
        dy = translate[1] if translate is not None else _opt_double(args, "dy", 0.0)
        line_obj = args.get("line")
        line_coeffs: Optional[List[float]] = None
        if isinstance(line_obj, dict):
            line_coeffs = _line_from_object(line_obj)[0]
        if line_coeffs is None:
            raw = args.get("line_coefficients")
            if isinstance(raw, list):
                line_coeffs = _double_list(raw)
        result = MathGeometry2DEngine.transform(
            pts, op,
            angle_deg=_opt_double(args, "angle_deg", 0.0),
            scale_x=_opt_double(args, "scale_x", 1.0),
            scale_y=_opt_double(args, "scale_y", 1.0),
            around=center, line_coefficients=line_coeffs, dx=dx, dy=dy)
        measures_text = "；".join("%s %s" % (m.title, m.plain) for m in result.measurements)
        headline = "平面变换（%s）：%s" % (op, measures_text or "已生成像点")
        return _geo_outcome(result, headline)
    raise MathFailure("不支持的 action：%s。可用 triangle、conic、line_conic、line_line、circle_circle、tangent、polygon、transform。" % action)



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
    outcome = wrap_math_tool("平面几何与圆锥曲线", run, args)
    outcome = _reject_nonfinite("平面几何与圆锥曲线", outcome)
    sys.stdout.write(compact_json({
        "ok": not outcome.is_error,
        "output": outcome.text,
        "isError": bool(outcome.is_error),
        "media": [],
        "artifact": outcome.artifact,
    }) + "\n")


if __name__ == "__main__":
    main()
