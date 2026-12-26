# -*- coding: utf-8 -*-
"""MathAlgebra.kt 的 MathAlgebraEngine 完整移植（Python 3 标准库）。

包含多项式求根、有理式识别、代数变形（化简/展开/因式分解/配方/代入）、
方程/不等式/线性方程组求解，以及恒等校验与代入校验工具函数。
"""
from __future__ import annotations

import math
from dataclasses import dataclass, field
from typing import Any, Dict, List, Optional, Sequence, Tuple

from math_core import (
    Add, Call, Expr, MathFailure, MathParser, MathRelation, MathStep, MathText, Mul, Neg, Num, Poly,
    Pow, SimpleFraction, Var, _java_round, eval_expr, eval_safe, simplify, to_latex, variables,
)


def _round(x: float) -> float:
    return _java_round(x)


# ———————————————————— 复数和多项式求根 ————————————————————

@dataclass
class ComplexNumber:
    re: float
    im: float = 0.0

    def __add__(self, o: "ComplexNumber") -> "ComplexNumber":
        return ComplexNumber(self.re + o.re, self.im + o.im)

    def __sub__(self, o: "ComplexNumber") -> "ComplexNumber":
        return ComplexNumber(self.re - o.re, self.im - o.im)

    def __mul__(self, o: "ComplexNumber") -> "ComplexNumber":
        return ComplexNumber(self.re * o.re - self.im * o.im, self.re * o.im + self.im * o.re)

    def __truediv__(self, o: "ComplexNumber") -> "ComplexNumber":
        d = o.re * o.re + o.im * o.im
        if d < 1e-30:
            raise MathFailure("复数除法分母为 0。")
        return ComplexNumber((self.re * o.re + self.im * o.im) / d, (self.im * o.re - self.re * o.im) / d)

    def abs_value(self) -> float:
        return math.hypot(self.re, self.im)

    def is_real(self) -> bool:
        return abs(self.im) < 1e-7


def poly_eval(coeffs_asc: Sequence[float], x: float) -> float:
    acc = 0.0
    for i in range(len(coeffs_asc) - 1, -1, -1):
        acc = acc * x + coeffs_asc[i]
    return acc


def poly_eval_derivative(coeffs_asc: Sequence[float], x: float) -> float:
    acc = 0.0
    for i in range(len(coeffs_asc) - 1, 0, -1):
        acc = acc * x + coeffs_asc[i] * i
    return acc


def polynomial_roots(coeffs_asc_raw: Sequence[float]) -> List[ComplexNumber]:
    n = len(coeffs_asc_raw) - 1
    while n > 0 and abs(coeffs_asc_raw[n]) < 1e-12:
        n -= 1
    if n <= 0:
        return []
    c = list(coeffs_asc_raw[:n + 1])
    if n == 1:
        return [ComplexNumber(-c[0] / c[1])]
    if n == 2:
        a, b, d = c[2], c[1], c[0]
        disc = b * b - 4 * a * d
        if disc >= 0:
            s = math.sqrt(disc)
            return [ComplexNumber((-b + s) / (2 * a)), ComplexNumber((-b - s) / (2 * a))]
        s = math.sqrt(-disc)
        return [ComplexNumber(-b / (2 * a), s / (2 * a)), ComplexNumber(-b / (2 * a), -s / (2 * a))]
    monic = [c[n - it] / c[n] for it in range(n + 1)]
    radius = 1.0 + (max(abs(monic[it]) for it in range(1, len(monic))) if len(monic) > 1 else 0.0)
    roots = []
    for k in range(n):
        angle = 2.0 * math.pi * k / n + 0.45
        roots.append(ComplexNumber(radius * math.cos(angle), radius * math.sin(angle)))
    for _ in range(600):
        max_delta = 0.0
        for i in range(n):
            z = roots[i]
            p = ComplexNumber(monic[0])
            for k in range(1, n + 1):
                p = p * z + ComplexNumber(monic[k])
            denom = ComplexNumber(1.0)
            for j in range(n):
                if j != i:
                    denom = denom * (z - roots[j])
            if denom.abs_value() < 1e-18:
                continue
            delta = p / denom
            roots[i] = z - delta
            max_delta = max(max_delta, delta.abs_value())
        if max_delta < 1e-13:
            break
    polished: List[ComplexNumber] = []
    for root in roots:
        if abs(root.im) < 1e-5:
            x = root.re
            for _ in range(12):
                fx = poly_eval(c, x)
                dfx = poly_eval_derivative(c, x)
                if abs(dfx) < 1e-14:
                    continue
                x -= fx / dfx
            polished.append(ComplexNumber(x, 0.0))
        else:
            polished.append(root)
    polished = [ComplexNumber(r.re, 0.0) if abs(r.im) < 1e-6 else r for r in polished]
    polished.sort(key=lambda r: (abs(r.im) > 1e-6, r.re, r.im))
    return polished


# ———————————————————— 结果类型 ————————————————————

@dataclass
class SolveOutcome:
    kind: str
    equation_latex: str
    headline: str
    solution_plain: str
    solution_latex: str
    steps: List[MathStep] = field(default_factory=list)
    verification: str = ""
    warnings: List[str] = field(default_factory=list)
    assumptions: str = ""


@dataclass
class VerifyOutcome:
    passed: bool
    summary: str
    details: List[str] = field(default_factory=list)
    counterexample: Optional[str] = None


@dataclass
class RootValue:
    real: float
    imaginary: float = 0.0
    multiplicity: int = 1

    def is_real(self) -> bool:
        return abs(self.imaginary) < 1e-7

    def text(self) -> str:
        if self.is_real():
            return MathText.number(self.real)
        re = MathText.number(self.real)
        im = MathText.number(abs(self.imaginary))
        sign = "+" if self.imaginary >= 0 else "-"
        return "%s %s %si" % (re, sign, im)

    def latex(self) -> str:
        if self.is_real():
            return MathText.number_latex(self.real)
        re = MathText.number_latex(self.real)
        im = MathText.number_latex(abs(self.imaginary))
        sign = "+" if self.imaginary >= 0 else "-"
        return "%s %s %si" % (re, sign, im)


@dataclass
class RationalPoly:
    numerator: Poly
    denominator: Poly

    def is_identity_zero(self) -> bool:
        return len(self.numerator.terms) == 0

    def is_constant(self) -> bool:
        return self.numerator.degree <= 0 and self.denominator.degree <= 0


@dataclass
class FactorOutcome:
    expr: Expr
    latex: str
    steps: List[MathStep]
    note: str


@dataclass
class Interval:
    from_: Optional[float]
    to: Optional[float]
    from_closed: bool
    to_closed: bool

    def plain(self, v: str) -> str:
        if self.from_ is None and self.to is None:
            return "全体实数"
        if self.from_ is None:
            return "%s %s %s" % (v, "≤" if self.to_closed else "<", MathText.number(self.to))  # type: ignore[arg-type]
        if self.to is None:
            return "%s %s %s" % (v, "≥" if self.from_closed else ">", MathText.number(self.from_))
        if abs(self.from_ - self.to) < 1e-9 and self.from_closed and self.to_closed:
            return "%s = %s" % (v, MathText.number(self.from_))
        return "%s %s %s %s %s %s" % (
            MathText.number(self.from_), "≤" if self.from_closed else "<", v,
            "≤" if self.to_closed else "<", v, "")

    def latex(self, v: str) -> str:
        if self.from_ is None and self.to is None:
            return "\\mathbb{R}"
        if self.from_ is None:
            return "(%s%s)" % ((v + " \\le ") if self.to_closed else (v + " < "), MathText.number_latex(self.to))  # type: ignore[arg-type]
        if self.to is None:
            return "(%s%s)" % ((v + " \\ge ") if self.from_closed else (v + " > "), MathText.number_latex(self.from_))
        if abs(self.from_ - self.to) < 1e-9 and self.from_closed and self.to_closed:
            return "\\{%s=%s\\}" % (v, MathText.number_latex(self.from_))
        return "\\left[%s, %s\\right]" % (MathText.number_latex(self.from_), MathText.number_latex(self.to))


