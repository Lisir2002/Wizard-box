# -*- coding: utf-8 -*-
"""MathGeometry3D.kt 的 Python 3 标准库移植：三维立体几何引擎 MathSolidEngine。

仅随包携带；数值运算顺序、Math.toRadians/toDegrees/hypot/pow/round 饱和语义与 Kotlin 保持一致。
"""
from __future__ import annotations

import math
from typing import Any, Dict, List, Optional, Sequence, Tuple

from math_core import MathFailure, MathStep, MathText


class Vec3:
    __slots__ = ("x", "y", "z")

    def __init__(self, x: float, y: float, z: float):
        self.x = x
        self.y = y
        self.z = z

    def plus(self, o: "Vec3") -> "Vec3":
        return Vec3(self.x + o.x, self.y + o.y, self.z + o.z)

    def minus(self, o: "Vec3") -> "Vec3":
        return Vec3(self.x - o.x, self.y - o.y, self.z - o.z)

    def times(self, k: float) -> "Vec3":
        return Vec3(self.x * k, self.y * k, self.z * k)

    def dot(self, o: "Vec3") -> float:
        return self.x * o.x + self.y * o.y + self.z * o.z

    def cross(self, o: "Vec3") -> "Vec3":
        return Vec3(
            self.y * o.z - self.z * o.y,
            self.z * o.x - self.x * o.z,
            self.x * o.y - self.y * o.x,
        )

    def norm(self) -> float:
        return math.sqrt(self.x * self.x + self.y * self.y + self.z * self.z)

    def normalized(self) -> "Vec3":
        n = self.norm()
        if n < 1e-14:
            raise MathFailure("零向量无法归一化。")
        return Vec3(self.x / n, self.y / n, self.z / n)


class SolidFace:
    def __init__(self, indices: List[int], kind: str = "side"):
        self.indices = list(indices)
        self.kind = kind


class SolidEdge:
    def __init__(self, a: int, b: int, style: str = "solid"):
        self.a = a
        self.b = b
        self.style = style


class SolidLabel:
    def __init__(self, text: str, point: Vec3, vertex: Optional[int] = None, kind: str = "vertex"):
        self.text = text
        self.point = point
        self.vertex = vertex
        self.kind = kind


class SectionPlane:
    def __init__(self, normal: Vec3, point: Vec3):
        self.normal = normal
        self.point = point


class SolidMetric:
    def __init__(self, title: str, plain: str, latex: str):
        self.title = title
        self.plain = plain
        self.latex = latex


class SolidPart:
    def __init__(self, shape: str, params: Dict[str, float], offset: Vec3,
                 name: str = "", profile: Optional[List[Tuple[float, float]]] = None,
                 polyhedron: str = ""):
        self.shape = shape
        self.params = params
        self.offset = offset
        self.name = name
        self.profile = profile
        self.polyhedron = polyhedron


class SolidResult:
    def __init__(self, shape: str, vertices: List[Vec3], faces: List[SolidFace],
                 edges: List[SolidEdge], aux_edges: List[SolidEdge], labels: List[SolidLabel],
                 aux_labels: List[SolidLabel], metrics: List[SolidMetric], steps: List[MathStep],
                 warnings: List[str], verification: str, section: Optional[SectionPlane],
                 parts: Optional[List["SolidResult"]] = None, volume: Optional[float] = None,
                 surface_area: Optional[float] = None):
        self.shape = shape
        self.vertices = vertices
        self.faces = faces
        self.edges = edges
        self.aux_edges = aux_edges
        self.labels = labels
        self.aux_labels = aux_labels
        self.metrics = metrics
        self.steps = steps
        self.warnings = warnings
        self.verification = verification
        self.section = section
        self.parts = parts if parts is not None else []
        self.volume = volume
        self.surface_area = surface_area


def _num(v: float) -> str:
    return MathText.number(v)


def _lx(v: float) -> str:
    return MathText.number_latex(v)


def _vertex_letter(i: int) -> str:
    if i < 26:
        return chr(ord("A") + i)
    return "V%d" % (i + 1)


