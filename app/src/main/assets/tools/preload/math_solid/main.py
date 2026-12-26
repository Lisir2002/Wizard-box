# -*- coding: utf-8 -*-
"""math_solid 容器原生工具包：与 Kotlin MathTools.mathSolidTool 逐字段一致。"""
from __future__ import annotations

import json
import math
import sys
from typing import Any, Dict, List, Optional, Tuple

from math_core import (MathFailure, MathStep, MathText, compact_json, math_envelope,
                       math_outcome, wrap_math_tool)
from solid_core import SolidPart, SolidResult, Vec3, MathSolidEngine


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


def _opt_string(args: Dict[str, Any], key: str, default: str = "") -> str:
    if key not in args or args[key] is None:
        return default
    v = args[key]
    if isinstance(v, bool):
        return "true" if v else "false"
    if isinstance(v, float):
        return _java_double_str(v)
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


def _json_object_double_map(raw: Any) -> Dict[str, float]:
    if not isinstance(raw, dict):
        return {}
    out: Dict[str, float] = {}
    for k, v in raw.items():
        d = _opt_double_value(v, math.nan)
        if math.isfinite(d):
            out[str(k)] = d
    return out


def _parse_vec3(arr: Any) -> Vec3:
    if not isinstance(arr, list):
        return Vec3(0.0, 0.0, 0.0)
    a = _double_list(arr)
    return Vec3(a[0] if len(a) > 0 else 0.0,
                a[1] if len(a) > 1 else 0.0,
                a[2] if len(a) > 2 else 0.0)


def _parse_solid_part(o: Dict[str, Any]) -> SolidPart:
    shape = _opt_string(o, "shape").strip()
    if shape == "":
        raise MathFailure("立体/部件需要 shape。")
    params = _json_object_double_map(o.get("params"))
    for k in ("radius", "r", "height", "h", "sides", "n", "r1", "r2", "edge", "a", "slices"):
        if k in o and o[k] is not None and isinstance(o[k], (int, float)) and not isinstance(o[k], bool):
            params[k] = float(o[k])
    polyhedron = _opt_string(o, "polyhedron").strip()
    profile_arr = o.get("profile")
    profile: Optional[List[Tuple[float, float]]] = None
    if isinstance(profile_arr, list):
        profile = []
        for i, item in enumerate(profile_arr):
            if isinstance(item, list):
                profile.append((_opt_double_at(item, 0, math.nan),
                                 _opt_double_at(item, 1, math.nan)))
            elif isinstance(item, dict):
                profile.append((_opt_double_value(item.get("x"), math.nan),
                                 _opt_double_value(item.get("r"), math.nan)))
            else:
                raise MathFailure("profile 第 %d 项应为 [x,r]。" % (i + 1))
    offset = _parse_vec3(o.get("offset"))
    name = _opt_string(o, "name")
    return SolidPart(shape, params, offset, name, profile, polyhedron)


def _metrics_json(metrics: List[Any]) -> List[Dict[str, Any]]:
    return [{"title": m.title, "plain": m.plain, "latex": m.latex} for m in metrics]


def _labels_json(labels: List[Any]) -> List[Dict[str, Any]]:
    out: List[Dict[str, Any]] = []
    for label in labels:
        point = [_args_round(label.point.x, 4), _args_round(label.point.y, 4),
                 _args_round(label.point.z, 4)]
        entry = {"text": label.text, "point": point, "kind": label.kind}
        if label.vertex is not None:
            entry["vertex"] = label.vertex
        else:
            entry["vertex"] = None
        out.append(entry)
    return out


def _aux_labels_json(labels: List[Any]) -> List[Dict[str, Any]]:
    out: List[Dict[str, Any]] = []
    for label in labels:
        out.append({
            "text": label.text,
            "point": [_args_round(label.point.x, 4), _args_round(label.point.y, 4),
                      _args_round(label.point.z, 4)],
            "kind": label.kind,
        })
    return out


def _to_double_or_null(text: str) -> Optional[float]:
    try:
        return float(text)
    except (ValueError, TypeError):
        return None