# Fix plain() literal copied from Kotlin's format (from ≤ v ≤ to)
def _interval_plain(self: Interval, v: str) -> str:
    if self.from_ is None and self.to is None:
        return "全体实数"
    if self.from_ is None:
        return "%s %s %s" % (v, "≤" if self.to_closed else "<", MathText.number(self.to))  # type: ignore[arg-type]
    if self.to is None:
        return "%s %s %s" % (v, "≥" if self.from_closed else ">", MathText.number(self.from_))
    if abs(self.from_ - self.to) < 1e-9 and self.from_closed and self.to_closed:
        return "%s = %s" % (v, MathText.number(self.from_))
    return "%s %s %s %s %s" % (
        MathText.number(self.from_), "≤" if self.from_closed else "<", v,
        "≤" if self.to_closed else "<", MathText.number(self.to))


def _interval_latex(self: Interval, v: str) -> str:
    if self.from_ is None and self.to is None:
        return "\\mathbb{R}"
    if self.from_ is None:
        return "(%s%s)" % ((v + " \\le ") if self.to_closed else (v + " < "), MathText.number_latex(self.to))  # type: ignore[arg-type]
    if self.to is None:
        return "(%s%s)" % ((v + " \\ge ") if self.from_closed else (v + " > "), MathText.number_latex(self.from_))
    if abs(self.from_ - self.to) < 1e-9 and self.from_closed and self.to_closed:
        return "\\{%s=%s\\}" % (v, MathText.number_latex(self.from_))
    return "\\left[%s, %s\\right]" % (MathText.number_latex(self.from_), MathText.number_latex(self.to))


Interval.plain = _interval_plain  # type: ignore[assignment]
Interval.latex = _interval_latex  # type: ignore[assignment]


# ———————————————————— 数值求根（MathCalculus.kt 共享函数） ————————————————————

def _add_root(roots: List[float], value: float, x_min: float, x_max: float) -> None:
    if value < x_min - 1e-7 or value > x_max + 1e-7:
        return
    if all(abs(r - value) >= 1e-5 * max(1.0, abs(value)) for r in roots):
        roots.append(value)


def find_numeric_roots(expr: Expr, variable: str, x_min: float, x_max: float, samples: int = 4000) -> List[float]:
    if not math.isfinite(x_min) or not math.isfinite(x_max) or x_max <= x_min:
        raise MathFailure("求根区间无效：需要有限的 x_min < x_max。")
    n = max(200, min(20000, samples))
    roots: List[float] = []
    prev_x = x_min
    prev_y = eval_safe(expr, {variable: prev_x})
    for i in range(1, n + 1):
        x = x_min + (x_max - x_min) * i / n
        y = eval_safe(expr, {variable: x})
        if y is None:
            prev_x = x
            prev_y = None
            continue
        if prev_y is not None:
            py = prev_y
            if abs(py) < 1e-9:
                _add_root(roots, prev_x, x_min, x_max)
            elif py * y < 0:
                a = prev_x
                b = x
                fa = py
                for _ in range(80):
                    mid = (a + b) / 2.0
                    fm = eval_safe(expr, {variable: mid})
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
                _add_root(roots, (a + b) / 2.0, x_min, x_max)
        prev_x = x
        prev_y = y
    if prev_y is not None and abs(prev_y) < 1e-8:
        _add_root(roots, prev_x, x_min, x_max)
    return sorted(roots)


# ———————————————————— 代数引擎 ————————————————————

def _poly_vars(poly: Poly) -> List[str]:
    out: List[str] = []
    for m in poly.terms:
        for k, _ in m.powers:
            if k not in out:
                out.append(k)
    return out


def _ordered_union(*lists: Sequence[str]) -> List[str]:
    out: List[str] = []
    for seq in lists:
        for v in seq:
            if v not in out:
                out.append(v)
    return out


