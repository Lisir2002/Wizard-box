# -*- coding: utf-8 -*-
"""MathUnitsVerify.kt 中 MathVerifyEngine 及其依赖的验证/微积分实现（Python 标准库）。"""
from __future__ import annotations

import math
from dataclasses import dataclass, field
from typing import Any, Dict, List, Optional, Sequence, Tuple

from math_core import (
    Add, Call, Expr, MathFailure, MathParser, MathStep, MathText, Mul, Neg, Num, Poly,
    Pow, Var, _java_round, eval_expr, eval_safe, simplify, to_latex, to_plain, variables,
)


@dataclass
class VerifyOutcome:
    passed: bool
    summary: str
    details: List[str] = field(default_factory=list)
    counterexample: Optional[str] = None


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
        # 简单对齐 Java Double.toString 的整数写法
        if v == int(v) and abs(v) < 1e7:
            return "%.1f" % v
        return repr(v)
    return str(v)


def parse_assignments(text: str) -> Dict[str, float]:
    out: Dict[str, float] = {}
    normalized = text.replace("，", ",").replace(";", ",").replace("；", ",")
    for piece in normalized.split(","):
        p = piece.strip()
        if p == "":
            continue
        parts = p.split("=", 1)
        if len(parts) == 2:
            name = parts[0].strip()
            value = eval_expr(MathParser.parse(parts[1]), {})
            out[name] = value
    if not out:
        raise MathFailure("assignments 需要形如 x=2,y=-1 的赋值列表。")
    return out


def deterministic_samples(vars_list: Sequence[str], count: int = 40) -> List[List[float]]:
    points: List[List[float]] = []
    base = [-2.3, -1.1, 0.37, 0.91, 1.73, 2.9, -0.62, 1.41]
    if len(vars_list) == 1:
        xs = [-3.0, -2.0, -1.0, -0.5, 0.0, 0.3, 0.7, 1.0, 1.5, 2.0, 3.0, 4.2]
        return [[x] for x in xs]
    for i in range(count):
        points.append([base[(i * 3 + j * 5) % len(base)] + 0.17 * (i % 5) - 0.31 * j for j in range(len(vars_list))])
    return points


def equivalent(left_text: str, right_text: str, vars_override: Optional[Sequence[str]] = None) -> VerifyOutcome:
    left = MathParser.parse(left_text)
    right = MathParser.parse(right_text)
    diff = simplify(Add([left, Neg(right)]))
    if isinstance(diff, Num) and abs(diff.value) < 1e-10:
        return VerifyOutcome(
            True,
            "符号化简后两边之差恒为 0，恒等式成立。",
            ["化简后：%s = %s" % (to_latex(simplify(left)), to_latex(simplify(right)))],
        )
    if vars_override is not None:
        vars_list = [v for v in vars_override if v.strip() != ""]
    else:
        vars_list = []
    if not vars_list:
        vars_list = sorted(set(variables(left)) | set(variables(right)))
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
            return VerifyOutcome(
                False,
                "找到一个反例，两边不恒等。",
                details=["化简后差：%s" % to_latex(diff)],
                counterexample="%s：左边=%s，右边=%s" % (example, MathText.number(l), MathText.number(r)),
            )
    if checked == 0:
        return VerifyOutcome(False, "无法在采样点上同时求值，不能验证恒等。", details=["请检查表达式定义域。"])
    return VerifyOutcome(
        True,
        "符号化简未完全证出，但 %d 组数值抽样全部相等（高置信度数值验证，不等同于形式证明）。" % checked,
        details=["化简后差：%s" % to_latex(diff)],
    )


def verify_solution(equation: str, assignments: str) -> VerifyOutcome:
    rel = MathText.relation(equation)
    if rel.op != "=":
        raise MathFailure("solution 校验需要等式方程。")
    env = parse_assignments(assignments)
    left = eval_safe(rel.lhs, env)
    right = eval_safe(rel.rhs, env)
    if left is None or right is None:
        assign_text = "，".join("%s=%s" % (k, MathText.number(v)) for k, v in env.items())
        return VerifyOutcome(False, "代入后超出定义域或无法求值。", details=["代入：%s" % assign_text])
    ok = abs(left - right) < 1e-7 * max(1.0, abs(left) + abs(right))
    detail = "左边 = %s，右边 = %s，差 = %s" % (MathText.number(left), MathText.number(right), MathText.number(left - right))
    return VerifyOutcome(ok, "代入成立。" if ok else "代入不成立。", details=[detail])


