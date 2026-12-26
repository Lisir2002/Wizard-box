# -*- coding: utf-8 -*-
"""共享数学基础：MathCore.kt 的表达式解析/求值/化简/格式化与统一信封。

仅使用 Python 3 标准库；各 math_* 预置包随包携带同一份实现，不依赖容器外文件。
"""
from __future__ import annotations

import json
import math
import re
from dataclasses import dataclass
from decimal import Decimal, ROUND_HALF_UP, Context, localcontext
from fractions import Fraction
from typing import Any, Dict, Iterable, List, Optional, Sequence, Tuple


class MathFailure(Exception):
    """数学工具统一可读错误；调用层捕获后转成 isError=true 的工具结果。"""


# ———————————————————— MathText ————————————————————

_GREEK_TO_NAME = {
    "π": "pi", "θ": "theta", "α": "alpha", "β": "beta", "γ": "gamma",
    "δ": "delta", "ε": "epsilon", "ζ": "zeta", "η": "eta", "ι": "iota",
    "κ": "kappa", "λ": "lambda", "μ": "mu", "ν": "nu", "ξ": "xi",
    "ρ": "rho", "σ": "sigma", "τ": "tau", "υ": "upsilon", "χ": "chi",
    "ψ": "psi", "ω": "omega", "φ": "phi", "Γ": "Gamma", "Δ": "Delta",
    "Θ": "Theta", "Λ": "Lambda", "Ξ": "Xi", "Π": "Pi", "Σ": "Sigma",
    "Φ": "Phi", "Ψ": "Psi", "Ω": "Omega",
}

_LATEX_SYMBOLS = {
    "theta": "\\theta", "alpha": "\\alpha", "beta": "\\beta", "gamma": "\\gamma",
    "delta": "\\delta", "epsilon": "\\epsilon", "lambda": "\\lambda", "mu": "\\mu",
    "sigma": "\\sigma", "phi": "\\phi", "omega": "\\omega", "rho": "\\rho",
    "pi": "\\pi", "tau": "\\tau", "Delta": "\\Delta", "Sigma": "\\Sigma",
    "Omega": "\\Omega", "Theta": "\\Theta", "Gamma": "\\Gamma", "Lambda": "\\Lambda",
}


def _strip_trailing_zeros(d: Decimal) -> Decimal:
    sign, digits, exp = d.as_tuple()
    digs = list(digits)
    while len(digs) > 1 and digs[-1] == 0:
        digs.pop()
        exp += 1
    return Decimal((sign, tuple(digs), exp))


def _java_g(value: float, precision: int = 6) -> str:
    """近似 Java String.format("%.<p>g", value)，用于 MathText.number 的长数字回退。"""
    if math.isnan(value):
        return "NaN"
    if math.isinf(value):
        return "Infinity" if value > 0 else "-Infinity"
    d = Decimal.from_float(value)
    if d == 0:
        return "0.00000" if precision > 1 else "0"
    exp = d.adjusted()
    p = 1 if precision == 0 else precision
    if exp < -4 or exp >= p:
        q = d.scaleb(-exp)
        quant = Decimal(1).scaleb(-(p - 1))
        q = q.quantize(quant, rounding=ROUND_HALF_UP)
        if abs(q) >= Decimal(10):
            q = q.scaleb(-1).quantize(quant, rounding=ROUND_HALF_UP)
            exp += 1
        mant = format(q, "f")
        if "." not in mant:
            mant += "." + "0" * (p - 1)
        sign = "+" if exp >= 0 else "-"
        return "%se%s%02d" % (mant, sign, abs(exp))
    quant = Decimal(1).scaleb(exp - p + 1)
    q = d.quantize(quant, rounding=ROUND_HALF_UP)
    if q == 0:
        q = abs(q)
    s = format(q, "f")
    if "." in s:
        s = s.rstrip("0").rstrip(".")
    return s


def _number_text(value: float) -> str:
    if math.isnan(value):
        return "无定义"
    if math.isinf(value):
        return "∞" if value > 0 else "-∞"
    if abs(value) < 1e-12:
        return "0"
    near = round(value)
    if abs(value - near) < 1e-10 and abs(near) < 1e15:
        return str(int(near))
    d = Decimal.from_float(value)
    ctx = Context(prec=8, rounding=ROUND_HALF_UP)
    with localcontext(ctx):
        bd = ctx.create_decimal(d)
    bd = _strip_trailing_zeros(bd)
    text = format(bd, "f")
    if len(text) > 18:
        text = _java_g(value, 6)
    return text


def _number_latex(value: float) -> str:
    if math.isnan(value):
        return "\\text{无定义}"
    if math.isinf(value):
        return "\\infty" if value > 0 else "-\\infty"
    near = round(value)
    if abs(value - near) < 1e-10 and abs(near) < 1e15:
        return str(int(near))
    return _number_text(value)


