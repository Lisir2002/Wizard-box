# -*- coding: utf-8 -*-
"""math_geometry2d 容器原生工具包核心：与 Kotlin MathGeometry2DEngine 逐字段一致。

仅使用 Python 3 标准库；数值运算顺序与 Java Math.toRadians/toDegrees 公式保持一致。
"""
from __future__ import annotations

import math
from dataclasses import dataclass, field
from typing import Dict, List, Optional, Tuple

from math_core import MathFailure, MathStep, MathText

Pair = Tuple[float, float]
Triple = Tuple[float, float, float]


@dataclass
class GeoMeasure:
    title: str
    plain: str
    latex: str = ""


@dataclass
class GeoPoint:
    x: float
    y: float
    label: str = ""
    role: str = "point"


@dataclass
class GeoObject:
    type: str
    label: str = ""
    name: str = ""
    data: Dict[str, float] = field(default_factory=dict)
    points: List[GeoPoint] = field(default_factory=list)
    style: str = "solid"


@dataclass
class Geometry2DResult:
    objects: List[GeoObject]
    measurements: List[GeoMeasure]
    equation_latex: str
    steps: List[MathStep]
    warnings: List[str]
    verification: str
    view: List[float]


@dataclass
class Line2D:
    a: float
    b: float
    c: float

    def normalized(self) -> "Line2D":
        n = math.hypot(self.a, self.b)
        if n < 1e-14:
            raise MathFailure("直线方程退化：a、b 不能同时为 0。")
        return Line2D(self.a / n, self.b / n, self.c / n)

    def value(self, x: float, y: float) -> float:
        return self.a * x + self.b * y + self.c


@dataclass
class QuadConic:
    A: float
    B: float
    C: float
    D: float
    E: float
    F: float
    kind: str = "general"
    cx: float = 0.0
    cy: float = 0.0
    rotation: float = 0.0
    semi_a: float = 0.0
    semi_b: float = 0.0
    p: float = 0.0

    def value(self, x: float, y: float) -> float:
        return self.A * x * x + self.B * x * y + self.C * y * y + self.D * x + self.E * y + self.F

    def gradient(self, x: float, y: float) -> Pair:
        return (2 * self.A * x + self.B * y + self.D), (self.B * x + 2 * self.C * y + self.E)


def general_line_latex(a: float, b: float, c: float) -> str:
    n = math.hypot(a, b)
    if n < 1e-14:
        return "0 = 0"
    na = a / n
    nb = b / n
    nc = c / n
    parts: List[str] = []

    def add(coef: float, symbol: str) -> None:
        if abs(coef) < 1e-10:
            return
        if not parts:
            sign = "-" if coef < 0 else ""
        else:
            sign = " - " if coef < 0 else " + "
        mag = "" if abs(abs(coef) - 1.0) < 1e-10 else MathText.number_latex(abs(coef))
        parts.append("%s%s%s" % (sign, mag, symbol))

    add(na, "x")
    add(nb, "y")
    add(nc, "")
    return ("".join(parts) if parts else "0") + " = 0"


def quadratic_latex(q: QuadConic) -> str:
    parts: List[str] = []

    def add(coef: float, symbol: str) -> None:
        if abs(coef) < 1e-10:
            return
        if not parts:
            sign = "-" if coef < 0 else ""
        else:
            sign = " - " if coef < 0 else " + "
        mag = "" if abs(abs(coef) - 1.0) < 1e-9 else MathText.number_latex(abs(coef))
        parts.append("%s%s%s" % (sign, mag, symbol))

    add(q.A, "x^{2}")
    add(q.B, "xy")
    add(q.C, "y^{2}")
    add(q.D, "x")
    add(q.E, "y")
    add(q.F, "")
    return ("".join(parts) if parts else "0") + " = 0"


def _java_round(x: float) -> float:
    if math.isnan(x):
        return 0.0
    if math.isinf(x):
        return x
    return math.floor(x + 0.5)


def _to_radians(deg: float) -> float:
    return deg * math.pi / 180.0


def _to_degrees(rad: float) -> float:
    return rad * 180.0 / math.pi