def verify_truth(relation_text: str, assignments: str) -> VerifyOutcome:
    rel = MathText.relation(relation_text)
    env = parse_assignments(assignments)
    left = eval_safe(rel.lhs, env)
    right = eval_safe(rel.rhs, env)
    if left is None or right is None:
        return VerifyOutcome(False, "代入后超出定义域或无法求值。")
    if rel.op == "=":
        ok = abs(left - right) < 1e-7 * max(1.0, abs(left) + abs(right))
    elif rel.op == "<":
        ok = left < right - 1e-10
    elif rel.op == ">":
        ok = left > right + 1e-10
    elif rel.op == "<=":
        ok = left <= right + 1e-10
    elif rel.op == ">=":
        ok = left >= right - 1e-10
    elif rel.op == "!=":
        ok = abs(left - right) > 1e-10
    else:
        ok = False
    return VerifyOutcome(
        ok,
        "关系成立。" if ok else "关系不成立。",
        details=["左边 = %s，右边 = %s" % (MathText.number(left), MathText.number(right))],
    )


# ———————————————————— 符号求导 ————————————————————

def differentiate(expr: Expr, variable: str) -> Expr:
    if isinstance(expr, Num):
        return Num(0.0)
    if isinstance(expr, Var):
        return Num(1.0 if expr.name == variable else 0.0)
    if isinstance(expr, Neg):
        return Neg(differentiate(expr.value, variable))
    if isinstance(expr, Add):
        return Add([differentiate(t, variable) for t in expr.terms])
    if isinstance(expr, Mul):
        terms: List[Expr] = []
        for i, factor in enumerate(expr.factors):
            rest = [f for j, f in enumerate(expr.factors) if j != i]
            d = differentiate(factor, variable)
            if len(rest) == 0:
                terms.append(d)
            elif len(rest) == 1:
                terms.append(Mul([d, rest[0]]))
            else:
                terms.append(Mul([d, Mul(rest)]))
        return Add(terms)
    if isinstance(expr, Pow):
        u = expr.base
        v = expr.exponent
        du = differentiate(u, variable)
        dv = differentiate(v, variable)
        if isinstance(v, Num):
            return Mul([Num(v.value), Pow(u, Num(v.value - 1.0)), du])
        if isinstance(u, Num):
            return Mul([Pow(u, v), Call("ln", [u]), dv])
        return Mul([
            Pow(u, v),
            Add([
                Mul([dv, Call("ln", [u])]),
                Mul([v, Pow(u, Num(-1.0)), du]),
            ]),
        ])
    if isinstance(expr, Call):
        args = expr.args

        def one_arg(fn) -> Expr:
            if len(args) != 1:
                raise MathFailure("函数 %s 在求导时需要 1 个参数。" % expr.name)
            u = args[0]
            return fn(u, differentiate(u, variable))

        n = expr.name
        if n == "sin":
            return one_arg(lambda u, du: Mul([Call("cos", [u]), du]))
        if n == "cos":
            return one_arg(lambda u, du: Mul([Num(-1.0), Call("sin", [u]), du]))
        if n == "tan":
            return one_arg(lambda u, du: Mul([Pow(Call("cos", [u]), Num(-2.0)), du]))
        if n == "cot":
            return one_arg(lambda u, du: Mul([Num(-1.0), Pow(Call("sin", [u]), Num(-2.0)), du]))
        if n == "sec":
            return one_arg(lambda u, du: Mul([Call("sec", [u]), Call("tan", [u]), du]))
        if n == "csc":
            return one_arg(lambda u, du: Mul([Num(-1.0), Call("csc", [u]), Call("cot", [u]), du]))
        if n == "asin":
            return one_arg(lambda u, du: Mul([du, Pow(Add([Num(1.0), Neg(Pow(u, Num(2.0)))]), Num(-0.5))]))
        if n == "acos":
            return one_arg(lambda u, du: Mul([Num(-1.0), du, Pow(Add([Num(1.0), Neg(Pow(u, Num(2.0)))]), Num(-0.5))]))
        if n == "atan":
            return one_arg(lambda u, du: Mul([du, Pow(Add([Num(1.0), Pow(u, Num(2.0))]), Num(-1.0))]))
        if n == "sinh":
            return one_arg(lambda u, du: Mul([Call("cosh", [u]), du]))
        if n == "cosh":
            return one_arg(lambda u, du: Mul([Call("sinh", [u]), du]))
        if n == "tanh":
            return one_arg(lambda u, du: Mul([Add([Num(1.0), Neg(Pow(Call("tanh", [u]), Num(2.0)))]), du]))
        if n in ("ln", "log"):
            if len(args) == 1:
                u = args[0]
                return Mul([differentiate(u, variable), Pow(u, Num(-1.0))])
            if len(args) == 2:
                u = args[0]
                base = args[1]
                return Mul([
                    differentiate(u, variable),
                    Pow(u, Num(-1.0)),
                    Pow(Call("ln", [base]), Num(-1.0)),
                ])
            raise MathFailure("log 需要 1 或 2 个参数。")
        if n in ("lg", "log10"):
            return one_arg(lambda u, du: Mul([du, Pow(u, Num(-1.0)), Pow(Call("ln", [Num(10.0)]), Num(-1.0))]))
        if n == "log2":
            return one_arg(lambda u, du: Mul([du, Pow(u, Num(-1.0)), Pow(Call("ln", [Num(2.0)]), Num(-1.0))]))
        if n == "exp":
            return one_arg(lambda u, du: Mul([Call("exp", [u]), du]))
        if n == "sqrt":
            return one_arg(lambda u, du: Mul([Num(0.5), du, Pow(u, Num(-0.5))]))
        if n == "cbrt":
            return one_arg(lambda u, du: Mul([Num(1.0 / 3.0), du, Pow(u, Num(-2.0 / 3.0))]))
        if n == "abs":
            return one_arg(lambda u, du: Mul([Call("sign", [u]), du]))
        if n == "percent":
            return one_arg(lambda u, du: Mul([Num(0.01), du]))
        if n == "pow":
            if len(args) != 2:
                raise MathFailure("pow 需要 2 个参数。")
            return differentiate(Pow(args[0], args[1]), variable)
        raise MathFailure("函数 %s 暂不支持符号求导。" % expr.name)
    raise MathFailure("表达式类型不支持求导。")