class MathText:
    @staticmethod
    def normalize(raw: str) -> str:
        s = (raw.strip()
             .replace("\\left", "")
             .replace("\\right", "")
             .replace("\\,", " ")
             .replace("\\;", " ")
             .replace("\\!", "")
             .replace("\\quad", " ")
             .replace("\\qquad", " ")
             .replace("$", "")
             .replace("\u00a0", " "))
        s = s.replace("\\dfrac", "\\frac").replace("\\tfrac", "\\frac")
        s = s.replace("\\operatorname{", "\\operatorname(")
        s = re.sub(r"\\operatorname\{([^}]*)\}", r"\1", s)
        for _ in range(12):
            nxt = re.sub(r"\\frac\s*\{([^{}]*)\}\s*\{([^{}]*)\}", lambda m: "((" + m.group(1) + ")/(" + m.group(2) + "))", s)
            if nxt == s:
                break
            s = nxt
        for _ in range(12):
            nxt = re.sub(r"\\sqrt\s*\{([^{}]*)\}", lambda m: "sqrt(" + m.group(1) + ")", s)
            if nxt == s:
                break
            s = nxt
        replacements = [
            ("\\cdot", "*"), ("\\times", "*"), ("\\div", "/"), ("\\pi", "pi"),
            ("\\theta", "theta"), ("\\alpha", "alpha"), ("\\beta", "beta"), ("\\gamma", "gamma"),
            ("\\delta", "delta"), ("\\lambda", "lambda"), ("\\mu", "mu"), ("\\sigma", "sigma"),
            ("\\phi", "phi"), ("\\omega", "omega"), ("\\rho", "rho"), ("\\tau", "tau"),
            ("\\Delta", "Delta"), ("\\Sigma", "Sigma"), ("\\Omega", "Omega"),
            ("\\sin", "sin"), ("\\cos", "cos"), ("\\tan", "tan"), ("\\cot", "cot"),
            ("\\sec", "sec"), ("\\csc", "csc"), ("\\arcsin", "asin"), ("\\arccos", "acos"),
            ("\\arctan", "atan"), ("\\sinh", "sinh"), ("\\cosh", "cosh"), ("\\tanh", "tanh"),
            ("\\ln", "ln"), ("\\log", "log"), ("\\lg", "lg"), ("\\exp", "exp"),
            ("\\le", "<="), ("\\leq", "<="), ("\\ge", ">="), ("\\geq", ">="),
            ("\\neq", "!="), ("\\ne", "!="), ("\\approx", "="), ("\\to", "->"),
            ("\\infty", "infinity"), ("\\infty", "inf"),
            ("\\", ""),
        ]
        for a, b in replacements:
            s = s.replace(a, b)
        s = re.sub(r"\^\s*\{([^{}]*)\}", lambda m: "^(" + m.group(1) + ")", s)
        s = re.sub(r"_\s*\{([^{}]*)\}", lambda m: "_" + m.group(1), s)
        s = s.replace("{", "(").replace("}", ")")
        s = (s.replace("×", "*").replace("·", "*").replace("∙", "*").replace("÷", "/")
             .replace("−", "-").replace("–", "-").replace("—", "-")
             .replace("²", "^2").replace("³", "^3").replace("√", "sqrt"))
        out = "".join(_GREEK_TO_NAME.get(ch, ch) for ch in s)
        out = re.sub(r"\s+", " ", out)
        return out.strip()

    @staticmethod
    def relation(raw: str) -> "MathRelation":
        s = MathText.normalize(raw)
        depth = 0
        found = -1
        op = ""
        i = 0
        while i < len(s):
            c = s[i]
            if c in "([":
                depth += 1
            elif c in ")]":
                depth -= 1
            if depth == 0:
                two = s[i:i + 2] if i + 1 < len(s) else ""
                candidate = ""
                if two in ("<=", ">=", "!=", "=="):
                    candidate = two
                elif c in "=<>":
                    candidate = c
                if candidate:
                    if found >= 0:
                        raise MathFailure("一次只能处理一个关系或等号，连不等式请拆成多个不等式。")
                    found = i
                    op = "=" if candidate == "==" else candidate
                    i += len(candidate)
                    continue
            i += 1
        if found < 0:
            raise MathFailure("缺少关系运算符：解方程/不等式需要形如 x^2-1=0 或 x>2 的表达式。")
        left = s[:found].strip()
        right = s[found + len(op):].strip()
        if left == "" or right == "":
            raise MathFailure("关系运算符两侧都必须有表达式。")
        return MathRelation(MathParser.parse(left), MathParser.parse(right), op)

    @staticmethod
    def latex_symbol(name: str) -> str:
        if name in _LATEX_SYMBOLS:
            return _LATEX_SYMBOLS[name]
        if "_" in name:
            parts = name.split("_", 1)
            return parts[0] + "_{" + parts[1] + "}"
        return name

    @staticmethod
    def fraction(value: float, max_denominator: int = 1000) -> Optional["SimpleFraction"]:
        if not math.isfinite(value):
            return None
        sign = -1 if value < 0 else 1
        x = abs(value)
        h1, h2, k1, k2 = 1, 0, 0, 1
        b = x
        for _ in range(32):
            a = math.floor(b)
            h = a * h1 + h2
            k = a * k1 + k2
            next_b = b - a
            if abs(next_b) < 1e-12:
                if 1 <= k <= max_denominator:
                    return SimpleFraction(sign * h, k)
                return None
            b = 1.0 / next_b
            h2, h1 = h1, h
            k2, k1 = k1, k
            if k1 > max_denominator:
                if 1 <= k2 <= max_denominator and abs(x - h2 / k2) < 1e-9:
                    return SimpleFraction(sign * h2, k2)
                return None
            if abs(x - h1 / k1) < 1e-10:
                return SimpleFraction(sign * h1, k1)
        return None

    @staticmethod
    def number(value: float, prefer_fraction: bool = False) -> str:
        if prefer_fraction:
            if math.isnan(value) or math.isinf(value) or abs(value) < 1e-12:
                pass
            else:
                f = MathText.fraction(value, 500)
                if f is not None and abs(f.to_double() - value) < 1e-9:
                    return f.text()
        return _number_text(value)

    @staticmethod
    def number_latex(value: float, prefer_fraction: bool = False) -> str:
        if prefer_fraction and math.isfinite(value):
            f = MathText.fraction(value, 500)
            if f is not None and abs(f.to_double() - value) < 1e-9:
                return f.latex()
        return _number_latex(value)


# ———————————————————— AST ————————————————————

@dataclass(frozen=True)
class Expr:
    pass


@dataclass(frozen=True)
class Num(Expr):
    value: float


@dataclass(frozen=True)
class Var(Expr):
    name: str


@dataclass(frozen=True)
class Neg(Expr):
    value: Expr


@dataclass(frozen=True)
class Add(Expr):
    terms: Tuple[Expr, ...]

    def __init__(self, terms: Sequence[Expr]):
        object.__setattr__(self, "terms", tuple(terms))


@dataclass(frozen=True)
class Mul(Expr):
    factors: Tuple[Expr, ...]

    def __init__(self, factors: Sequence[Expr]):
        object.__setattr__(self, "factors", tuple(factors))


@dataclass(frozen=True)
class Pow(Expr):
    base: Expr
    exponent: Expr


@dataclass(frozen=True)
class Call(Expr):
    name: str
    args: Tuple[Expr, ...]

    def __init__(self, name: str, args: Sequence[Expr]):
        object.__setattr__(self, "name", name)
        object.__setattr__(self, "args", tuple(args))


@dataclass(frozen=True)
class MathRelation:
    lhs: Expr
    rhs: Expr
    op: str


@dataclass(frozen=True)
class SimpleFraction:
    numerator: int
    denominator: int

    def to_double(self) -> float:
        return self.numerator / self.denominator

    def text(self) -> str:
        if self.denominator == 1:
            return str(self.numerator)
        return "%d/%d" % (self.numerator, self.denominator)

    def latex(self) -> str:
        if self.denominator == 1:
            return str(self.numerator)
        return "\\frac{%d}{%d}" % (self.numerator, self.denominator)


# ———————————————————— 解析器 ————————————————————

FUNCTIONS = {
    "sin", "cos", "tan", "cot", "sec", "csc", "asin", "acos", "atan", "atan2",
    "sinh", "cosh", "tanh", "asinh", "acosh", "atanh", "ln", "log", "lg", "log10", "log2",
    "exp", "sqrt", "cbrt", "abs", "sign", "floor", "ceil", "round", "min", "max",
    "pow", "mod", "hypot", "gcd", "lcm", "factorial", "percent", "root",
}

CONSTANTS = {
    "pi": math.pi,
    "e": math.e,
    "tau": math.pi * 2.0,
    "phi": (1.0 + math.sqrt(5.0)) / 2.0,
    "infinity": math.inf,
}


@dataclass
class _Token:
    type: str
    text: str
    number: float = 0.0