def solid_outcome(result: SolidResult, headline_override: Optional[str] = None) -> Any:
    spec: Dict[str, Any] = {
        "type": "solid",
        "shape": result.shape,
        "vertices": [
            [_args_round(v.x, 6), _args_round(v.y, 6), _args_round(v.z, 6)]
            for v in result.vertices
        ],
        "faces": [{"indices": f.indices, "kind": f.kind} for f in result.faces],
        "edges": [[e.a, e.b, e.style] for e in result.edges],
        "auxEdges": [[e.a, e.b, e.style] for e in result.aux_edges],
        "labels": _labels_json(result.labels),
        "auxLabels": _aux_labels_json(result.aux_labels),
        "metrics": _metrics_json(result.metrics),
    }
    if result.section is not None:
        spec["section"] = {
            "normal": [result.section.normal.x, result.section.normal.y, result.section.normal.z],
            "point": [result.section.point.x, result.section.point.y, result.section.point.z],
        }
    else:
        spec["section"] = None

    headline = headline_override
    if headline is None:
        non_blank = [m for m in result.metrics if m.plain.strip() != ""]
        headline = "；".join("%s %s" % (m.title, m.plain) for m in result.metrics[:3])
        if headline == "":
            headline = "三维立体场景"

    measurements: Dict[str, str] = {}
    for m in result.metrics:
        if m.plain.strip() != "":
            measurements[m.title] = m.plain
    data: Dict[str, Any] = {"shape": result.shape, "measurements": measurements}

    total_volume = result.volume
    if total_volume is None:
        fallback = next((m for m in result.metrics if m.title.startswith("总体积")), None)
        if fallback is not None:
            total_volume = _to_double_or_null(fallback.plain)
    if total_volume is not None:
        data["volume"] = _args_round(total_volume, 8)

    total_area = result.surface_area
    if total_area is None:
        fallback = next((m for m in result.metrics if m.title.startswith("总表面积")), None)
        if fallback is not None:
            total_area = _to_double_or_null(fallback.plain)
    if total_area is not None:
        data["surface_area"] = _args_round(total_area, 8)

    envelope = math_envelope(
        "solid", headline, "", data, spec, result.steps,
        "立体坐标：z 轴向上，底面中心/球心位于原点；网格为离散近似（曲面 48 等分、球 32×16 网格）。",
        result.warnings, result.verification,
    )

    out: List[str] = ["三维立体（%s）：%s" % (result.shape, headline)]
    if len(result.metrics) > 3:
        out.append("\n其余：" + "；".join(
            "%s %s" % (m.title, m.plain) for m in result.metrics[3:7]))
    if result.steps:
        out.append("\n步骤：" + "；".join("%s %s" % (s.title, s.latex) for s in result.steps))
    if result.verification.strip() != "":
        out.append("\n校验：" + result.verification)
    if result.warnings:
        out.append("\n注意：" + "；".join(result.warnings))
    return math_outcome("".join(out), envelope)


def run(args: Dict[str, Any]):
    engine = MathSolidEngine()
    shape = _opt_string(args, "shape").strip()
    if shape == "":
        raise MathFailure("需要 shape。")
    if shape.lower() == "composite" or shape == "组合体":
        parts_arr = args.get("parts")
        if not isinstance(parts_arr, list):
            raise MathFailure("composite 需要 parts 数组。")
        parts: List[SolidPart] = []
        for i, o in enumerate(parts_arr):
            if not isinstance(o, dict):
                raise MathFailure("parts 第 %d 项需要对象。" % (i + 1))
            parts.append(_parse_solid_part(o))
        result = engine.composite(parts)
    else:
        result = engine.build(_parse_solid_part(args))
    return solid_outcome(result)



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
    outcome = wrap_math_tool("立体几何与三维展示", run, args)
    outcome = _reject_nonfinite("立体几何与三维展示", outcome)
    sys.stdout.write(compact_json({
        "ok": not outcome.is_error,
        "output": outcome.text,
        "isError": bool(outcome.is_error),
        "media": [],
        "artifact": outcome.artifact,
    }) + "\n")


if __name__ == "__main__":
    main()