def derivative(expression: str, variable: str) -> Expr:
    expr = MathParser.parse(expression)
    v = variable if variable.strip() else "x"
    return simplify(differentiate(expr, v))


# ———————————————————— 符号/数值积分 ————————————————————

@dataclass
class IntegrationOutcome:
    antiderivative: Optional[Expr]
    antiderivative_latex: Optional[str]
    definite_value: Optional[float]
    definite_text: Optional[str]
    method: str
    steps: List[MathStep]
    warnings: List[str]


def eval_constant(text: str) -> float:
    expr = MathParser.parse(text)
    vars_list = variables(expr)
    if vars_list:
        raise MathFailure("上下限必须是常数表达式，不能包含变量：%s。" % ", ".join(vars_list))
    return eval_expr(expr, {})


def linear_of(expr: Expr, variable: str) -> Optional[Tuple[float, float]]:
    poly = Poly.of(expr)
    if poly is None:
        return None
    vars_set = poly.variables()
    if any(v != variable for v in vars_set):
        return None
    coeffs = poly.univariate(variable, strict=True)
    if coeffs is None:
        return None
    if len(coeffs) == 1:
        return 0.0, coeffs[0]
    if len(coeffs) == 2:
        return coeffs[1], coeffs[0]
    return None


def integrate_symbolic(expr: Expr, variable: str) -> Optional[Expr]:
    e = simplify(expr)
    if variable not in variables(e):
        return Mul([e, Var(variable)])
    poly = Poly.of(e)
    if poly is not None:
        coeffs = poly.univariate(variable, strict=True)
        if coeffs is not None:
            terms: List[Expr] = []
            for power, c in enumerate(coeffs):
                if abs(c) > 1e-12:
                    new_power = power + 1
                    terms.append(Mul([
                        Num(c / new_power),
                        Var(variable) if new_power == 1 else Pow(Var(variable), Num(float(new_power))),
                    ]))
            return Num(0.0) if not terms else simplify(Add(terms))
    if isinstance(e, Neg):
        inner = integrate_symbolic(e.value, variable)
        return Neg(inner) if inner is not None else None
    if isinstance(e, Add):
        parts: List[Expr] = []
        for term in e.terms:
            p = integrate_symbolic(term, variable)
            if p is None:
                return None
            parts.append(p)
        return Add(parts)
    if isinstance(e, Mul):
        constant_factors = [f for f in e.factors if variable not in variables(f)]
        variable_factors = [f for f in e.factors if variable in variables(f)]
        if not constant_factors:
            return None
        if not variable_factors:
            return Mul([Mul(constant_factors), Var(variable)])
        if len(variable_factors) != 1:
            return None
        integrated = integrate_symbolic(variable_factors[0], variable)
        if integrated is None:
            return None
        return Mul([Mul(constant_factors), integrated])
    if isinstance(e, Pow):
        if not isinstance(e.exponent, Num):
            return None
        exponent = e.exponent.value
        linear = linear_of(e.base, variable)
        if linear is None:
            return None
        a, b = linear
        if abs(a) < 1e-12:
            return None
        u = e.base
        if abs(exponent + 1.0) < 1e-12:
            return Mul([Num(1.0 / a), Call("ln", [Call("abs", [u])])])
        return Mul([Num(1.0 / (a * (exponent + 1.0))), Pow(u, Num(exponent + 1.0))])
    if isinstance(e, Call):
        if len(e.args) != 1:
            return None
        u = e.args[0]
        linear = linear_of(u, variable)
        if linear is None:
            return None
        a, b = linear
        if abs(a) < 1e-12:
            return None
        if e.name == "sin":
            return Mul([Num(-1.0 / a), Call("cos", [u])])
        if e.name == "cos":
            return Mul([Num(1.0 / a), Call("sin", [u])])
        if e.name == "exp":
            return Mul([Num(1.0 / a), Call("exp", [u])])
        if e.name == "sqrt":
            return Mul([Num(2.0 / (3.0 * a)), Pow(u, Num(1.5))])
        if e.name == "cbrt":
            return Mul([Num(3.0 / (4.0 * a)), Pow(u, Num(4.0 / 3.0))])
        if e.name in ("ln", "log"):
            return Mul([
                Num(1.0 / a),
                Add([Mul([u, Call("ln", [u])]), Neg(u)]),
            ])
        if e.name == "tan":
            return Mul([Num(-1.0 / a), Call("ln", [Call("abs", [Call("cos", [u])])])])
        return None
    return None


