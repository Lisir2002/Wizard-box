# -*- coding: utf-8 -*-
"""MathPlotChart.kt 的 MathPlotEngine / MathChartEngine 完整移植（Python 3 标准库）。

数值计算顺序、阈值、舍入与错误文案与 Kotlin 源码逐项对齐；仅依赖标准库与包内
math_core / calculus_core / linear_stats_core，不跨预置包引用。
"""
from __future__ import annotations

import math
from dataclasses import dataclass, field
from typing import Any, Callable, Dict, List, Optional, Sequence, Tuple

from math_core import (
    Add, Expr, MathFailure, MathParser, MathText, Neg, eval_safe, simplify, to_latex, variables,
)
from calculus_core import differentiate
from linear_stats_core import MathStatsEngine


def _kmin(a: float, b: float) -> float:
    # Java Math.min 语义（NaN 传播、带符号零）
    if math.isnan(a) or math.isnan(b):
        return math.nan
    if a == 0.0 and b == 0.0:
        return a if math.copysign(1.0, a) < 0 else b
    return a if a < b else b


def _kmax(a: float, b: float) -> float:
    # Java Math.max 语义（NaN 传播、带符号零）
    if math.isnan(a) or math.isnan(b):
        return math.nan
    if a == 0.0 and b == 0.0:
        return b if math.copysign(1.0, b) < 0 else a
    return a if a > b else b


def _java_round_long(v: float) -> int:
    if math.isnan(v):
        return 0
    if v >= 9223372036854775807.0:
        return 9223372036854775807
    if v <= -9223372036854775808.0:
        return -9223372036854775808
    return int(math.floor(v + 0.5))


def _round_to(v: float, digits: int) -> float:
    scale = 10.0 ** digits
    return float(_java_round_long(v * scale)) / scale


def _get_or_none(values: Optional[Sequence[float]], index: int) -> Optional[float]:
    if values is None or index < 0 or index >= len(values):
        return None
    return values[index]


@dataclass
class PlotSegment:
    expr: str
    from_x: float
    to: float


@dataclass
class PlotCurve:
    kind: str
    expr: str = ""
    x_expr: str = ""
    y_expr: str = ""
    var_name: str = "x"
    label: str = ""
    color: int = 0
    range: Optional[List[float]] = None
    segments: List[PlotSegment] = field(default_factory=list)


@dataclass
class PlotSlider:
    name: str
    min: float
    max: float
    value: float


@dataclass
class PlotFeature:
    x: float
    y: float
    label: str
    kind: str


@dataclass
class PlotShading:
    curve_index: int
    a: float
    b: float
    area: float


@dataclass
class PlotTangent:
    curve_index: int
    x: float
    y: float
    slope: float


@dataclass
class PlotResult:
    title: str
    curves: List[PlotCurve]
    view: List[float]
    params: Dict[str, float]
    sliders: List[PlotSlider]
    features: List[PlotFeature]
    shading: List[PlotShading]
    tangents: List[PlotTangent]
    warnings: List[str]
    summary: str


@dataclass
class ChartSeries:
    name: str
    values: List[float]


@dataclass
class ChartResult:
    kind: str
    title: str
    categories: List[str]
    series: List[ChartSeries]
    x_label: str
    y_label: str
    summary: str
    insights: List[str]
    warnings: List[str]
    histogram_bin_width: Optional[float] = None
    histogram_bins: List[float] = field(default_factory=list)