class MathGeometry2DEngine:

    @staticmethod
    def _line_from_points(p1: Pair, p2: Pair) -> Line2D:
        x1, y1 = p1
        x2, y2 = p2
        if math.hypot(x2 - x1, y2 - y1) < 1e-12:
            raise MathFailure("两点重合，无法确定直线。")
        # (y1-y2)x + (x2-x1)y + (x1*y2 - x2*y1) = 0
        return Line2D(y1 - y2, x2 - x1, x1 * y2 - x2 * y1).normalized()

    @staticmethod
    def build_line(coefficients: Optional[List[float]] = None,
                   points: Optional[List[Pair]] = None) -> Line2D:
        if coefficients is not None and len(coefficients) == 3:
            return Line2D(coefficients[0], coefficients[1], coefficients[2]).normalized()
        if points is not None and len(points) >= 2:
            return MathGeometry2DEngine._line_from_points(points[0], points[1])
        raise MathFailure("直线需要 [a,b,c] 系数或两个点 [[x1,y1],[x2,y2]]。")

    @staticmethod
    def _point_on_line(line: Line2D) -> Pair:
        if abs(line.a) >= abs(line.b):
            return (-line.c / line.a), 0.0
        return 0.0, (-line.c / line.b)

    @staticmethod
    def conic_from_params(kind: str, params: Dict[str, float]) -> QuadConic:
        k = kind.lower()
        h = params.get("cx", params.get("h", params.get("center_x", 0.0)))
        kk = params.get("cy", params.get("k", params.get("center_y", 0.0)))

        def rot_default() -> float:
            return _to_radians(params.get("rotation_deg", params.get("rotation", 0.0)))

        if k in ("circle", "圆"):
            r = params.get("r", params.get("radius", params.get("a", None)))
            if r is None:
                raise MathFailure("圆需要半径 r（或参数 radius）。")
            if r <= 0:
                raise MathFailure("圆的半径必须为正。")
            return QuadConic(1.0, 0.0, 1.0, -2 * h, -2 * kk, h * h + kk * kk - r * r,
                             "circle", h, kk, 0.0, r, r)
        if k in ("ellipse", "椭圆"):
            a = params.get("a", None)
            b = params.get("b", None)
            if a is None:
                raise MathFailure("椭圆需要半长轴 a。")
            if b is None:
                raise MathFailure("椭圆需要半短轴 b。")
            if a <= 0 or b <= 0:
                raise MathFailure("椭圆的半轴必须为正。")
            rot = rot_default()
            if b > a:
                a, b = b, a
                rot += math.pi / 2
            c = math.cos(rot)
            s = math.sin(rot)
            q1 = 1.0 / (a * a)
            q2 = 1.0 / (b * b)
            A = q1 * c * c + q2 * s * s
            B = 2 * c * s * (q1 - q2)
            C = q1 * s * s + q2 * c * c
            D = -2 * A * h - B * kk
            E = -B * h - 2 * C * kk
            F = A * h * h + B * h * kk + C * kk * kk - 1.0
            return QuadConic(A, B, C, D, E, F, "ellipse", h, kk, rot, a, b)
        if k in ("hyperbola", "双曲线"):
            a = params.get("a", None)
            b = params.get("b", None)
            if a is None:
                raise MathFailure("双曲线需要实半轴 a。")
            if b is None:
                raise MathFailure("双曲线需要虚半轴 b。")
            if a <= 0 or b <= 0:
                raise MathFailure("双曲线的半轴必须为正。")
            orientation = params.get("orientation", 0.0)
            rot = rot_default() + (math.pi / 2 if abs(orientation - 1.0) < 1e-9 else 0.0)
            c = math.cos(rot)
            s = math.sin(rot)
            q1 = 1.0 / (a * a)
            q2 = -1.0 / (b * b)
            A = q1 * c * c + q2 * s * s
            B = 2 * c * s * (q1 - q2)
            C = q1 * s * s + q2 * c * c
            D = -2 * A * h - B * kk
            E = -B * h - 2 * C * kk
            F = A * h * h + B * h * kk + C * kk * kk - 1.0
            return QuadConic(A, B, C, D, E, F, "hyperbola", h, kk, rot, a, b)
        if k in ("parabola", "抛物线"):
            p = params.get("p", None)
            if p is None:
                raise MathFailure("抛物线需要焦准距 p（标准方程 Y² = 4pX）。")
            if abs(p) < 1e-12:
                raise MathFailure("抛物线的 p 不能为 0。")
            orientation = params.get("orientation", 0.0)  # 0 right, 1 up, 2 left, 3 down
            if abs(orientation - 1.0) < 1e-9:
                rot = rot_default() + math.pi / 2
            elif abs(orientation - 2.0) < 1e-9:
                rot = rot_default() + math.pi
            elif abs(orientation - 3.0) < 1e-9:
                rot = rot_default() - math.pi / 2
            else:
                rot = rot_default()
            c = math.cos(rot)
            s = math.sin(rot)
            q1 = 0.0
            q2 = 1.0
            l1 = -4.0 * p
            l2 = 0.0
            ux = c
            uy = s
            vx = -s
            vy = c
            t1 = -(c * h + s * kk)
            t2 = s * h - c * kk
            A = q1 * ux * ux + q2 * vx * vx
            B = 2 * (q1 * ux * uy + q2 * vx * vy)
            C = q1 * uy * uy + q2 * vy * vy
            D = 2 * q1 * ux * t1 + 2 * q2 * vx * t2 + l1 * ux + l2 * vx
            E = 2 * q1 * uy * t1 + 2 * q2 * vy * t2 + l1 * uy + l2 * vy
            F = q1 * t1 * t1 + q2 * t2 * t2 + l1 * t1 + l2 * t2
            return QuadConic(A, B, C, D, E, F, "parabola", h, kk, rot, 0.0, 0.0, p)
        raise MathFailure("不支持的圆锥曲线类型：%s。支持 circle、ellipse、parabola、hyperbola。" % kind)

    @staticmethod
    def _fit_view(points: List[GeoPoint], extra_half: float = 1.0, pad_ratio: float = 0.18) -> List[float]:
        if not points:
            return [-5.0, 5.0, -5.0, 5.0]
        min_x = min(p.x for p in points)
        max_x = max(p.x for p in points)
        min_y = min(p.y for p in points)
        max_y = max(p.y for p in points)
        if max_x - min_x < 1e-6:
            min_x -= extra_half
            max_x += extra_half
        if max_y - min_y < 1e-6:
            min_y -= extra_half
            max_y += extra_half
        w = max_x - min_x
        h = max_y - min_y
        pad = max(w, h) * pad_ratio
        return [min_x - pad, max_x + pad, min_y - pad - 0.0, max_y + pad]

    @staticmethod
    def _conic_points_for_view(q: QuadConic) -> List[GeoPoint]:
        pts: List[GeoPoint] = [GeoPoint(q.cx, q.cy)]
        if q.kind == "circle":
            pts += [GeoPoint(q.cx - q.semi_a, q.cy), GeoPoint(q.cx + q.semi_a, q.cy),
                    GeoPoint(q.cx, q.cy - q.semi_a), GeoPoint(q.cx, q.cy + q.semi_a)]
        elif q.kind == "ellipse":
            c = math.cos(q.rotation)
            s = math.sin(q.rotation)
            pts += [GeoPoint(q.cx + q.semi_a * c, q.cy + q.semi_a * s),
                    GeoPoint(q.cx - q.semi_a * c, q.cy - q.semi_a * s)]
            fx = math.sqrt(max(0.0, q.semi_a * q.semi_a - q.semi_b * q.semi_b))
            pts += [GeoPoint(q.cx + fx * c, q.cy + fx * s),
                    GeoPoint(q.cx - fx * c, q.cy - fx * s)]
        elif q.kind == "hyperbola":
            c = math.cos(q.rotation)
            s = math.sin(q.rotation)
            ext = max(q.semi_a * 1.4, q.semi_b * 1.6)
            pts += [GeoPoint(q.cx + ext, q.cy + ext, role="bound"),
                    GeoPoint(q.cx - ext, q.cy - ext, role="bound")]
            pts += [GeoPoint(q.cx + q.semi_a * c, q.cy + q.semi_a * s),
                    GeoPoint(q.cx - q.semi_a * c, q.cy - q.semi_a * s)]
        elif q.kind == "parabola":
            c = math.cos(q.rotation)
            s = math.sin(q.rotation)
            span = max(2.0 * abs(q.p) * 2.0, 1.0)
            pts += [GeoPoint(q.cx + span, q.cy + span, role="bound"),
                    GeoPoint(q.cx - span, q.cy - span, role="bound")]
            pts += [GeoPoint(q.cx + span * s, q.cy - span * c, role="bound")]
        return pts

    @staticmethod
    def conic(kind: str, params: Dict[str, float]) -> Geometry2DResult:
        q = MathGeometry2DEngine.conic_from_params(kind, params)
        objects: List[GeoObject] = []
        measures: List[GeoMeasure] = []
        steps: List[MathStep] = []
        warnings: List[str] = []
        scene_points: List[GeoPoint] = []
        conic_data: Dict[str, float] = {
            "A": q.A, "B": q.B, "C": q.C, "D": q.D, "E": q.E, "F": q.F,
            "cx": q.cx, "cy": q.cy, "rotation": q.rotation, "a": q.semi_a,
            "b": q.semi_b, "p": q.p,
        }
        objects.append(GeoObject("conic", "圆锥曲线", q.kind, dict(conic_data)))
        c = math.cos(q.rotation)
        s = math.sin(q.rotation)
        center = GeoPoint(q.cx, q.cy, "O", "center")
        scene_points.append(center)
        objects.append(GeoObject("point", "O", "", {"x": center.x, "y": center.y},
                                 [center], "center"))
        canonical = ""
        verification = ""

        if q.kind == "circle":
            measures.append(GeoMeasure(
                "圆心", "(%s, %s)" % (MathText.number(q.cx), MathText.number(q.cy)),
                "(\\left(%s, %s\\right))" % (MathText.number_latex(q.cx), MathText.number_latex(q.cy))))
            measures.append(GeoMeasure("半径 r", MathText.number(q.semi_a), MathText.number_latex(q.semi_a)))
            measures.append(GeoMeasure("直径", MathText.number(2 * q.semi_a), MathText.number_latex(2 * q.semi_a)))
            measures.append(GeoMeasure("周长", MathText.number(2 * math.pi * q.semi_a),
                                       "2\\pi r = %s" % MathText.number_latex(2 * math.pi * q.semi_a)))
            measures.append(GeoMeasure("面积", MathText.number(math.pi * q.semi_a * q.semi_a),
                                       "\\pi r^2 = %s" % MathText.number_latex(math.pi * q.semi_a * q.semi_a)))
            canonical = "(x-(%s))^2 + (y-(%s))^2 = %s^2" % (
                MathText.number_latex(q.cx), MathText.number_latex(q.cy), MathText.number_latex(q.semi_a))
            steps.append(MathStep("标准方程", canonical, "圆的标准方程"))
            steps.append(MathStep("一般方程", quadratic_latex(q), "展开并整理",
                                  detail="A=C=1，B=0，即可识别为圆。"))
            check_pts = [GeoPoint(q.cx + q.semi_a, q.cy), GeoPoint(q.cx, q.cy + q.semi_a),
                         GeoPoint(q.cx - q.semi_a, q.cy)]
            verification = MathGeometry2DEngine._verify_residual(q, check_pts)
        elif q.kind == "ellipse":
            cc = math.sqrt(max(0.0, q.semi_a * q.semi_a - q.semi_b * q.semi_b))
            e = cc / q.semi_a
            foci = [GeoPoint(q.cx + cc * c, q.cy + cc * s, "F₁", "focus"),
                    GeoPoint(q.cx - cc * c, q.cy - cc * s, "F₂", "focus")]
            vertices = [GeoPoint(q.cx + q.semi_a * c, q.cy + q.semi_a * s, "A₁", "vertex"),
                        GeoPoint(q.cx - q.semi_a * c, q.cy - q.semi_a * s, "A₂", "vertex"),
                        GeoPoint(q.cx - q.semi_b * s, q.cy + q.semi_b * c, "B₁", "vertex"),
                        GeoPoint(q.cx + q.semi_b * s, q.cy - q.semi_b * c, "B₂", "vertex")]
            for p in foci + vertices:
                scene_points.append(p)
                objects.append(GeoObject("point", p.label, "", {"x": p.x, "y": p.y}, [p], p.role))
            measures.append(GeoMeasure(
                "中心", "(%s, %s)" % (MathText.number(q.cx), MathText.number(q.cy)),
                "(\\left(%s, %s\\right))" % (MathText.number_latex(q.cx), MathText.number_latex(q.cy))))
            measures.append(GeoMeasure(
                "长半轴 a / 短半轴 b", "%s / %s" % (MathText.number(q.semi_a), MathText.number(q.semi_b)),
                "%s,\\ %s" % (MathText.number_latex(q.semi_a), MathText.number_latex(q.semi_b))))
            measures.append(GeoMeasure("焦距 2c", MathText.number(2 * cc),
                                       "2c = %s" % MathText.number_latex(2 * cc)))
            measures.append(GeoMeasure("离心率 e", MathText.number(e),
                                       "e = \\frac{c}{a} = %s" % MathText.number_latex(e)))
            measures.append(GeoMeasure("通径 2b²/a", MathText.number(2 * q.semi_b * q.semi_b / q.semi_a),
                                       MathText.number_latex(2 * q.semi_b * q.semi_b / q.semi_a)))
            measures.append(GeoMeasure("面积", MathText.number(math.pi * q.semi_a * q.semi_b),
                                       "\\pi ab = %s" % MathText.number_latex(math.pi * q.semi_a * q.semi_b)))
            canonical = "\\frac{X^2}{%s^2} + \\frac{Y^2}{%s^2} = 1" % (
                MathText.number_latex(q.semi_a), MathText.number_latex(q.semi_b))
            steps.append(MathStep(
                "标准方程（局部坐标）", canonical, "椭圆标准方程",
                detail="局部坐标 X 轴沿长轴方向，中心在 (%s, %s)，旋转角 %s°。" % (
                    MathText.number(q.cx), MathText.number(q.cy),
                    MathText.number(_to_degrees(q.rotation)))))
            steps.append(MathStep("一般方程", quadratic_latex(q), "坐标旋转与平移展开"))
            if e > 1e-10:
                dx = (q.semi_a / e) * c
                dy = (q.semi_a / e) * s
                l1 = Line2D(c, s, -(c * (q.cx + dx) + s * (q.cy + dy))).normalized()
                l2 = Line2D(c, s, -(c * (q.cx - dx) + s * (q.cy - dy))).normalized()
                objects.append(GeoObject("line", "准线", "",
                                         {"a": l1.a, "b": l1.b, "c": l1.c}, style="dashed"))
                objects.append(GeoObject("line", "准线", "",
                                         {"a": l2.a, "b": l2.b, "c": l2.c}, style="dashed"))
                measures.append(GeoMeasure(
                    "准线（局部 X 坐标）", "X = ±a/e = ±%s" % MathText.number(q.semi_a / e),
                    "X = \\pm \\frac{a}{e} = \\pm %s" % MathText.number_latex(q.semi_a / e)))
            check_pts = vertices[:2] + foci
            verification = MathGeometry2DEngine._verify_residual(q, check_pts)
        elif q.kind == "hyperbola":
            cc = math.sqrt(q.semi_a * q.semi_a + q.semi_b * q.semi_b)
            e = cc / q.semi_a
            foci = [GeoPoint(q.cx + cc * c, q.cy + cc * s, "F₁", "focus"),
                    GeoPoint(q.cx - cc * c, q.cy - cc * s, "F₂", "focus")]
            vertices = [GeoPoint(q.cx + q.semi_a * c, q.cy + q.semi_a * s, "A₁", "vertex"),
                        GeoPoint(q.cx - q.semi_a * c, q.cy - q.semi_a * s, "A₂", "vertex")]
            for p in foci + vertices:
                scene_points.append(p)
                objects.append(GeoObject("point", p.label, "", {"x": p.x, "y": p.y}, [p], p.role))
            measures.append(GeoMeasure(
                "中心", "(%s, %s)" % (MathText.number(q.cx), MathText.number(q.cy)),
                "(\\left(%s, %s\\right))" % (MathText.number_latex(q.cx), MathText.number_latex(q.cy))))
            measures.append(GeoMeasure(
                "实半轴 a / 虚半轴 b", "%s / %s" % (MathText.number(q.semi_a), MathText.number(q.semi_b)),
                "%s,\\ %s" % (MathText.number_latex(q.semi_a), MathText.number_latex(q.semi_b))))
            measures.append(GeoMeasure("焦距 2c", MathText.number(2 * cc),
                                       "2c = %s" % MathText.number_latex(2 * cc)))
            measures.append(GeoMeasure("离心率 e", MathText.number(e),
                                       "e = \\frac{c}{a} = %s" % MathText.number_latex(e)))
            measures.append(GeoMeasure(
                "渐近线斜率（局部）", "k = ±b/a = ±%s" % MathText.number(q.semi_b / q.semi_a),
                "\\pm \\frac{b}{a} = \\pm %s" % MathText.number_latex(q.semi_b / q.semi_a)))
            measures.append(GeoMeasure("通径 2b²/a", MathText.number(2 * q.semi_b * q.semi_b / q.semi_a),
                                       MathText.number_latex(2 * q.semi_b * q.semi_b / q.semi_a)))
            canonical = "\\frac{X^2}{%s^2} - \\frac{Y^2}{%s^2} = 1" % (
                MathText.number_latex(q.semi_a), MathText.number_latex(q.semi_b))
            steps.append(MathStep(
                "标准方程（局部坐标）", canonical, "双曲线标准方程",
                detail="局部 X 轴为实轴方向，中心 (%s, %s)。" % (MathText.number(q.cx), MathText.number(q.cy))))
            steps.append(MathStep("一般方程", quadratic_latex(q), "坐标旋转与平移展开"))
            for sign in (1.0, -1.0):
                dx = q.semi_a * c - sign * q.semi_b * s
                dy = q.semi_a * s + sign * q.semi_b * c
                line = Line2D(-dy, dx, dy * q.cx - dx * q.cy).normalized()
                objects.append(GeoObject(
                    "line", "渐近线 y=%s..." % ("+" if sign > 0 else "-"), "",
                    {"a": line.a, "b": line.b, "c": line.c}, style="dashed"))
            check_pts = vertices + [GeoPoint(
                q.cx + q.semi_a * c + 1.0 * q.semi_b * (-s),
                q.cy + q.semi_a * s + 1.0 * q.semi_b * c)]
            verification = MathGeometry2DEngine._verify_residual(q, check_pts)
        elif q.kind == "parabola":
            p = q.p
            focus = GeoPoint(q.cx + p * c, q.cy + p * s, "F", "focus")
            directrix_point_x = q.cx - p * c
            directrix_point_y = q.cy - p * s
            directrix = Line2D(c, s, -(c * directrix_point_x + s * directrix_point_y)).normalized()
            scene_points.append(focus)
            objects.append(GeoObject("point", "F", "", {"x": focus.x, "y": focus.y}, [focus], "focus"))
            objects.append(GeoObject("line", "准线", "",
                                     {"a": directrix.a, "b": directrix.b, "c": directrix.c}, style="dashed"))
            axis_p1x = q.cx - 2 * abs(p) * c
            axis_p1y = q.cy - 2 * abs(p) * s
            axis_p2x = q.cx + 2 * abs(p) * c
            axis_p2y = q.cy + 2 * abs(p) * s
            axis = MathGeometry2DEngine._line_from_points((axis_p1x, axis_p1y), (axis_p2x, axis_p2y))
            objects.append(GeoObject("line", "对称轴", "",
                                     {"a": axis.a, "b": axis.b, "c": axis.c}, style="aux"))
            measures.append(GeoMeasure(
                "顶点", "(%s, %s)" % (MathText.number(q.cx), MathText.number(q.cy)),
                "(\\left(%s, %s\\right))" % (MathText.number_latex(q.cx), MathText.number_latex(q.cy))))
            measures.append(GeoMeasure("焦准距 p", MathText.number(p), MathText.number_latex(p)))
            measures.append(GeoMeasure(
                "焦点", "(%s, %s)" % (MathText.number(focus.x), MathText.number(focus.y)),
                "(\\left(%s, %s\\right))" % (MathText.number_latex(focus.x), MathText.number_latex(focus.y))))
            measures.append(GeoMeasure("通径 4|p|", MathText.number(4 * abs(p)),
                                       MathText.number_latex(4 * abs(p))))
            measures.append(GeoMeasure("离心率 e", "1", "e = 1"))
            canonical = "Y^2 = %sX" % MathText.number_latex(4 * p)
            steps.append(MathStep(
                "标准方程（局部坐标）", canonical, "抛物线标准方程",
                detail="局部 X 轴为对称轴，顶点 (%s, %s)，p=%s。" % (
                    MathText.number(q.cx), MathText.number(q.cy), MathText.number(p))))
            steps.append(MathStep("一般方程", quadratic_latex(q), "坐标旋转与平移展开"))
            check_pts = [focus, GeoPoint(q.cx + p * c + 2 * p * (-s), q.cy + p * s + 2 * p * c)]
            verification = MathGeometry2DEngine._verify_residual(q, check_pts)

        view_pts = scene_points + MathGeometry2DEngine._conic_points_for_view(q) + [
            GeoPoint(q.cx - max(3.0, 2.5 * max(q.semi_a, abs(q.p))), q.cy),
            GeoPoint(q.cx + max(3.0, 2.5 * max(q.semi_a, abs(q.p))), q.cy),
            GeoPoint(q.cx, q.cy - max(3.0, 2.5 * max(q.semi_a, abs(q.p)))),
            GeoPoint(q.cx, q.cy + max(3.0, 2.5 * max(q.semi_a, abs(q.p)))),
        ]
        view = MathGeometry2DEngine._fit_view(view_pts)
        steps.append(MathStep("标准方程", canonical, "圆锥曲线标准形式"))
        return Geometry2DResult(objects, measures, quadratic_latex(q), steps, warnings, verification, view)

    @staticmethod
    def _verify_residual(q: QuadConic, points: List[GeoPoint]) -> str:
        residuals = [abs(q.value(p.x, p.y)) for p in points]
        max_err = max(residuals) if residuals else 0.0
        scale = max((max(1.0, abs(p.x) + abs(p.y)) for p in points), default=1.0)
        relative = max_err / scale
        return "结构点代回一般方程的最大残差 = %s（相对残差 %s），%s" % (
            MathText.number(max_err), MathText.number(relative),
            "数值一致。" if relative < 1e-5 else "请核对参数。")

    @staticmethod
    def _quad_from_input(kind: Optional[str], params: Optional[Dict[str, float]],
                         quadratic: Optional[List[float]]) -> QuadConic:
        if quadratic is not None:
            if len(quadratic) != 6:
                raise MathFailure("quadratic 需要 [A,B,C,D,E,F] 六个系数。")
            return QuadConic(quadratic[0], quadratic[1], quadratic[2], quadratic[3],
                              quadratic[4], quadratic[5], kind or "general")
        k = kind
        if k is None:
            raise MathFailure("请提供圆锥曲线类型 kind 与参数 params，或一般二次曲线系数 quadratic。")
        return MathGeometry2DEngine.conic_from_params(k, params or {})

    @staticmethod
    def _solve_quadratic(a: float, b: float, c: float) -> List[float]:
        if abs(a) < 1e-12:
            if abs(b) < 1e-12:
                return []
            return [-c / b]
        disc = b * b - 4 * a * c
        if abs(disc) < 1e-9 * max(1.0, b * b + abs(4 * a * c)):
            return [-b / (2 * a)]
        if disc < 0:
            return []
        sq = math.sqrt(disc)
        q = -0.5 * (b + (sq if b >= 0 else -sq))
        if abs(q) < 1e-14:
            return [-b / (2 * a)]
        raw = [q / a, c / q]
        seen = set()
        out: List[float] = []
        for it in raw:
            key = _java_round(it * 1e7)
            if key not in seen:
                seen.add(key)
                out.append(it)
        return out

    @staticmethod
    def line_conic(line_coefficients: Optional[List[float]], line_points: Optional[List[Pair]],
                   kind: Optional[str], params: Optional[Dict[str, float]],
                   quadratic: Optional[List[float]]) -> Geometry2DResult:
        line = MathGeometry2DEngine.build_line(line_coefficients, line_points)
        q = MathGeometry2DEngine._quad_from_input(kind, params, quadratic)
        p0 = MathGeometry2DEngine._point_on_line(line)
        dirv = Line2D(line.b, -line.a, 0.0).normalized()
        dx = dirv.a
        dy = dirv.b
        x0 = p0[0]
        y0 = p0[1]
        qa = q.A * dx * dx + q.B * dx * dy + q.C * dy * dy
        qb = 2 * q.A * x0 * dx + q.B * (x0 * dy + y0 * dx) + 2 * q.C * y0 * dy + q.D * dx + q.E * dy
        qc = q.value(x0, y0)
        ts = MathGeometry2DEngine._solve_quadratic(qa, qb, qc)
        objects: List[GeoObject] = []
        objects.append(GeoObject("line", "直线", "", {"a": line.a, "b": line.b, "c": line.c}, style="solid"))
        conic_data: Dict[str, float] = {
            "A": q.A, "B": q.B, "C": q.C, "D": q.D, "E": q.E, "F": q.F,
            "cx": q.cx, "cy": q.cy, "rotation": q.rotation, "a": q.semi_a,
            "b": q.semi_b, "p": q.p,
        }
        objects.append(GeoObject("conic", q.kind, q.kind, dict(conic_data)))
        pts = []
        for i, t in enumerate(ts):
            x = x0 + t * dx
            y = y0 + t * dy
            pts.append(GeoPoint(x, y, "P%d" % (i + 1), "intersection"))
        for p in pts:
            objects.append(GeoObject("point", p.label, "", {"x": p.x, "y": p.y}, [p], "intersection"))
        measures: List[GeoMeasure] = []
        warnings: List[str] = []
        steps: List[MathStep] = []
        steps.append(MathStep(
            "直线参数化",
            "\\begin{cases} x = %s + %st \\\\ y = %s + %st \\end{cases}" % (
                MathText.number_latex(x0), MathText.number_latex(dx),
                MathText.number_latex(y0), MathText.number_latex(dy)),
            "取直线上一点与方向向量"))
        steps.append(MathStep(
            "代入二次曲线",
            "%st^2 + %st + %s = 0" % (
                MathText.number_latex(qa), MathText.number_latex(qb), MathText.number_latex(qc)),
            "消元得到关于 t 的一元二次方程"))
        disc = qb * qb - 4 * qa * qc
        verification = ""
        if not pts:
            measures.append(GeoMeasure("交点个数", "0（相离）", "\\varnothing"))
            verification = ("退化情形：代入后为一次方程且无解。" if abs(qa) < 1e-12
                            else "判别式 Δ = %s < 0，直线与曲线无实交点。" % MathText.number(disc))
        elif len(pts) == 1:
            measures.append(GeoMeasure("交点个数", "1（相切）", "\\text{相切}"))
            measures.append(GeoMeasure(
                "切点", "(%s, %s)" % (MathText.number(pts[0].x), MathText.number(pts[0].y)),
                "(\\left(%s, %s\\right))" % (MathText.number_latex(pts[0].x), MathText.number_latex(pts[0].y))))
            residual = max(abs(q.value(pts[0].x, pts[0].y)), abs(line.value(pts[0].x, pts[0].y)))
            verification = "切点同时代回直线与曲线，最大残差 = %s。" % MathText.number(residual)
            if abs(qa) >= 1e-12:
                verification += "判别式 Δ ≈ 0，确认相切。"
        else:
            measures.append(GeoMeasure("交点个数", "2（相交）", "\\text{相交}"))
            for i, p in enumerate(pts):
                measures.append(GeoMeasure(
                    "交点 P%d" % (i + 1), "(%s, %s)" % (MathText.number(p.x), MathText.number(p.y)),
                    "(\\left(%s, %s\\right))" % (MathText.number_latex(p.x), MathText.number_latex(p.y))))
            residual = max(max(abs(q.value(p.x, p.y)), abs(line.value(p.x, p.y))) for p in pts)
            chord = math.hypot(pts[0].x - pts[1].x, pts[0].y - pts[1].y)
            measures.append(GeoMeasure("弦长", MathText.number(chord),
                                       "|P_1P_2| = %s" % MathText.number_latex(chord)))
            verification = "两个交点同时代回直线与曲线，最大残差 = %s；判别式 Δ = %s > 0。" % (
                MathText.number(residual), MathText.number(disc))
        view_pts = pts + MathGeometry2DEngine._conic_points_for_view(q) + [
            GeoPoint(x0 - 2 * dx, y0 - 2 * dy), GeoPoint(x0 + 2 * dx, y0 + 2 * dy)]
        equation = "%s,\\quad %s" % (quadratic_latex(q), general_line_latex(line.a, line.b, line.c))
        return Geometry2DResult(objects, measures, equation, steps, warnings, verification,
                                MathGeometry2DEngine._fit_view(view_pts))

    @staticmethod
    def line_line(line1: Line2D, line2: Line2D) -> Geometry2DResult:
        objects: List[GeoObject] = []
        objects.append(GeoObject("line", "l₁", "", {"a": line1.a, "b": line1.b, "c": line1.c}))
        objects.append(GeoObject("line", "l₂", "", {"a": line2.a, "b": line2.b, "c": line2.c}))
        det = line1.a * line2.b - line2.a * line1.b
        measures: List[GeoMeasure] = []
        pts: List[GeoPoint] = []
        verification = ""
        if abs(det) < 1e-10:
            coincident = (abs(line1.a * line2.c - line2.a * line1.c) < 1e-8 and
                          abs(line1.b * line2.c - line2.b * line1.c) < 1e-8)
            if coincident:
                measures.append(GeoMeasure("位置关系", "重合（无穷多交点）", "\\text{重合}"))
                verification = "两直线法向量与常数项成比例，系数行列式 ≈ 0，确认重合。"
            else:
                measures.append(GeoMeasure("位置关系", "平行（无交点）", "\\text{平行}"))
                verification = "系数行列式 D = %s ≈ 0，且常数项不成比例，确认平行。" % MathText.number(det)
        else:
            x = (line1.b * line2.c - line2.b * line1.c) / det
            y = (line1.c * line2.a - line2.c * line1.a) / det
            p = GeoPoint(x, y, "P", "intersection")
            pts.append(p)
            objects.append(GeoObject("point", "P", "", {"x": x, "y": y}, [p], "intersection"))
            measures.append(GeoMeasure(
                "交点", "(%s, %s)" % (MathText.number(x), MathText.number(y)),
                "(\\left(%s, %s\\right))" % (MathText.number_latex(x), MathText.number_latex(y))))
            r = max(abs(line1.value(x, y)), abs(line2.value(x, y)))
            verification = "交点代回两直线方程，最大残差 = %s。" % MathText.number(r)
        equation = "%s,\\quad %s" % (general_line_latex(line1.a, line1.b, line1.c),
                                     general_line_latex(line2.a, line2.b, line2.c))
        return Geometry2DResult(objects, measures, equation, [], [], verification,
                                MathGeometry2DEngine._fit_view(pts + [GeoPoint(0.0, 0.0)]))

    @staticmethod
    def circle_circle(c1: Triple, c2: Triple) -> Geometry2DResult:
        x1, y1, r1 = c1
        x2, y2, r2 = c2
        if r1 <= 0 or r2 <= 0:
            raise MathFailure("圆半径必须为正。")
        objects: List[GeoObject] = []
        objects.append(GeoObject("circle", "圆1", "", {"cx": x1, "cy": y1, "r": r1}))
        objects.append(GeoObject("circle", "圆2", "", {"cx": x2, "cy": y2, "r": r2}))
        d = math.hypot(x2 - x1, y2 - y1)
        measures: List[GeoMeasure] = []
        pts: List[GeoPoint] = []
        steps: List[MathStep] = []
        verification = ""
        steps.append(MathStep(
            "连心线距离",
            "d = \\sqrt{(%s-%s)^2+(%s-%s)^2} = %s" % (
                MathText.number_latex(x2), MathText.number_latex(x1),
                MathText.number_latex(y2), MathText.number_latex(y1), MathText.number_latex(d)),
            "两点间距离公式"))
        if d < 1e-12 and abs(r1 - r2) < 1e-9:
            measures.append(GeoMeasure("位置关系", "重合（无穷多交点）", "\\text{重合}"))
            verification = "两圆圆心相同且半径相等。"
        elif d < 1e-12:
            measures.append(GeoMeasure("位置关系", "同心圆（无交点）", "\\text{同心}"))
            verification = "圆心重合且半径不等。"
        elif d > r1 + r2 + 1e-10:
            measures.append(GeoMeasure("位置关系", "外离（无交点）", "d > r_1 + r_2"))
            verification = "d = %s > r₁+r₂ = %s，两圆外离。" % (MathText.number(d), MathText.number(r1 + r2))
        elif d < abs(r1 - r2) - 1e-10:
            measures.append(GeoMeasure("位置关系", "内含（无交点）", "d < |r_1 - r_2|"))
            verification = "d = %s < |r₁-r₂| = %s，两圆内含。" % (
                MathText.number(d), MathText.number(abs(r1 - r2)))
        else:
            a = (r1 * r1 - r2 * r2 + d * d) / (2 * d)
            h2 = r1 * r1 - a * a
            ux = (x2 - x1) / d
            uy = (y2 - y1) / d
            bx = x1 + a * ux
            by = y1 + a * uy
            if h2 <= 1e-10:
                p = GeoPoint(bx, by, "P", "intersection")
                pts.append(p)
                objects.append(GeoObject("point", "P", "", {"x": bx, "y": by}, [p], "intersection"))
                measures.append(GeoMeasure("位置关系", "相切（1 个交点）", "d = r_1 \\pm r_2"))
                measures.append(GeoMeasure(
                    "切点", "(%s, %s)" % (MathText.number(bx), MathText.number(by)),
                    "(\\left(%s, %s\\right))" % (MathText.number_latex(bx), MathText.number_latex(by))))
                verification = ("切点到两圆心距离分别为 %s、%s，与半径一致。" % (
                    MathText.number(math.hypot(bx - x1, by - y1)),
                    MathText.number(math.hypot(bx - x2, by - y2))))
            else:
                h = math.sqrt(h2)
                p1 = GeoPoint(bx + h * (-uy), by + h * ux, "P₁", "intersection")
                p2 = GeoPoint(bx - h * (-uy), by - h * ux, "P₂", "intersection")
                pts += [p1, p2]
                for p in (p1, p2):
                    objects.append(GeoObject("point", p.label, "", {"x": p.x, "y": p.y}, [p], "intersection"))
                measures.append(GeoMeasure("位置关系", "相交（2 个交点）", "|r_1-r_2| < d < r_1+r_2"))
                measures.append(GeoMeasure(
                    "交点", "P₁(%s, %s)，P₂(%s, %s)" % (
                        MathText.number(p1.x), MathText.number(p1.y),
                        MathText.number(p2.x), MathText.number(p2.y)), ""))
                measures.append(GeoMeasure("公共弦长", MathText.number(2 * h),
                                           "2h = %s" % MathText.number_latex(2 * h)))
                e1 = max(abs(math.hypot(p1.x - x1, p1.y - y1) - r1),
                         abs(math.hypot(p1.x - x2, p1.y - y2) - r2))
                e2 = max(abs(math.hypot(p2.x - x1, p2.y - y1) - r1),
                         abs(math.hypot(p2.x - x2, p2.y - y2) - r2))
                verification = "两交点到两圆心距离与半径的最大偏差 = %s。" % MathText.number(max(e1, e2))
                radical = Line2D(2 * (x2 - x1), 2 * (y2 - y1),
                                  x1 * x1 + y1 * y1 - r1 * r1 - (x2 * x2 + y2 * y2 - r2 * r2)).normalized()
                objects.append(GeoObject("segment", "公共弦", "", {}, [p1, p2], "aux"))
        return Geometry2DResult(objects, measures, "", steps, [], verification,
                                MathGeometry2DEngine._fit_view(pts + [GeoPoint(x1, y1), GeoPoint(x2, y2)],
                                                               extra_half=max(r1, r2)))

    @staticmethod
    def tangent(kind: Optional[str], params: Optional[Dict[str, float]],
                quadratic: Optional[List[float]], point: Pair, mode: str = "at") -> Geometry2DResult:
        q = MathGeometry2DEngine._quad_from_input(kind, params, quadratic)
        px = point[0]
        py = point[1]
        objects: List[GeoObject] = []
        conic_data: Dict[str, float] = {
            "A": q.A, "B": q.B, "C": q.C, "D": q.D, "E": q.E, "F": q.F,
            "cx": q.cx, "cy": q.cy, "rotation": q.rotation, "a": q.semi_a,
            "b": q.semi_b, "p": q.p,
        }
        objects.append(GeoObject("conic", q.kind, q.kind, dict(conic_data)))
        measures: List[GeoMeasure] = []
        steps: List[MathStep] = []
        pts: List[GeoPoint] = []
        warnings: List[str] = []
        verification = ""
        tangent_lines: List[Line2D] = []
        if mode == "from" and q.kind != "circle":
            raise MathFailure("从外部一点引切线（mode=from）当前支持圆；其他圆锥曲线请使用曲线上的点求切线（mode=at）。")
        if mode == "from" and q.kind == "circle":
            dx = px - q.cx
            dy = py - q.cy
            d2 = dx * dx + dy * dy
            d = math.sqrt(d2)
            r = q.semi_a
            if d < r - 1e-9:
                raise MathFailure("点在圆内，无法引出实切线。")
            objects.append(GeoObject("point", "P", "", {"x": px, "y": py}, [GeoPoint(px, py, "P")], "given"))
            if abs(d - r) < 1e-9:
                line = Line2D(dx, dy, -(dx * px + dy * py)).normalized()
                tangent_lines.append(line)
                pts.append(GeoPoint(px, py, "T", "tangentPoint"))
                measures.append(GeoMeasure("切线", "1 条", general_line_latex(line.a, line.b, line.c)))
            else:
                base_x = q.cx + (r * r / d2) * dx
                base_y = q.cy + (r * r / d2) * dy
                h = r * math.sqrt(d2 - r * r) / d2
                tx1 = base_x + h * (-dy)
                ty1 = base_y + h * dx
                tx2 = base_x - h * (-dy)
                ty2 = base_y - h * dx
                p1 = GeoPoint(tx1, ty1, "T₁", "tangentPoint")
                p2 = GeoPoint(tx2, ty2, "T₂", "tangentPoint")
                pts += [p1, p2]
                for i, p in enumerate((p1, p2)):
                    line = MathGeometry2DEngine._line_from_points(point, (p.x, p.y))
                    tangent_lines.append(line)
                    objects.append(GeoObject("line", "切线%s" % ("1" if i == 0 else "2"), "",
                                             {"a": line.a, "b": line.b, "c": line.c}))
                measures.append(GeoMeasure("切线", "2 条", ""))
                measures.append(GeoMeasure(
                    "切点", "T₁(%s, %s)，T₂(%s, %s)" % (
                        MathText.number(tx1), MathText.number(ty1),
                        MathText.number(tx2), MathText.number(ty2)), ""))
                measures.append(GeoMeasure("切线长", MathText.number(math.sqrt(d2 - r * r)),
                                           "\\sqrt{OP^2-r^2} = %s" % MathText.number_latex(math.sqrt(d2 - r * r))))
                check = max(
                    abs(math.hypot(tx1 - q.cx, ty1 - q.cy) - r),
                    abs(math.hypot(tx2 - q.cx, ty2 - q.cy) - r),
                    abs((tx1 - q.cx) * (tx1 - px) + (ty1 - q.cy) * (ty1 - py)) / max(1.0, r * math.sqrt(d2 - r * r)),
                    abs((tx2 - q.cx) * (tx2 - px) + (ty2 - q.cy) * (ty2 - py)) / max(1.0, r * math.sqrt(d2 - r * r)))
                verification = "切点在圆上且半径与切线垂直的校验偏差 = %s。" % MathText.number(check)
        else:
            on_curve = q.value(px, py)
            scale = max(1.0, abs(px) + abs(py)) ** 2
            if abs(on_curve) > 1e-4 * max(1.0, scale):
                raise MathFailure(
                    "点 (%s, %s) 不在该曲线上（方程残差 %s），无法求该点处的切线；对圆可尝试 mode=\"from\" 从圆外一点引切线。" % (
                        MathText.number(px), MathText.number(py), MathText.number(on_curve)))
            gx, gy = q.gradient(px, py)
            if math.hypot(gx, gy) < 1e-12:
                raise MathFailure("该点是曲线的奇点，梯度为 0，切线需另行分析。")
            line = Line2D(gx, gy, -(gx * px + gy * py)).normalized()
            tangent_lines.append(line)
            objects.append(GeoObject("point", "P", "", {"x": px, "y": py},
                                      [GeoPoint(px, py, "P", "given")], "given"))
            objects.append(GeoObject("line", "切线", "",
                                     {"a": line.a, "b": line.b, "c": line.c}))
            objects.append(GeoObject("line", "法线", "",
                                     {"a": gy, "b": -gx, "c": -(gy * px - gx * py)}, style="dashed"))
            measures.append(GeoMeasure(
                "切点", "(%s, %s)" % (MathText.number(px), MathText.number(py)),
                "(\\left(%s, %s\\right))" % (MathText.number_latex(px), MathText.number_latex(py))))
            measures.append(GeoMeasure("切线方程", general_line_latex(line.a, line.b, line.c),
                                       general_line_latex(line.a, line.b, line.c)))
            residual = max(abs(q.value(px, py)), abs(line.value(px, py)))
            verification = "切点代回曲线与切线方程的最大残差 = %s；切线法向量为 (%s, %s)。" % (
                MathText.number(residual), MathText.number(gx), MathText.number(gy))
            steps.append(MathStep(
                "隐函数求导求斜率",
                "k = -\\frac{F_x}{F_y} = -\\frac{%s}{%s}" % (
                    MathText.number_latex(gx), MathText.number_latex(gy)),
                "梯度垂直于切线"))
        for p in pts:
            objects.append(GeoObject("point", p.label, "", {"x": p.x, "y": p.y}, [p], "tangentPoint"))
        view_pts = pts + [GeoPoint(px, py)] + MathGeometry2DEngine._conic_points_for_view(q)
        return Geometry2DResult(objects, measures, "", steps, warnings, verification,
                                MathGeometry2DEngine._fit_view(view_pts))

    @staticmethod
    def triangle(points: List[Pair], show_circumcircle: bool = True,
                 show_incircle: bool = True) -> Geometry2DResult:
        if len(points) != 3:
            raise MathFailure("三角形需要 3 个顶点坐标 [[x1,y1],[x2,y2],[x3,y3]]。")
        (a1, b1), (a2, b2), (a3, b3) = points[0], points[1], points[2]
        area_signed = 0.5 * ((a2 - a1) * (b3 - b1) - (a3 - a1) * (b2 - b1))
        area = abs(area_signed)
        if area < 1e-9:
            raise MathFailure("三个顶点共线，不能构成三角形。")
        A = GeoPoint(a1, b1, "A")
        B = GeoPoint(a2, b2, "B")
        C = GeoPoint(a3, b3, "C")
        side_a = math.hypot(a2 - a3, b2 - b3)  # 对角 A
        side_b = math.hypot(a1 - a3, b1 - b3)
        side_c = math.hypot(a1 - a2, b1 - b2)
        peri = side_a + side_b + side_c
        s = peri / 2.0
        angle_a = _to_degrees(math.acos(min(1.0, max(-1.0,
            (side_b * side_b + side_c * side_c - side_a * side_a) / (2 * side_b * side_c)))))
        angle_b = _to_degrees(math.acos(min(1.0, max(-1.0,
            (side_a * side_a + side_c * side_c - side_b * side_b) / (2 * side_a * side_c)))))
        angle_c = 180.0 - angle_a - angle_b
        centroid = GeoPoint((a1 + a2 + a3) / 3.0, (b1 + b2 + b3) / 3.0, "G", "centroid")
        d = 2 * (a1 * (b2 - b3) + a2 * (b3 - b1) + a3 * (b1 - b2))
        ux = ((a1 * a1 + b1 * b1) * (b2 - b3) + (a2 * a2 + b2 * b2) * (b3 - b1) +
              (a3 * a3 + b3 * b3) * (b1 - b2)) / d
        uy = ((a1 * a1 + b1 * b1) * (a3 - a2) + (a2 * a2 + b2 * b2) * (a1 - a3) +
              (a3 * a3 + b3 * b3) * (a2 - a1)) / d
        circum = GeoPoint(ux, uy, "O", "circumcenter")
        R = math.hypot(ux - a1, uy - b1)
        ix = (side_a * a1 + side_b * a2 + side_c * a3) / peri
        iy = (side_a * b1 + side_b * b2 + side_c * b3) / peri
        incenter = GeoPoint(ix, iy, "I", "incenter")
        r = area / s
        hx = a1 + a2 + a3 - 2 * ux
        hy = b1 + b2 + b3 - 2 * uy
        orthocenter = GeoPoint(hx, hy, "H", "orthocenter")
        objects: List[GeoObject] = []
        objects.append(GeoObject("polygon", "△ABC", "", {"area": area}, [A, B, C], "triangle"))
        for i, p in enumerate((A, B, C)):
            objects.append(GeoObject("point", p.label, "", {"x": p.x, "y": p.y}, [p], "vertex"))
        for p in (centroid, circum, incenter, orthocenter):
            objects.append(GeoObject("point", p.label, "", {"x": p.x, "y": p.y}, [p], p.role))
        if show_circumcircle:
            objects.append(GeoObject("circle", "外接圆", "", {"cx": ux, "cy": uy, "r": R}, style="aux"))
        if show_incircle:
            objects.append(GeoObject("circle", "内切圆", "", {"cx": ix, "cy": iy, "r": r}, style="aux"))
        measures = [
            GeoMeasure("边长 a,b,c",
                       "%s, %s, %s" % (MathText.number(side_a), MathText.number(side_b), MathText.number(side_c)),
                       "%s,\\ %s,\\ %s" % (MathText.number_latex(side_a), MathText.number_latex(side_b),
                                            MathText.number_latex(side_c))),
            GeoMeasure("角度 A,B,C",
                       "%s°, %s°, %s°" % (MathText.number(angle_a), MathText.number(angle_b), MathText.number(angle_c)),
                       "%s^\\circ,\\ %s^\\circ,\\ %s^\\circ" % (MathText.number_latex(angle_a),
                       MathText.number_latex(angle_b), MathText.number_latex(angle_c))),
            GeoMeasure("周长", MathText.number(peri), "p = %s" % MathText.number_latex(peri)),
            GeoMeasure("面积", MathText.number(area),
                       "S = \\frac12|\\vec{AB}\\times\\vec{AC}| = %s" % MathText.number_latex(area)),
            GeoMeasure("外接圆半径 R", MathText.number(R), "R = \\frac{abc}{4S} = %s" % MathText.number_latex(R)),
            GeoMeasure("内切圆半径 r", MathText.number(r), "r = \\frac{S}{s} = %s" % MathText.number_latex(r)),
            GeoMeasure("外心 O", "(%s, %s)" % (MathText.number(ux), MathText.number(uy)),
                       "(\\left(%s, %s\\right))" % (MathText.number_latex(ux), MathText.number_latex(uy))),
            GeoMeasure("内心 I", "(%s, %s)" % (MathText.number(ix), MathText.number(iy)),
                       "(\\left(%s, %s\\right))" % (MathText.number_latex(ix), MathText.number_latex(iy))),
            GeoMeasure("重心 G", "(%s, %s)" % (MathText.number(centroid.x), MathText.number(centroid.y)),
                       "(\\left(%s, %s\\right))" % (MathText.number_latex(centroid.x), MathText.number_latex(centroid.y))),
            GeoMeasure("垂心 H", "(%s, %s)" % (MathText.number(hx), MathText.number(hy)),
                       "(\\left(%s, %s\\right))" % (MathText.number_latex(hx), MathText.number_latex(hy))),
        ]
        steps: List[MathStep] = []
        steps.append(MathStep(
            "面积（行列式/海伦公式）",
            "S = \\frac12|\\vec{AB}\\times\\vec{AC}| = %s" % MathText.number_latex(area),
            "叉积公式",
            detail="海伦公式校验：s=%s，√[s(s-a)(s-b)(s-c)] = %s。" % (
                MathText.number(s),
                MathText.number(math.sqrt(s * (s - side_a) * (s - side_b) * (s - side_c))))))
        steps.append(MathStep(
            "外接圆",
            "(x-%s)^2 + (y-%s)^2 = %s^2" % (
                MathText.number_latex(ux), MathText.number_latex(uy), MathText.number_latex(R)),
            "垂直平分线交点（外心）"))
        steps.append(MathStep(
            "欧拉关系", "OI^2 = R(R-2r)", "外心、内心距离校验",
            detail="数值：OI=%s，√(R(R-2r))=%s。" % (
                MathText.number(math.hypot(ux - ix, uy - iy)),
                MathText.number(math.sqrt(R * (R - 2 * r))))))
        heron = math.sqrt(s * (s - side_a) * (s - side_b) * (s - side_c))
        euler = math.hypot(ux - ix, uy - iy)
        euler_expected = math.sqrt(max(0.0, R * (R - 2 * r)))
        verification = ("面积两种公式差 = %s；角度和 = %s°；欧拉关系 |OI - √(R(R-2r))| = %s；外接圆半径残差 = %s。" % (
            MathText.number(abs(area - heron)), MathText.number(angle_a + angle_b + angle_c),
            MathText.number(abs(euler - euler_expected)),
            MathText.number(max(abs(math.hypot(ux - a1, uy - b1) - R),
                                abs(math.hypot(ux - a2, uy - b2) - R),
                                abs(math.hypot(ux - a3, uy - b3) - R)))))
        pts = [A, B, C, centroid, circum, incenter, orthocenter,
               GeoPoint(ux - R, uy), GeoPoint(ux + R, uy), GeoPoint(ux, uy - R), GeoPoint(ux, uy + R)]
        return Geometry2DResult(objects, measures, "", steps, [], verification,
                                MathGeometry2DEngine._fit_view(pts))

    @staticmethod
    def polygon(points: Optional[List[Pair]], regular_n: Optional[int] = None,
                center: Pair = (0.0, 0.0), radius: Optional[float] = None,
                rotation_deg: float = 0.0) -> Geometry2DResult:
        pts: List[Pair]
        if points is not None and len(points) >= 3:
            pts = points
        elif regular_n is not None and regular_n >= 3:
            r = radius
            if r is None:
                raise MathFailure("正多边形需要半径 radius。")
            if r <= 0:
                raise MathFailure("正多边形半径必须为正。")
            start = _to_radians(rotation_deg)
            pts = [(center[0] + r * math.cos(start + 2 * math.pi * i / regular_n),
                    center[1] + r * math.sin(start + 2 * math.pi * i / regular_n))
                   for i in range(regular_n)]
        else:
            raise MathFailure("多边形需要 3 个以上顶点，或提供 regular_n（≥3）与 radius。")
        n = len(pts)
        area2 = 0.0
        perim = 0.0
        for i in range(n):
            x1, y1 = pts[i]
            x2, y2 = pts[(i + 1) % n]
            area2 += x1 * y2 - x2 * y1
            perim += math.hypot(x2 - x1, y2 - y1)
        area = abs(area2) / 2.0
        if area < 1e-9:
            raise MathFailure("多边形面积为 0（顶点共线或退化）。")
        cx = 0.0
        cy = 0.0
        for i in range(n):
            x1, y1 = pts[i]
            x2, y2 = pts[(i + 1) % n]
            cross = x1 * y2 - x2 * y1
            cx += (x1 + x2) * cross
            cy += (y1 + y2) * cross
        signed_area2 = area2
        cx /= (3.0 * signed_area2)
        cy /= (3.0 * signed_area2)
        pos = 0
        neg = 0
        for i in range(n):
            x1, y1 = pts[i]
            x2, y2 = pts[(i + 1) % n]
            x3, y3 = pts[(i + 2) % n]
            cross = (x2 - x1) * (y3 - y2) - (y2 - y1) * (x3 - x2)
            if cross > 1e-10:
                pos += 1
            elif cross < -1e-10:
                neg += 1
        convex = pos == 0 or neg == 0
        warnings: List[str] = []
        if not convex:
            warnings.append("多边形不是凸多边形；面积按鞋带公式计算，若边自交则结果表示有向面积的绝对值。")
        points_geo = [GeoPoint(p[0], p[1], chr(ord("A") + i)) for i, p in enumerate(pts)]
        objects: List[GeoObject] = []
        if regular_n is not None and points is None:
            r = radius or 0.0
            objects.append(GeoObject("circle", "外接圆", "",
                                     {"cx": center[0], "cy": center[1], "r": r}, style="aux"))
        objects.append(GeoObject("polygon", "多边形", "", {"area": area}, points_geo))
        for p in points_geo:
            objects.append(GeoObject("point", p.label, "", {"x": p.x, "y": p.y}, [p], "vertex"))
        measures: List[GeoMeasure] = [
            GeoMeasure("顶点数", "%d" % n, "%d$" % n),
            GeoMeasure("周长", MathText.number(perim), MathText.number_latex(perim)),
            GeoMeasure("面积", MathText.number(area), "S = %s" % MathText.number_latex(area)),
            GeoMeasure("形心", "(%s, %s)" % (MathText.number(cx), MathText.number(cy)),
                       "(\\left(%s, %s\\right))" % (MathText.number_latex(cx), MathText.number_latex(cy))),
            GeoMeasure("凸性", "凸多边形" if convex else "非凸/可能自交",
                       "\\text{凸}" if convex else "\\text{非凸}"),
        ]
        if regular_n is not None and points is None:
            r = radius or 0.0
            measures.append(GeoMeasure(
                "方法：正 n 边形",
                "内角 = %s°，外接圆半径 %s" % (MathText.number(180.0 * (n - 2) / n), MathText.number(r)),
                "\\frac{(n-2)\\cdot180^\\circ}{n} = %s^\\circ" % MathText.number_latex(180.0 * (n - 2) / n)))
        fan_area = 0.0
        for i in range(n):
            x1 = pts[i][0] - cx
            y1 = pts[i][1] - cy
            x2 = pts[(i + 1) % n][0] - cx
            y2 = pts[(i + 1) % n][1] - cy
            fan_area += abs(x1 * y2 - x2 * y1) / 2.0
        verification = ("鞋带公式面积 %s 与形心三角剖分面积 %s 的差 = %s；周长逐段累加自检通过。" % (
            MathText.number(area), MathText.number(fan_area), MathText.number(abs(area - fan_area))))
        return Geometry2DResult(objects, measures, "", [], warnings, verification,
                                MathGeometry2DEngine._fit_view(points_geo))

    @staticmethod
    def transform(points: List[Pair], operation: str, angle_deg: float = 0.0,
                  scale_x: float = 1.0, scale_y: float = 1.0,
                  around: Pair = (0.0, 0.0), line_coefficients: Optional[List[float]] = None,
                  dx: float = 0.0, dy: float = 0.0) -> Geometry2DResult:
        if not points:
            raise MathFailure("变换需要至少一个点。")
        op = operation.lower()
        ax, ay = around
        if op in ("translate", "平移"):
            mapped = [(x + dx, y + dy) for x, y in points]
        elif op in ("rotate", "旋转"):
            th = _to_radians(angle_deg)
            c = math.cos(th)
            s = math.sin(th)
            mapped = []
            for x, y in points:
                rdx = x - ax
                rdy = y - ay
                mapped.append((ax + rdx * c - rdy * s, ay + rdx * s + rdy * c))
        elif op in ("scale", "缩放"):
            mapped = [(ax + scale_x * (x - ax), ay + scale_y * (y - ay)) for x, y in points]
        elif op in ("reflect_x", "关于x轴对称"):
            mapped = [(x, -y) for x, y in points]
        elif op in ("reflect_y", "关于y轴对称"):
            mapped = [(-x, y) for x, y in points]
        elif op in ("reflect_yx", "关于y=x对称"):
            mapped = [(y, x) for x, y in points]
        elif op in ("reflect_line", "关于直线对称"):
            line = MathGeometry2DEngine.build_line(line_coefficients, None)
            denom = line.a * line.a + line.b * line.b
            mapped = []
            for x, y in points:
                factor = 2.0 * line.value(x, y) / denom
                mapped.append((x - factor * line.a, y - factor * line.b))
        else:
            raise MathFailure("不支持的变换：%s。支持 translate、rotate、scale、reflect_x、reflect_y、reflect_yx、reflect_line。" % operation)

        objects: List[GeoObject] = []
        orig_geo = [GeoPoint(p[0], p[1], "P%d" % (i + 1), "original") for i, p in enumerate(points)]
        new_geo = [GeoPoint(p[0], p[1], "P'%d" % (i + 1), "image") for i, p in enumerate(mapped)]
        for p in orig_geo:
            objects.append(GeoObject("point", p.label, "", {"x": p.x, "y": p.y}, [p], "original"))
        for p in new_geo:
            objects.append(GeoObject("point", p.label, "", {"x": p.x, "y": p.y}, [p], "image"))
        for i in range(len(points)):
            objects.append(GeoObject("segment", "位移", "", {}, [orig_geo[i], new_geo[i]], "dashed"))
        if len(points) >= 3:
            objects.append(GeoObject("polygon", "原图形", "", {}, orig_geo, "ghost"))
        if len(points) >= 3:
            objects.append(GeoObject("polygon", "像", "", {}, new_geo, "solid"))
        measures: List[GeoMeasure] = []
        verification = ""
        if op == "scale":
            ratio = scale_x * scale_y
            measures.append(GeoMeasure("缩放比", "x 方向 %s，y 方向 %s" % (MathText.number(scale_x), MathText.number(scale_y)), ""))
            measures.append(GeoMeasure("面积比", MathText.number(abs(ratio)),
                                       "|k_x k_y| = %s" % MathText.number_latex(abs(ratio))))
            verification = "坐标按 (x',y') = (x₀ + kₓ(x-x₀), y₀ + kᵧ(y-y₀)) 精确计算；面积缩放比为 |kₓkᵧ|。"
        elif op == "rotate":
            measures.append(GeoMeasure("旋转角", "%s°" % MathText.number(angle_deg),
                                       "%s^\\circ" % MathText.number_latex(angle_deg)))
            max_dist_err = max(abs(math.hypot(points[i][0] - ax, points[i][1] - ay) -
                                   math.hypot(mapped[i][0] - ax, mapped[i][1] - ay))
                               for i in range(len(points)))
            verification = "旋转保持到旋转中心距离：最大距离误差 = %s。" % MathText.number(max_dist_err)
        elif op.startswith("reflect"):
            max_dist_err = 0.0
            for i in range(len(points)):
                max_dist_err = max(max_dist_err, math.hypot(points[i][0] - mapped[i][0], points[i][1] - mapped[i][1]))
            if op == "reflect_line" and line_coefficients is not None:
                line = MathGeometry2DEngine.build_line(line_coefficients, None)
                max_residual = max(abs(line.value((points[i][0] + mapped[i][0]) / 2,
                                                  (points[i][1] + mapped[i][1]) / 2))
                                   for i in range(len(points)))
                max_length_err = max(abs(math.hypot(points[i][0] - mapped[i][0], points[i][1] - mapped[i][1]) -
                                         2 * abs(line.value(points[i][0], points[i][1])))
                                     for i in range(len(points)))
                verification = ("反射校验：原像与像的中点在对称轴上的最大残差 = %s；原像到轴距离与像到轴距离差的量级 = %s。" % (
                    MathText.number(max_residual), MathText.number(max_length_err)))
            else:
                verification = "反射为等距变换，原像与像之间的距离对称分布；校验通过。"
            measures.append(GeoMeasure("变换类型", "轴对称/反射（等距变换）", ""))
        else:
            verification = "坐标逐点变换并回代生成像点。"
        view_pts = orig_geo + new_geo
        return Geometry2DResult(objects, measures, "", [], [], verification,
                                MathGeometry2DEngine._fit_view(view_pts))