def adaptive_simpson(expr: Expr, variable: str, a: float, b: float) -> float:
    def f(x: float) -> float:
        v = eval_safe(expr, {variable: x})
        if v is None:
            raise MathFailure("数值积分在 %s=%s 处无定义，无法继续。" % (variable, MathText.number(x)))
        return v

    def simpson(left: float, right: float) -> float:
        mid = (left + right) / 2.0
        return (right - left) / 6.0 * (f(left) + 4 * f(mid) + f(right))

    def recurse(left: float, right: float, whole: float, eps: float, depth: int) -> float:
        mid = (left + right) / 2.0
        l = simpson(left, mid)
        r = simpson(mid, right)
        if depth <= 0 or abs(l + r - whole) <= 15 * eps:
            return l + r + (l + r - whole) / 15.0
        return recurse(left, mid, l, eps / 2, depth - 1) + recurse(mid, right, r, eps / 2, depth - 1)

    whole = simpson(a, b)
    result = recurse(a, b, whole, 1e-9, 20)
    if not math.isfinite(result):
        raise MathFailure("数值积分结果不是有限数（可能存在奇点）。")
    return result


def integrate(expression: str, variable: str,
              lower_text: Optional[str] = None, upper_text: Optional[str] = None) -> IntegrationOutcome:
    expr = MathParser.parse(expression)
    v = variable if variable.strip() else "x"
    steps: List[MathStep] = []
    warnings: List[str] = []
    antiderivative = integrate_symbolic(expr, v)
    antiderivative_latex = to_latex(simplify(antiderivative)) if antiderivative is not None else None
    if antiderivative is not None:
        steps.append(MathStep("被积函数", to_latex(expr), "读取表达式"))
        steps.append(MathStep("求原函数", antiderivative_latex or "", "基本积分公式与线性换元"))
    has_lower = not (lower_text is None or lower_text.strip() == "")
    has_upper = not (upper_text is None or upper_text.strip() == "")
    if not has_lower and not has_upper:
        if antiderivative is None:
            raise MathFailure("该被积函数超出了当前符号积分规则（支持多项式、线性换元的基本初等函数与部分有理式）；定积分可改用数值积分。")
        return IntegrationOutcome(
            simplify(antiderivative), antiderivative_latex, None, None,
            "符号积分（基本公式 + 线性换元）", steps, warnings,
        )
    if has_lower != has_upper:
        raise MathFailure("计算定积分需要同时提供 lower 和 upper；求不定积分请两个都省略。")
    lower = eval_constant(lower_text)  # type: ignore[arg-type]
    upper = eval_constant(upper_text)  # type: ignore[arg-type]
    if not math.isfinite(lower) or not math.isfinite(upper):
        raise MathFailure("定积分上下限必须是有限实数。")
    value: Optional[float] = None
    method = ""
    if antiderivative is not None:
        f_upper = eval_safe(antiderivative, {v: upper})
        f_lower = eval_safe(antiderivative, {v: lower})
        if f_upper is not None and f_lower is not None and math.isfinite(f_upper - f_lower):
            value = f_upper - f_lower
            method = "牛顿-莱布尼茨公式（符号原函数）"
            steps.append(MathStep(
                "代入上下限",
                "\\left[%s\\right]_{%s}^{%s} = %s" % (
                    antiderivative_latex, MathText.number_latex(lower),
                    MathText.number_latex(upper), MathText.number_latex(value)),
                "牛顿-莱布尼茨公式",
            ))
        else:
            warnings.append("原函数在积分区间端点无定义或不可求值，已自动改用数值积分。")
    if value is None:
        value = adaptive_simpson(expr, v, lower, upper)
        method = "自适应辛普森数值积分"
        steps.append(MathStep(
            "数值积分",
            "%s \\le %s \\le %s 上自适应辛普森积分" % (MathText.number_latex(lower), v, MathText.number_latex(upper)),
            "自适应辛普森法",
            detail="无法给出简洁原函数时，用高精度数值积分计算定积分。",
        ))
        warnings.append("该定积分由数值方法计算（误差约 1e-8 量级）。")
    steps.append(MathStep(
        "定积分结果",
        "\\int_{%s}^{%s} %s\\,d%s = %s" % (
            MathText.number_latex(lower), MathText.number_latex(upper),
            to_latex(expr), v, MathText.number_latex(value)),
        method,
    ))
    return IntegrationOutcome(
        simplify(antiderivative) if antiderivative is not None else None,
        antiderivative_latex,
        value,
        MathText.number(value),
        method,
        steps,
        warnings,
    )