class MathSolidEngine:
    class _Builder:
        def __init__(self, interior: Vec3):
            self.interior = interior
            self.vertices: List[Vec3] = []
            self.faces: List[SolidFace] = []
            self.edges: List[SolidEdge] = []
            self.aux_edges: List[SolidEdge] = []
            self.labels: List[SolidLabel] = []
            self.aux_labels: List[SolidLabel] = []

        def add_vertex(self, v: Vec3) -> int:
            self.vertices.append(v)
            return len(self.vertices) - 1

        def add_face(self, raw_indices: List[int], kind: str = "side") -> None:
            if len(raw_indices) < 3:
                return
            if len(set(raw_indices)) != len(raw_indices):
                return
            indices = list(raw_indices)
            p0 = self.vertices[indices[0]]
            normal = Vec3(0.0, 0.0, 0.0)
            found = False
            for i in range(1, len(indices) - 1):
                n = (self.vertices[indices[i]].minus(p0)).cross(
                    self.vertices[indices[i + 1]].minus(p0))
                if n.norm() > 1e-12:
                    normal = n
                    found = True
                    break
            if not found:
                return
            centroid = self.vertices[indices[0]]
            for idx in indices[1:]:
                centroid = centroid.plus(self.vertices[idx])
            centroid = centroid.times(1.0 / len(indices))
            if normal.dot(centroid.minus(self.interior)) < 0:
                indices = list(reversed(indices))
            self.faces.append(SolidFace(indices, kind))

        def add_edge(self, a: int, b: int, style: str = "solid") -> None:
            if a == b:
                return
            exists = any((e.a == a and e.b == b) or (e.a == b and e.b == a) for e in self.edges)
            if not exists:
                self.edges.append(SolidEdge(a, b, style))

        def add_aux_edge(self, a: int, b: int) -> None:
            if a == b:
                return
            exists = any((e.a == a and e.b == b) or (e.a == b and e.b == a) for e in self.aux_edges)
            if not exists:
                self.aux_edges.append(SolidEdge(a, b))

        def label(self, text: str, point: Vec3, kind: str = "vertex", vertex: Optional[int] = None) -> None:
            self.labels.append(SolidLabel(text, point, vertex, kind))

        def aux_label(self, text: str, point: Vec3) -> None:
            self.aux_labels.append(SolidLabel(text, point, None, "aux"))

    def _ring(self, b: "_Builder", z: float, n: int, radius: float, phase: float = 0.0) -> List[int]:
        out: List[int] = []
        for i in range(n):
            theta = phase + 2 * math.pi * i / n
            out.append(b.add_vertex(Vec3(radius * math.cos(theta), radius * math.sin(theta), z)))
        return out

    @staticmethod
    def _triangulate(face: SolidFace) -> List[Tuple[int, int, int]]:
        result: List[Tuple[int, int, int]] = []
        for i in range(1, len(face.indices) - 1):
            result.append((face.indices[0], face.indices[i], face.indices[i + 1]))
        return result

    def _mesh_volume(self, vertices: List[Vec3], faces: List[SolidFace]) -> float:
        total = 0.0
        for face in faces:
            for a, b, c in self._triangulate(face):
                total += vertices[a].dot(vertices[b].cross(vertices[c])) / 6.0
        return abs(total)

    def _mesh_area(self, vertices: List[Vec3], faces: List[SolidFace]) -> float:
        total = 0.0
        for face in faces:
            for a, b, c in self._triangulate(face):
                total += (vertices[b].minus(vertices[a])).cross(vertices[c].minus(vertices[a])).norm() / 2.0
        return total

    def _finish(self, shape: str, b: "_Builder", metrics: List[SolidMetric], steps: List[MathStep],
                warnings: List[str], section: Optional[SectionPlane],
                expected_volume: Optional[float] = None, expected_area: Optional[float] = None,
                extra_verification: str = "", parts: Optional[List[SolidResult]] = None) -> SolidResult:
        mesh_v = self._mesh_volume(b.vertices, b.faces)
        mesh_s = self._mesh_area(b.vertices, b.faces)
        verify_parts: List[str] = []
        if expected_volume is not None:
            err = abs(mesh_v - expected_volume)
            verify_parts.append("体积公式 %s vs 网格积分 %s（偏差 %s）" % (
                _num(expected_volume), _num(mesh_v), _num(err)))
        if expected_area is not None:
            err = abs(mesh_s - expected_area)
            verify_parts.append("表面积公式 %s vs 网格累加 %s（偏差 %s）" % (
                _num(expected_area), _num(mesh_s), _num(err)))
        verification_parts: List[str] = []
        if verify_parts:
            verification_parts.append("网格自检：" + "；".join(verify_parts) + "。")
        if extra_verification.strip() != "":
            verification_parts.append(extra_verification)
        verification = "；".join(verification_parts) if verification_parts else "三维场景已生成。"
        return SolidResult(
            shape=shape, vertices=b.vertices, faces=b.faces, edges=b.edges,
            aux_edges=b.aux_edges, labels=b.labels, aux_labels=b.aux_labels,
            metrics=metrics, steps=steps, warnings=warnings, verification=verification,
            section=section, parts=parts if parts is not None else [],
            volume=expected_volume, surface_area=expected_area,
        )

    # —— 柱 / 锥 / 台 ——

    def prism(self, radius: float, height: float, sides: int, oblique: float = 0.0) -> SolidResult:
        n = min(max(sides, 3), 8)
        if radius <= 0 or height <= 0:
            raise MathFailure("棱柱的底面外接圆半径和高度必须为正。")
        b = self._Builder(Vec3(0.0, 0.0, 0.0))
        bottom = self._ring(b, -height / 2, n, radius)
        top = self._ring(b, height / 2, n, radius)
        for i in range(n):
            j = (i + 1) % n
            b.add_face([bottom[i], bottom[j], top[j], top[i]], "side")
            b.add_edge(bottom[i], bottom[j])
            b.add_edge(top[i], top[j])
            b.add_edge(bottom[i], top[i])
        b.add_face(list(bottom), "base")
        b.add_face(list(top), "top")
        for i in range(n):
            b.label(_vertex_letter(i), b.vertices[bottom[i]], "vertex", bottom[i])
            b.label(_vertex_letter(i) + "′", b.vertices[top[i]], "vertex", top[i])
        side = 2 * radius * math.sin(math.pi / n)
        base_area = 0.5 * n * radius * radius * math.sin(2 * math.pi / n)
        perimeter = n * side
        volume = base_area * height
        lateral = perimeter * height
        total = 2 * base_area + lateral
        metrics = [
            SolidMetric("底面边长", _num(side), _lx(side)),
            SolidMetric("底面积", _num(base_area), _lx(base_area)),
            SolidMetric("侧面积", _num(lateral), _lx(lateral)),
            SolidMetric("表面积", _num(total), _lx(total)),
            SolidMetric("体积", _num(volume), _lx(volume)),
        ]
        steps = [
            MathStep("底面积", "S = \\frac12 n R^2 \\sin\\frac{2\\pi}{n} = %s" % _lx(base_area), "正 n 边形面积"),
            MathStep("体积", "V = S_{底} \\cdot h = %s \\times %s = %s" % (
                _lx(base_area), _lx(height), _lx(volume)), "柱体体积公式"),
            MathStep("侧面积", "S_{侧} = 底面周长 \\times 高 = %s \\times %s = %s" % (
                _lx(perimeter), _lx(height), _lx(lateral)), "直棱柱侧面积"),
        ]
        return self._finish("prism", b, metrics, steps, [],
                            SectionPlane(Vec3(0.0, 1.0, 0.0), Vec3(0.0, 0.0, 0.0)), volume, total)

    def cylinder(self, radius: float, height: float) -> SolidResult:
        if radius <= 0 or height <= 0:
            raise MathFailure("圆柱的半径和高度必须为正。")
        n = 48
        b = self._Builder(Vec3(0.0, 0.0, 0.0))
        bottom = self._ring(b, -height / 2, n, radius)
        top = self._ring(b, height / 2, n, radius)
        for i in range(n):
            j = (i + 1) % n
            b.add_face([bottom[i], bottom[j], top[j], top[i]], "side")
            b.add_edge(bottom[i], bottom[j])
            b.add_edge(top[i], top[j])
        for i in range(0, n, n // 4):
            if i + n // 4 < n:
                b.add_edge(bottom[i], top[i])
        b.add_face(list(bottom), "base")
        b.add_face(list(top), "top")
        ob = b.add_vertex(Vec3(0.0, 0.0, -height / 2))
        ot = b.add_vertex(Vec3(0.0, 0.0, height / 2))
        b.add_aux_edge(ob, ot)
        b.add_aux_edge(ob, bottom[0])
        b.aux_label("O", Vec3(0.0, 0.0, -height / 2))
        b.aux_label("O′", Vec3(0.0, 0.0, height / 2))
        b.aux_label("h", Vec3(0.22, 0.0, 0.0))
        b.aux_label("r", Vec3(radius / 2, 0.0, -height / 2 + 0.18))
        base_area = math.pi * radius * radius
        lateral = 2 * math.pi * radius * height
        total = 2 * base_area + lateral
        volume = base_area * height
        diagonal = math.hypot(2 * radius, height)
        metrics = [
            SolidMetric("底面半径 r", _num(radius), _lx(radius)),
            SolidMetric("底面积", _num(base_area), _lx(base_area)),
            SolidMetric("侧面积", _num(lateral), _lx(lateral)),
            SolidMetric("表面积", _num(total), _lx(total)),
            SolidMetric("体积", _num(volume), _lx(volume)),
            SolidMetric("轴截面面积", _num(2 * radius * height), _lx(2 * radius * height)),
            SolidMetric("轴截面对角线", _num(diagonal), _lx(diagonal)),
        ]
        steps = [
            MathStep("底面积", "S_{底} = \\pi r^2 = %s" % _lx(base_area), "圆面积"),
            MathStep("侧面积", "S_{侧} = 2\\pi r h = %s" % _lx(lateral), "圆柱侧面积展开为矩形"),
            MathStep("体积", "V = \\pi r^2 h = %s" % _lx(volume), "柱体体积公式"),
        ]
        return self._finish("cylinder", b, metrics, steps, [],
                            SectionPlane(Vec3(0.0, 1.0, 0.0), Vec3(0.0, 0.0, 0.0)), volume, total)

    def pyramid(self, radius: float, height: float, sides: int) -> SolidResult:
        n = min(max(sides, 3), 8)
        if radius <= 0 or height <= 0:
            raise MathFailure("棱锥的底面外接圆半径和高度必须为正。")
        b = self._Builder(Vec3(0.0, 0.0, -height / 6))
        base = self._ring(b, -height / 2, n, radius)
        apex = b.add_vertex(Vec3(0.0, 0.0, height / 2))
        for i in range(n):
            j = (i + 1) % n
            b.add_face([base[i], base[j], apex], "side")
            b.add_edge(base[i], base[j])
            b.add_edge(base[i], apex)
        b.add_face(list(base), "base")
        for i in range(n):
            b.label(_vertex_letter(i), b.vertices[base[i]], "vertex", base[i])
        b.label("S", Vec3(0.0, 0.0, height / 2), "vertex", apex)
        side = 2 * radius * math.sin(math.pi / n)
        apothem = radius * math.cos(math.pi / n)
        slant = math.sqrt(height * height + apothem * apothem)
        lateral_edge = math.sqrt(height * height + radius * radius)
        base_area = 0.5 * n * radius * radius * math.sin(2 * math.pi / n)
        perimeter = n * side
        lateral = perimeter * slant / 2
        total = base_area + lateral
        volume = base_area * height / 3
        metrics = [
            SolidMetric("底面边长", _num(side), _lx(side)),
            SolidMetric("底面积", _num(base_area), _lx(base_area)),
            SolidMetric("斜高（侧面高）", _num(slant), _lx(slant)),
            SolidMetric("侧棱长", _num(lateral_edge), _lx(lateral_edge)),
            SolidMetric("侧面积", _num(lateral), _lx(lateral)),
            SolidMetric("表面积", _num(total), _lx(total)),
            SolidMetric("体积", _num(volume), _lx(volume)),
        ]
        steps = [
            MathStep("斜高", "l = \\sqrt{h^2 + a_p^2} = %s" % _lx(slant), "勾股定理",
                     detail="a_p 为底面正 n 边形的边心距 %s。" % _num(apothem)),
            MathStep("侧面积", "S_{侧} = \\frac12 P l = %s" % _lx(lateral), "正棱锥侧面积"),
            MathStep("体积", "V = \\frac13 S_{底} h = %s" % _lx(volume), "锥体体积公式"),
        ]
        return self._finish("pyramid", b, metrics, steps, [],
                            SectionPlane(Vec3(0.0, 1.0, 0.0), Vec3(0.0, 0.0, 0.0)), volume, total)

    def cone(self, radius: float, height: float) -> SolidResult:
        if radius <= 0 or height <= 0:
            raise MathFailure("圆锥的半径和高度必须为正。")
        n = 48
        b = self._Builder(Vec3(0.0, 0.0, -height / 6))
        base = self._ring(b, -height / 2, n, radius)
        apex = b.add_vertex(Vec3(0.0, 0.0, height / 2))
        for i in range(n):
            j = (i + 1) % n
            b.add_face([base[i], base[j], apex], "side")
            b.add_edge(base[i], base[j])
        for i in range(0, n, n // 4):
            b.add_edge(base[i], apex)
        b.add_face(list(base), "base")
        ob = b.add_vertex(Vec3(0.0, 0.0, -height / 2))
        b.add_aux_edge(ob, apex)
        b.add_aux_edge(ob, base[0])
        b.aux_label("O", Vec3(0.0, 0.0, -height / 2))
        b.label("S", Vec3(0.0, 0.0, height / 2), "vertex", apex)
        b.aux_label("h", Vec3(0.22, 0.0, 0.0))
        b.aux_label("r", Vec3(radius / 2, 0.0, -height / 2 + 0.18))
        slant = math.sqrt(radius * radius + height * height)
        base_area = math.pi * radius * radius
        lateral = math.pi * radius * slant
        total = base_area + lateral
        volume = base_area * height / 3
        sector_angle = 2 * math.pi * radius / slant
        metrics = [
            SolidMetric("底面半径 r", _num(radius), _lx(radius)),
            SolidMetric("母线长 l", _num(slant), _lx(slant)),
            SolidMetric("底面积", _num(base_area), _lx(base_area)),
            SolidMetric("侧面积", _num(lateral), _lx(lateral)),
            SolidMetric("表面积", _num(total), _lx(total)),
            SolidMetric("体积", _num(volume), _lx(volume)),
            SolidMetric("侧面展开扇形圆心角",
                        _num(math.degrees(sector_angle)) + "°",
                        _lx(math.degrees(sector_angle)) + "^\\circ"),
        ]
        steps = [
            MathStep("母线", "l = \\sqrt{r^2 + h^2} = %s" % _lx(slant), "勾股定理"),
            MathStep("侧面积", "S_{侧} = \\pi r l = %s" % _lx(lateral), "圆锥侧面积"),
            MathStep("体积", "V = \\frac13 \\pi r^2 h = %s" % _lx(volume), "锥体体积公式"),
        ]
        return self._finish("cone", b, metrics, steps, [],
                            SectionPlane(Vec3(0.0, 1.0, 0.0), Vec3(0.0, 0.0, 0.0)), volume, total)

    def frustum(self, r1: float, r2: float, height: float, sides: Optional[int] = None) -> SolidResult:
        if r1 <= 0 or r2 < 0 or height <= 0:
            raise MathFailure("圆台/棱台要求 r1>0、r2≥0、height>0。")
        if abs(r1 - r2) < 1e-12:
            raise MathFailure("上下底面半径相等时为柱体，请使用 cylinder/prism。")
        if r2 == 0.0:
            return self.cone(r1, height)
        n = min(max(sides, 3), 12) if sides is not None else 48
        is_circle = sides is None
        b = self._Builder(Vec3(0.0, 0.0, 0.0))
        bottom = self._ring(b, -height / 2, n, r1)
        top = self._ring(b, height / 2, n, r2)
        for i in range(n):
            j = (i + 1) % n
            b.add_face([bottom[i], bottom[j], top[j], top[i]], "side")
            b.add_edge(bottom[i], bottom[j])
            b.add_edge(top[i], top[j])
        if is_circle:
            for i in range(0, n, n // 4):
                b.add_edge(bottom[i], top[i])
        else:
            for i in range(n):
                b.add_edge(bottom[i], top[i])
        b.add_face(list(bottom), "base")
        b.add_face(list(top), "top")
        if not is_circle:
            for i in range(n):
                b.label(_vertex_letter(i), b.vertices[bottom[i]], "vertex", bottom[i])
                b.label(_vertex_letter(i) + "′", b.vertices[top[i]], "vertex", top[i])
        else:
            ob = b.add_vertex(Vec3(0.0, 0.0, -height / 2))
            ot = b.add_vertex(Vec3(0.0, 0.0, height / 2))
            b.add_aux_edge(ob, ot)
            b.add_aux_edge(ob, bottom[0])
            b.add_aux_edge(ot, top[0])
            b.aux_label("O", Vec3(0.0, 0.0, -height / 2))
            b.aux_label("O′", Vec3(0.0, 0.0, height / 2))
            b.aux_label("h", Vec3(0.22, 0.0, 0.0))
            b.aux_label("r", Vec3(r1 / 2, 0.0, -height / 2 + 0.18))
            b.aux_label("r′", Vec3(r2 / 2, 0.0, height / 2 + 0.18))
        apothem1 = r1 * math.cos(math.pi / n)
        apothem2 = r2 * math.cos(math.pi / n)
        diff = (r1 - r2) if is_circle else (apothem1 - apothem2)
        slant = math.sqrt(height * height + diff * diff)
        base_area = math.pi * r1 * r1 if is_circle else 0.5 * n * r1 * r1 * math.sin(2 * math.pi / n)
        top_area = math.pi * r2 * r2 if is_circle else 0.5 * n * r2 * r2 * math.sin(2 * math.pi / n)
        perimeter1 = 2 * math.pi * r1 if is_circle else 2 * n * r1 * math.sin(math.pi / n)
        perimeter2 = 2 * math.pi * r2 if is_circle else 2 * n * r2 * math.sin(math.pi / n)
        lateral = 0.5 * (perimeter1 + perimeter2) * slant
        total = base_area + top_area + lateral
        volume = height / 3.0 * (base_area + top_area + math.sqrt(base_area * top_area))
        metrics = [
            SolidMetric("母线/斜高 l", _num(slant), _lx(slant)),
            SolidMetric("下底面积 S₁", _num(base_area), _lx(base_area)),
            SolidMetric("上底面积 S₂", _num(top_area), _lx(top_area)),
            SolidMetric("侧面积", _num(lateral), _lx(lateral)),
            SolidMetric("表面积", _num(total), _lx(total)),
            SolidMetric("体积", _num(volume), _lx(volume)),
            SolidMetric("体积（中截面近似式）", _num(0.5 * (base_area + top_area) * height), "\\text{近似}"),
        ]
        steps = [
            MathStep("母线", "l = \\sqrt{h^2 + (r_1-r_2)^2} = %s" % _lx(slant), "勾股定理"),
            MathStep("侧面积", "S_{侧} = \\frac12 (C_1 + C_2) l = %s" % _lx(lateral), "台体侧面积"),
            MathStep("体积", "V = \\frac{h}{3}(S_1 + S_2 + \\sqrt{S_1S_2}) = %s" % _lx(volume),
                     "台体体积公式", detail="公式同样适用于棱台（S₁、S₂ 为上下底面积）。"),
        ]
        shape = "frustum" if is_circle else "pyramid_frustum"
        return self._finish(shape, b, metrics, steps, [],
                           SectionPlane(Vec3(0.0, 1.0, 0.0), Vec3(0.0, 0.0, 0.0)), volume, total)

    # —— 球与半球 ——

    def sphere(self, radius: float) -> SolidResult:
        if radius <= 0:
            raise MathFailure("球的半径必须为正。")
        slices = 32
        stacks = 16
        b = self._Builder(Vec3(0.0, 0.0, 0.0))
        top = b.add_vertex(Vec3(0.0, 0.0, radius))
        rings: List[List[int]] = []
        for lat_index in range(1, stacks):
            lat = math.pi / 2 - math.pi * lat_index / stacks
            z = radius * math.sin(lat)
            rr = radius * math.cos(lat)
            rings.append(self._ring(b, z, slices, rr))
        bottom = b.add_vertex(Vec3(0.0, 0.0, -radius))
        for j in range(slices):
            j2 = (j + 1) % slices
            b.add_face([rings[0][j], rings[0][j2], top], "side")
        for i in range(len(rings) - 1):
            for j in range(slices):
                j2 = (j + 1) % slices
                b.add_face([rings[i][j], rings[i][j2], rings[i + 1][j2], rings[i + 1][j]], "side")
        for j in range(slices):
            j2 = (j + 1) % slices
            b.add_face([rings[-1][j2], rings[-1][j], bottom], "side")
        equator = self._ring(b, 0.0, slices, radius)
        for j in range(slices):
            b.add_edge(equator[j], equator[(j + 1) % slices])
        for plane in (0.0, math.pi / 2):
            prev: List[int] = []
            for k in range(0, stacks + 1):
                lat = -math.pi / 2 + math.pi * k / stacks
                if k == 0:
                    prev.append(bottom)
                elif k == stacks:
                    prev.append(top)
                else:
                    z = radius * math.sin(lat)
                    rr = radius * math.cos(lat)
                    prev.append(b.add_vertex(Vec3(rr * math.cos(plane), rr * math.sin(plane), z)))
            for k in range(1, len(prev)):
                b.add_edge(prev[k - 1], prev[k])
        center = b.add_vertex(Vec3(0.0, 0.0, 0.0))
        surf = b.add_vertex(Vec3(radius, 0.0, 0.0))
        b.add_aux_edge(center, surf)
        b.aux_label("O", Vec3(0.0, 0.0, 0.0))
        b.aux_label("r", Vec3(radius / 2, 0.0, 0.18))
        volume = 4.0 / 3.0 * math.pi * math.pow(radius, 3)
        area = 4 * math.pi * radius * radius
        metrics = [
            SolidMetric("半径 r", _num(radius), _lx(radius)),
            SolidMetric("直径 d", _num(2 * radius), _lx(2 * radius)),
            SolidMetric("表面积", _num(area), _lx(area)),
            SolidMetric("体积", _num(volume), _lx(volume)),
            SolidMetric("大圆面积", _num(math.pi * radius * radius), _lx(math.pi * radius * radius)),
        ]
        steps = [
            MathStep("表面积", "S = 4\\pi r^2 = %s" % _lx(area), "球面面积公式"),
            MathStep("体积", "V = \\frac43 \\pi r^3 = %s" % _lx(volume), "球体体积公式"),
        ]
        return self._finish("sphere", b, metrics, steps, [],
                             SectionPlane(Vec3(0.0, 1.0, 0.0), Vec3(0.0, 0.0, 0.0)), volume, area)

    def hemisphere(self, radius: float) -> SolidResult:
        if radius <= 0:
            raise MathFailure("半球的半径必须为正。")
        slices = 32
        stacks = 8
        b = self._Builder(Vec3(0.0, 0.0, radius / 4))
        rings: List[List[int]] = []
        bottom_ring = self._ring(b, 0.0, slices, radius)
        for lat_index in range(1, stacks):
            lat = math.pi * lat_index / (2 * stacks)
            z = radius * math.sin(lat)
            rr = radius * math.cos(lat)
            rings.append(self._ring(b, z, slices, rr))
        top = b.add_vertex(Vec3(0.0, 0.0, radius))
        for j in range(slices):
            j2 = (j + 1) % slices
            b.add_face([bottom_ring[j], bottom_ring[j2], rings[0][j2], rings[0][j]], "side")
        for i in range(len(rings) - 1):
            for j in range(slices):
                j2 = (j + 1) % slices
                b.add_face([rings[i][j], rings[i][j2], rings[i + 1][j2], rings[i + 1][j]], "side")
        for j in range(slices):
            j2 = (j + 1) % slices
            b.add_face([rings[-1][j], rings[-1][j2], top], "side")
        b.add_face(list(bottom_ring), "base")
        for j in range(slices):
            b.add_edge(bottom_ring[j], bottom_ring[(j + 1) % slices])
        for plane in (0.0, math.pi / 2):
            prev: List[int] = []
            start_index = int((plane / (2 * math.pi)) * slices)
            start_index = min(max(start_index, 0), slices - 1)
            for k in range(0, stacks + 1):
                lat = math.pi / 2 * k / stacks
                if k == stacks:
                    prev.append(top)
                elif k == 0:
                    prev.append(bottom_ring[start_index])
                else:
                    z = radius * math.sin(lat)
                    rr = radius * math.cos(lat)
                    prev.append(b.add_vertex(Vec3(rr * math.cos(plane), rr * math.sin(plane), z)))
            for k in range(1, len(prev)):
                b.add_edge(prev[k - 1], prev[k])
        b.aux_label("O", Vec3(0.0, 0.0, 0.0))
        b.aux_label("r", Vec3(radius / 2, 0.0, 0.12))
        volume = 2.0 / 3.0 * math.pi * math.pow(radius, 3)
        curved = 2 * math.pi * radius * radius
        total = 3 * math.pi * radius * radius
        metrics = [
            SolidMetric("半径 r", _num(radius), _lx(radius)),
            SolidMetric("曲面面积", _num(curved), _lx(curved)),
            SolidMetric("底面积", _num(math.pi * radius * radius), _lx(math.pi * radius * radius)),
            SolidMetric("表面积", _num(total), _lx(total)),
            SolidMetric("体积", _num(volume), _lx(volume)),
        ]
        steps = [
            MathStep("表面积", "S = 2\\pi r^2 + \\pi r^2 = %s" % _lx(total), "半球曲面 + 底面圆"),
            MathStep("体积", "V = \\frac23 \\pi r^3 = %s" % _lx(volume), "半球体积"),
        ]
        return self._finish("hemisphere", b, metrics, steps, [],
                            SectionPlane(Vec3(0.0, 1.0, 0.0), Vec3(0.0, 0.0, 0.0)), volume, total)

    # —— 正多面体 ——

    @staticmethod
    def _icosahedron_vertices() -> List[Vec3]:
        phi = (1 + math.sqrt(5.0)) / 2
        out: List[Vec3] = []
        for s1 in (-1.0, 1.0):
            for s2 in (-1.0, 1.0):
                out.append(Vec3(0.0, s1, s2 * phi))
                out.append(Vec3(s1, s2 * phi, 0.0))
                out.append(Vec3(s2 * phi, 0.0, s1))
        return out

    @staticmethod
    def _dodecahedron_vertices() -> List[Vec3]:
        phi = (1 + math.sqrt(5.0)) / 2
        inv = 1.0 / phi
        out: List[Vec3] = []
        for s1 in (-1.0, 1.0):
            for s2 in (-1.0, 1.0):
                for s3 in (-1.0, 1.0):
                    out.append(Vec3(s1, s2, s3))
        for s1 in (-1.0, 1.0):
            for s2 in (-1.0, 1.0):
                out.append(Vec3(0.0, s1 * inv, s2 * phi))
                out.append(Vec3(s1 * inv, s2 * phi, 0.0))
                out.append(Vec3(s2 * phi, 0.0, s1 * inv))
        return out

    def regular_polyhedron(self, name: str, edge: float) -> SolidResult:
        if edge <= 0:
            raise MathFailure("正多面体的棱长必须为正。")
        key = name.lower()
        b = self._Builder(Vec3(0.0, 0.0, 0.0))
        face_kinds: List[List[int]] = []
        volume_formula: float
        area_formula: float
        volume_latex: str
        area_latex: str
        diag_note = ""
        char_faces = 0

        if key in ("tetrahedron", "tetra", "正四面体"):
            raw = [Vec3(1.0, 1.0, 1.0), Vec3(1.0, -1.0, -1.0), Vec3(-1.0, 1.0, -1.0), Vec3(-1.0, -1.0, 1.0)]
            scale = edge / (2 * math.sqrt(2.0))
            ids = [b.add_vertex(v.times(scale)) for v in raw]
            face_kinds = [[0, 1, 2], [0, 1, 3], [0, 2, 3], [1, 2, 3]]
            char_faces = 4
            volume_formula = math.pow(edge, 3) / (6 * math.sqrt(2.0))
            area_formula = math.sqrt(3.0) * edge * edge
            volume_latex = "\\frac{a^3}{6\\sqrt2} = %s" % _lx(volume_formula)
            area_latex = "\\sqrt3 a^2 = %s" % _lx(area_formula)
            for i, vid in enumerate(ids):
                b.label(_vertex_letter(i), b.vertices[vid], "vertex", vid)
        elif key in ("cube", "hexahedron", "正方体", "立方体"):
            s = edge / 2
            raw = [
                Vec3(-s, -s, -s), Vec3(s, -s, -s), Vec3(s, s, -s), Vec3(-s, s, -s),
                Vec3(-s, -s, s), Vec3(s, -s, s), Vec3(s, s, s), Vec3(-s, s, s),
            ]
            ids = [b.add_vertex(v) for v in raw]
            face_kinds = [
                [0, 1, 2, 3], [4, 5, 6, 7],
                [0, 1, 5, 4], [1, 2, 6, 5], [2, 3, 7, 6], [3, 0, 4, 7],
            ]
            char_faces = 6
            volume_formula = math.pow(edge, 3)
            area_formula = 6 * edge * edge
            volume_latex = "a^3 = %s" % _lx(volume_formula)
            area_latex = "6a^2 = %s" % _lx(area_formula)
            diag_note = "面对角线 √2a = %s，体对角线 √3a = %s" % (
                _num(edge * math.sqrt(2.0)), _num(edge * math.sqrt(3.0)))
            for i, vid in enumerate(ids):
                b.label(_vertex_letter(i), b.vertices[vid], "vertex", vid)
        elif key in ("octahedron", "octa", "正八面体"):
            scale = edge / math.sqrt(2.0)
            raw = [Vec3(1.0, 0.0, 0.0), Vec3(-1.0, 0.0, 0.0), Vec3(0.0, 1.0, 0.0),
                   Vec3(0.0, -1.0, 0.0), Vec3(0.0, 0.0, 1.0), Vec3(0.0, 0.0, -1.0)]
            for v in raw:
                b.add_vertex(v.times(scale))
            face_kinds = [
                [0, 2, 4], [2, 1, 4], [1, 3, 4], [3, 0, 4],
                [2, 0, 5], [1, 2, 5], [3, 1, 5], [0, 3, 5],
            ]
            char_faces = 8
            volume_formula = math.sqrt(2.0) / 3 * math.pow(edge, 3)
            area_formula = 2 * math.sqrt(3.0) * edge * edge
            volume_latex = "\\frac{\\sqrt2}{3} a^3 = %s" % _lx(volume_formula)
            area_latex = "2\\sqrt3 a^2 = %s" % _lx(area_formula)
            for i in range(6):
                b.label(_vertex_letter(i), b.vertices[i], "vertex", i)
        elif key in ("dodecahedron", "dodeca", "正十二面体"):
            raw = self._dodecahedron_vertices()
            phi = (1 + math.sqrt(5.0)) / 2
            scale = edge / (2.0 / phi)
            for v in raw:
                b.add_vertex(v.times(scale))
            normals = [v.normalized() for v in self._icosahedron_vertices()]
            face_kinds = []
            for n in normals:
                dots = [v.dot(n) for v in raw]
                max_dot = max(dots) if dots else 0.0
                face_vertices = [i for i in range(len(raw)) if abs(dots[i] - max_dot) < 1e-5]
                if len(face_vertices) != 5:
                    continue
                center = raw[face_vertices[0]]
                for idx in face_vertices[1:]:
                    center = center.plus(raw[idx])
                center = center.times(0.2)
                helper = Vec3(0.0, 0.0, 1.0) if abs(n.z) < 0.9 else Vec3(1.0, 0.0, 0.0)
                ux = helper.cross(n).normalized()
                uy = n.cross(ux).normalized()

                def _angle(idx: int) -> float:
                    d = raw[idx].minus(center)
                    return math.atan2(d.dot(uy), d.dot(ux))

                sorted_face = sorted(face_vertices, key=_angle)
                face_kinds.append(sorted_face)
            if len(face_kinds) != 12:
                raise MathFailure("正十二面体面生成失败（得到 %d 个面）。" % len(face_kinds))
            char_faces = 12
            volume_formula = (15 + 7 * math.sqrt(5.0)) / 4 * math.pow(edge, 3)
            area_formula = 3 * math.sqrt(25 + 10 * math.sqrt(5.0)) * edge * edge
            volume_latex = "\\frac{15+7\\sqrt5}{4} a^3 = %s" % _lx(volume_formula)
            area_latex = "3\\sqrt{25+10\\sqrt5} a^2 = %s" % _lx(area_formula)
        elif key in ("icosahedron", "icosa", "正二十面体"):
            raw = self._icosahedron_vertices()
            scale = edge / 2.0
            for v in raw:
                b.add_vertex(v.times(scale))
            edge_dist = 2.0
            faces: List[List[int]] = []
            for i in range(len(raw)):
                for j in range(i + 1, len(raw)):
                    for k in range(j + 1, len(raw)):
                        if abs(raw[i].minus(raw[j]).norm() - edge_dist) < 1e-4 and \
                           abs(raw[i].minus(raw[k]).norm() - edge_dist) < 1e-4 and \
                           abs(raw[j].minus(raw[k]).norm() - edge_dist) < 1e-4:
                            faces.append([i, j, k])
            if len(faces) != 20:
                raise MathFailure("正二十面体面生成失败（得到 %d 个面）。" % len(faces))
            face_kinds = faces
            char_faces = 20
            volume_formula = 5 * (3 + math.sqrt(5.0)) / 12 * math.pow(edge, 3)
            area_formula = 5 * math.sqrt(3.0) * edge * edge
            volume_latex = "\\frac{5(3+\\sqrt5)}{12} a^3 = %s" % _lx(volume_formula)
            area_latex = "5\\sqrt3 a^2 = %s" % _lx(area_formula)
        else:
            raise MathFailure("不支持的正多面体：%s。支持 tetrahedron、cube、octahedron、dodecahedron、icosahedron。" % name)

        for face in face_kinds:
            b.add_face(face, "side")
            for i in range(len(face)):
                b.add_edge(face[i], face[(i + 1) % len(face)])
        euler_v = len(b.vertices)
        euler_e = len(b.edges)
        euler_f = len(b.faces)
        metrics = [
            SolidMetric("棱长 a", _num(edge), _lx(edge)),
            SolidMetric("顶点数 V / 棱数 E / 面数 F", "%d / %d / %d" % (euler_v, euler_e, euler_f),
                        "V-E+F=%d" % euler_f),
            SolidMetric("表面积", _num(area_formula), area_latex),
            SolidMetric("体积", _num(volume_formula), volume_latex),
        ]
        steps = [
            MathStep("欧拉公式", "V - E + F = %d - %d + %d = %d" % (
                euler_v, euler_e, euler_f, euler_v - euler_e + euler_f), "凸多面体欧拉公式"),
            MathStep("表面积", area_latex, "正多面体面积公式"),
            MathStep("体积", volume_latex, "正多面体体积公式"),
        ]
        verification_extra = "欧拉公式 V-E+F = %d；面数 %d，顶点数 %d，棱数 %d。" % (
            euler_v - euler_e + euler_f, char_faces, euler_v, euler_e)
        if diag_note.strip() != "":
            verification_extra += " " + diag_note + "。"
        return self._finish(key, b, metrics, steps, [],
                            SectionPlane(Vec3(1.0, -1.0, 0.0), Vec3(0.0, 0.0, 0.0)),
                            volume_formula, area_formula, verification_extra)

    # —— 旋转体（平面图形绕轴旋转） ——

    def revolution(self, profile: List[Tuple[float, float]], slices: int = 48) -> SolidResult:
        if len(profile) < 2:
            raise MathFailure("旋转体需要至少 2 个母线采样点 [[x,r],...]。")
        normalized = profile if profile[0][0] <= profile[-1][0] else list(reversed(profile))
        for x, r in normalized:
            if not math.isfinite(x) or not math.isfinite(r):
                raise MathFailure("母线坐标必须为有限数。")
            if r < -1e-9:
                raise MathFailure("母线的半径坐标 r 不能为负（旋转轴为 x 轴）。")
        xs = [p[0] for p in normalized]
        for a, b in zip(xs, xs[1:]):
            if abs(b - a) < 1e-12:
                raise MathFailure("母线相邻点的 x 坐标不能相同（会出现竖直悬壁）。")
        n = min(max(slices, 12), 96)
        r_max = max(p[1] for p in normalized)
        if r_max < 1e-9:
            raise MathFailure("母线半径为 0，退化为一维线段。")
        x_min = xs[0]
        x_max = xs[-1]
        center_x = (x_min + x_max) / 2
        b = self._Builder(Vec3(center_x, 0.0, 0.0))
        rings: List[Optional[List[int]]] = []
        for x, r in normalized:
            if r < 1e-9:
                rings.append(None)
            else:
                ids = self._ring(b, 0.0, n, r, 0.0)
                for i in range(n):
                    theta = 2 * math.pi * i / n
                    b.vertices[ids[i]] = Vec3(x - center_x, r * math.cos(theta), r * math.sin(theta))
                rings.append(ids)
        poles = []
        for idx, (x, r) in enumerate(normalized):
            if r < 1e-9:
                poles.append(b.add_vertex(Vec3(x - center_x, 0.0, 0.0)))
            else:
                poles.append(-1)

        def ring_or_pole(index: int, j: int) -> int:
            ring = rings[index]
            return ring[j] if ring is not None else poles[index]

        for i in range(len(normalized) - 1):
            ring_a = rings[i]
            ring_b = rings[i + 1]
            for j in range(n):
                j2 = (j + 1) % n
                a1 = ring_or_pole(i, j)
                a2 = ring_or_pole(i, j2)
                b1 = ring_or_pole(i + 1, j)
                b2 = ring_or_pole(i + 1, j2)
                face = list(dict.fromkeys([a1, a2, b2, b1]))
                if len(face) >= 3:
                    b.add_face(face, "side")
                if ring_a is not None:
                    b.add_edge(ring_a[j], ring_a[j2])
                if ring_b is not None:
                    b.add_edge(ring_b[j], ring_b[j2])
        start_ring = rings[0]
        end_ring = rings[-1]
        if start_ring is not None:
            b.add_face(list(start_ring), "base")
        if end_ring is not None:
            b.add_face(list(end_ring), "top")
        for theta_index in (0, n // 2):
            chain = [ring_or_pole(i, theta_index) for i in range(len(normalized))]
            for k in range(1, len(chain)):
                if chain[k] != chain[k - 1]:
                    b.add_edge(chain[k - 1], chain[k])
        axis_start = b.add_vertex(Vec3(x_min - center_x, 0.0, 0.0))
        axis_end = b.add_vertex(Vec3(x_max - center_x, 0.0, 0.0))
        b.add_aux_edge(axis_start, axis_end)
        volume = 0.0
        lateral = 0.0
        slant_total = 0.0
        for i in range(len(normalized) - 1):
            x1, r1 = normalized[i]
            x2, r2 = normalized[i + 1]
            h = x2 - x1
            slant = math.hypot(h, r2 - r1)
            slant_total += slant
            volume += math.pi * h / 3.0 * (r1 * r1 + r1 * r2 + r2 * r2)
            lateral += math.pi * (r1 + r2) * slant
        cap_area = (math.pi * normalized[0][1] ** 2 if normalized[0][1] > 1e-9 else 0.0) + \
                   (math.pi * normalized[-1][1] ** 2 if normalized[-1][1] > 1e-9 else 0.0)
        total_surface = lateral + cap_area
        metrics = [
            SolidMetric("旋转轴", "x 轴（截面中为水平轴）", ""),
            SolidMetric("轴向长度", _num(x_max - x_min), _lx(x_max - x_min)),
            SolidMetric("最大半径", _num(r_max), _lx(r_max)),
            SolidMetric("侧面积（旋转曲面）", _num(lateral), _lx(lateral)),
            SolidMetric("表面积（含端盖）", _num(total_surface), _lx(total_surface)),
            SolidMetric("体积", _num(volume), _lx(volume)),
        ]
        steps = [
            MathStep("体积（圆台切片法）",
                     "V = \\sum \\frac{\\pi \\Delta x_i}{3}(r_i^2+r_ir_{i+1}+r_{i+1}^2) = %s" % _lx(volume),
                     "旋转体体积圆台近似/数值积分"),
            MathStep("侧面积", "S_{侧} = \\sum \\pi(r_i+r_{i+1})l_i = %s" % _lx(lateral), "旋转曲面面积"),
        ]
        warnings = ["母线用直线段近似，曲线边界请增加采样点；计算使用圆台分段求和，采样点足够多时收敛到精确值。"]
        return self._finish("revolution", b, metrics, steps, warnings,
                            SectionPlane(Vec3(0.0, 1.0, 0.0), Vec3(0.0, 0.0, 0.0)), volume, total_surface)

    # —— 组合体 ——

    @staticmethod
    def _shift_solid(child: SolidResult, offset: Vec3) -> SolidResult:
        return SolidResult(
            shape=child.shape,
            vertices=[v.plus(offset) for v in child.vertices],
            faces=child.faces,
            edges=child.edges,
            aux_edges=child.aux_edges,
            labels=[SolidLabel(l.text, l.point.plus(offset), l.vertex, l.kind) for l in child.labels],
            aux_labels=[SolidLabel(l.text, l.point.plus(offset), None, l.kind) for l in child.aux_labels],
            metrics=child.metrics,
            steps=child.steps,
            warnings=child.warnings,
            verification=child.verification,
            section=SectionPlane(child.section.normal, child.section.point.plus(offset)) if child.section is not None else None,
            parts=[MathSolidEngine._shift_solid(p, offset) for p in child.parts],
            volume=child.volume,
            surface_area=child.surface_area,
        )

    def composite(self, parts: List[SolidPart]) -> SolidResult:
        if len(parts) == 0:
            raise MathFailure("组合体至少需要一个组成部分。")
        if len(parts) > 8:
            raise MathFailure("组合体最多支持 8 个组成部件。")
        results: List[SolidResult] = []
        for part in parts:
            child = self.build(part)
            if part.offset.x == 0.0 and part.offset.y == 0.0 and part.offset.z == 0.0:
                results.append(child)
            else:
                results.append(self._shift_solid(child, part.offset))
        b = self._Builder(Vec3(0.0, 0.0, 0.0))
        warnings = ["组合体按各部件独立拼接渲染与度量；体积、表面积按部件求和，假设各部件互不重叠。"]
        total_v = 0.0
        total_s = 0.0
        metrics: List[SolidMetric] = []
        steps: List[MathStep] = []
        for index, child in enumerate(results):
            vertex_offset = len(b.vertices)
            b.vertices.extend(child.vertices)
            for face in child.faces:
                b.faces.append(SolidFace([i + vertex_offset for i in face.indices], face.kind))
            for edge in child.edges:
                b.edges.append(SolidEdge(edge.a + vertex_offset, edge.b + vertex_offset, edge.style))
            for edge in child.aux_edges:
                b.aux_edges.append(SolidEdge(edge.a + vertex_offset, edge.b + vertex_offset, edge.style))
            for label in child.labels:
                vertex = label.vertex + vertex_offset if label.vertex is not None else None
                b.labels.append(SolidLabel("%d:%s" % (index + 1, label.text), label.point, vertex, label.kind))
            for label in child.aux_labels:
                b.aux_labels.append(SolidLabel("%d:%s" % (index + 1, label.text), label.point, None, label.kind))
            v = child.volume if child.volume is not None else self._mesh_volume(child.vertices, child.faces)
            s = child.surface_area if child.surface_area is not None else self._mesh_area(child.vertices, child.faces)
            total_v += v
            total_s += s
            metrics.append(SolidMetric("部件 %d（%s）体积" % (index + 1, child.shape), _num(v), _lx(v)))
            metrics.append(SolidMetric("部件 %d（%s）表面积" % (index + 1, child.shape), _num(s), _lx(s)))
        metrics.insert(0, SolidMetric("总体积（拼接和）", _num(total_v), _lx(total_v)))
        metrics.insert(1, SolidMetric("总表面积（拼接和）", _num(total_s), _lx(total_s)))
        steps.append(MathStep("组合体度量", "V = \\sum V_i = %s,\\quad S = \\sum S_i = %s" % (
            _lx(total_v), _lx(total_s)), "分部件求和"))
        v_check = abs(self._mesh_volume(b.vertices, b.faces) - total_v)
        s_check = abs(self._mesh_area(b.vertices, b.faces) - total_s)
        verification = "网格自检：拼接后网格体积 %s 与公式和 %s 偏差 %s；网格表面积 %s 与公式和 %s 偏差 %s。" % (
            _num(self._mesh_volume(b.vertices, b.faces)), _num(total_v), _num(v_check),
            _num(self._mesh_area(b.vertices, b.faces)), _num(total_s), _num(s_check))
        return SolidResult(
            shape="composite", vertices=b.vertices, faces=b.faces, edges=b.edges,
            aux_edges=b.aux_edges, labels=b.labels, aux_labels=b.aux_labels,
            metrics=metrics, steps=steps, warnings=warnings, verification=verification,
            section=None, parts=results,
        )

    def build(self, part: SolidPart) -> SolidResult:
        shape = part.shape.lower()
        params = part.params
        if shape in ("prism", "棱柱"):
            radius = params.get("radius", params.get("r"))
            if radius is None:
                raise MathFailure("prism 需要 radius。")
            height = params.get("height", params.get("h"))
            if height is None:
                raise MathFailure("prism 需要 height。")
            sides = int(params.get("sides", params.get("n", 4.0)))
            return self.prism(radius, height, sides)
        if shape in ("cylinder", "圆柱"):
            radius = params.get("radius", params.get("r"))
            if radius is None:
                raise MathFailure("cylinder 需要 radius。")
            height = params.get("height", params.get("h"))
            if height is None:
                raise MathFailure("cylinder 需要 height。")
            return self.cylinder(radius, height)
        if shape in ("pyramid", "棱锥"):
            radius = params.get("radius", params.get("r"))
            if radius is None:
                raise MathFailure("pyramid 需要 radius。")
            height = params.get("height", params.get("h"))
            if height is None:
                raise MathFailure("pyramid 需要 height。")
            sides = int(params.get("sides", params.get("n", 4.0)))
            return self.pyramid(radius, height, sides)
        if shape in ("cone", "圆锥"):
            radius = params.get("radius", params.get("r"))
            if radius is None:
                raise MathFailure("cone 需要 radius。")
            height = params.get("height", params.get("h"))
            if height is None:
                raise MathFailure("cone 需要 height。")
            return self.cone(radius, height)
        if shape in ("frustum", "pyramid_frustum", "圆台", "棱台"):
            sides = None
            if "sides" in params:
                sides = int(params["sides"])
            elif shape == "pyramid_frustum":
                sides = 4
            r1 = params.get("r1")
            if r1 is None:
                raise MathFailure("frustum 需要 r1。")
            r2 = params.get("r2")
            if r2 is None:
                raise MathFailure("frustum 需要 r2。")
            height = params.get("height", params.get("h"))
            if height is None:
                raise MathFailure("frustum 需要 height。")
            return self.frustum(r1, r2, height, sides)
        if shape in ("sphere", "球"):
            radius = params.get("radius", params.get("r"))
            if radius is None:
                raise MathFailure("sphere 需要 radius。")
            return self.sphere(radius)
        if shape in ("hemisphere", "半球"):
            radius = params.get("radius", params.get("r"))
            if radius is None:
                raise MathFailure("hemisphere 需要 radius。")
            return self.hemisphere(radius)
        if shape in ("regular_polyhedron", "polyhedron", "正多面体"):
            polyhedron = part.polyhedron
            if polyhedron.strip() == "":
                raise MathFailure("正多面体需要 polyhedron 名称（tetrahedron/cube/octahedron/dodecahedron/icosahedron）。")
            edge = params.get("edge", params.get("a"))
            if edge is None:
                raise MathFailure("正多面体需要 edge 棱长。")
            return self.regular_polyhedron(polyhedron, edge)
        if shape in ("tetrahedron", "cube", "octahedron", "dodecahedron", "icosahedron"):
            edge = params.get("edge", params.get("a"))
            if edge is None:
                raise MathFailure("正多面体需要 edge 棱长。")
            return self.regular_polyhedron(part.shape, edge)
        if shape in ("revolution", "旋转体"):
            if part.profile is None:
                raise MathFailure("旋转体需要 profile 母线点列 [[x,r],...]。")
            slices = int(params.get("slices", 48.0))
            return self.revolution(part.profile, slices)
        if shape in ("composite", "组合体"):
            raise MathFailure("嵌套组合体不支持；请在 composite 的 parts 中直接列出各几何体。")
        raise MathFailure("不支持的立体类型：%s。支持 prism、cylinder、pyramid、cone、frustum、sphere、hemisphere、tetrahedron、cube、octahedron、dodecahedron、icosahedron、revolution、composite。" % part.shape)