class MathPlotEngine:
    @staticmethod
    def _expr_with_params(text: str, variable: str, params: Dict[str, float]) -> Expr:
        expr = MathParser.parse(text)
        allowed = set(params.keys())
        allowed.add(variable)
        missing = [v for v in variables(expr) if v not in allowed]
        if missing:
            raise MathFailure(
                "表达式 %s 中使用了未提供数值的变量：%s。请通过 params 提供参数值。"
                % (text[:40], ", ".join(missing))
            )
        return expr

    @staticmethod
    def _eval_with_params(expr: Expr, variable: str, x: float, params: Dict[str, float]) -> Optional[float]:
        env = dict(params)
        env[variable] = x
        return eval_safe(expr, env)

    @staticmethod
    def _make_evaluator(expr: Expr, variable: str, params: Dict[str, float]) -> Callable[[float], Optional[float]]:
        # 优化：复用同一个 env 字典，避免每个采样点重复复制参数表；语义与逐次复制一致。
        env = dict(params)

        def evaluate(x: float) -> Optional[float]:
            env[variable] = x
            return eval_safe(expr, env)

        return evaluate

    @staticmethod
    def _relation_difference_with_params(text: str, params: Dict[str, float]) -> Tuple[Expr, str]:
        relation = MathText.relation(text)
        if relation.op != "=":
            raise MathFailure("隐函数/不等式边界需要等式；不等式请放在 inequalities 列表中。")
        diff = simplify(Add([relation.lhs, Neg(relation.rhs)]))
        vars_list = [v for v in variables(diff) if v not in params]
        if len(vars_list) != 2:
            raise MathFailure("隐函数方程应恰含两个变量（x、y），当前变量：%s。" % ", ".join(vars_list))
        return diff, ",".join(sorted(vars_list))

    @staticmethod
    def _rel_eval_relation(relation: Any, x: float, y: float,
                           env: Dict[str, float]) -> bool:
        env["x"] = x
        env["y"] = y
        left = eval_safe(relation.lhs, env)
        right = eval_safe(relation.rhs, env)
        if left is None or right is None:
            return False
        op = relation.op
        if op == "=":
            return abs(left - right) < 1e-7 * _kmax(1.0, abs(left) + abs(right))
        if op == "<":
            return left < right
        if op == ">":
            return left > right
        if op == "<=":
            return left <= right + 1e-10
        if op == ">=":
            return left >= right - 1e-10
        if op == "!=":
            return abs(left - right) > 1e-9
        return False

    @staticmethod
    def _rel_eval_with_params(text: str, x: float, y: float, params: Dict[str, float]) -> bool:
        relation = MathText.relation(text)
        env = dict(params)
        return MathPlotEngine._rel_eval_relation(relation, x, y, env)

    @staticmethod
    def _add_root(roots: List[float], x: float, min_v: float, max_v: float) -> None:
        if x < min_v - 1e-6 or x > max_v + 1e-6:
            return
        for existing in roots:
            if abs(existing - x) < 1e-4 * _kmax(1.0, abs(x)):
                return
        roots.append(x)

    @staticmethod
    def _scan_roots(evaluate: Callable[[float], Optional[float]], min_v: float, max_v: float,
                    samples: int = 1200) -> List[float]:
        roots: List[float] = []
        prev_x = min_v
        prev_y = evaluate(min_v)
        span = max_v - min_v
        for i in range(1, samples + 1):
            x = min_v + span * i / samples
            y = evaluate(x)
            if prev_y is not None and y is not None:
                if abs(prev_y) < 1e-9:
                    MathPlotEngine._add_root(roots, prev_x, min_v, max_v)
                elif prev_y * y < 0 and abs(prev_y) < 1e6 and abs(y) < 1e6:
                    a = prev_x
                    b = x
                    fa = prev_y
                    for _ in range(70):
                        mid = (a + b) / 2
                        fm = evaluate(mid)
                        if fm is None:
                            break
                        if abs(fm) < 1e-12:
                            a = mid
                            b = mid
                            break
                        if fa * fm <= 0:
                            b = mid
                        else:
                            a = mid
                            fa = fm
                    MathPlotEngine._add_root(roots, (a + b) / 2, min_v, max_v)
            prev_x = x
            prev_y = y
        return roots

    @staticmethod
    def sample_explicit(curve: PlotCurve, view: Sequence[float], params: Dict[str, float],
                        samples: int = 900) -> List[List[Tuple[float, float]]]:
        if curve.kind != "explicit":
            return []
        expr = MathPlotEngine._expr_with_params(curve.expr, curve.var_name, params)
        first = _get_or_none(curve.range, 0)
        second = _get_or_none(curve.range, 1)
        x_min = (first if not (first < view[0]) else view[0]) if first is not None else view[0]
        x_max = (second if not (second > view[1]) else view[1]) if second is not None else view[1]
        if x_max <= x_min:
            return []
        evaluate = MathPlotEngine._make_evaluator(expr, curve.var_name, params)
        per = samples
        pieces: List[List[Tuple[float, float]]] = []
        current: List[Tuple[float, float]] = []
        prev_y: Optional[float] = None
        prev_x = x_min
        span = x_max - x_min
        jump_limit = _kmax(50.0, 8.0 * (view[3] - view[2]))

        def flush() -> None:
            nonlocal current
            if len(current) >= 2:
                pieces.append(current)
            current = []

        for i in range(0, per + 1):
            x = x_min + span * i / per
            y = evaluate(x)
            if y is None or not math.isfinite(y) or abs(y) > 1e7:
                flush()
                prev_y = None
                prev_x = x
                continue
            if prev_y is not None and abs(y - prev_y) > jump_limit and y * prev_y < 0:
                flush()
            current.append((x, y))
            prev_y = y
            prev_x = x
        flush()
        return pieces

    @staticmethod
    def sample_parametric(curve: PlotCurve, params: Dict[str, float],
                          samples: int = 800) -> List[List[Tuple[float, float]]]:
        x_expr = MathPlotEngine._expr_with_params(curve.x_expr, curve.var_name, params)
        y_expr = MathPlotEngine._expr_with_params(curve.y_expr, curve.var_name, params)
        v0 = _get_or_none(curve.range, 0)
        v1 = _get_or_none(curve.range, 1)
        t_min = v0 if v0 is not None else 0.0
        t_max = v1 if v1 is not None else (2 * math.pi)
        eval_x = MathPlotEngine._make_evaluator(x_expr, curve.var_name, params)
        eval_y = MathPlotEngine._make_evaluator(y_expr, curve.var_name, params)
        pieces: List[List[Tuple[float, float]]] = []
        current: List[Tuple[float, float]] = []
        prev_x: Optional[float] = None
        prev_y: Optional[float] = None
        span = t_max - t_min

        def flush() -> None:
            nonlocal current
            if len(current) >= 2:
                pieces.append(current)
            current = []

        for i in range(0, samples + 1):
            t = t_min + span * i / samples
            x = eval_x(t)
            y = eval_y(t)
            if (x is None or y is None or not math.isfinite(x) or not math.isfinite(y)
                    or abs(x) > 1e7 or abs(y) > 1e7):
                flush()
                prev_x = None
                prev_y = None
                continue
            if prev_x is not None and prev_y is not None and _hypot(x - prev_x, y - prev_y) > 1e6:
                flush()
            current.append((x, y))
            prev_x = x
            prev_y = y
        flush()
        return pieces

    @staticmethod
    def sample_polar(curve: PlotCurve, params: Dict[str, float],
                     samples: int = 1000) -> List[List[Tuple[float, float]]]:
        r_expr = MathPlotEngine._expr_with_params(curve.expr, curve.var_name, params)
        v0 = _get_or_none(curve.range, 0)
        v1 = _get_or_none(curve.range, 1)
        t_min = v0 if v0 is not None else 0.0
        t_max = v1 if v1 is not None else (2 * math.pi)
        eval_r = MathPlotEngine._make_evaluator(r_expr, curve.var_name, params)
        pieces: List[List[Tuple[float, float]]] = []
        current: List[Tuple[float, float]] = []
        span = t_max - t_min

        def flush() -> None:
            nonlocal current
            if len(current) >= 2:
                pieces.append(current)
            current = []

        for i in range(0, samples + 1):
            theta = t_min + span * i / samples
            r = eval_r(theta)
            if r is None or not math.isfinite(r) or abs(r) > 1e6:
                flush()
                continue
            current.append((r * math.cos(theta), r * math.sin(theta)))
        flush()
        return pieces

    @staticmethod
    def _implicit_diff_evaluator(expr_text: str, params: Dict[str, float]) -> Callable[[float, float], float]:
        rel = MathText.relation(expr_text)
        diff = simplify(Add([rel.lhs, Neg(rel.rhs)]))
        vars_list = [v for v in variables(diff) if v not in params]
        if len(vars_list) != 2:
            raise MathFailure("隐式方程应恰含两个变量（x、y），当前：%s。" % ", ".join(vars_list))
        names = sorted(vars_list)
        # 优化：复用 env，避免每个网格点重复复制参数表。
        env = dict(params)

        def evaluate(x: float, y: float) -> float:
            env[names[0]] = x
            env[names[1]] = y
            value = eval_safe(diff, env)
            return value if value is not None else math.nan

        return evaluate

    @staticmethod
    def implicit_segments(expr_text: str, view: Sequence[float], params: Dict[str, float],
                          grid: int = 80) -> List[Tuple[Tuple[float, float], Tuple[float, float]]]:
        f = MathPlotEngine._implicit_diff_evaluator(expr_text, params)
        nx = grid if grid >= 20 else 20
        if nx > 200:
            nx = 200
        ny = nx
        vx0, vx1, vy0, vy1 = view[0], view[1], view[2], view[3]
        span_x = vx1 - vx0
        span_y = vy1 - vy0
        xs = [vx0 + span_x * i / nx for i in range(nx + 1)]
        ys = [vy0 + span_y * j / ny for j in range(ny + 1)]
        values: List[List[float]] = [[f(x, y) for x in xs] for y in ys]
        segments: List[Tuple[Tuple[float, float], Tuple[float, float]]] = []
        for j in range(ny):
            y0 = ys[j]
            y1 = ys[j + 1]
            row0 = values[j]
            row1 = values[j + 1]
            for i in range(nx):
                x0 = xs[i]
                x1 = xs[i + 1]
                v00 = row0[i]
                v10 = row0[i + 1]
                v11 = row1[i + 1]
                v01 = row1[i]
                if math.isnan(v00) or math.isnan(v10) or math.isnan(v11) or math.isnan(v01):
                    continue
                crossings: List[Tuple[float, float]] = []

                def edge(va: float, vb: float, ax: float, ay: float, bx: float, by: float) -> None:
                    if (va > 0 and vb < 0) or (va < 0 and vb > 0) or va == 0.0:
                        t = 0.0 if va == 0.0 else va / (va - vb)
                        crossings.append((ax + t * (bx - ax), ay + t * (by - ay)))

                edge(v00, v10, x0, y0, x1, y0)
                edge(v10, v11, x1, y0, x1, y1)
                edge(v11, v01, x1, y1, x0, y1)
                edge(v01, v00, x0, y1, x0, y0)
                if len(crossings) == 2:
                    segments.append((crossings[0], crossings[1]))
                elif len(crossings) == 4:
                    segments.append((crossings[0], crossings[1]))
                    segments.append((crossings[2], crossings[3]))
        return segments

    @staticmethod
    def inequality_mask(relation_text: str, view: Sequence[float], params: Dict[str, float],
                        cols: int = 64, rows: int = 64) -> List[bool]:
        c = 16 if cols < 16 else (160 if cols > 160 else cols)
        r = 16 if rows < 16 else (160 if rows > 160 else rows)
        # 优化：只解析关系一次，网格内复用 AST 与 env（原 Kotlin 逐格解析，结果严格一致）。
        relation = MathText.relation(relation_text)
        env = dict(params)
        mask: List[bool] = [False] * (c * r)
        vx0, vx1, vy0, vy1 = view[0], view[1], view[2], view[3]
        span_x = vx1 - vx0
        span_y = vy1 - vy0
        for j in range(r):
            y = vy0 + span_y * (j + 0.5) / r
            base = j * c
            for i in range(c):
                x = vx0 + span_x * (i + 0.5) / c
                mask[base + i] = MathPlotEngine._rel_eval_relation(relation, x, y, env)
        return mask

    @staticmethod
    def _auto_view(curves: Sequence[PlotCurve], params: Dict[str, float],
                   requested: Optional[Sequence[float]]) -> List[float]:
        if (requested is not None and len(requested) == 4
                and requested[0] < requested[1] and requested[2] < requested[3]):
            return [requested[0], requested[1], requested[2], requested[3]]
        min_x = math.inf
        max_x = -math.inf
        min_y = math.inf
        max_y = -math.inf
        any_value = False
        for curve in curves:
            if curve.kind == "explicit":
                r0 = _get_or_none(curve.range, 0)
                r1 = _get_or_none(curve.range, 1)
                x_min = r0 if r0 is not None else -10.0
                x_max = r1 if r1 is not None else 10.0
                min_x = _kmin(min_x, x_min)
                max_x = _kmax(max_x, x_max)
                any_value = True
                temp_view = [x_min, x_max, -1e6, 1e6]
                for piece in MathPlotEngine.sample_explicit(curve, temp_view, params, 500):
                    for _x, y in piece:
                        if y > -1e4 and y < 1e4:
                            min_y = _kmin(min_y, y)
                            max_y = _kmax(max_y, y)
                            any_value = True
            elif curve.kind == "parametric":
                for piece in MathPlotEngine.sample_parametric(curve, params, 500):
                    for x, y in piece:
                        min_x = _kmin(min_x, x)
                        max_x = _kmax(max_x, x)
                        min_y = _kmin(min_y, y)
                        max_y = _kmax(max_y, y)
                        any_value = True
            elif curve.kind == "polar":
                for piece in MathPlotEngine.sample_polar(curve, params, 600):
                    for x, y in piece:
                        min_x = _kmin(min_x, x)
                        max_x = _kmax(max_x, x)
                        min_y = _kmin(min_y, y)
                        max_y = _kmax(max_y, y)
                        any_value = True
            else:
                min_x = _kmin(min_x, -10.0)
                max_x = _kmax(max_x, 10.0)
                min_y = _kmin(min_y, -10.0)
                max_y = _kmax(max_y, 10.0)
                any_value = True
        if not any_value:
            return [-10.0, 10.0, -10.0, 10.0]
        if (not math.isfinite(min_x) or not math.isfinite(max_x) or max_x - min_x < 1e-6):
            min_x = -10.0
            max_x = 10.0
        if (not math.isfinite(min_y) or not math.isfinite(max_y) or max_y - min_y < 1e-6):
            min_y = -6.0
            max_y = 6.0
        if min_y > 0:
            min_y = 0.0
        if max_y < 0:
            max_y = 0.0
        span_x = max_x - min_x
        span_y = max_y - min_y
        pad_x = span_x * 0.12
        pad_y = span_y * 0.15
        return [min_x - pad_x, max_x + pad_x, min_y - pad_y, max_y + pad_y]

    @staticmethod
    def build(
        title: str,
        curves_input: Sequence[PlotCurve],
        requested_view: Optional[Sequence[float]],
        params: Dict[str, float],
        sliders: Sequence[PlotSlider],
        tangent_requests: Sequence[Tuple[int, float]],
        shading_requests: Sequence[Tuple[int, float, float]],
        compute_features: bool = True,
    ) -> PlotResult:
        if len(curves_input) == 0:
            raise MathFailure("至少需要一条曲线。")
        if len(curves_input) > 12:
            raise MathFailure("单次绘图最多支持 12 条曲线，避免画面与计算负担过重。")
        for i, curve in enumerate(curves_input):
            if curve.kind == "explicit":
                MathPlotEngine._expr_with_params(curve.expr, curve.var_name, params)
            elif curve.kind == "parametric":
                MathPlotEngine._expr_with_params(curve.x_expr, curve.var_name, params)
                MathPlotEngine._expr_with_params(curve.y_expr, curve.var_name, params)
            elif curve.kind == "polar":
                MathPlotEngine._expr_with_params(curve.expr, curve.var_name, params)
            elif curve.kind == "implicit":
                if MathText.relation(curve.expr).op != "=":
                    raise MathFailure("第 %d 条隐式曲线需要等式。" % (i + 1))
            elif curve.kind == "inequality":
                MathText.relation(curve.expr)
            else:
                raise MathFailure(
                    "不支持的曲线类型：%s。支持 explicit、parametric、polar、implicit、inequality。" % curve.kind
                )
        view = MathPlotEngine._auto_view(curves_input, params, requested_view)
        warnings: List[str] = []
        features: List[PlotFeature] = []
        if compute_features:
            for index, curve in enumerate(curves_input):
                if curve.kind == "explicit" and len(features) < 60:
                    expr = MathPlotEngine._expr_with_params(curve.expr, curve.var_name, params)
                    r0 = _get_or_none(curve.range, 0)
                    r1 = _get_or_none(curve.range, 1)
                    x_min = r0 if r0 is not None else view[0]
                    x_max = r1 if r1 is not None else view[1]
                    eval_expr = MathPlotEngine._make_evaluator(expr, curve.var_name, params)
                    roots = MathPlotEngine._scan_roots(eval_expr, x_min, x_max, 900)
                    for x in roots[:8]:
                        y = eval_expr(x)
                        if y is not None and abs(y) < 1e-4 * _kmax(1.0, view[3] - view[2]):
                            rx = _round_to(x, 6)
                            features.append(PlotFeature(rx, 0.0, "x=%s" % MathText.number(rx), "root"))
                    if x_min <= 0.0 and 0.0 <= x_max:
                        y0 = eval_expr(0.0)
                        if y0 is not None and math.isfinite(y0) and not any(abs(r) < 1e-6 for r in roots):
                            ry = _round_to(y0, 6)
                            features.append(PlotFeature(0.0, ry, "y=%s" % MathText.number(ry), "yIntercept"))
                    d_expr = simplify(differentiate(expr, curve.var_name))
                    eval_d = MathPlotEngine._make_evaluator(d_expr, curve.var_name, params)
                    critical = MathPlotEngine._scan_roots(eval_d, x_min, x_max, 900)
                    for x in critical[:8]:
                        y = eval_expr(x)
                        if y is None:
                            continue
                        left = eval_d(x - 1e-4)
                        if left is None:
                            continue
                        right = eval_d(x + 1e-4)
                        if right is None:
                            continue
                        if left * right < 0:
                            is_max = left > 0
                            rx = _round_to(x, 6)
                            ry = _round_to(y, 6)
                            features.append(PlotFeature(
                                rx, ry,
                                "%s (%s, %s)" % ("极大" if is_max else "极小", MathText.number(rx), MathText.number(ry)),
                                "maximum" if is_max else "minimum",
                            ))
                    for j in range(index + 1, len(curves_input)):
                        other = curves_input[j]
                        if other.kind != "explicit":
                            continue
                        other_expr = MathPlotEngine._expr_with_params(other.expr, other.var_name, params)
                        or0 = _get_or_none(other.range, 0)
                        or1 = _get_or_none(other.range, 1)
                        overlap_min = _kmax(x_min, or0 if or0 is not None else view[0])
                        overlap_max = _kmin(x_max, or1 if or1 is not None else view[1])
                        if overlap_max <= overlap_min:
                            continue
                        eval_other = MathPlotEngine._make_evaluator(other_expr, other.var_name, params)

                        def intersection_eval(x: float) -> Optional[float]:
                            a = eval_expr(x)
                            b = eval_other(x)
                            if a is None or b is None:
                                return None
                            return a - b

                        intersections = MathPlotEngine._scan_roots(intersection_eval, overlap_min, overlap_max, 900)
                        for x in intersections[:6]:
                            y = eval_expr(x)
                            if y is not None and math.isfinite(y):
                                rx = _round_to(x, 6)
                                ry = _round_to(y, 6)
                                features.append(PlotFeature(
                                    rx, ry,
                                    "交点 (%s, %s)" % (MathText.number(rx), MathText.number(ry)),
                                    "intersection",
                                ))
        tangents: List[PlotTangent] = []
        for curve_index, x0 in tangent_requests:
            curve = curves_input[curve_index] if 0 <= curve_index < len(curves_input) else None
            if curve is None:
                raise MathFailure("切线请求引用了不存在的曲线下标 %d。" % curve_index)
            if curve.kind != "explicit":
                raise MathFailure("切线仅支持显式函数曲线。")
            expr = MathPlotEngine._expr_with_params(curve.expr, curve.var_name, params)
            y0 = MathPlotEngine._eval_with_params(expr, curve.var_name, x0, params)
            if y0 is None:
                raise MathFailure("切点在 x=%s 处无定义。" % MathText.number(x0))
            d_expr = simplify(differentiate(expr, curve.var_name))
            slope = MathPlotEngine._eval_with_params(d_expr, curve.var_name, x0, params)
            if slope is None:
                raise MathFailure("导数在 x=%s 处无定义。" % MathText.number(x0))
            tangents.append(PlotTangent(curve_index, x0, y0, slope))
        shading: List[PlotShading] = []
        for curve_index, a, b in shading_requests:
            curve = curves_input[curve_index] if 0 <= curve_index < len(curves_input) else None
            if curve is None:
                raise MathFailure("积分阴影引用了不存在的曲线下标 %d。" % curve_index)
            if curve.kind != "explicit":
                raise MathFailure("积分阴影仅支持显式函数曲线。")
            if b <= a:
                raise MathFailure("积分阴影需要区间 a < b。")
            expr = MathPlotEngine._expr_with_params(curve.expr, curve.var_name, params)
            eval_expr = MathPlotEngine._make_evaluator(expr, curve.var_name, params)
            acc = 0.0
            valid = True
            n = 2000
            h = (b - a) / n
            for i in range(0, n + 1):
                x = a + i * h
                y = eval_expr(x)
                if y is None or not math.isfinite(y):
                    valid = False
                    break
                weight = 1 if (i == 0 or i == n) else (2 if i % 2 == 0 else 4)
                acc += weight * y
            if not valid:
                warnings.append(
                    "积分区间 [%s, %s] 内函数无定义，已跳过该阴影。" % (MathText.number(a), MathText.number(b))
                )
                continue
            shading.append(PlotShading(curve_index, a, b, acc * h / 3.0))
        if any(c.kind == "implicit" or c.kind == "inequality" for c in curves_input):
            warnings.append("隐函数与不等式区域按数值网格采样绘制（网格 80×80 与 64×64），局部细节可通过放大查看。")
        summary_parts: List[str] = []
        for i, c in enumerate(curves_input):
            label = c.label
            if label.strip() == "":
                if c.kind == "explicit":
                    label = "f%d(%s) = %s" % (i + 1, c.var_name, c.expr)
                elif c.kind == "parametric":
                    label = "x=%s, y=%s" % (c.x_expr, c.y_expr)
                elif c.kind == "polar":
                    label = "r(%s) = %s" % (c.var_name, c.expr)
                elif c.kind == "implicit":
                    label = c.expr
                else:
                    label = c.expr
            summary_parts.append(label)
        if features:
            summary_parts.append("标出 %d 个特征点" % len(features))
        if tangents:
            summary_parts.append("切线斜率 " + "，".join(MathText.number(t.slope) for t in tangents))
        if shading:
            summary_parts.append("阴影面积 " + "，".join(MathText.number(s.area) for s in shading))
        return PlotResult(
            title="函数图象" if title.strip() == "" else title,
            curves=list(curves_input),
            view=view,
            params=params,
            sliders=list(sliders),
            features=features,
            shading=shading,
            tangents=tangents,
            warnings=warnings,
            summary="；".join(summary_parts),
        )

    @staticmethod
    def _round_feature(v: float) -> float:
        return _round_to(v, 6)