# ———————————————————— 极限 ————————————————————

@dataclass
class LimitOutcome:
    value_text: str
    value_latex: str
    numeric: Optional[float]
    method: str
    warnings: List[str]


def clean_limit(value: float) -> float:
    if not math.isfinite(value):
        return value
    rounded = round(value * 1e8) / 1e8
    near = round(rounded)
    return float(near) if abs(rounded - near) < 1e-6 else rounded


def limit(expression: str, variable: str, point_text: str, direction: str = "both") -> LimitOutcome:
    expr = MathParser.parse(expression)
    v = variable if variable.strip() else "x"
    point_raw = point_text.strip().lower()
    is_pos_inf = point_raw in ("inf", "+inf", "infinity", "+infinity", "∞")
    is_neg_inf = point_raw in ("-inf", "-infinity", "-∞")
    warnings: List[str] = []
    if is_pos_inf or is_neg_inf:
        sign = 1.0 if is_pos_inf else -1.0
        samples = [sign * x for x in (1e2, 1e3, 1e4, 1e5, 1e6)]
        values = [eval_safe(expr, {v: x}) for x in samples]
        last = values[-1] if values else None
        if last is None:
            raise MathFailure("在无穷远处函数无定义，无法求极限。")
        stable = all(it is not None and abs(it - last) < 1e-3 * max(1.0, abs(last)) for it in values[-3:])
        if stable:
            rounded = clean_limit(last)
            return LimitOutcome(
                MathText.number(rounded), MathText.number_latex(rounded), rounded,
                "无穷远处大数采样（x=±10²…10⁶）",
                ["极限由数值采样估计；若存在振荡或在更大尺度发散，可能产生误判。"],
            )
        nonnull_last = [it for it in values if it is not None][-3:]
        growing = (all(abs(it) > 1e2 for it in nonnull_last)
                   and all(abs(b) >= abs(a) for a, b in zip(nonnull_last, nonnull_last[1:])))
        if growing:
            return LimitOutcome(
                "∞", "\\infty", None, "无穷远处增长趋势判断",
                ["函数无界增长；若左右趋于不同符号的无穷，请分别指定 direction。"],
            )
        return LimitOutcome(
            "不存在（不收敛）", "\\text{不存在}", None, "无穷远处采样未收敛",
            ["数值采样没有稳定趋势，不能据此给出严格证明。"],
        )
    point = eval_constant(point_text)
    direct = eval_safe(expr, {v: point})
    if direct is not None:
        rounded = clean_limit(direct)
        return LimitOutcome(
            MathText.number(rounded), MathText.number_latex(rounded), rounded,
            "直接代入（函数在点处有定义且连续）", [],
        )
    eps = 1e-6
    left_value = eval_safe(expr, {v: point - eps})
    right_value = eval_safe(expr, {v: point + eps})
    direction_l = direction.lower()

    def side_text(side: str, value: Optional[float]) -> str:
        if value is None:
            return "%s: 无定义" % side
        rounded = clean_limit(value)
        return "%s: %s" % (side, MathText.number(rounded))

    if direction_l == "left":
        if left_value is None:
            raise MathFailure("左极限无法求值（点左侧无定义）。")
        rounded = clean_limit(left_value)
        return LimitOutcome(
            MathText.number(rounded), MathText.number_latex(rounded), rounded,
            "左侧数值极限（epsilon=1e-6）", ["数值极限与精确值可能存在微小误差。"],
        )
    if direction_l == "right":
        if right_value is None:
            raise MathFailure("右极限无法求值（点右侧无定义）。")
        rounded = clean_limit(right_value)
        return LimitOutcome(
            MathText.number(rounded), MathText.number_latex(rounded), rounded,
            "右侧数值极限（epsilon=1e-6）", ["数值极限与精确值可能存在微小误差。"],
        )
    if left_value is not None and right_value is not None:
        if math.isinf(left_value) and math.isinf(right_value) and (1 if left_value > 0 else -1) == (1 if right_value > 0 else -1):
            if left_value > 0:
                return LimitOutcome("∞", "\\infty", None, "左右两侧均趋于无穷", ["函数在趋近点无界。"])
            return LimitOutcome("-∞", "-\\infty", None, "左右两侧均趋于无穷", ["函数在趋近点无界。"])
        if abs(left_value - right_value) <= 1e-3 * max(1.0, abs(left_value) + abs(right_value)):
            rounded = clean_limit((left_value + right_value) / 2.0)
            return LimitOutcome(
                MathText.number(rounded), MathText.number_latex(rounded), rounded,
                "左右两侧数值极限一致（epsilon=1e-6）",
                ["数值极限为高精度近似；若原函数可化简，可再用 math_algebra 或 math_calculus 求导验证。"],
            )
        warnings.append("左极限与右极限不一致：%s，%s" % (side_text("左", left_value), side_text("右", right_value)))
        return LimitOutcome("不存在（左右极限不同）", "\\text{不存在}", None, "左右极限比较", warnings)
    only = left_value if left_value is not None else right_value
    if only is not None and math.isinf(only):
        if only > 0:
            return LimitOutcome("∞", "\\infty", None, "单侧趋于无穷", ["另一侧无定义或超出实数定义域。"])
        return LimitOutcome("-∞", "-\\infty", None, "单侧趋于无穷", ["另一侧无定义或超出实数定义域。"])
    if only is not None:
        rounded = clean_limit(only)
        return LimitOutcome(
            MathText.number(rounded), MathText.number_latex(rounded), rounded,
            "单侧数值极限（另一侧无定义）", ["函数只在趋近点一侧有定义。"],
        )
    raise MathFailure("在 %s 附近函数两侧均无法求值；请检查表达式或指定左/右极限。" % point_text)