class MathAlgebraEngine:

    @staticmethod
    def parse_expr(text: str) -> Expr:
        return MathParser.parse(text)

    @staticmethod
    def simplify(text: str) -> Expr:
        return simplify(MathParser.parse(text))

    @staticmethod
    def expand(text: str) -> Tuple[Expr, List[MathStep]]:
        expr = MathParser.parse(text)
        poly = Poly.of(expr)
        if poly is None:
            raise MathFailure("展开目前只支持多项式（数字、变量与加减乘、非负整数次幂）。")
        expanded = simplify(poly.to_expr())
        steps: List[MathStep] = []
        steps.append(MathStep("原式", to_latex(expr), "读取表达式"))
        if isinstance(expr, Pow) and isinstance(expr.base, (Add, Mul, Neg)):
            steps.append(MathStep("按乘法分配律展开", to_latex(expanded), "多项式展开", detail="将括号按分配律逐项相乘并合并同类项"))
        else:
            steps.append(MathStep("合并同类项", to_latex(expanded), "合并同类项"))
        return expanded, steps

    @staticmethod
    def factor(text: str) -> FactorOutcome:
        expr = MathParser.parse(text)
        poly = Poly.of(expr)
        if poly is None:
            raise MathFailure("因式分解目前只支持有理系数多项式。")
        if not poly.terms:
            return FactorOutcome(Num(0.0), "0", [], "零多项式")
        vars_list = _poly_vars(poly)
        if len(vars_list) > 1:
            simplified = simplify(poly.to_expr())
            return FactorOutcome(simplified, to_latex(simplified), [], "多元多项式暂时只做合并同类项；一元多项式可做有理数域因式分解。")
        variable = vars_list[0] if vars_list else None
        if variable is None:
            c = next(iter(poly.terms.values()))
            return FactorOutcome(Num(c), MathText.number_latex(c), [], "常数")
        coeffs = poly.univariate(variable, strict=True)
        if coeffs is None:
            raise MathFailure("无法转化为一元多项式。")
        steps: List[MathStep] = []
        steps.append(MathStep("原式", to_latex(simplify(expr)), "读取多项式"))
        factors_expr, factor_steps = MathAlgebraEngine._factor_univariate(coeffs, variable)
        steps.extend(factor_steps)
        return FactorOutcome(factors_expr, to_latex(factors_expr), steps, "")

    @staticmethod
    def _common_integer_scale(coeffs: Sequence[float]) -> Optional[int]:
        for scale in (1, 2, 3, 4, 6, 10, 12, 100, 1000):
            if all(abs(it * scale - _round(it * scale)) < 1e-7 for it in coeffs):
                return scale
        return None

    @staticmethod
    def _gcd_long(a: int, b: int) -> int:
        return math.gcd(abs(a), abs(b))

    @staticmethod
    def _reduc(p: int, q: int) -> SimpleFraction:
        g = max(MathAlgebraEngine._gcd_long(p, q), 1)
        pp = p // g
        qq = q // g
        if qq < 0:
            pp = -pp
            qq = -qq
        return SimpleFraction(pp, qq)

    @staticmethod
    def _divisors(n: int) -> List[int]:
        if n <= 0:
            return [1]
        out = set()
        d = 1
        while d * d <= n:
            if n % d == 0:
                out.add(d)
                out.add(n // d)
            d += 1
        return sorted(out)

    @staticmethod
    def _find_rational_root(int_coeffs: Sequence[int]) -> Optional[SimpleFraction]:
        if len(int_coeffs) <= 2:
            return None
        lead = abs(int(int_coeffs[-1]))
        constant = int(int_coeffs[0])
        if constant == 0:
            return SimpleFraction(0, 1)
        p_divs = MathAlgebraEngine._divisors(abs(int(constant)))
        q_divs = MathAlgebraEngine._divisors(lead)
        seen = set()
        for p in p_divs:
            for q in q_divs:
                for sign in (1, -1):
                    frac = MathAlgebraEngine._reduc(p * sign, q)
                    key = (frac.numerator, frac.denominator)
                    if key in seen:
                        continue
                    seen.add(key)
                    if abs(poly_eval([float(x) for x in int_coeffs], frac.to_double())) < 1e-6:
                        return frac
        return None

    @staticmethod
    def _synthetic_divide(coeffs_asc: Sequence[float], root: float) -> List[float]:
        n = len(coeffs_asc) - 1
        if n <= 0:
            return [0.0]
        quotient = [0.0] * n
        acc = coeffs_asc[n]
        quotient[n - 1] = acc
        for i in range(n - 1, 0, -1):
            acc = acc * root + coeffs_asc[i]
            quotient[i - 1] = acc
        return quotient

    @staticmethod
    def _generated_multiplicity(coeffs_asc: Sequence[float], root: float) -> int:
        if abs(poly_eval(coeffs_asc, root)) > 1e-6:
            return 0
        cur = list(coeffs_asc)
        count = 0
        while len(cur) > 1 and abs(poly_eval(cur, root)) < 1e-5 and count < 20:
            cur = MathAlgebraEngine._synthetic_divide(cur, root)
            count += 1
        return count

    @staticmethod
    def _factor_univariate(coeffs_asc: Sequence[float], variable: str) -> Tuple[Expr, List[MathStep]]:
        steps: List[MathStep] = []
        coeffs = list(coeffs_asc)
        while len(coeffs) > 1 and abs(coeffs[-1]) < 1e-12:
            coeffs = coeffs[:-1]
        factors: List[Expr] = []
        constant = 1.0
        lead = coeffs[-1]
        if abs(lead) < 1e-14:
            return Num(0.0), steps
        if abs(lead - 1.0) > 1e-9:
            constant *= lead
            coeffs = [c / lead for c in coeffs]
            steps.append(MathStep("提取首项系数", "\\text{首项系数 } %s" % MathText.number_latex(lead), "提公因式"))
        integer_scale = MathAlgebraEngine._common_integer_scale(coeffs)
        roots: List[Tuple[SimpleFraction, int]] = []
        if integer_scale is not None:
            int_coeffs = [int(_round(c * integer_scale)) for c in coeffs]
            found: List[Tuple[SimpleFraction, int]] = []
            guard = 0
            while len(int_coeffs) > 2 and guard < 30:
                guard += 1
                root = MathAlgebraEngine._find_rational_root(int_coeffs)
                if root is None:
                    break
                root_double = root.to_double()
                current = [float(x) for x in int_coeffs]
                multiplicity = MathAlgebraEngine._generated_multiplicity(current, root_double)
                count = max(1, multiplicity)
                for _ in range(count):
                    found.append((root, 1))
                    factors.append(Add([
                        Var(variable),
                        Num(abs(root.numerator) / root.denominator) if root.numerator < 0
                        else Neg(Num(root.numerator / root.denominator)),
                    ]))
                current2 = [float(x) for x in int_coeffs]
                for _ in range(count):
                    current2 = MathAlgebraEngine._synthetic_divide(current2, root_double)
                int_coeffs = []
                for v in current2:
                    scaled = _round(v)
                    if abs(v - scaled) < 1e-7:
                        int_coeffs.append(int(scaled))
                if not int_coeffs:
                    int_coeffs.append(1)
                roots = found
                coeffs = current2
        if roots:
            steps.append(MathStep(
                "用有理根定理找到根",
                ",\\ ".join("x=%s" % it[0].latex() for it in roots),
                "有理根定理 + 综合除法",
                detail="有理根只可能是常数项因数除以首项系数因数，逐个代入并降次。",
            ))
        remaining = list(coeffs)
        while len(remaining) > 1 and abs(remaining[-1]) < 1e-10:
            remaining = remaining[:-1]
        if len(remaining) > 1:
            rem_expr_raw = Add([
                (Num(c) if power == 0 else Mul([Num(c), Pow(Var(variable), Num(float(power)))]))
                for power, c in enumerate(remaining)
            ])
            rem_poly = Poly.of(rem_expr_raw)
            rem_poly_expr = rem_poly.to_expr() if rem_poly is not None else Num(remaining[0])
            if len(remaining) == 2:
                factors.append(Add([Mul([Num(remaining[1]), Var(variable)]), Num(remaining[0])]))
            elif len(remaining) > 2:
                factors.append(simplify(rem_poly_expr))
            elif abs(remaining[0] - 1.0) > 1e-9:
                constant *= remaining[0]
        if not factors:
            pconst = Poly.of(Num(constant))
            simplified = pconst.to_expr() if pconst is not None else Num(constant)
            return simplified, steps
        result = factors[0]
        for f in factors[1:]:
            result = Mul([result, f])
        if abs(constant - 1.0) > 1e-9:
            result = Mul([Num(constant), result])
        final_expr = simplify(result)
        steps.append(MathStep("写出因式分解结果", to_latex(final_expr), "因式分解"))
        return final_expr, steps

    @staticmethod
    def complete_square(text: str, variable: Optional[str] = None) -> Tuple[Expr, List[MathStep]]:
        expr = MathParser.parse(text)
        poly = Poly.of(expr)
        if poly is None:
            raise MathFailure("配方只支持一元二次多项式。")
        vars_list = _poly_vars(poly)
        v = variable if (variable is not None and variable.strip() != "") else (vars_list[0] if vars_list else None)
        if v is None:
            raise MathFailure("配方的表达式里没有变量。")
        if len(vars_list) > 1:
            raise MathFailure("配方只支持单变量多项式，当前变量：%s。" % ", ".join(vars_list))
        coeffs = poly.univariate(v, strict=True)
        if coeffs is None:
            raise MathFailure("无法将表达式视为关于 %s 的多项式。" % v)
        degree = len(coeffs) - 1
        if degree != 2:
            raise MathFailure("配方只支持二次多项式，当前次数为 %d。" % degree)
        a, b, c = coeffs[2], coeffs[1], coeffs[0]
        if abs(a) < 1e-12:
            raise MathFailure("二次项系数不能为 0。")
        h = -b / (2 * a)
        k = c - a * h * h
        var_expr = Var(v)
        inner = simplify(Add([var_expr, Num(-h)]))
        result = simplify(Add([Mul([Num(a), Pow(inner, Num(2.0))]), Num(k)]))
        original = simplify(Add([
            Mul([Num(a), Pow(var_expr, Num(2.0))]),
            Mul([Num(b), var_expr]),
            Num(c),
        ]))
        steps = [
            MathStep("原式", to_latex(original), "读取二次三项式"),
            MathStep("提取二次项系数", "%s\\left(%s^2+%s%s\\right)+%s" % (
                MathText.number_latex(a), to_latex(var_expr), MathText.number_latex(b / a), to_latex(var_expr), MathText.number_latex(c)),
                "提取公因式"),
            MathStep("配成完全平方", "%s\\left(%s-%s\\right)^2+%s" % (
                MathText.number_latex(a), to_latex(var_expr), MathText.number_latex(-h), MathText.number_latex(k)),
                "加上并减去一次项系数一半的平方"),
            MathStep("配方结果", to_latex(result), "合并常数项"),
        ]
        return result, steps

    @staticmethod
    def substitute(text: str, variable: str, value_text: str) -> Expr:
        expr = MathParser.parse(text)
        replacement = MathParser.parse(value_text)

        def sub(e: Expr) -> Expr:
            if isinstance(e, Var):
                return replacement if e.name == variable else e
            if isinstance(e, Num):
                return e
            if isinstance(e, Neg):
                return Neg(sub(e.value))
            if isinstance(e, Add):
                return Add([sub(t) for t in e.terms])
            if isinstance(e, Mul):
                return Mul([sub(f) for f in e.factors])
            if isinstance(e, Pow):
                return Pow(sub(e.base), sub(e.exponent))
            if isinstance(e, Call):
                return Call(e.name, [sub(a) for a in e.args])
            return e

        return simplify(sub(expr))

    @staticmethod
    def as_rational(expr: Expr) -> Optional[RationalPoly]:
        if isinstance(expr, Num):
            return RationalPoly(Poly.constant(expr.value), Poly.one())
        if isinstance(expr, Var):
            return RationalPoly(Poly.variable(expr.name), Poly.one())
        if isinstance(expr, Neg):
            r = MathAlgebraEngine.as_rational(expr.value)
            if r is None:
                return None
            return RationalPoly(r.numerator.scale(-1.0), r.denominator)
        if isinstance(expr, Add):
            if not expr.terms:
                return None
            acc = MathAlgebraEngine.as_rational(expr.terms[0])
            if acc is None:
                return None
            for term in expr.terms[1:]:
                right = MathAlgebraEngine.as_rational(term)
                if right is None:
                    return None
                acc = RationalPoly(
                    acc.numerator * right.denominator + right.numerator * acc.denominator,
                    acc.denominator * right.denominator,
                )
            return acc
        if isinstance(expr, Mul):
            acc = RationalPoly(Poly.one(), Poly.one())
            for factor in expr.factors:
                p = MathAlgebraEngine.as_rational(factor)
                if p is None:
                    return None
                acc = RationalPoly(acc.numerator * p.numerator, acc.denominator * p.denominator)
            return acc
        if isinstance(expr, Pow):
            if not isinstance(expr.exponent, Num):
                return None
            exponent = expr.exponent.value
            if abs(exponent - _round(exponent)) > 1e-10 or abs(exponent) > 12:
                return None
            p = MathAlgebraEngine.as_rational(expr.base)
            if p is None:
                return None
            e = int(exponent)
            if e >= 0:
                return RationalPoly(p.numerator.pow(e), p.denominator.pow(e))
            return RationalPoly(p.denominator.pow(-e), p.numerator.pow(-e))
        if isinstance(expr, Call):
            return None
        return None

    @staticmethod
    def _relation_latex(lhs: Expr, rhs: Expr, op: str) -> str:
        sym = {"<=": "\\le", ">=": "\\ge", "!=": "\\ne", "<": "<", ">": ">", "=": "="}.get(op, "=")
        return "%s %s %s" % (to_latex(lhs), sym, to_latex(rhs))

    @staticmethod
    def _variable_list(rel: MathRelation) -> List[str]:
        return _ordered_union(variables(rel.lhs), variables(rel.rhs))

    @staticmethod
    def _poly_to_expr_var(poly: Poly, variable: str) -> Expr:
        coeffs = poly.univariate(variable, strict=False)
        if coeffs is not None:
            parts: List[Expr] = []
            for power, c in enumerate(coeffs):
                if abs(c) < 1e-12:
                    continue
                if power == 0:
                    parts.append(Num(c))
                elif power == 1:
                    parts.append(Var(variable) if abs(c - 1.0) < 1e-12 else Mul([Num(c), Var(variable)]))
                else:
                    parts.append(Mul([Num(c), Pow(Var(variable), Num(float(power)))]))
            if not parts:
                return Num(0.0)
            return parts[0] if len(parts) == 1 else Add(parts)
        return poly.to_expr()

    @staticmethod
    def _real_roots_of(coeffs_asc: Sequence[float]) -> List[float]:
        roots = [r.re for r in polynomial_roots(coeffs_asc) if r.is_real()]
        out: List[float] = []
        keys = set()
        for r in roots:
            key = _round(r * 1e8) / 1e8
            if key not in keys:
                keys.add(key)
                out.append(r)
        return out

    @staticmethod
    def solve_equation(equation: str, variable_hint: Optional[str] = None, domain: str = "real",
                       with_steps: bool = True, x_min: float = -20.0, x_max: float = 20.0) -> SolveOutcome:
        rel = MathText.relation(equation)
        if rel.op != "=":
            return MathAlgebraEngine.solve_inequality(equation, variable_hint, with_steps)
        vars_list = MathAlgebraEngine._variable_list(rel)
        hint = variable_hint.strip() if variable_hint is not None and variable_hint.strip() != "" else None
        variable = hint if hint is not None else (vars_list[0] if len(vars_list) == 1 else None)
        if variable is None:
            if not vars_list:
                ok = abs(eval_expr(rel.lhs) - eval_expr(rel.rhs)) < 1e-9
                return SolveOutcome(
                    kind="equation", equation_latex=MathAlgebraEngine._relation_latex(rel.lhs, rel.rhs, "="),
                    headline="恒等式成立" if ok else "恒等式不成立",
                    solution_plain="对任意实数成立" if ok else "无解",
                    solution_latex="\\text{恒成立}" if ok else "\\varnothing",
                    warnings=[],
                )
            raise MathFailure("方程包含多个变量（%s），请用 variable 指定求解变量，或使用 system 模式解方程组。" % "、".join(vars_list))
        if vars_list and variable not in vars_list and any(it != variable for it in vars_list):
            if len(vars_list) > 1:
                raise MathFailure("除 %s 外还含有其他变量；单方程求解请只保留一个未知数。" % variable)
        original_latex = MathAlgebraEngine._relation_latex(rel.lhs, rel.rhs, "=")
        diff = simplify(Add([rel.lhs, Neg(rel.rhs)]))
        rp = MathAlgebraEngine.as_rational(diff)
        if rp is not None:
            all_vars = _ordered_union(_poly_vars(rp.numerator), _poly_vars(rp.denominator))
            all_vars = [v for v in all_vars if v != variable]
            if all_vars:
                raise MathFailure("方程还含有其他变量（%s）；单方程求解只能保留一个未知数。" % "、".join(all_vars))
            numerator_coeffs = rp.numerator.univariate(variable, strict=True)
            denominator_coeffs = rp.denominator.univariate(variable, strict=True)
            if numerator_coeffs is None or denominator_coeffs is None:
                raise MathFailure("方程无法化为一元多项式或有理式。")
            return MathAlgebraEngine._solve_polynomial_or_rational(
                original_latex, rel, variable, numerator_coeffs, denominator_coeffs, domain, with_steps,
            )
        return MathAlgebraEngine._solve_numerically(original_latex, rel, diff, variable, domain, with_steps, x_min, x_max)

    @staticmethod
    def _clean_root(v: float) -> float:
        r = _round(v * 1e8) / 1e8
        return 0.0 if abs(r) < 1e-10 else r

    @staticmethod
    def _verify_roots(rel: MathRelation, variable: str, roots: Sequence[RootValue]) -> str:
        if not roots:
            return "无根可代入检验"
        checks = []
        for root in roots:
            if not root.is_real():
                continue
            env = {variable: root.real}
            left = eval_safe(rel.lhs, env)
            right = eval_safe(rel.rhs, env)
            if left is None or right is None:
                checks.append("%s=%s（超出定义域）" % (variable, root.text()))
            else:
                ok = abs(left - right) < 1e-5 * max(1.0, abs(left) + abs(right))
                checks.append("%s=%s %s" % (variable, root.text(), "成立" if ok else "不成立"))
        return "；".join(checks)

    @staticmethod
    def _solve_polynomial_or_rational(original_latex: str, rel: MathRelation, variable: str,
                                      numerator: Sequence[float], denominator: Sequence[float],
                                      domain: str, with_steps: bool) -> SolveOutcome:
        num = list(numerator)
        while len(num) > 1 and abs(num[-1]) < 1e-12:
            num = num[:-1]
        den = list(denominator)
        while len(den) > 1 and abs(den[-1]) < 1e-12:
            den = den[:-1]
        steps: List[MathStep] = []
        if abs(den[-1] if den else 1.0) < 1e-12:
            raise MathFailure("分母恒为 0，方程无意义。")
        denominator_roots = MathAlgebraEngine._real_roots_of(den) if len(den) > 1 else []
        degree = len(num) - 1
        normalized_num = list(num)
        if degree <= 0:
            constant = normalized_num[0] if normalized_num else 0.0
            no_solution = abs(constant) > 1e-9
            return SolveOutcome(
                kind="equation", equation_latex=original_latex,
                headline="无解" if no_solution else "恒等式成立",
                solution_plain="无解" if no_solution else "对定义域内任意实数成立",
                solution_latex="\\varnothing" if no_solution else "\\text{恒成立（需满足分母不为 0）}",
                steps=[MathStep("化简方程", MathText.number_latex(constant) + "=0", "移项并合并同类项")] if with_steps else [],
                verification="已检查化简后的常数项",
                warnings=(["定义域排除：" + "、".join("%s≠%s" % (variable, MathText.number(it)) for it in denominator_roots)]
                          if denominator_roots else []),
                assumptions="复数域" if domain == "complex" else "实数域",
            )
        if with_steps:
            steps.append(MathStep("原方程", original_latex, "读取方程"))
            poly_expr = simplify(Add([
                (Num(c) if i == 0 else Mul([Num(c), Pow(Var(variable), Num(float(i)))]))
                for i, c in enumerate(num)
            ]))
            steps.append(MathStep("移项并化简", "%s=0" % to_latex(poly_expr), "移项、合并同类项"))
            if len(den) > 1:
                steps.append(MathStep(
                    "写出定义域限制",
                    ",\\ ".join("%s \\ne %s" % (variable, MathText.number_latex(it)) for it in denominator_roots) if denominator_roots else "\\text{分母不为 0}",
                    "分母不能为 0",
                ))
        roots_complex = polynomial_roots(num)
        real_roots = [MathAlgebraEngine._clean_root(r.re) for r in roots_complex if r.is_real()]
        if domain == "complex":
            roots_in_domain = [RootValue(MathAlgebraEngine._clean_root(r.re), MathAlgebraEngine._clean_root(r.im)) for r in roots_complex]
        else:
            roots_in_domain = [RootValue(r) for r in real_roots]
            roots_in_domain = [r for r in roots_in_domain if not any(abs(d - r.real) < 1e-6 for d in denominator_roots)]
        excluded = ([r for r in real_roots if any(abs(d - r) < 1e-6 for d in denominator_roots)]
                    if domain == "real" else [])
        if with_steps:
            if domain == "real" and not roots_in_domain:
                steps.append(MathStep("判断根的情况", "\\text{该方程在实数范围内无解}", "判别式或根的性质", verified=True))
            if degree == 1:
                a, b = num[1], num[0]
                root = -b / a
                steps.append(MathStep("一次方程求解", "%s = -\\frac{%s}{%s} = %s" % (
                    variable, MathText.number_latex(b), MathText.number_latex(a), MathText.number_latex(root)),
                    "把一次方程化成 ax+b=0，再系数化为 1"))
            elif degree == 2:
                a, b, c = num[2], num[1], num[0]
                disc = b * b - 4 * a * c
                steps.append(MathStep("计算判别式", "\\Delta = b^2-4ac = %s" % MathText.number_latex(disc), "判别式"))
                disc_latex = MathText.number_latex(math.sqrt(disc)) if disc >= 0 else "i\\sqrt{%s}" % MathText.number_latex(-disc)
                steps.append(MathStep(
                    "使用求根公式",
                    "%s = \\frac{-b \\pm \\sqrt{\\Delta}}{2a} = \\frac{%s \\pm %s}{%s}" % (
                        variable, MathText.number_latex(-b), disc_latex, MathText.number_latex(2 * a)),
                    "二次方程求根公式",
                ))
            else:
                steps.append(MathStep(
                    "求根",
                    "%s = %s" % (variable, ",\\ ".join(r.latex() for r in roots_in_domain) if roots_in_domain else "\\text{无实数根}"),
                    "有理根/数值求根",
                    detail="高次方程给出全部实根（按数值精度）；有理因式被识别时会给出因式信息。",
                ))
        if not roots_in_domain:
            if excluded:
                solution_latex = "\\varnothing\\quad(\\text{增根 } %s \\text{ 被舍去})" % "、".join("%s=%s" % (variable, MathText.number_latex(it)) for it in excluded)
            else:
                solution_latex = "\\varnothing"
        else:
            solution_latex = ",\\quad ".join("%s = %s" % (variable, r.latex()) for r in roots_in_domain)
        if not roots_in_domain:
            if excluded:
                solution_plain = "无解（%s 是增根）" % "、".join("%s=%s" % (variable, MathText.number(it)) for it in excluded)
            else:
                solution_plain = "无解"
        else:
            solution_plain = "，".join("%s = %s" % (variable, r.text()) for r in roots_in_domain)
        verification = MathAlgebraEngine._verify_roots(rel, variable, roots_in_domain)
        warnings: List[str] = []
        if len(den) > 1:
            warnings.append("已排除分母为 0 的点：" + "、".join("%s≠%s" % (variable, MathText.number(it)) for it in denominator_roots))
        if excluded:
            warnings.append("舍去增根：" + "、".join("%s=%s" % (variable, MathText.number(it)) for it in excluded))
        if degree >= 3 and any((not r.is_real()) or abs(r.real - _round(r.real)) > 1e-9 for r in roots_in_domain):
            warnings.append("高次方程的根为数值近似（保留 8 位有效数字）。")
        return SolveOutcome(
            kind="equation", equation_latex=original_latex,
            headline="无实数解" if not roots_in_domain else "解得 %d 个根" % len(roots_in_domain),
            solution_plain=solution_plain, solution_latex=solution_latex,
            steps=steps if with_steps else [],
            verification=verification,
            warnings=warnings,
            assumptions="复数域" if domain == "complex" else "实数域",
        )

    @staticmethod
    def _solve_numerically(original_latex: str, rel: MathRelation, diff: Expr, variable: str,
                           domain: str, with_steps: bool, x_min: float, x_max: float) -> SolveOutcome:
        if domain == "complex":
            raise MathFailure("含有超越函数/根式的方程目前只做实数域数值求根。")
        if x_max <= x_min:
            raise MathFailure("数值求根区间必须满足 x_min < x_max。")
        roots = find_numeric_roots(diff, variable, x_min, x_max)
        verified = [r for r in roots if abs(eval_expr(diff, {variable: r})) < 1e-4 * max(1.0, abs(r))]
        steps = [
            MathStep("原方程", original_latex, "读取方程"),
            MathStep("数值求根", "在 %s\\in[%s,%s] 上扫描符号变化并二分" % (
                variable, MathText.number(x_min), MathText.number(x_max)),
                "符号变化 + 二分法",
                detail="超越方程没有通用代数求根公式，给出区间内的实数数值解。"),
        ] if with_steps else []
        return SolveOutcome(
            kind="equation", equation_latex=original_latex,
            headline="区间内未找到实根" if not verified else "找到 %d 个实数近似根" % len(verified),
            solution_plain=("在区间 [%s, %s] 内未找到根" % (MathText.number(x_min), MathText.number(x_max))) if not verified
            else "，".join("%s ≈ %s" % (variable, MathText.number(it)) for it in verified),
            solution_latex="\\text{区间内未找到根}" if not verified
            else ",\\quad ".join("%s \\approx %s" % (variable, MathText.number_latex(it)) for it in verified),
            steps=steps,
            verification="已代回原方程检验，残差小于 1e-4（数值近似）",
            warnings=["超越/根式方程使用数值求根，可能遗漏区间外、相切或高度振荡的根；可调整 x_min/x_max。"],
            assumptions="实数域数值近似，区间 [%s, %s]" % (MathText.number(x_min), MathText.number(x_max)),
        )

    @staticmethod
    def _complement_points(points: Sequence[float]) -> List[Interval]:
        sorted_pts = []
        seen = set()
        for p in points:
            k = _round(p * 1e8)
            if k not in seen:
                seen.add(k)
                sorted_pts.append(p)
        sorted_pts.sort()
        out: List[Interval] = []
        start: Optional[float] = None
        for p in sorted_pts:
            out.append(Interval(start, p, False, False))
            start = p
        out.append(Interval(start, None, False, False))
        return out

    @staticmethod
    def _merge_intervals(items: Sequence[Interval]) -> List[Interval]:
        if not items:
            return []
        sorted_items = sorted(items, key=lambda iv: (iv.from_ if iv.from_ is not None else -math.inf, iv.to if iv.to is not None else math.inf))
        merged: List[Interval] = []
        for iv in sorted_items:
            if not merged:
                merged.append(iv)
                continue
            last = merged[-1]
            touch = last.to is not None and iv.from_ is not None and (iv.from_ <= last.to + 1e-9)
            if touch and (last.to_closed or iv.from_closed or iv.from_ < last.to - 1e-9):  # type: ignore[operator]
                if last.to is None or iv.to is None:
                    end = None
                    end_closed = False
                else:
                    end = max(last.to, iv.to)
                    if abs(last.to - iv.to) < 1e-9:
                        end_closed = last.to_closed or iv.to_closed
                    elif end == last.to:
                        end_closed = last.to_closed
                    else:
                        end_closed = iv.to_closed
                merged[-1] = Interval(last.from_, end, last.from_closed, end_closed)
            else:
                merged.append(iv)
        return merged

    @staticmethod
    def _sign_satisfies(sample: float, op: str, num: Sequence[float], den: Sequence[float]) -> bool:
        n = poly_eval(num, sample)
        d = poly_eval(den, sample)
        if abs(d) < 1e-12:
            return False
        value = n / d
        if op == "<":
            return value < -1e-10
        if op == ">":
            return value > 1e-10
        if op == "<=":
            return value <= 1e-10
        if op == ">=":
            return value >= -1e-10
        return False

    @staticmethod
    def _verify_inequality_samples(rel: MathRelation, variable: str, intervals: Sequence[Interval]) -> str:
        samples: List[float] = []
        for iv in intervals:
            if iv.from_ is not None and iv.to is not None:
                samples.append((iv.from_ + iv.to) / 2.0)
            elif iv.from_ is not None:
                samples.append(iv.from_ + 1.0)
            elif iv.to is not None:
                samples.append(iv.to - 1.0)
            else:
                samples.append(0.0)
        if not samples:
            return "解集为空，未抽样"
        results: List[str] = []
        for x in samples:
            env = {variable: x}
            l = eval_safe(rel.lhs, env)
            r = eval_safe(rel.rhs, env)
            if l is None or r is None:
                results.append("x=%s 定义域外" % MathText.number(x))
            else:
                if rel.op == "<":
                    ok = l < r + 1e-9
                elif rel.op == ">":
                    ok = l > r - 1e-9
                elif rel.op == "<=":
                    ok = l <= r + 1e-9
                elif rel.op == ">=":
                    ok = l >= r - 1e-9
                elif rel.op == "!=":
                    ok = abs(l - r) > 1e-9
                else:
                    ok = abs(l - r) < 1e-9
                results.append("x=%s %s" % (MathText.number(x), "成立" if ok else "不成立"))
        return "解集区间抽样：" + "；".join(results)

    @staticmethod
    def _relation_symbol(op: str) -> str:
        return {"<=": "\\le", ">=": "\\ge", "!=": "\\ne", "<": "<", ">": ">", "=": "="}.get(op, "=")

    @staticmethod
    def solve_inequality(inequality: str, variable_hint: Optional[str] = None, with_steps: bool = True) -> SolveOutcome:
        rel = MathText.relation(inequality)
        if rel.op == "=":
            raise MathFailure("这是等式，请用方程求解。")
        vars_list = MathAlgebraEngine._variable_list(rel)
        hint = variable_hint.strip() if variable_hint is not None and variable_hint.strip() != "" else None
        variable = hint if hint is not None else (vars_list[0] if len(vars_list) == 1 else None)
        if variable is None:
            raise MathFailure("不等式必须只包含一个未知数，或通过 variable 指定。")
        extra = [v for v in vars_list if v != variable]
        if extra:
            raise MathFailure("不等式还包含其他变量：%s。" % "、".join(extra))
        original_latex = MathAlgebraEngine._relation_latex(rel.lhs, rel.rhs, rel.op)
        diff_expr = simplify(Add([rel.lhs, Neg(rel.rhs)]))
        rp = MathAlgebraEngine.as_rational(diff_expr)
        if rp is None:
            raise MathFailure("目前不等式求解支持多项式与有理不等式；三角/指数不等式需要数值方法或图像分析。")
        extras = [v for v in _ordered_union(_poly_vars(rp.numerator), _poly_vars(rp.denominator)) if v != variable]
        if extras:
            raise MathFailure("不等式含有其他变量：%s。" % "、".join(extras))
        num_poly = rp.numerator
        den_poly = rp.denominator
        num_coeffs = num_poly.univariate(variable, strict=True)
        if num_coeffs is None:
            num_coeffs = [0.0]
        den_coeffs = den_poly.univariate(variable, strict=True)
        if den_coeffs is None:
            den_coeffs = [1.0]
        num_roots = MathAlgebraEngine._real_roots_of(num_coeffs)
        den_roots = MathAlgebraEngine._real_roots_of(den_coeffs)
        critical = []
        seen = set()
        for x in list(num_roots) + list(den_roots):
            k = _round(x * 1e8)
            if k not in seen:
                seen.add(k)
                critical.append(x)
        critical.sort()
        steps: List[MathStep] = []
        if with_steps:
            steps.append(MathStep("原不等式", original_latex, "读取不等式"))
            steps.append(MathStep("移项并整理", "%s %s 0" % (to_latex(diff_expr), MathAlgebraEngine._relation_symbol(rel.op)), "移项、合并同类项"))
            if critical:
                steps.append(MathStep("求临界点", ",\\ ".join("%s=%s" % (variable, MathText.number_latex(it)) for it in critical), "令分子、分母分别等于 0"))
            if den_roots:
                steps.append(MathStep("定义域", ",\\ ".join("%s\\ne %s" % (variable, MathText.number_latex(it)) for it in den_roots), "分母不为 0"))
        if rel.op == "!=":
            solution = MathAlgebraEngine._complement_points(critical)
        else:
            bounds = critical
            raw_intervals: List[Tuple[float, float]] = []
            if not bounds:
                ok = MathAlgebraEngine._sign_satisfies(0.0, rel.op, num_coeffs, den_coeffs)
                if ok:
                    raw_intervals.append((-1e18, 1e18))
            else:
                left_sample = bounds[0] - 1.0
                if MathAlgebraEngine._sign_satisfies(left_sample, rel.op, num_coeffs, den_coeffs):
                    raw_intervals.append((-1e18, bounds[0]))
                for i in range(len(bounds) - 1):
                    mid = (bounds[i] + bounds[i + 1]) / 2.0
                    if MathAlgebraEngine._sign_satisfies(mid, rel.op, num_coeffs, den_coeffs):
                        raw_intervals.append((bounds[i], bounds[i + 1]))
                right_sample = bounds[-1] + 1.0
                if MathAlgebraEngine._sign_satisfies(right_sample, rel.op, num_coeffs, den_coeffs):
                    raw_intervals.append((bounds[-1], 1e18))
            equality_included = rel.op in ("<=", ">=")
            intervals: List[Interval] = []
            for a, b in raw_intervals:
                left_bound = None if a <= -1e17 else a
                right_bound = None if b >= 1e17 else b
                left_closed = (left_bound is not None and equality_included
                               and any(abs(it - left_bound) < 1e-7 for it in num_roots)
                               and not any(abs(it - left_bound) < 1e-7 for it in den_roots))
                right_closed = (right_bound is not None and equality_included
                                and any(abs(it - right_bound) < 1e-7 for it in num_roots)
                                and not any(abs(it - right_bound) < 1e-7 for it in den_roots))
                if left_bound is not None and right_bound is not None and abs(left_bound - right_bound) < 1e-9 and left_closed:
                    intervals.append(Interval(left_bound, left_bound, True, True))
                elif left_bound is None or right_bound is None or left_bound < right_bound - 1e-9:
                    intervals.append(Interval(left_bound, right_bound, left_closed, right_closed))
            if equality_included:
                for pt in critical:
                    if not any(abs(it - pt) < 1e-7 for it in den_roots) and any(abs(it - pt) < 1e-7 for it in num_roots):
                        covered = any(
                            (iv.from_ is None or pt > iv.from_ + 1e-9 or (abs(pt - iv.from_) < 1e-9 and iv.from_closed))
                            and (iv.to is None or pt < iv.to - 1e-9 or (abs(pt - iv.to) < 1e-9 and iv.to_closed))
                            and (iv.from_ is None or pt >= iv.from_ - 1e-9)
                            and (iv.to is None or pt <= iv.to + 1e-9)
                            for iv in intervals
                        )
                        if not covered:
                            intervals.append(Interval(pt, pt, True, True))
            solution = MathAlgebraEngine._merge_intervals(intervals)
        sol_plain = " ∪ ".join(iv.plain(variable) for iv in solution) if solution else "无解"
        sol_latex = "\\ \\cup\\ ".join(iv.latex(variable) for iv in solution) if solution else "\\varnothing"
        if with_steps:
            steps.append(MathStep("检验各区间符号并取解", sol_latex, "穿根法/符号表",
                                  detail="在每个临界点分割的区间内取一个测试点判断不等式是否成立；分母零点始终排除。"))
        return SolveOutcome(
            kind="inequality", equation_latex=original_latex,
            headline="无解" if not solution else "解集已求出",
            solution_plain=sol_plain, solution_latex=sol_latex,
            steps=steps if with_steps else [],
            verification=MathAlgebraEngine._verify_inequality_samples(rel, variable, solution),
            warnings=(["分母不能为 0，已从解集中排除：" + "、".join("%s=%s" % (variable, MathText.number(it)) for it in den_roots)]
                      if den_roots else []),
            assumptions="实数域",
        )

    @staticmethod
    def _latex_equation(eq: str) -> str:
        try:
            rel = MathText.relation(eq)
            return MathAlgebraEngine._relation_latex(rel.lhs, rel.rhs, rel.op)
        except Exception:
            return eq

    @staticmethod
    def _matrix_latex(rows: Sequence[Sequence[float]], cols: int) -> str:
        body = " \\\\ ".join(
            " & ".join(MathText.number_latex(row[i]) for i in range(cols)) + " & " + MathText.number_latex(row[cols])
            for row in rows
        )
        return "\\left[\\begin{matrix}%s\\end{matrix}\\right]" % body

    @staticmethod
    def _rref(input_rows: Sequence[Sequence[float]]) -> List[List[float]]:
        inp = [list(r) for r in input_rows]
        rows = len(inp)
        cols = len(inp[0]) - 1 if inp else 0
        lead = 0
        for r in range(rows):
            if lead >= cols:
                break
            i = r
            while abs(inp[i][lead]) < 1e-10:
                i += 1
                if i == rows:
                    i = r
                    lead += 1
                    if lead == cols:
                        return inp
            if i != r:
                inp[i], inp[r] = inp[r], inp[i]
            pivot = inp[r][lead]
            for j in range(cols + 1):
                inp[r][j] /= pivot
            for j in range(rows):
                if j != r:
                    factor = inp[j][lead]
                    if abs(factor) > 1e-14:
                        for k in range(cols + 1):
                            inp[j][k] -= factor * inp[r][k]
            lead += 1
        return inp

    @staticmethod
    def solve_system(equations: Sequence[str], variables_hint: Optional[Sequence[str]] = None,
                     with_steps: bool = True) -> SolveOutcome:
        if not equations:
            raise MathFailure("方程组不能为空。")
        parsed = [MathText.relation(it) for it in equations]
        if any(it.op != "=" for it in parsed):
            raise MathFailure("方程组目前只支持等式；不等式组请逐个求解后用 math_plot 或集合工具合并。")
        hint_list = None
        if variables_hint is not None:
            cleaned = [v.strip() for v in variables_hint if v.strip() != ""]
            hint_list = cleaned if cleaned else None
        if hint_list is not None:
            vars_list = hint_list
        else:
            vars_list = []
            for rel in parsed:
                for v in _ordered_union(variables(rel.lhs), variables(rel.rhs)):
                    if v not in vars_list:
                        vars_list.append(v)
            vars_list.sort()
        if not vars_list:
            raise MathFailure("方程组中没有找到未知数。")
        if len(vars_list) > 8:
            raise MathFailure("一次最多求解 8 个未知数的线性方程组。")
        rows: List[List[float]] = []
        steps: List[MathStep] = []
        for rel in parsed:
            diff = simplify(Add([rel.lhs, Neg(rel.rhs)]))
            poly = Poly.of(diff)
            if poly is None:
                raise MathFailure("方程组目前支持线性方程组；当前方程含有非线性项或超越函数。")
            if poly.degree > 1:
                raise MathFailure("方程组目前只支持线性方程组；当前方程次数为 %d。" % poly.degree)
            coeffs = [0.0] * (len(vars_list) + 1)
            for mono, c in poly.terms.items():
                if len(mono.powers) > 1:
                    raise MathFailure("方程组目前只支持线性方程组（不支持变量乘积项）。")
                var_name = mono.powers[0][0] if mono.powers else None
                if var_name is None:
                    coeffs[len(vars_list)] -= c
                else:
                    idx = vars_list.index(var_name) if var_name in vars_list else -1
                    if idx < 0:
                        raise MathFailure("方程组出现未声明的变量：%s。" % var_name)
                    coeffs[idx] += c
            rows.append(coeffs)
        original_matrix = [list(r) for r in rows]
        rref = MathAlgebraEngine._rref([list(r) for r in rows])
        if with_steps:
            steps.append(MathStep("写出增广矩阵", MathAlgebraEngine._matrix_latex(original_matrix, len(vars_list)), "将每个方程整理为未知数线性组合等于常数"))
            steps.append(MathStep("高斯消元化为行简化阶梯形", MathAlgebraEngine._matrix_latex(rref, len(vars_list)), "初等行变换"))
        for row in rref:
            all_zero_coeff = all(abs(row[it]) < 1e-9 for it in range(len(vars_list)))
            if all_zero_coeff and abs(row[len(vars_list)]) > 1e-7:
                return SolveOutcome(
                    kind="system", equation_latex=",\\ ".join(MathAlgebraEngine._latex_equation(it) for it in equations),
                    headline="方程组无解", solution_plain="无解", solution_latex="\\varnothing",
                    steps=(steps + [MathStep("发现矛盾行", "0 = %s" % MathText.number_latex(row[len(vars_list)]), "增广矩阵出现 [0 … 0 | b≠0]")]) if with_steps else [],
                    verification="行简化后出现矛盾方程", warnings=[], assumptions="实数/复数线性方程组",
                )
        pivot_cols: List[int] = []
        row_idx = 0
        for col in range(len(vars_list)):
            pivot_row = None
            for rr in range(row_idx, len(rref)):
                if abs(rref[rr][col]) > 1e-8:
                    pivot_row = rr
                    break
            if pivot_row is None:
                continue
            pivot_cols.append(col)
            row_idx += 1
        eq_latex = ",\\ ".join(MathAlgebraEngine._latex_equation(it) for it in equations)
        if len(pivot_cols) < len(vars_list):
            free = [vars_list[it] for it in range(len(vars_list)) if it not in pivot_cols]
            solution_lines: List[str] = []
            for i in range(len(pivot_cols)):
                p = pivot_cols[i]
                terms: List[str] = []
                for f in range(len(free)):
                    col = vars_list.index(free[f])
                    coef = -rref[i][col]
                    if abs(coef) > 1e-8:
                        terms.append("%s*%s" % (MathText.number(coef), free[f]))
                const = rref[i][len(vars_list)]
                rhs = " + ".join([MathText.number(const)] + terms)
                solution_lines.append("%s = %s" % (vars_list[p], rhs))
            return SolveOutcome(
                kind="system", equation_latex=eq_latex,
                headline="方程组有无穷多解",
                solution_plain="有自由变量：%s；%s" % ("、".join(free), "；".join(solution_lines)),
                solution_latex="\\text{自由变量：} " + ", ".join(free) + ",\\quad " + ",\\ ".join(solution_lines),
                steps=(steps + [MathStep("读取行简化阶梯形", MathAlgebraEngine._matrix_latex(rref, len(vars_list)), "主元变量用自由变量表示")]) if with_steps else [],
                verification="行简化矩阵秩小于未知数个数，存在自由变量",
                warnings=["自由变量：" + "、".join(free)], assumptions="实数/复数线性方程组",
            )
        solution = [0.0] * len(vars_list)
        for i in range(len(pivot_cols)):
            solution[pivot_cols[i]] = rref[i][len(vars_list)]
        sol_plain = "，".join("%s = %s" % (v, MathText.number(solution[i])) for i, v in enumerate(vars_list))
        sol_latex = ",\\quad ".join("%s = %s" % (v, MathText.number_latex(solution[i])) for i, v in enumerate(vars_list))
        env = {v: solution[i] for i, v in enumerate(vars_list)}
        checks_list: List[str] = []
        for idx, rel in enumerate(parsed):
            l = eval_safe(rel.lhs, env)
            r = eval_safe(rel.rhs, env)
            ok = l is not None and r is not None and abs(l - r) < 1e-5 * max(1.0, abs(l) + abs(r))
            checks_list.append("方程%d%s" % (idx + 1, "成立" if ok else "不成立"))
        checks = "；".join(checks_list)
        if with_steps:
            steps.append(MathStep("读出解", sol_latex, "行简化阶梯形对应唯一解"))
            steps.append(MathStep("代回验算", "\\text{各方程代入均满足}", "最小二乘/高斯消元验算"))
        return SolveOutcome(
            kind="system", equation_latex=eq_latex,
            headline="唯一解", solution_plain=sol_plain, solution_latex=sol_latex,
            steps=steps if with_steps else [], verification=checks,
            warnings=[], assumptions="实数/复数线性方程组",
        )

    # ———————— 验证（与 MathVerifyEngine 的 identity/solution/truth 共享实现） ————————

    @staticmethod
    def equivalent(left_text: str, right_text: str, vars_override: Optional[Sequence[str]] = None) -> VerifyOutcome:
        left = MathParser.parse(left_text)
        right = MathParser.parse(right_text)
        diff = simplify(Add([left, Neg(right)]))
        if isinstance(diff, Num) and abs(diff.value) < 1e-10:
            return VerifyOutcome(True, "符号化简后两边之差恒为 0，恒等式成立。",
                                 ["化简后：%s = %s" % (to_latex(simplify(left)), to_latex(simplify(right)))])
        if vars_override is not None:
            vars_list = [v for v in vars_override if v.strip() != ""]
        else:
            vars_list = []
        if not vars_list:
            vars_list = sorted(_ordered_union(variables(left), variables(right)))
        if not vars_list:
            l = eval_safe(left, {})
            r = eval_safe(right, {})
            if l is not None and r is not None and abs(l - r) < 1e-8:
                return VerifyOutcome(True, "两边数值相等：%s = %s" % (_kstr(l), _kstr(r)))
            return VerifyOutcome(False, "两边不相等。", counterexample="左边=%s，右边=%s" % (_kstr(l), _kstr(r)))
        samples = deterministic_samples(vars_list)
        checked = 0
        for point in samples:
            env = {v: point[i] for i, v in enumerate(vars_list)}
            l = eval_safe(left, env)
            if l is None:
                continue
            r = eval_safe(right, env)
            if r is None:
                continue
            checked += 1
            if abs(l - r) > 1e-7 * max(1.0, abs(l) + abs(r)):
                example = "，".join("%s=%s" % (vars_list[i], MathText.number(point[i])) for i in range(len(vars_list)))
                return VerifyOutcome(False, "找到一个反例，两边不恒等。",
                                     details=["化简后差：%s" % to_latex(diff)],
                                     counterexample="%s：左边=%s，右边=%s" % (example, MathText.number(l), MathText.number(r)))
        if checked == 0:
            return VerifyOutcome(False, "无法在采样点上同时求值，不能验证恒等。", details=["请检查表达式定义域。"])
        return VerifyOutcome(True, "符号化简未完全证出，但 %d 组数值抽样全部相等（高置信度数值验证，不等同于形式证明）。" % checked,
                             details=["化简后差：%s" % to_latex(diff)])


def _kstr(v: Any) -> str:
    if v is None:
        return "null"
    if isinstance(v, bool):
        return "true" if v else "false"
    if isinstance(v, float):
        if math.isnan(v):
            return "NaN"
        if math.isinf(v):
            return "Infinity" if v > 0 else "-Infinity"
        if v == int(v) and abs(v) < 1e7:
            return "%.1f" % v
        return repr(v)
    return str(v)


def deterministic_samples(vars_list: Sequence[str], count: int = 40) -> List[List[float]]:
    base = [-2.3, -1.1, 0.37, 0.91, 1.73, 2.9, -0.62, 1.41]
    if len(vars_list) == 1:
        return [[x] for x in (-3.0, -2.0, -1.0, -0.5, 0.0, 0.3, 0.7, 1.0, 1.5, 2.0, 3.0, 4.2)]
    points: List[List[float]] = []
    for i in range(count):
        points.append([base[(i * 3 + j * 5) % len(base)] + 0.17 * (i % 5) - 0.31 * j for j in range(len(vars_list))])
    return points