def _hypot(a: float, b: float) -> float:
    return math.hypot(a, b)


class MathChartEngine:
    PALETTE = ["#4DA3FF", "#7BD88F", "#FFB454", "#FF7A90", "#B18CFF", "#4DD8E6"]

    @staticmethod
    def build(
        kind: str,
        title: str,
        categories_input: Sequence[str],
        series_input: Sequence[ChartSeries],
        x_label: str,
        y_label: str,
        bins: int = 8,
    ) -> ChartResult:
        k = kind.lower()
        if len(series_input) == 0:
            raise MathFailure("至少需要一组数据 series。")
        for s in series_input:
            if len(s.values) == 0:
                raise MathFailure("数据序列 %s 不能为空。" % s.name)
            for v in s.values:
                if not math.isfinite(v):
                    raise MathFailure("数据包含非有限数值。")
        warnings: List[str] = []
        insights: List[str] = []
        categories = list(categories_input)
        series = list(series_input)
        histogram_bin_width: Optional[float] = None
        histogram_bins: List[float] = []
        if k == "pie":
            if len(series_input) != 1:
                raise MathFailure("饼图只支持一组数据（各扇区数值）。")
            if any(v < 0 for v in series_input[0].values):
                raise MathFailure("饼图数值不能为负。")
            if len(categories) == 0:
                categories = ["项目%d" % (i + 1) for i in range(len(series_input[0].values))]
            if len(categories) != len(series_input[0].values):
                raise MathFailure("饼图 categories 数量必须与数值个数一致。")
        elif k in ("bar", "line", "area", "scatter"):
            count = len(series_input[0].values)
            for s in series_input:
                if len(s.values) != count:
                    raise MathFailure(
                        "所有数据序列长度必须一致（%s 长度为 %d，应为 %d）。" % (s.name, len(s.values), count)
                    )
            if len(categories) == 0:
                categories = [str(i) for i in range(1, count + 1)]
            if len(categories) != count:
                raise MathFailure("categories 数量（%d）必须等于数据点数量（%d）。" % (len(categories), count))
            if k == "scatter" and len(series_input) > 1:
                warnings.append("散点图当前按类别序号作为 x 坐标绘制。")
        elif k == "histogram":
            if len(series_input) != 1:
                raise MathFailure("直方图只支持一组原始数据。")
            data = series_input[0].values
            n = 3 if bins < 3 else (30 if bins > 30 else bins)
            min_v = min(data)
            max_v = max(data)
            if abs(max_v - min_v) < 1e-12:
                raise MathFailure("直方图数据全部相同，无法分箱。")
            width = (max_v - min_v) / n
            counts = [0] * n
            for v in data:
                idx = int((v - min_v) / width)
                if idx < 0:
                    idx = 0
                elif idx > n - 1:
                    idx = n - 1
                counts[idx] += 1
            histogram_bin_width = width
            histogram_bins = [min_v + width * i for i in range(n)] + [max_v]
            categories = [
                "[%s, %s)" % (MathText.number(min_v + width * i), MathText.number(min_v + width * (i + 1)))
                for i in range(n)
            ]
            series = [ChartSeries("频数", [float(c) for c in counts])]
        else:
            raise MathFailure("不支持的图表类型：%s。支持 bar、line、pie、scatter、area、histogram。" % kind)

        if len(series) > 0:
            primary = series[0].values
            max_v = max(primary)
            min_v = min(primary)
            max_index = primary.index(max_v)
            min_index = primary.index(min_v)
            if k != "histogram":
                if max_index < len(categories):
                    insights.append("最大值 %s 出现在「%s」" % (MathText.number(max_v), categories[max_index]))
                if min_index < len(categories) and min_index != max_index:
                    insights.append("最小值 %s 出现在「%s」" % (MathText.number(min_v), categories[min_index]))
            if k == "pie":
                total = 0.0
                for v in primary:
                    total += v
                if not (total > 0):
                    raise MathFailure("饼图数据总和必须大于 0。")
                top = max(primary)
                insights.append(
                    "总和 = %s；占比最高：%s（%s%%）" % (
                        MathText.number(total), categories[primary.index(top)],
                        MathText.number(top / total * 100),
                    )
                )
            elif len(series) == 1:
                total = 0.0
                for v in primary:
                    total += v
                insights.append("平均值 = %s" % MathText.number(total / len(primary)))
            if k == "line" or k == "area" or len(series) == 1:
                desc = MathStatsEngine.describe(primary)
                insights.append(
                    "中位数 %s，极差 %s" % (MathText.number(desc.median), MathText.number(desc.maximum - desc.minimum))
                )
        if len(series) > 1:
            n = len(series[0].values)
            if n >= 2:
                for i in range(0, len(series) - 1):
                    try:
                        r, _cov = MathStatsEngine.correlation(series[i].values, series[i + 1].values)
                    except Exception:
                        continue
                    insights.append("%s 与 %s 相关系数 r = %s" % (
                        series[i].name, series[i + 1].name, MathText.number(r),
                    ))
        insights.append("配色方案：" + "、".join(MathChartEngine.PALETTE[:len(series)]))
        summary = "%s（%s）：%d 个序列，%d 个分类；%s" % (
            "数据图表" if title.strip() == "" else title,
            k, len(series), len(categories), "；".join(insights[:3]),
        )
        return ChartResult(
            kind=k,
            title=title,
            categories=categories,
            series=series,
            x_label=x_label,
            y_label=y_label,
            summary=summary,
            insights=insights,
            warnings=warnings,
            histogram_bin_width=histogram_bin_width,
            histogram_bins=histogram_bins,
        )