# ———————————————————— MathVerifyEngine ————————————————————

@dataclass
class MathVerifyResult:
    passed: bool
    summary: str
    details: List[str]
    counterexample: Optional[str]
    method: str
    confidence: str


def _from_outcome(o: VerifyOutcome, method: str, confidence: str) -> MathVerifyResult:
    return MathVerifyResult(o.passed, o.summary, list(o.details), o.counterexample, method, confidence)


class MathVerifyEngine:
    @staticmethod
    def solution(equation: str, assignments: str) -> MathVerifyResult:
        outcome = verify_solution(equation, assignments)
        method = "精确代入求值" + ("（浮点容差 1e-7）" if outcome.passed else "")
        return _from_outcome(outcome, method, "高" if outcome.passed else "确定")

    @staticmethod
    def identity(left: str, right: str) -> MathVerifyResult:
        outcome = equivalent(left, right)
        symbolic = "符号" in outcome.summary
        return _from_outcome(
            outcome,
            "符号化简" if symbolic else "数值抽样验证",
            "高" if symbolic else "中高（若存在极稀疏反例可能漏检）",
        )

    @staticmethod
    def truth(relation: str, assignments: str) -> MathVerifyResult:
        outcome = verify_truth(relation, assignments)
        return _from_outcome(outcome, "精确代入求值", "确定")

    @staticmethod
    def derivative(expression: str, variable: str, claimed: str) -> MathVerifyResult:
        v = variable if variable.strip() else "x"
        actual = derivative(expression, v)
        outcome = equivalent(to_plain(actual), claimed)
        details: List[str] = ["程序求导结果：%s" % to_latex(actual)]
        details.extend(outcome.details)
        passed = outcome.passed
        counterexample = outcome.counterexample
        expr = MathParser.parse(expression)
        claim = MathParser.parse(claimed)
        test_xs = [-1.7, -0.4, 0.35, 1.2, 2.4]
        numeric_checked = 0
        if not passed:
            for x in test_xs:
                h = 1e-5
                f1 = eval_safe(expr, {v: x + h})
                if f1 is None:
                    continue
                f2 = eval_safe(expr, {v: x - h})
                if f2 is None:
                    continue
                numeric = (f1 - f2) / (2 * h)
                candidate = eval_safe(claim, {v: x})
                if candidate is None:
                    continue
                numeric_checked += 1
                if abs(numeric - candidate) > 1e-4 * max(1.0, abs(numeric) + abs(candidate)):
                    counterexample = "%s=%s 处：实际导数 ≈ %s，声称的导数 = %s" % (
                        v, MathText.number(x), MathText.number(numeric), MathText.number(candidate))
                    details.append(counterexample)
                    break
            if numeric_checked >= 3:
                passed = True
        summary = ("求导结果校验通过（符号一致或数值差分全部吻合）。" if passed
                   else (outcome.summary if outcome.summary.strip() else "求导结果不成立。"))
        return MathVerifyResult(
            passed, summary, details, counterexample,
            "符号求导 + 化简比较" if outcome.passed else "符号比较 + 中心差分数值抽查",
            "高" if outcome.passed else "确定",
        )

    @staticmethod
    def integral(expression: str, variable: str, lower: str, upper: str,
                 claimed: float, tolerance: float = 1e-4) -> MathVerifyResult:
        v = variable if variable.strip() else "x"
        outcome = integrate(expression, v, lower, upper)
        actual = outcome.definite_value
        if actual is None:
            raise MathFailure("无法得到该定积分的数值结果。")
        diff = abs(actual - claimed)
        scale = max(1.0, abs(actual) + abs(claimed))
        passed = diff <= tolerance * scale
        details = [
            "数值积分结果 = %s（%s）" % (MathText.number(actual), outcome.method),
            "声称值 = %s，绝对误差 = %s，相对误差 = %s" % (
                MathText.number(claimed), MathText.number(diff), MathText.number(diff / scale)),
        ]
        if outcome.antiderivative_latex is not None:
            details.append("原函数：%s" % outcome.antiderivative_latex)
        return MathVerifyResult(
            passed,
            "定积分声称值与数值计算结果在容差内一致。" if passed else "定积分声称值与数值计算结果不一致。",
            details,
            None if passed else "数值积分 ≈ %s，与声称值 %s 相差 %s" % (
                MathText.number(actual), MathText.number(claimed), MathText.number(diff)),
            outcome.method,
            "高（数值容差 %s）" % MathText.number(tolerance),
        )

    @staticmethod
    def limit(expression: str, variable: str, point: str, direction: str, claimed: str) -> MathVerifyResult:
        outcome = limit(expression, variable if variable.strip() else "x", point,
                        direction if direction.strip() else "both")
        claimed_norm = claimed.strip().lower().replace(" ", "")
        claimed_is_inf = claimed_norm in ("inf", "+inf", "infinity", "+infinity", "∞", "-inf", "-infinity", "-∞")
        details: List[str] = ["数值极限判断：%s（%s）" % (outcome.value_text, outcome.method)]
        if claimed_is_inf:
            expected_pos = not claimed_norm.startswith("-")
            actual_inf = outcome.value_text in ("∞", "-∞")
            passed = actual_inf and ((outcome.value_text == "∞") == expected_pos)
            if not passed:
                details.append("声称的极限为 %s，但数值分析给出 %s。" % (claimed, outcome.value_text))
        else:
            claimed_value = eval_expr(MathParser.parse(claimed), {})
            if outcome.numeric is None:
                passed = False
                details.append("声称的极限为 %s，但数值分析未能收敛到有限值（%s）。" % (
                    MathText.number(claimed_value), outcome.value_text))
            else:
                diff = abs(outcome.numeric - claimed_value)
                scale = max(1.0, abs(outcome.numeric) + abs(claimed_value))
                passed = diff <= 1e-3 * scale
                details.append("声称值 %s，与数值极限相差 %s。" % (
                    MathText.number(claimed_value), MathText.number(diff)))
        details.extend(outcome.warnings)
        return MathVerifyResult(
            passed,
            "极限声称值与数值分析一致。" if passed else "极限声称值与数值分析不一致（或需更高精度/符号方法确认）。",
            details,
            None if passed else "数值极限：%s" % outcome.value_text,
            "数值邻近极限采样",
            "中高（数值方法，不构成严格证明）",
        )