def _tokenize(text: str) -> List[_Token]:
    out: List[_Token] = []
    i = 0
    n = len(text)
    while i < n:
        c = text[i]
        if c.isspace():
            i += 1
        elif c.isdigit() or (c == "." and i + 1 < n and text[i + 1].isdigit()):
            start = i
            while i < n and text[i].isdigit():
                i += 1
            if i < n and text[i] == ".":
                i += 1
                while i < n and text[i].isdigit():
                    i += 1
            if i < n and text[i] in "eE":
                j = i + 1
                if j < n and text[j] in "+-":
                    j += 1
                if j < n and text[j].isdigit():
                    i = j
                    while i < n and text[i].isdigit():
                        i += 1
            literal = text[start:i]
            try:
                num = float(literal)
            except ValueError:
                raise MathFailure("无法解析数字：%s" % literal)
            out.append(_Token("number", literal, num))
        elif c.isalpha() or c == "_":
            start = i
            while i < n and (text[i].isalnum() or text[i] == "_"):
                i += 1
            out.append(_Token("ident", text[start:i]))
        elif c in "([":
            out.append(_Token("lparen", "("))
            i += 1
        elif c in ")]":
            out.append(_Token("rparen", ")"))
            i += 1
        elif c == ",":
            out.append(_Token("comma", ","))
            i += 1
        elif c == "*" and i + 1 < n and text[i + 1] == "*":
            out.append(_Token("op", "^"))
            i += 2
        elif c in "+-*/^!%":
            out.append(_Token("op", c))
            i += 1
        elif c in "<>=":
            raise MathFailure("表达式内部不支持关系比较；解方程/不等式请使用 math_solve，绘图分段函数请拆分曲线或使用条件表达式。")
        else:
            raise MathFailure("表达式包含不支持的字符：%s" % c)
    out.append(_Token("end", ""))
    return out


class _Parser:
    def __init__(self, tokens: List[_Token]):
        self.tokens = tokens
        self.index = 0

    def peek(self) -> _Token:
        return self.tokens[self.index]

    def advance(self) -> _Token:
        t = self.tokens[self.index]
        self.index += 1
        return t

    def match_op(self, op: str) -> bool:
        t = self.peek()
        if t.type == "op" and t.text == op:
            self.index += 1
            return True
        return False

    @staticmethod
    def starts_primary(t: _Token) -> bool:
        return t.type in ("number", "ident", "lparen")

    def parse_expression(self) -> Expr:
        left = self.parse_term()
        terms = [left]
        while True:
            t = self.peek()
            if t.type == "op" and t.text in ("+", "-"):
                self.advance()
                right = self.parse_term()
                terms.append(Neg(right) if t.text == "-" else right)
            else:
                break
        return terms[0] if len(terms) == 1 else Add(terms)

    def parse_term(self) -> Expr:
        left = self.parse_unary()
        factors = [left]
        while True:
            t = self.peek()
            if t.type == "op" and t.text == "*":
                self.advance()
                factors.append(self.parse_unary())
            elif t.type == "op" and t.text == "/":
                self.advance()
                denominator = self.parse_unary()
                factors.append(Pow(denominator, Num(-1.0)))
            elif self.starts_primary(t):
                factors.append(self.parse_unary())
            else:
                return left if len(factors) == 1 else Mul(factors)

    def parse_unary(self) -> Expr:
        t = self.peek()
        if t.type == "op" and t.text in ("+", "-"):
            self.advance()
            operand = self.parse_unary()
            return Neg(operand) if t.text == "-" else operand
        return self.parse_power()

    def parse_power(self) -> Expr:
        base = self.parse_postfix()
        if self.match_op("^"):
            exponent = self.parse_unary()
            return Pow(base, exponent)
        return base

    def parse_postfix(self) -> Expr:
        expr = self.parse_primary()
        while True:
            if self.match_op("!"):
                expr = Call("factorial", [expr])
            elif self.match_op("%"):
                expr = Call("percent", [expr])
            else:
                break
        return expr

    def parse_primary(self) -> Expr:
        t = self.advance()
        if t.type == "number":
            return Num(t.number)
        if t.type == "ident":
            if self.peek().type == "lparen":
                if t.text not in FUNCTIONS:
                    names = "、".join(sorted(FUNCTIONS))
                    raise MathFailure("不支持的函数「%s」。可用函数：%s" % (t.text, names))
                self.advance()
                args: List[Expr] = []
                if self.peek().type == "rparen":
                    self.advance()
                else:
                    while True:
                        args.append(self.parse_expression())
                        if self.peek().type == "comma":
                            self.advance()
                            continue
                        if self.peek().type == "rparen":
                            self.advance()
                            break
                        raise MathFailure("函数 %s 的括号不匹配。" % t.text)
                return Call(t.text, args)
            return Var(t.text)
        if t.type == "lparen":
            inner = self.parse_expression()
            if self.peek().type != "rparen":
                raise MathFailure("括号不匹配。")
            self.advance()
            return inner
        raise MathFailure("表达式在「%s」附近无法解析。" % t.text)

    def expect_end(self) -> None:
        if self.peek().type != "end":
            raise MathFailure("表达式末尾有多余内容：%s" % self.peek().text)


class MathParser:
    FUNCTIONS = FUNCTIONS
    CONSTANTS = CONSTANTS

    @staticmethod
    def parse(raw: str) -> Expr:
        normalized = MathText.normalize(raw)
        if normalized.strip() == "":
            raise MathFailure("表达式为空。")
        parser = _Parser(_tokenize(normalized))
        expr = parser.parse_expression()
        parser.expect_end()
        return expr

    @staticmethod
    def parse_equation(raw: str) -> MathRelation:
        return MathText.relation(raw)


def variables(expr: Expr) -> List[str]:
    """按 Kotlin Set 语义返回去重变量名；顺序不用于数学值，仅用于错误提示/排序处再排序。"""
    out: List[str] = []
    seen = set()

    def visit(e: Expr) -> None:
        if isinstance(e, Num):
            return
        if isinstance(e, Var):
            if e.name not in seen:
                seen.add(e.name)
                out.append(e.name)
        elif isinstance(e, Neg):
            visit(e.value)
        elif isinstance(e, Add):
            for t in e.terms:
                visit(t)
        elif isinstance(e, Mul):
            for f in e.factors:
                visit(f)
        elif isinstance(e, Pow):
            visit(e.base)
            visit(e.exponent)
        elif isinstance(e, Call):
            for a in e.args:
                visit(a)

    visit(expr)
    return out


def _var_set(expr: Expr) -> set:
    return set(variables(expr))


# ———————————————————— 数值函数 ————————————————————

def _java_round(x: float) -> float:
    if math.isnan(x):
        return 0.0
    if math.isinf(x):
        return float(x)
    return float(math.floor(x + 0.5))


def _safe_unary(fn, x: float) -> float:
    try:
        return fn(x)
    except OverflowError:
        return math.inf
    except ValueError:
        return math.nan