# ———————————————————— 泰勒展开 / 曲线分析（MathCalculus.kt） ————————————————————

from algebra_core import MathAlgebraEngine, find_numeric_roots, poly_eval, polynomial_roots


@dataclass
class SeriesOutcome:
    polynomial: Expr
    latex: str
    coefficients: List[float]


@dataclass
class CurveOutcome:
    derivative_latex: str
    second_derivative_latex: str
    monotonic_intervals: List[str]
    extrema: List[str]
    inflections: List[str]
    asymptotes: List[str]
    warnings: List[str]


def taylor(expression: str, variable: str, center_text: str, order: int) -> SeriesOutcome:
    expr = MathParser.parse(expression)
    v = variable if variable.strip() else "x"
    if order < 0 or order > 12:
        raise MathFailure("泰勒展开阶数必须在 0 到 12 之间。")
    center = eval_constant(center_text)
    current = expr
    coeffs: List[float] = []
    factorial = 1.0
    for k in range(0, order + 1):
        value = eval_safe(current, {v: center})
        if value is None:
            raise MathFailure("在 x=%s 处第 %d 阶导数无法求值，不能展开。" % (MathText.number(center), k))
        if k > 0:
            factorial *= k
        coeffs.append(value / factorial)
        if k < order:
            current = simplify(differentiate(current, v))
    terms: List[Expr] = []
    for k, c in enumerate(coeffs):
        if abs(c) > 1e-12:
            base = Var(v) if abs(center) < 1e-12 else Add([Var(v), Num(-center)])
            if k == 0:
                power = None
            elif k == 1:
                power = base
            else:
                power = Pow(base, Num(float(k)))
            terms.append(Num(c) if power is None else Mul([Num(c), power]))
    polynomial = Num(0.0) if not terms else simplify(Add(terms))
    tail = ("%s^{%d}" % (v, order + 1)) if abs(center) < 1e-12 else "(%s-%s)^{%d}" % (
        v, MathText.number_latex(center), order + 1)
    latex = ("0 + O(%s)" % tail) if not terms else "%s + O\\left(%s\\right)" % (to_latex(polynomial), tail)
    return SeriesOutcome(polynomial, latex, coeffs)


def curve_analysis(expression: str, variable: str, x_min: float, x_max: float) -> CurveOutcome:
    expr = MathParser.parse(expression)
    v = variable if variable.strip() else "x"
    if x_max <= x_min:
        raise MathFailure("分析区间必须满足 x_min < x_max。")
    d1 = simplify(differentiate(expr, v))
    d2 = simplify(differentiate(d1, v))
    warnings: List[str] = []
    critical1 = find_numeric_roots(d1, v, x_min, x_max)
    critical2 = find_numeric_roots(d2, v, x_min, x_max)
    all_points = [x_min] + critical1 + [x_max]
    seen = set()
    uniq: List[float] = []
    for pt in all_points:
        key = _java_round(pt * 1e7)
        if key not in seen:
            seen.add(key)
            uniq.append(pt)
    points = sorted(uniq)
    monotonic: List[str] = []
    for i in range(len(points) - 1):
        a = points[i]
        b = points[i + 1]
        if b - a < 1e-7:
            continue
        mid = (a + b) / 2.0
        slope = eval_safe(d1, {v: mid})
        if slope is not None and abs(slope) > 1e-9:
            trend = "递增" if slope > 0 else "递减"
            monotonic.append("[%s, %s] %s" % (MathText.number(a), MathText.number(b), trend))
    extrema: List[str] = []
    for x in critical1:
        y = eval_safe(expr, {v: x})
        if y is None:
            continue
        left_slope = eval_safe(d1, {v: x - 1e-4})
        right_slope = eval_safe(d1, {v: x + 1e-4})
        if left_slope is None or right_slope is None:
            continue
        if left_slope > 0 and right_slope < 0:
            kind = "极大值"
        elif left_slope < 0 and right_slope > 0:
            kind = "极小值"
        else:
            continue
        extrema.append("%s (%s, %s)" % (kind, MathText.number(x), MathText.number(y)))
    inflections: List[str] = []
    for x in critical2:
        left_curv = eval_safe(d2, {v: x - 1e-4})
        right_curv = eval_safe(d2, {v: x + 1e-4})
        y = eval_safe(expr, {v: x})
        if y is None:
            continue
        if left_curv is not None and right_curv is not None and left_curv * right_curv < 0:
            inflections.append("拐点 (%s, %s)" % (MathText.number(x), MathText.number(y)))
    asymptotes: List[str] = []
    rp = MathAlgebraEngine.as_rational(expr)
    if rp is not None:
        den_vars = rp.denominator.variables()
        if len(den_vars) == 0 or den_vars == {v}:
            den_coeffs = rp.denominator.univariate(v, strict=True)
            if den_coeffs is not None:
                for root in polynomial_roots(den_coeffs):
                    if not root.is_real():
                        continue
                    num_coeffs = rp.numerator.univariate(v, strict=True)
                    num = poly_eval(num_coeffs, root.re) if num_coeffs is not None else None
                    if num is not None and abs(num) > 1e-7:
                        asymptotes.append("垂直渐近线 %s=%s" % (v, MathText.number(clean_limit(root.re))))
    warnings.append("极值、拐点与渐近线基于数值求根与符号分析；相切重根、密集振荡等边界情形可能遗漏，建议结合 math_plot 图像核对。")
    return CurveOutcome(
        to_latex(d1), to_latex(d2), monotonic, extrema, inflections, asymptotes, warnings,
    )


class MathCalculusEngine:
    @staticmethod
    def derivative(expression: str, variable: str) -> Expr:
        return derivative(expression, variable)

    @staticmethod
    def integrate(expression: str, variable: str, lower_text: Optional[str] = None,
                  upper_text: Optional[str] = None) -> IntegrationOutcome:
        return integrate(expression, variable, lower_text, upper_text)

    @staticmethod
    def limit(expression: str, variable: str, point_text: str, direction: str = "both") -> LimitOutcome:
        return limit(expression, variable, point_text, direction)

    @staticmethod
    def taylor(expression: str, variable: str, center_text: str, order: int) -> SeriesOutcome:
        return taylor(expression, variable, center_text, order)

    @staticmethod
    def curve_analysis(expression: str, variable: str, x_min: float, x_max: float) -> CurveOutcome:
        return curve_analysis(expression, variable, x_min, x_max)