def _safe_exp(x: float) -> float:
    try:
        return math.exp(x)
    except OverflowError:
        return math.inf


def _safe_pow(a: float, b: float) -> float:
    try:
        return math.pow(a, b)
    except OverflowError:
        return math.inf
    except ValueError:
        return math.nan


def _log_any(x: float) -> float:
    if math.isnan(x):
        return math.nan
    if x == 0.0:
        return -math.inf
    if x < 0:
        return math.nan
    if math.isinf(x):
        return math.inf
    return math.log(x)


def _log_base(x: float, base: float) -> float:
    return _log_any(x) / _log_any(base)


def _gcd_long(a: int, b: int) -> int:
    x, y = abs(a), abs(b)
    while y != 0:
        x, y = y, x % y
    return x


def _trunc_long(x: float) -> int:
    if math.isnan(x):
        return 0
    if math.isinf(x):
        return (1 << 63) - 1 if x > 0 else -(1 << 63)
    return int(x)


def call_function(name: str, args: Sequence[float]) -> float:
    def need(count: int) -> None:
        if len(args) != count:
            raise MathFailure("函数 %s 需要 %d 个参数，实际收到 %d 个。" % (name, count, len(args)))

    if name == "sin":
        need(1); return _safe_unary(math.sin, args[0])
    if name == "cos":
        need(1); return _safe_unary(math.cos, args[0])
    if name == "tan":
        need(1); return _safe_unary(math.tan, args[0])
    if name == "cot":
        need(1); return 1.0 / _safe_unary(math.tan, args[0])
    if name == "sec":
        need(1); return 1.0 / _safe_unary(math.cos, args[0])
    if name == "csc":
        need(1); return 1.0 / _safe_unary(math.sin, args[0])
    if name == "asin":
        need(1); return _safe_unary(math.asin, args[0])
    if name == "acos":
        need(1); return _safe_unary(math.acos, args[0])
    if name == "atan":
        need(1); return _safe_unary(math.atan, args[0])
    if name == "atan2":
        need(2); return math.atan2(args[0], args[1])
    if name == "sinh":
        need(1); return _safe_unary(math.sinh, args[0])
    if name == "cosh":
        need(1); return _safe_unary(math.cosh, args[0])
    if name == "tanh":
        need(1); return _safe_unary(math.tanh, args[0])
    if name == "asinh":
        need(1); return _safe_unary(math.asinh, args[0])
    if name == "acosh":
        need(1); return _safe_unary(math.acosh, args[0])
    if name == "atanh":
        need(1); return _safe_unary(math.atanh, args[0])
    if name in ("ln", "log"):
        if len(args) == 1:
            return _log_any(args[0])
        if len(args) == 2:
            return _log_base(args[0], args[1])
        raise MathFailure("函数 %s 需要 1 或 2 个参数。" % name)
    if name in ("lg", "log10"):
        need(1); return _log_any(args[0]) / math.log(10.0)
    if name == "log2":
        need(1); return _log_any(args[0]) / math.log(2.0)
    if name == "exp":
        need(1); return _safe_exp(args[0])
    if name == "sqrt":
        need(1)
        if args[0] < 0:
            raise MathFailure("负数不能开平方（实数范围内）。")
        return math.sqrt(args[0])
    if name == "cbrt":
        need(1)
        return math.copysign(abs(args[0]) ** (1.0 / 3.0), args[0])
    if name == "root":
        need(2)
        if args[1] == 0.0:
            raise MathFailure("根指数不能为 0。")
        if args[0] < 0 and abs(args[1] - round(args[1])) > 1e-10:
            raise MathFailure("负数不能开偶次方根。")
        if args[0] < 0:
            return -_safe_pow(-args[0], 1.0 / args[1])
        return _safe_pow(args[0], 1.0 / args[1])
    if name == "abs":
        need(1); return abs(args[0])
    if name == "sign":
        need(1)
        x = args[0]
        if math.isnan(x):
            return math.nan
        return 1.0 if x > 0 else (-1.0 if x < 0 else 0.0)
    if name == "floor":
        need(1); return float(math.floor(args[0]))
    if name == "ceil":
        need(1); return float(math.ceil(args[0]))
    if name == "round":
        need(1); return _java_round(args[0])
    if name == "min":
        if not args:
            raise MathFailure("min 至少需要 1 个参数。")
        return min(args)
    if name == "max":
        if not args:
            raise MathFailure("max 至少需要 1 个参数。")
        return max(args)
    if name == "pow":
        need(2); return _safe_pow(args[0], args[1])
    if name == "mod":
        need(2)
        if args[1] == 0.0:
            raise MathFailure("取模的除数不能为 0。")
        return ((math.fmod(args[0], args[1])) + args[1]) % args[1]
    if name == "hypot":
        need(2); return math.hypot(args[0], args[1])
    if name == "gcd":
        if len(args) != 2:
            raise MathFailure("gcd 需要 2 个整数参数。")
        return float(_gcd_long(_trunc_long(args[0]), _trunc_long(args[1])))
    if name == "lcm":
        if len(args) != 2:
            raise MathFailure("lcm 需要 2 个整数参数。")
        a = abs(_trunc_long(args[0])); b = abs(_trunc_long(args[1]))
        if a == 0 or b == 0:
            return 0.0
        return float(a // _gcd_long(a, b) * b)
    if name == "factorial":
        need(1)
        x = args[0]
        if x < 0 or abs(x - round(x)) > 1e-9 or x > 170:
            raise MathFailure("阶乘只支持 0 到 170 的整数。")
        acc = 1.0
        for i in range(2, int(x) + 1):
            acc *= i
        return acc
    if name == "percent":
        need(1); return args[0] / 100.0
    raise MathFailure("不支持的函数：%s" % name)


def eval_expr(expr: Expr, env: Optional[Dict[str, float]] = None) -> float:
    env = env or {}
    if isinstance(expr, Num):
        return expr.value
    if isinstance(expr, Var):
        if expr.name in env:
            return env[expr.name]
        if expr.name in CONSTANTS:
            return CONSTANTS[expr.name]
        raise MathFailure("未知变量或常量：%s" % expr.name)
    if isinstance(expr, Neg):
        return -eval_expr(expr.value, env)
    if isinstance(expr, Add):
        acc = 0.0
        for t in expr.terms:
            acc += eval_expr(t, env)
        return acc
    if isinstance(expr, Mul):
        acc = 1.0
        for f in expr.factors:
            acc *= eval_expr(f, env)
        return acc
    if isinstance(expr, Pow):
        b = eval_expr(expr.base, env)
        p = eval_expr(expr.exponent, env)
        if b == 0.0 and p < 0.0:
            raise MathFailure("0 的负数次幂无定义。")
        if b < 0.0 and abs(p - round(p)) > 1e-10:
            raise MathFailure("负数不能取非整数次幂（实数范围内无定义）。")
        return _safe_pow(b, p)
    if isinstance(expr, Call):
        return call_function(expr.name, [eval_expr(a, env) for a in expr.args])
    raise MathFailure("未知表达式类型。")


def eval_safe(expr: Expr, env: Optional[Dict[str, float]] = None) -> Optional[float]:
    try:
        v = eval_expr(expr, env)
        return v if math.isfinite(v) else None
    except Exception:
        return None


def eval_at(expr: Expr, x: float, var_name: str = "x") -> float:
    return eval_expr(expr, {var_name: x})


# ———————————————————— 符号化简 ————————————————————

EPS = 1e-12


def simplify(expr: Expr) -> Expr:
    if isinstance(expr, Num):
        return Num(0.0) if abs(expr.value) < EPS else expr
    if isinstance(expr, Var):
        return expr
    if isinstance(expr, Neg):
        v = simplify(expr.value)
        if isinstance(v, Num):
            return Num(-v.value)
        if isinstance(v, Neg):
            return v.value
        return Neg(v)
    if isinstance(expr, Add):
        return _simplify_add([simplify(t) for t in expr.terms])
    if isinstance(expr, Mul):
        return _simplify_mul([simplify(f) for f in expr.factors])
    if isinstance(expr, Pow):
        return _simplify_pow(simplify(expr.base), simplify(expr.exponent))
    if isinstance(expr, Call):
        return _simplify_call(expr.name, [simplify(a) for a in expr.args])
    return expr


def _simplify_mul_only(expr: Expr) -> Expr:
    factors = expr.factors if isinstance(expr, Mul) else [expr]
    return _simplify_mul(list(factors))


def _split_coefficient(expr: Expr) -> Tuple[float, Expr]:
    if isinstance(expr, Num):
        return expr.value, Num(1.0)
    if isinstance(expr, Neg):
        c, rest = _split_coefficient(expr.value)
        return -c, rest
    if isinstance(expr, Mul):
        coeff = 1.0
        rest: List[Expr] = []
        for factor in expr.factors:
            if isinstance(factor, Num):
                coeff *= factor.value
            else:
                rest.append(factor)
        if len(rest) == 0:
            rest_expr: Expr = Num(1.0)
        elif len(rest) == 1:
            rest_expr = rest[0]
        else:
            rest_expr = _simplify_mul_only(Mul(rest))
        return coeff, rest_expr
    return 1.0, expr


def _simplify_add(raw_terms: Sequence[Expr]) -> Expr:
    flat: List[Expr] = []
    for term in raw_terms:
        if isinstance(term, Add):
            flat.extend(term.terms)
        else:
            flat.append(term)
    coefficients: Dict[Expr, float] = {}
    numeric = 0.0
    for term in flat:
        coeff, rest = _split_coefficient(term)
        if isinstance(rest, Num) and abs(rest.value - 1.0) < EPS:
            numeric += coeff
        else:
            coefficients[rest] = coefficients.get(rest, 0.0) + coeff
    entries = [(rest, coeff) for rest, coeff in coefficients.items() if abs(coeff) > EPS]
    entries.sort(key=lambda item: to_plain(item[0]))
    symbolic: List[Expr] = []
    for rest, coeff in entries:
        if abs(coeff - 1.0) < EPS:
            symbolic.append(rest)
        elif abs(coeff + 1.0) < EPS:
            symbolic.append(Neg(rest))
        elif isinstance(rest, Mul):
            symbolic.append(_simplify_mul_only(Mul([Num(coeff)] + list(rest.factors))))
        else:
            symbolic.append(_simplify_mul_only(Mul([Num(coeff), rest])))
    all_terms = symbolic + ([Num(numeric)] if abs(numeric) > EPS else [])
    if len(all_terms) == 0:
        return Num(0.0)
    if len(all_terms) == 1:
        return all_terms[0]
    return Add(all_terms)


def _numeric_exponent(expr: Expr) -> Optional[float]:
    if isinstance(expr, Num):
        return expr.value
    if isinstance(expr, Neg):
        v = _numeric_exponent(expr.value)
        return -v if v is not None else None
    return None


def _add_exponent(mapping: Dict[Expr, float], base: Expr, exp: float) -> None:
    mapping[base] = mapping.get(base, 0.0) + exp


def _simplify_mul(raw_factors: Sequence[Expr]) -> Expr:
    flat: List[Expr] = []
    for f in raw_factors:
        if isinstance(f, Mul):
            flat.extend(f.factors)
        else:
            flat.append(f)
    numeric = 1.0
    exp_by_base: Dict[Expr, float] = {}
    other: List[Expr] = []
    for factor in flat:
        if isinstance(factor, Num):
            numeric *= factor.value
        elif isinstance(factor, Neg):
            numeric *= -1.0
            inner = factor.value
            if isinstance(inner, Num):
                numeric *= inner.value
            elif isinstance(inner, Pow):
                _add_exponent(exp_by_base, inner.base, _numeric_exponent(inner.exponent) if _numeric_exponent(inner.exponent) is not None else 1.0)
            else:
                _add_exponent(exp_by_base, inner, 1.0)
        elif isinstance(factor, Pow):
            exp = _numeric_exponent(factor.exponent)
            if exp is not None:
                _add_exponent(exp_by_base, factor.base, exp)
            else:
                other.append(factor)
        else:
            _add_exponent(exp_by_base, factor, 1.0)
    if abs(numeric) < EPS:
        return Num(0.0)
    factors: List[Expr] = []
    if abs(numeric - 1.0) > EPS:
        factors.append(Num(numeric))
    symbolic: List[Expr] = []
    for base, exp in exp_by_base.items():
        if abs(exp) > EPS:
            symbolic.append(base if abs(exp - 1.0) < EPS else Pow(base, Num(exp)))
    symbolic.extend(other)
    symbolic.sort(key=to_plain)
    factors.extend(symbolic)
    if len(factors) == 0:
        return Num(1.0)
    if len(factors) == 1:
        return factors[0]
    return Mul(factors)


def _simplify_pow(base: Expr, exponent: Expr) -> Expr:
    if isinstance(exponent, Num):
        e = exponent.value
        if abs(e) < EPS:
            return Num(1.0)
        if abs(e - 1.0) < EPS:
            return base
        if isinstance(base, Num):
            if base.value == 0.0 and e > 0:
                return Num(0.0)
            if base.value == 1.0:
                return Num(1.0)
            try:
                v = _safe_pow(base.value, e)
            except Exception:
                v = None
            if v is not None and math.isfinite(v) and abs(e - round(e)) < EPS and abs(e) <= 20 and abs(v) < 1e12:
                return Num(v)
            if v is not None and math.isfinite(v) and abs(v) < 1e9:
                frac = MathText.fraction(v, 100)
                if frac is not None and abs(frac.to_double() - v) < 1e-10:
                    return Num(v)
        if isinstance(base, Pow) and isinstance(base.exponent, Num):
            return _simplify_pow(base.base, Num(base.exponent.value * e))
        return Pow(base, exponent)
    if isinstance(base, Num) and base.value == 1.0:
        return Num(1.0)
    if isinstance(exponent, Neg):
        return Pow(base, exponent.value)
    return Pow(base, exponent)


def _simplify_call(name: str, args: Sequence[Expr]) -> Expr:
    if all(isinstance(a, Num) for a in args):
        values = [a.value for a in args]  # type: ignore[attr-defined]
        if name in ("abs", "sign", "floor", "ceil", "round", "percent"):
            try:
                v = call_function(name, values)
            except Exception:
                v = None
            if v is not None and math.isfinite(v):
                return Num(v)
        elif name == "sqrt":
            if len(values) == 1 and values[0] >= 0:
                r = math.sqrt(values[0])
                if abs(r - round(r)) < 1e-10:
                    return Num(float(round(r)))
        elif name in ("ln", "log", "lg", "log10", "log2"):
            if len(values) == 1 and abs(values[0] - 1.0) < EPS:
                return Num(0.0)
        elif name == "exp":
            if len(values) == 1 and abs(values[0]) < EPS:
                return Num(1.0)
        elif name in ("sin", "tan", "sinh", "tanh", "asin", "atan"):
            if len(values) == 1 and abs(values[0]) < EPS:
                return Num(0.0)
        elif name in ("cos", "cosh"):
            if len(values) == 1 and abs(values[0]) < EPS:
                return Num(1.0)
        elif name in ("min", "max"):
            if values:
                return Num(min(values) if name == "min" else max(values))
    return Call(name, list(args))


# ———————————————————— 输出格式 ————————————————————

def precedence(expr: Expr) -> int:
    if isinstance(expr, Add):
        return 1
    if isinstance(expr, Mul):
        return 2
    if isinstance(expr, Neg):
        return 3
    if isinstance(expr, Pow):
        return 4
    if isinstance(expr, Call):
        return 5
    return 6


def _render_signed(term: Expr) -> str:
    if isinstance(term, Neg):
        return "- " + to_plain(term.value, 1)
    if isinstance(term, Mul):
        first = term.factors[0] if term.factors else None
        if isinstance(first, Num) and first.value < 0:
            rest = to_plain(term.factors[1], 2) if len(term.factors) == 2 else to_plain(Mul(term.factors[1:]), 2)
            return "- " + rest
        return "+ " + to_plain(term, 1)
    return "+ " + to_plain(term, 1)


def to_plain(expr: Expr, parent_prec: int = 0) -> str:
    if isinstance(expr, Num):
        text = MathText.number(expr.value)
    elif isinstance(expr, Var):
        text = expr.name
    elif isinstance(expr, Neg):
        text = "-" + to_plain(expr.value, 3)
    elif isinstance(expr, Add):
        parts: List[str] = []
        for idx, term in enumerate(expr.terms):
            parts.append(to_plain(term, 1) if idx == 0 else _render_signed(term))
        text = " ".join(parts)
    elif isinstance(expr, Mul):
        parts = []
        for idx, factor in enumerate(expr.factors):
            rendered = to_plain(factor, 2)
            if idx > 0 and isinstance(factor, Num) and factor.value < 0 and abs(factor.value + 1.0) > EPS:
                rendered = "(" + rendered + ")"
            parts.append(rendered)
        text = "*".join(parts)
    elif isinstance(expr, Pow):
        b = "(" + to_plain(expr.base) + ")" if precedence(expr.base) < 4 else to_plain(expr.base, 4)
        e = "(" + to_plain(expr.exponent) + ")" if precedence(expr.exponent) <= 4 else to_plain(expr.exponent, 5)
        text = b + "^" + e
    elif isinstance(expr, Call):
        text = expr.name + "(" + ", ".join(to_plain(a) for a in expr.args) + ")"
    else:
        text = ""
    if precedence(expr) < parent_prec:
        return "(" + text + ")"
    return text


def _latex_paren(expr: Expr, parent_prec: int) -> str:
    if precedence(expr) < parent_prec:
        return "\\left(" + to_latex(expr) + "\\right)"
    return to_latex(expr)


def _render_latex_signed(term: Expr) -> str:
    if isinstance(term, Neg):
        return "- " + to_latex(term.value, 1)
    if isinstance(term, Mul):
        first = term.factors[0] if term.factors else None
        if isinstance(first, Num) and first.value < 0:
            rest = to_latex(term.factors[1], 2) if len(term.factors) == 2 else to_latex(Mul(term.factors[1:]), 2)
            return "- " + rest
        return "+ " + to_latex(term, 1)
    return "+ " + to_latex(term, 1)


def _latex_mul(factors: Sequence[Expr]) -> str:
    if not factors:
        return "1"
    inverse_index = -1
    for i, f in enumerate(factors):
        if isinstance(f, Pow) and isinstance(f.exponent, Num) and f.exponent.value == -1.0:
            inverse_index = i
            break
    if inverse_index >= 0:
        numerator = [f for i, f in enumerate(factors) if i != inverse_index]
        denominator = factors[inverse_index].exponent  # type: ignore[union-attr]
        base = factors[inverse_index].base  # type: ignore[union-attr]
        if not numerator:
            num_latex = "1"
        else:
            num_latex = to_latex(Mul(numerator), 2)
            if num_latex.startswith("\\left(") and num_latex.endswith("\\right)"):
                num_latex = num_latex[len("\\left("):-len("\\right)")]
        return "\\frac{" + num_latex + "}{" + to_latex(base) + "}"
    numeric_negative = False
    parts: List[str] = []
    for factor in factors:
        if isinstance(factor, Num):
            if factor.value < 0:
                numeric_negative = True
            abs_val = abs(factor.value)
            if abs(abs_val - 1.0) < EPS:
                continue
            parts.append(MathText.number_latex(abs_val))
        else:
            parts.append(_latex_paren(factor, 2))
    if not parts:
        return "-1" if numeric_negative else "1"
    joined = " \\cdot ".join(parts)
    return "-" + joined if numeric_negative else joined


def to_latex(expr: Expr, parent_prec: int = 0) -> str:
    if isinstance(expr, Num):
        text = MathText.number_latex(expr.value)
    elif isinstance(expr, Var):
        text = MathText.latex_symbol(expr.name)
    elif isinstance(expr, Neg):
        text = "-" + to_latex(expr.value, 3)
    elif isinstance(expr, Add):
        parts: List[str] = []
        for idx, term in enumerate(expr.terms):
            parts.append(to_latex(term, 1) if idx == 0 else _render_latex_signed(term))
        text = " ".join(parts)
    elif isinstance(expr, Mul):
        text = _latex_mul(expr.factors)
    elif isinstance(expr, Pow):
        if isinstance(expr.exponent, Num) and expr.exponent.value == -1.0:
            text = "\\frac{1}{" + _latex_paren(expr.base, 1) + "}"
        elif isinstance(expr.exponent, Num) and expr.exponent.value == 0.5:
            text = "\\sqrt{" + to_latex(expr.base) + "}"
        else:
            b = "\\left(" + to_latex(expr.base) + "\\right)" if precedence(expr.base) < 4 else to_latex(expr.base, 4)
            text = b + "^{" + to_latex(expr.exponent) + "}"
    elif isinstance(expr, Call):
        name = expr.name
        if name == "asin":
            name_latex = "\\arcsin"
        elif name == "acos":
            name_latex = "\\arccos"
        elif name == "atan":
            name_latex = "\\arctan"
        elif name in ("ln", "log"):
            name_latex = "\\ln"
        elif name in ("lg", "log10"):
            name_latex = "\\log_{10}"
        elif name == "log2":
            name_latex = "\\log_{2}"
        elif name in ("sin", "cos", "tan", "cot", "sec", "csc", "sinh", "cosh", "tanh"):
            name_latex = "\\" + name
        else:
            name_latex = "\\operatorname{" + name + "}"
        text = name_latex + "\\left(" + ", ".join(to_latex(a) for a in expr.args) + "\\right)"
    else:
        text = ""
    if precedence(expr) < parent_prec:
        return "\\left(" + text + "\\right)"
    return text


# ———————————————————— 多项式 ————————————————————

@dataclass(frozen=True)
class Monomial:
    powers: Tuple[Tuple[str, int], ...]

    def __init__(self, powers: Dict[str, int]):
        object.__setattr__(self, "powers", tuple(sorted((k, v) for k, v in powers.items() if v != 0)))

    @property
    def total_degree(self) -> int:
        return sum(v for _, v in self.powers)

    def get(self, key: str) -> int:
        for k, v in self.powers:
            if k == key:
                return v
        return 0

    def __lt__(self, other: "Monomial") -> bool:
        if self.total_degree != other.total_degree:
            return self.total_degree > other.total_degree
        keys = sorted(set(k for k, _ in self.powers) | set(k for k, _ in other.powers))
        for key in keys:
            a = self.get(key)
            b = other.get(key)
            if a != b:
                return a > b
        return False


class Poly:
    def __init__(self, terms: Dict[Monomial, float]):
        self.terms: Dict[Monomial, float] = dict(terms)

    @property
    def degree(self) -> int:
        if not self.terms:
            return -1
        return max(m.total_degree for m in self.terms)

    def __add__(self, other: "Poly") -> "Poly":
        mapping = dict(self.terms)
        for m, c in other.terms.items():
            mapping[m] = mapping.get(m, 0.0) + c
        return Poly({m: c for m, c in mapping.items() if abs(c) > EPS})

    def __sub__(self, other: "Poly") -> "Poly":
        return self + other.scale(-1.0)

    def __mul__(self, other: "Poly") -> "Poly":
        mapping: Dict[Monomial, float] = {}
        for m1, c1 in self.terms.items():
            for m2, c2 in other.terms.items():
                powers: Dict[str, int] = {}
                keys = set(k for k, _ in m1.powers) | set(k for k, _ in m2.powers)
                for key in keys:
                    p = m1.get(key) + m2.get(key)
                    if p != 0:
                        powers[key] = p
                m = Monomial(powers)
                mapping[m] = mapping.get(m, 0.0) + c1 * c2
        return Poly({m: c for m, c in mapping.items() if abs(c) > EPS})

    def scale(self, c: float) -> "Poly":
        return Poly({m: v * c for m, v in self.terms.items() if abs(v * c) > EPS})

    def pow(self, n: int) -> "Poly":
        if n < 0:
            raise MathFailure("多项式不支持负指数。")
        result = Poly.one()
        for _ in range(n):
            result = result * self
        return result

    def univariate(self, variable: str, strict: bool = True) -> Optional[List[float]]:
        if not self.terms:
            return [0.0]
        if strict:
            for m in self.terms:
                for k, v in m.powers:
                    if k != variable and v != 0:
                        return None
        max_deg = max(m.get(variable) for m in self.terms)
        coeffs = [0.0] * (max_deg + 1)
        for m, c in self.terms.items():
            coeffs[m.get(variable)] += c
        return coeffs

    def variables(self) -> set:
        out = set()
        for m in self.terms:
            for k, _ in m.powers:
                out.add(k)
        return out

    def to_expr(self) -> Expr:
        if not self.terms:
            return Num(0.0)
        parts: List[Expr] = []
        for monomial, coeff in sorted(self.terms.items(), key=lambda kv: kv[0]):
            factors: List[Expr] = []
            if abs(coeff - 1.0) > EPS or monomial.total_degree == 0:
                factors.append(Num(coeff))
            for variable, power in monomial.powers:
                v = Var(variable)
                factors.append(v if power == 1 else Pow(v, Num(float(power))))
            parts.append(factors[0] if len(factors) == 1 else Mul(factors))
        return simplify(Add(parts))

    @staticmethod
    def zero() -> "Poly":
        return Poly({})

    @staticmethod
    def one() -> "Poly":
        return Poly.constant(1.0)

    @staticmethod
    def constant(c: float) -> "Poly":
        return Poly({}) if abs(c) < EPS else Poly({Monomial({}): c})

    @staticmethod
    def variable(name: str) -> "Poly":
        return Poly({Monomial({name: 1}): 1.0})

    @staticmethod
    def of(expr: Expr) -> Optional["Poly"]:
        if isinstance(expr, Num):
            return Poly.constant(expr.value)
        if isinstance(expr, Var):
            return Poly.variable(expr.name)
        if isinstance(expr, Neg):
            p = Poly.of(expr.value)
            return p.scale(-1.0) if p is not None else None
        if isinstance(expr, Add):
            acc = Poly.zero()
            for term in expr.terms:
                p = Poly.of(term)
                if p is None:
                    return None
                acc = acc + p
            return acc
        if isinstance(expr, Mul):
            acc = Poly.one()
            for factor in expr.factors:
                p = Poly.of(factor)
                if p is None:
                    return None
                acc = acc * p
            return acc
        if isinstance(expr, Pow):
            base_poly = Poly.of(expr.base)
            if base_poly is None or not isinstance(expr.exponent, Num):
                return None
            exponent = expr.exponent.value
            if abs(exponent - round(exponent)) > 1e-10 or exponent < 0 or exponent > 40:
                return None
            return base_poly.pow(int(exponent))
        return None


# ———————————————————— 精确有理数 ————————————————————

class Rat:
    def __init__(self, numerator: int, denominator: int = 1):
        if denominator == 0:
            raise MathFailure("分母不能为 0。")
        if denominator < 0:
            numerator, denominator = -numerator, -denominator
        g = math.gcd(abs(numerator), denominator) or 1
        self.numerator = numerator // g
        self.denominator = denominator // g

    @staticmethod
    def of(num: int, den: int = 1) -> "Rat":
        return Rat(num, den)

    def __add__(self, other: "Rat") -> "Rat":
        return Rat(self.numerator * other.denominator + other.numerator * self.denominator,
                   self.denominator * other.denominator)

    def __sub__(self, other: "Rat") -> "Rat":
        return self + other.negate()

    def __mul__(self, other: "Rat") -> "Rat":
        return Rat(self.numerator * other.numerator, self.denominator * other.denominator)

    def __truediv__(self, other: "Rat") -> "Rat":
        if other.numerator == 0:
            raise MathFailure("除数不能为 0。")
        return Rat(self.numerator * other.denominator, self.denominator * other.numerator)

    def negate(self) -> "Rat":
        return Rat(-self.numerator, self.denominator)

    def abs(self) -> "Rat":
        return Rat(abs(self.numerator), self.denominator)

    def pow(self, n: int) -> "Rat":
        if n == 0:
            return Rat(1, 1)
        p = self.numerator ** abs(n)
        q = self.denominator ** abs(n)
        return Rat(p, q) if n > 0 else Rat(q, p)

    def to_double(self) -> float:
        return self.numerator / self.denominator

    def is_integer(self) -> bool:
        return self.denominator == 1

    def __eq__(self, other: object) -> bool:
        return isinstance(other, Rat) and self.numerator == other.numerator and self.denominator == other.denominator

    def __lt__(self, other: "Rat") -> bool:
        return self.numerator * other.denominator < other.numerator * self.denominator

    def __str__(self) -> str:
        return str(self.numerator) if self.denominator == 1 else "%d/%d" % (self.numerator, self.denominator)

    def text(self) -> str:
        return str(self)

    def latex(self) -> str:
        if self.denominator == 1:
            return str(self.numerator)
        return "\\frac{%d}{%d}" % (self.numerator, self.denominator)


def _sqrt_bigint(n: int) -> int:
    if n <= 0:
        return 0
    return math.isqrt(n)


def exact_eval(expr: Expr) -> Rat:
    if isinstance(expr, Num):
        if not math.isfinite(expr.value):
            raise MathFailure("无法对无穷值做精确计算。")
        try:
            d = Decimal(str(expr.value)).normalize()
        except Exception:
            raise MathFailure("无法对无穷值做精确计算。")
        sign, digits, exp = d.as_tuple()
        num = int("".join(str(x) for x in digits) or "0")
        if sign:
            num = -num
        if exp >= 0:
            return Rat(num * (10 ** exp), 1)
        return Rat(num, 10 ** (-exp))
    if isinstance(expr, Var):
        raise MathFailure("精确计算模式不支持变量或无理常数：%s" % expr.name)
    if isinstance(expr, Neg):
        return exact_eval(expr.value).negate()
    if isinstance(expr, Add):
        acc = Rat(0)
        for term in expr.terms:
            acc = acc + exact_eval(term)
        return acc
    if isinstance(expr, Mul):
        acc = Rat(1)
        for factor in expr.factors:
            acc = acc * exact_eval(factor)
        return acc
    if isinstance(expr, Pow):
        base = exact_eval(expr.base)
        if not isinstance(expr.exponent, Num):
            raise MathFailure("精确模式只支持数字指数的幂。")
        exp = expr.exponent.value
        if abs(exp - round(exp)) > 1e-10:
            raise MathFailure("精确模式只支持整数指数幂。")
        if base.numerator == 0 and exp < 0:
            raise MathFailure("0 的负数次幂无定义。")
        return base.pow(int(exp))
    if isinstance(expr, Call):
        if expr.name == "percent":
            if len(expr.args) == 1:
                return exact_eval(expr.args[0]) / Rat(100)
            raise MathFailure("percent 需要 1 个参数。")
        if expr.name == "factorial":
            if len(expr.args) != 1:
                raise MathFailure("factorial 需要 1 个参数。")
            value = exact_eval(expr.args[0])
            if not value.is_integer() or value.numerator < 0 or value.numerator > 170:
                raise MathFailure("精确阶乘只支持 0 到 170 的整数。")
            acc = 1
            for i in range(2, value.numerator + 1):
                acc *= i
            return Rat(acc, 1)
        if expr.name == "sqrt":
            if len(expr.args) != 1:
                raise MathFailure("sqrt 需要 1 个参数。")
            value = exact_eval(expr.args[0])
            if value.numerator < 0:
                raise MathFailure("负数不能开平方（实数范围内）。")
            n_root = _sqrt_bigint(value.numerator)
            d_root = _sqrt_bigint(value.denominator)
            if n_root * n_root == value.numerator and d_root * d_root == value.denominator:
                return Rat(n_root, d_root)
            raise MathFailure("该平方根不是有理数；可改用普通计算获取小数近似。")
        raise MathFailure("精确模式不支持函数 %s。" % expr.name)
    raise MathFailure("无法精确计算该表达式。")


# ———————————————————— 统一信封 ————————————————————

@dataclass
class MathStep:
    title: str
    latex: str
    rule: str = ""
    verified: bool = True
    detail: str = ""


def _steps_json(steps: Sequence[MathStep]) -> List[Dict[str, Any]]:
    return [
        {"title": s.title, "latex": s.latex, "rule": s.rule, "verified": bool(s.verified), "detail": s.detail}
        for s in steps
    ]


def math_envelope(kind: str, summary: str, latex: str = "", data: Optional[Dict[str, Any]] = None,
                  spec: Optional[Dict[str, Any]] = None, steps: Sequence[MathStep] = (),
                  assumptions: str = "", warnings: Sequence[str] = (), verification: str = "") -> Dict[str, Any]:
    o: Dict[str, Any] = {
        "v": 1,
        "kind": kind,
        "summary": summary,
        "data": data if data is not None else {},
        "steps": _steps_json(steps),
        "warnings": list(warnings),
        "assumptions": assumptions,
        "verification": verification,
    }
    if latex.strip() != "":
        o["latex"] = latex
    if spec is not None:
        o["spec"] = spec
    return o


def compact_json(obj: Any) -> str:
    return json.dumps(obj, ensure_ascii=False, separators=(",", ":"))


@dataclass
class Outcome:
    text: str
    is_error: bool = False
    artifact: str = ""


def math_outcome(text: str, envelope: Dict[str, Any], is_error: bool = False) -> Outcome:
    return Outcome(text, is_error, compact_json(envelope))


def wrap_math_tool(title: str, fn, args: Dict[str, Any]) -> Outcome:
    try:
        return fn(args)
    except MathFailure as failure:
        msg = str(failure) or "参数或计算范围不受支持"
        return Outcome("%s 失败：%s" % (title, msg), True)
    except Exception as error:  # 保持 Kotlin mathTool 的兜底格式
        msg = str(error) or error.__class__.__name__
        return Outcome("%s 内部错误：%s" % (title, msg), True)
