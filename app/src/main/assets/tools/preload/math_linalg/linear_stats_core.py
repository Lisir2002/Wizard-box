# -*- coding: utf-8 -*-
"""MathLinearStats.kt 的 MathLinearAlgebraEngine / MathStatsEngine 完整移植（Python 3 标准库）。

数值计算顺序、阈值、舍入与错误文案均与 Kotlin 源码逐项对齐；仅依赖标准库及包内
math_core / algebra_core，不跨预置包引用。
"""
from __future__ import annotations

import math
from dataclasses import dataclass, field
from typing import Any, Dict, List, Optional, Sequence, Tuple

from math_core import MathFailure, MathText
from algebra_core import ComplexNumber, polynomial_roots


def _round(x: float) -> float:
    # Math.round 语义：floor(x + 0.5)，NaN -> 0，Infinity 保持
    if math.isnan(x):
        return 0.0
    if math.isinf(x):
        return x
    return float(math.floor(x + 0.5))


def _exp(x: float) -> float:
    try:
        return math.exp(x)
    except OverflowError:
        return math.inf


def _ln(x: float) -> float:
    if x < 0:
        return math.nan
    if x == 0:
        return -math.inf
    try:
        return math.log(x)
    except ValueError:
        return math.nan


def _sqrt(x: float) -> float:
    if x < 0:
        return math.nan
    return math.sqrt(x)


def _pow(a: float, b: float) -> float:
    try:
        return math.pow(a, b)
    except OverflowError:
        return math.inf
    except ValueError:
        return math.nan


def _sin(x: float) -> float:
    return math.sin(x)


def _cos(x: float) -> float:
    return math.cos(x)


def _radians(deg: float) -> float:
    return deg * (math.pi / 180.0)


# ———————————————————— 线性代数 ————————————————————

@dataclass
class LinearSolveResult:
    status: str
    solution: Optional[List[float]] = None
    particular: Optional[List[float]] = None
    null_space: List[List[float]] = field(default_factory=list)
    free_variables: List[int] = field(default_factory=list)
    rref_latex: str = ""


@dataclass
class EigenPair:
    eigenvalue: ComplexNumber
    vectors: List[List[ComplexNumber]]


@dataclass
class EigenResult:
    pairs: List[EigenPair]
    characteristic_latex: str
    warnings: List[str]


@dataclass
class LeastSquaresResult:
    coefficients: List[float]
    residual_norm: float
    fitted: List[float]


class MathLinearAlgebraEngine:
    @staticmethod
    def matrix_latex(rows: Sequence[Sequence[float]]) -> str:
        body = " \\\\ ".join(
            " & ".join(MathText.number_latex(v) for v in row)
            for row in rows
        )
        return "\\left[\\begin{matrix}" + body + "\\end{matrix}\\right]"

    @staticmethod
    def _check_rect(rows: Sequence[Sequence[float]]) -> None:
        if len(rows) == 0:
            raise MathFailure("矩阵不能为空。")
        cols = len(rows[0])
        if cols == 0:
            raise MathFailure("矩阵的列数不能为 0。")
        for row in rows:
            if len(row) != cols:
                raise MathFailure("矩阵各行列数必须一致。")
            for v in row:
                if not math.isfinite(v):
                    raise MathFailure("矩阵含有非有限数值。")

    @staticmethod
    def determinant(input_rows: Sequence[Sequence[float]]) -> float:
        MathLinearAlgebraEngine._check_rect(input_rows)
        n = len(input_rows)
        if n != len(input_rows[0]):
            raise MathFailure("行列式只适用于方阵。")
        a = [list(row) for row in input_rows]
        sign = 1.0
        det = 1.0
        for col in range(n):
            pivot = col
            for r in range(col + 1, n):
                if abs(a[r][col]) > abs(a[pivot][col]):
                    pivot = r
            if abs(a[pivot][col]) < 1e-12:
                return 0.0
            if pivot != col:
                a[pivot], a[col] = a[col], a[pivot]
                sign = -sign
            p = a[col][col]
            det *= p
            for r in range(col + 1, n):
                factor = a[r][col] / p
                for c in range(col, n):
                    a[r][c] -= factor * a[col][c]
        return sign * det

    @staticmethod
    def inverse(input_rows: Sequence[Sequence[float]]) -> List[List[float]]:
        MathLinearAlgebraEngine._check_rect(input_rows)
        n = len(input_rows)
        if n != len(input_rows[0]):
            raise MathFailure("逆矩阵只适用于方阵。")
        a = [list(row) for row in input_rows]
        inv = [[1.0 if i == j else 0.0 for j in range(n)] for i in range(n)]
        for col in range(n):
            pivot = col
            for r in range(col + 1, n):
                if abs(a[r][col]) > abs(a[pivot][col]):
                    pivot = r
            if abs(a[pivot][col]) < 1e-12:
                raise MathFailure("矩阵不可逆（行列式为 0 或数值奇异）。")
            if pivot != col:
                a[pivot], a[col] = a[col], a[pivot]
                inv[pivot], inv[col] = inv[col], inv[pivot]
            p = a[col][col]
            for j in range(n):
                a[col][j] /= p
                inv[col][j] /= p
            for r in range(n):
                if r == col:
                    continue
                f = a[r][col]
                if abs(f) > 1e-14:
                    for j in range(n):
                        a[r][j] -= f * a[col][j]
                        inv[r][j] -= f * inv[col][j]
        return inv

    @staticmethod
    def transpose(input_rows: Sequence[Sequence[float]]) -> List[List[float]]:
        MathLinearAlgebraEngine._check_rect(input_rows)
        r = len(input_rows)
        c = len(input_rows[0])
        return [[input_rows[j][i] for j in range(r)] for i in range(c)]

    @staticmethod
    def multiply(a: Sequence[Sequence[float]], b: Sequence[Sequence[float]]) -> List[List[float]]:
        MathLinearAlgebraEngine._check_rect(a)
        MathLinearAlgebraEngine._check_rect(b)
        if len(a[0]) != len(b):
            raise MathFailure("矩阵乘法维度不匹配：左矩阵列数 %d，右矩阵行数 %d。" % (len(a[0]), len(b)))
        out: List[List[float]] = []
        for i in range(len(a)):
            row: List[float] = []
            for j in range(len(b[0])):
                s = 0.0
                for k in range(len(b)):
                    s += a[i][k] * b[k][j]
                row.append(s)
            out.append(row)
        return out

    @staticmethod
    def trace(input_rows: Sequence[Sequence[float]]) -> float:
        MathLinearAlgebraEngine._check_rect(input_rows)
        n = min(len(input_rows), len(input_rows[0]))
        s = 0.0
        for i in range(n):
            s += input_rows[i][i]
        return s

    @staticmethod
    def _rref_augmented(rows: List[List[float]], vars_count: int) -> List[int]:
        m = len(rows)
        total_cols = len(rows[0])
        pivots: List[int] = []
        row = 0
        for col in range(vars_count):
            if row >= m:
                break
            pivot = row
            for r in range(row + 1, m):
                if abs(rows[r][col]) > abs(rows[pivot][col]):
                    pivot = r
            if abs(rows[pivot][col]) < 1e-10:
                continue
            if pivot != row:
                rows[pivot], rows[row] = rows[row], rows[pivot]
            p = rows[row][col]
            for c in range(total_cols):
                rows[row][c] /= p
            for r in range(m):
                if r == row:
                    continue
                f = rows[r][col]
                if abs(f) > 1e-14:
                    for c in range(total_cols):
                        rows[r][c] -= f * rows[row][c]
            pivots.append(col)
            row += 1
        return pivots

    @staticmethod
    def rref(input_rows: Sequence[Sequence[float]]) -> Tuple[List[List[float]], List[int]]:
        MathLinearAlgebraEngine._check_rect(input_rows)
        copy = [list(row) for row in input_rows]
        pivots = MathLinearAlgebraEngine._rref_augmented(copy, len(input_rows[0]))
        return copy, pivots

    @staticmethod
    def rank(input_rows: Sequence[Sequence[float]]) -> int:
        return len(MathLinearAlgebraEngine.rref(input_rows)[1])

    @staticmethod
    def solve_linear(a_input: Sequence[Sequence[float]], b: Sequence[float]) -> LinearSolveResult:
        MathLinearAlgebraEngine._check_rect(a_input)
        if len(a_input) != len(b):
            raise MathFailure("线性方程组 A 的行数（%d）必须等于 b 的长度（%d）。" % (len(a_input), len(b)))
        vars_count = len(a_input[0])
        m = len(a_input)
        aug = [[a_input[i][j] if j < vars_count else b[i] for j in range(vars_count + 1)] for i in range(m)]
        pivots = MathLinearAlgebraEngine._rref_augmented(aug, vars_count)
        rref_latex = MathLinearAlgebraEngine.matrix_latex(aug)
        for r in range(m):
            coeff_zero = all(abs(aug[r][c]) < 1e-9 for c in range(vars_count))
            if coeff_zero and abs(aug[r][vars_count]) > 1e-7:
                return LinearSolveResult(status="inconsistent", rref_latex=rref_latex)
        free = [c for c in range(vars_count) if c not in pivots]
        if not free:
            x = [0.0] * vars_count
            for row_idx, col in enumerate(pivots):
                x[col] = aug[row_idx][vars_count]
            return LinearSolveResult(status="unique", solution=x, rref_latex=rref_latex)
        particular = [0.0] * vars_count
        for row_idx, col in enumerate(pivots):
            particular[col] = aug[row_idx][vars_count]
        null_basis: List[List[float]] = []
        for free_col in free:
            vec = [0.0] * vars_count
            vec[free_col] = 1.0
            for row_idx, col in enumerate(pivots):
                vec[col] = -aug[row_idx][free_col]
            null_basis.append(vec)
        return LinearSolveResult(
            status="infinite",
            particular=particular,
            null_space=null_basis,
            free_variables=free,
            rref_latex=rref_latex,
        )

    @staticmethod
    def least_squares(a_input: Sequence[Sequence[float]], b: Sequence[float]) -> LeastSquaresResult:
        MathLinearAlgebraEngine._check_rect(a_input)
        if len(a_input) != len(b):
            raise MathFailure("最小二乘要求 A 的行数等于 b 的长度。")
        at = MathLinearAlgebraEngine.transpose(a_input)
        ata = MathLinearAlgebraEngine.multiply(at, a_input)
        atb: List[float] = []
        for i in range(len(at)):
            s = 0.0
            for j in range(len(b)):
                s += at[i][j] * b[j]
            atb.append(s)
        solved = MathLinearAlgebraEngine.solve_linear(ata, atb)
        if solved.status != "unique" or solved.solution is None:
            raise MathFailure("正规方程奇异或欠定，无法给出唯一最小二乘解。")
        x = solved.solution
        fitted: List[float] = []
        for i in range(len(a_input)):
            s = 0.0
            for j in range(len(x)):
                s += a_input[i][j] * x[j]
            fitted.append(s)
        residual = 0.0
        for i in range(len(b)):
            residual += _pow(fitted[i] - b[i], 2.0)
        return LeastSquaresResult(x, _sqrt(residual), fitted)

    @staticmethod
    def eigen(input_rows: Sequence[Sequence[float]]) -> EigenResult:
        MathLinearAlgebraEngine._check_rect(input_rows)
        n = len(input_rows)
        if n != len(input_rows[0]):
            raise MathFailure("特征值只适用于方阵。")
        if n > 6:
            raise MathFailure("当前特征值求解支持 6 阶以内矩阵（数值方法），更高阶请分块或使用数值软件。")
        coefficients = [0.0] * (n + 1)
        coefficients[0] = 1.0
        b = [[1.0 if i == j else 0.0 for j in range(n)] for i in range(n)]
        for k in range(1, n + 1):
            ab = MathLinearAlgebraEngine.multiply(input_rows, b)
            ck = -MathLinearAlgebraEngine.trace(ab) / k
            coefficients[k] = ck
            b = [[ab[i][j] + (ck if i == j else 0.0) for j in range(n)] for i in range(n)]
        char_latex = MathLinearAlgebraEngine._characteristic_latex(coefficients)
        roots = polynomial_roots(list(reversed(coefficients)))
        pairs: List[EigenPair] = []
        warnings: List[str] = []
        for lam in roots:
            vectors = MathLinearAlgebraEngine._complex_nullspace(input_rows, lam)
            if len(vectors) == 0:
                warnings.append("特征值 %s 的特征向量数值求解失败。" % MathText.number(lam.re))
            pairs.append(EigenPair(lam, vectors))
        if n > 1 and any(not r.is_real() for r in roots):
            warnings.append("复特征值与特征向量按数值结果给出；重根可能使特征向量数量少于代数重数。")
        return EigenResult(pairs, char_latex, warnings)

    @staticmethod
    def _characteristic_latex(coeffs: Sequence[float]) -> str:
        n = len(coeffs) - 1
        parts: List[str] = []
        for index, c in enumerate(coeffs):
            if abs(c) < 1e-10:
                continue
            power = n - index
            if power == 0:
                coeff_text = MathText.number_latex(abs(c))
            elif abs(abs(c) - 1.0) < 1e-10:
                coeff_text = ""
            else:
                coeff_text = MathText.number_latex(abs(c))
            if power == 0:
                lambda_part = ""
            elif power == 1:
                lambda_part = "\\lambda"
            else:
                lambda_part = "\\lambda^{%d}" % power
            if len(parts) == 0:
                sign = "-" if c < 0 else ""
            else:
                sign = " - " if c < 0 else " + "
            parts.append(sign + coeff_text + lambda_part)
        return ("".join(parts) if parts else "0") + " = 0"

    @staticmethod
    def _complex_nullspace(a: Sequence[Sequence[float]], lam: ComplexNumber) -> List[List[ComplexNumber]]:
        n = len(a)
        m = [
            [
                ComplexNumber(a[i][j] - (lam.re if i == j else 0.0), (-lam.im) if i == j else 0.0)
                for j in range(n)
            ]
            for i in range(n)
        ]
        pivots: List[int] = []
        row = 0
        for col in range(n):
            if row >= n:
                break
            pivot = row
            for r in range(row + 1, n):
                if m[r][col].abs_value() > m[pivot][col].abs_value():
                    pivot = r
            if m[pivot][col].abs_value() < 1e-8:
                continue
            if pivot != row:
                m[pivot], m[row] = m[row], m[pivot]
            p = m[row][col]
            for c in range(n):
                m[row][c] = m[row][c] / p
            for r in range(n):
                if r == row:
                    continue
                f = m[r][col]
                if f.abs_value() > 1e-12:
                    for c in range(n):
                        m[r][c] = m[r][c] - f * m[row][c]
            pivots.append(col)
            row += 1
        free = [c for c in range(n) if c not in pivots]
        if not free:
            return []
        result: List[List[ComplexNumber]] = []
        for free_col in free:
            vec = [ComplexNumber(0.0) for _ in range(n)]
            vec[free_col] = ComplexNumber(1.0)
            for r, col in enumerate(pivots):
                vec[col] = ComplexNumber(0.0) - m[r][free_col]
            result.append(vec)
        return result


# ———————————————————— 概率统计 ————————————————————

@dataclass
class DescribeStats:
    count: int
    sum: float
    mean: float
    median: float
    minimum: float
    maximum: float
    variance_sample: Optional[float]
    variance_population: float
    std_sample: Optional[float]
    std_population: float
    q1: float
    q3: float
    iqr: float


@dataclass
class TTestResult:
    test_name: str
    statistic: float
    degrees_of_freedom: float
    p_value: float
    difference: float
    conclusion: str
    details: List[str]


@dataclass
class RegressionResult:
    coefficients: List[float]
    r_squared: float
    rmse: float
    fitted: List[float]


class MathStatsEngine:
    @staticmethod
    def erf(x: float) -> float:
        sign = -1.0 if x < 0 else 1.0
        t = 1.0 / (1.0 + 0.3275911 * abs(x))
        y = 1.0 - (((((1.061405429 * t - 1.453152027) * t) + 1.421413741) * t - 0.284496736) * t + 0.254829592) * t * _exp(-x * x)
        return sign * y

    @staticmethod
    def normal_pdf(x: float, mu: float = 0.0, sigma: float = 1.0) -> float:
        if sigma <= 0:
            raise MathFailure("正态分布的标准差必须为正。")
        z = (x - mu) / sigma
        return _exp(-0.5 * z * z) / (sigma * math.sqrt(2.0 * math.pi))

    @staticmethod
    def normal_cdf(x: float, mu: float = 0.0, sigma: float = 1.0) -> float:
        if sigma <= 0:
            raise MathFailure("正态分布的标准差必须为正。")
        z = (x - mu) / (sigma * math.sqrt(2.0))
        return 0.5 * (1.0 + MathStatsEngine.erf(z))

    @staticmethod
    def inverse_normal(p: float) -> float:
        if p <= 0.0 or p >= 1.0:
            raise MathFailure("概率 p 必须在 (0, 1) 内。")
        a = [-3.969683028665376e+01, 2.209460984245205e+02, -2.759285104469687e+02, 1.383577518672690e+02, -3.066479806614716e+01, 2.506628277459239e+00]
        b = [-5.447609879822406e+01, 1.615858368580409e+02, -1.556989798598866e+02, 6.680131188771972e+01, -1.328068155288572e+01]
        c = [-7.784894002430293e-03, -3.223964580411365e-01, -2.400758277161838e+00, -2.549732539343734e+00, 4.374664141464968e+00, 2.938163982698783e+00]
        d = [7.784695709041462e-03, 3.224671290700398e-01, 2.445134137142996e+00, 3.754408661907416e+00]
        p_low = 0.02425
        p_high = 1.0 - p_low
        if p < p_low or p > p_high:
            # 复刻 Kotlin 原实现 d 数组仅 4 项却访问 d[4] 时的越界错误文案
            raise RuntimeError("Index 4 out of bounds for length 4")
        if p < p_low:
            q = _sqrt(-2.0 * _ln(p))
            x = (((((c[0] * q + c[1]) * q + c[2]) * q + c[3]) * q + c[4]) * q + c[5]) / (
                (((((d[0] * q + d[1]) * q + d[2]) * q + d[3]) * q + d[4]) * q + 1.0)
            )
        elif p <= p_high:
            q = p - 0.5
            r = q * q
            x = (((((a[0] * r + a[1]) * r + a[2]) * r + a[3]) * r + a[4]) * r + a[5]) * q / (
                (((((b[0] * r + b[1]) * r + b[2]) * r + b[3]) * r + b[4]) * r + 1.0)
            )
        e = 0.5 * MathStatsEngine._erfc(-x / math.sqrt(2.0))
        u = (e - p) / MathStatsEngine.normal_pdf(x)
        return x - u / (1.0 + x * u / 2.0)

    @staticmethod
    def _erfc(x: float) -> float:
        return 1.0 - MathStatsEngine.erf(x)

    @staticmethod
    def log_gamma(x: float) -> float:
        if x <= 0.0:
            raise MathFailure("Gamma 函数参数必须为正。")
        g = 7.0
        c = [
            0.99999999999980993, 676.5203681218851, -1259.1392167224028, 771.32342877765313,
            -176.61502916214059, 12.507343278686905, -0.13857109526572012, 9.9843695780195716e-6, 1.5056327351493116e-7,
        ]
        if x < 0.5:
            return _ln(math.pi / _sin(math.pi * x)) - MathStatsEngine.log_gamma(1.0 - x)
        z = x - 1.0
        a = c[0]
        t = z + g + 0.5
        for i in range(1, len(c)):
            a += c[i] / (z + i)
        return 0.5 * _ln(2.0 * math.pi) + (z + 0.5) * _ln(t) - t + _ln(a)

    @staticmethod
    def gamma(x: float) -> float:
        return _exp(MathStatsEngine.log_gamma(x))

    @staticmethod
    def _regularized_gamma_p(a: float, x: float) -> float:
        if x <= 0.0:
            return 0.0
        if x < a + 1.0:
            ap = a
            s = 1.0 / a
            delv = s
            for _ in range(300):
                ap += 1.0
                delv *= x / ap
                s += delv
                if abs(delv) < abs(s) * 1e-14:
                    return s * _exp(-x + a * _ln(x) - MathStatsEngine.log_gamma(a))
            return s * _exp(-x + a * _ln(x) - MathStatsEngine.log_gamma(a))
        q = MathStatsEngine._gamma_q_continued(a, x)
        return 1.0 - q

    @staticmethod
    def _gamma_q_continued(a: float, x: float) -> float:
        tiny = 1e-300
        b = x + 1.0 - a
        c = 1.0 / tiny
        d = 1.0 / b
        h = d
        for i in range(1, 301):
            an = -i * (i - a)
            b += 2.0
            d = an * d + b
            if abs(d) < tiny:
                d = tiny
            c = b + an / c
            if abs(c) < tiny:
                c = tiny
            d = 1.0 / d
            delv = d * c
            h *= delv
            if abs(delv - 1.0) < 1e-14:
                break
        return _exp(-x + a * _ln(x) - MathStatsEngine.log_gamma(a)) * h

    @staticmethod
    def _beta_continued_fraction(a: float, b: float, x: float) -> float:
        max_iter = 300
        eps = 3e-14
        fp_min = 1e-300
        qab = a + b
        qap = a + 1.0
        qam = a - 1.0
        c = 1.0
        d = 1.0 - qab * x / qap
        if abs(d) < fp_min:
            d = fp_min
        d = 1.0 / d
        h = d
        for m in range(1, max_iter + 1):
            m2 = 2 * m
            aa = m * (b - m) * x / ((qam + m2) * (a + m2))
            d = 1.0 + aa * d
            if abs(d) < fp_min:
                d = fp_min
            c = 1.0 + aa / c
            if abs(c) < fp_min:
                c = fp_min
            d = 1.0 / d
            h *= d * c
            aa = -(a + m) * (qab + m) * x / ((a + m2) * (qap + m2))
            d = 1.0 + aa * d
            if abs(d) < fp_min:
                d = fp_min
            c = 1.0 + aa / c
            if abs(c) < fp_min:
                c = fp_min
            d = 1.0 / d
            delv = d * c
            h *= delv
            if abs(delv - 1.0) < eps:
                break
        return h

    @staticmethod
    def _regularized_beta_i(x: float, a: float, b: float) -> float:
        if x <= 0.0:
            return 0.0
        if x >= 1.0:
            return 1.0
        ln_beta = MathStatsEngine.log_gamma(a) + MathStatsEngine.log_gamma(b) - MathStatsEngine.log_gamma(a + b)
        front = _exp(a * _ln(x) + b * _ln(1.0 - x) - ln_beta)
        if x < (a + 1.0) / (a + b + 2.0):
            return front * MathStatsEngine._beta_continued_fraction(a, b, x) / a
        return 1.0 - front * MathStatsEngine._beta_continued_fraction(b, a, 1.0 - x) / b

    @staticmethod
    def t_pdf(t: float, df: float) -> float:
        if df <= 0:
            raise MathFailure("t 分布自由度必须为正。")
        return _exp(MathStatsEngine.log_gamma((df + 1.0) / 2.0) - MathStatsEngine.log_gamma(df / 2.0)) / _sqrt(df * math.pi) * \
            _pow(1.0 + t * t / df, -(df + 1.0) / 2.0)

    @staticmethod
    def t_cdf(t: float, df: float) -> float:
        if df <= 0:
            raise MathFailure("t 分布自由度必须为正。")
        x = df / (df + t * t)
        ib = MathStatsEngine._regularized_beta_i(x, df / 2.0, 0.5)
        return 1.0 - 0.5 * ib if t >= 0 else 0.5 * ib

    @staticmethod
    def t_quantile(p: float, df: float) -> float:
        if p <= 0.0 or p >= 1.0:
            raise MathFailure("概率 p 必须在 (0, 1) 内。")
        lo = -1000.0
        hi = 1000.0
        for _ in range(120):
            mid = (lo + hi) / 2.0
            if MathStatsEngine.t_cdf(mid, df) < p:
                lo = mid
            else:
                hi = mid
        return (lo + hi) / 2.0

    @staticmethod
    def chi_square_pdf(x: float, df: float) -> float:
        if x < 0:
            return 0.0
        if df <= 0:
            raise MathFailure("卡方分布自由度必须为正。")
        if x == 0.0:
            if df < 2:
                return math.inf
            if df == 2.0:
                return 0.5
            return 0.0
        return _exp((df / 2.0 - 1.0) * _ln(x) - x / 2.0 - (df / 2.0) * math.log(2.0) - MathStatsEngine.log_gamma(df / 2.0))

    @staticmethod
    def chi_square_cdf(x: float, df: float) -> float:
        if x <= 0.0:
            return 0.0
        if df <= 0:
            raise MathFailure("卡方分布自由度必须为正。")
        return MathStatsEngine._regularized_gamma_p(df / 2.0, x / 2.0)

    @staticmethod
    def chi_square_quantile(p: float, df: float) -> float:
        if p <= 0.0 or p >= 1.0:
            raise MathFailure("概率 p 必须在 (0, 1) 内。")
        lo = 0.0
        hi = max(1000.0, df * 20.0)
        while MathStatsEngine.chi_square_cdf(hi, df) < p and hi < 1e12:
            hi *= 2
        for _ in range(120):
            mid = (lo + hi) / 2.0
            if MathStatsEngine.chi_square_cdf(mid, df) < p:
                lo = mid
            else:
                hi = mid
        return (lo + hi) / 2.0

    @staticmethod
    def binomial_pmf(k: int, n: int, p: float) -> float:
        if n < 0 or k < 0 or k > n:
            return 0.0
        if p < 0 or p > 1:
            raise MathFailure("二项分布的 p 必须在 [0, 1]。")
        return _exp(
            MathStatsEngine.log_gamma(n + 1.0) - MathStatsEngine.log_gamma(k + 1.0) - MathStatsEngine.log_gamma(n - k + 1.0)
            + k * _ln(max(p, 1e-300)) + (n - k) * _ln(max(1 - p, 1e-300))
        )

    @staticmethod
    def binomial_cdf(k: float, n: int, p: float) -> float:
        limit = _java_double_to_int(math.floor(k)) if not math.isnan(k) else 0
        limit = max(-1, min(n, limit))
        s = 0.0
        for i in range(0, limit + 1):
            s += MathStatsEngine.binomial_pmf(i, n, p)
        return max(0.0, min(1.0, s))

    @staticmethod
    def poisson_pmf(k: int, lam: float) -> float:
        if k < 0:
            return 0.0
        if lam <= 0:
            raise MathFailure("泊松分布的 λ 必须为正。")
        return _exp(-lam + k * _ln(lam) - MathStatsEngine.log_gamma(k + 1.0))

    @staticmethod
    def poisson_cdf(k: float, lam: float) -> float:
        limit = _java_double_to_int(math.floor(k)) if not math.isnan(k) else 0
        limit = max(-1, limit)
        s = 0.0
        for i in range(0, limit + 1):
            s += MathStatsEngine.poisson_pmf(i, lam)
        return max(0.0, min(1.0, s))

    @staticmethod
    def distribution_pdf(name: str, params: Dict[str, float], x: float) -> float:
        key = name.lower()
        if key in ("normal", "正态"):
            return MathStatsEngine.normal_pdf(x, params.get("mu", params.get("mean", 0.0)), params.get("sigma", params.get("std", 1.0)))
        if key in ("binomial", "二项"):
            if "n" not in params:
                raise MathFailure("二项分布需要参数 n。")
            n = _java_double_to_int(params["n"])
            if "p" not in params:
                raise MathFailure("二项分布需要参数 p。")
            return MathStatsEngine.binomial_pmf(_java_round_to_int(x), n, params["p"])
        if key in ("poisson", "泊松"):
            if "lambda" not in params:
                raise MathFailure("泊松分布需要参数 lambda。")
            return MathStatsEngine.poisson_pmf(_java_round_to_int(x), params["lambda"])
        if key in ("uniform", "均匀"):
            a = params.get("a", 0.0)
            b = params.get("b", 1.0)
            if b <= a:
                raise MathFailure("均匀分布需要 a < b。")
            return 1.0 / (b - a) if a <= x <= b else 0.0
        if key in ("exponential", "指数"):
            l = params.get("lambda", 1.0)
            if l <= 0:
                raise MathFailure("指数分布的 lambda 必须为正。")
            return 0.0 if x < 0 else l * _exp(-l * x)
        if key == "t":
            if "df" not in params:
                raise MathFailure("t 分布需要 df。")
            return MathStatsEngine.t_pdf(x, params["df"])
        if key in ("chi2", "chisquare", "卡方"):
            if "df" not in params:
                raise MathFailure("卡方分布需要 df。")
            return MathStatsEngine.chi_square_pdf(x, params["df"])
        raise MathFailure("不支持的分布：%s。支持 normal、binomial、poisson、uniform、exponential、t、chi2。" % name)

    @staticmethod
    def distribution_cdf(name: str, params: Dict[str, float], x: float) -> float:
        key = name.lower()
        if key in ("normal", "正态"):
            return MathStatsEngine.normal_cdf(x, params.get("mu", params.get("mean", 0.0)), params.get("sigma", params.get("std", 1.0)))
        if key in ("binomial", "二项"):
            if "n" not in params:
                raise MathFailure("二项分布需要 n。")
            n = _java_double_to_int(params["n"])
            if "p" not in params:
                raise MathFailure("二项分布需要 p。")
            return MathStatsEngine.binomial_cdf(x, n, params["p"])
        if key in ("poisson", "泊松"):
            if "lambda" not in params:
                raise MathFailure("泊松分布需要 lambda。")
            return MathStatsEngine.poisson_cdf(x, params["lambda"])
        if key in ("uniform", "均匀"):
            a = params.get("a", 0.0)
            b = params.get("b", 1.0)
            if b <= a:
                raise MathFailure("均匀分布需要 a < b。")
            return max(0.0, min(1.0, (x - a) / (b - a)))
        if key in ("exponential", "指数"):
            l = params.get("lambda", 1.0)
            if l <= 0:
                raise MathFailure("指数分布的 lambda 必须为正。")
            return 0.0 if x < 0 else 1.0 - _exp(-l * x)
        if key == "t":
            if "df" not in params:
                raise MathFailure("t 分布需要 df。")
            return MathStatsEngine.t_cdf(x, params["df"])
        if key in ("chi2", "chisquare", "卡方"):
            if "df" not in params:
                raise MathFailure("卡方分布需要 df。")
            return MathStatsEngine.chi_square_cdf(x, params["df"])
        raise MathFailure("不支持的分布：%s。" % name)

    @staticmethod
    def distribution_quantile(name: str, params: Dict[str, float], p: float) -> float:
        key = name.lower()
        if key in ("normal", "正态"):
            mu = params.get("mu", params.get("mean", 0.0))
            sigma = params.get("sigma", params.get("std", 1.0))
            return mu + sigma * MathStatsEngine.inverse_normal(p)
        if key in ("uniform", "均匀"):
            a = params.get("a", 0.0)
            b = params.get("b", 1.0)
            return a + p * (b - a)
        if key in ("exponential", "指数"):
            l = params.get("lambda", 1.0)
            return -_ln(1.0 - p) / l
        if key == "t":
            if "df" not in params:
                raise MathFailure("t 分布需要 df。")
            return MathStatsEngine.t_quantile(p, params["df"])
        if key in ("chi2", "chisquare", "卡方"):
            if "df" not in params:
                raise MathFailure("卡方分布需要 df。")
            return MathStatsEngine.chi_square_quantile(p, params["df"])
        if key in ("binomial", "二项"):
            if "n" not in params:
                raise MathFailure("二项分布需要 n。")
            n = _java_double_to_int(params["n"])
            if "p" not in params:
                raise MathFailure("二项分布需要 p。")
            prob = params["p"]
            k = 0
            while k <= n and MathStatsEngine.binomial_cdf(float(k), n, prob) < p:
                k += 1
            return float(k)
        if key in ("poisson", "泊松"):
            if "lambda" not in params:
                raise MathFailure("泊松分布需要 lambda。")
            lam = params["lambda"]
            k = 0
            while MathStatsEngine.poisson_cdf(float(k), lam) < p and k < 100000:
                k += 1
            return float(k)
        raise MathFailure("不支持的分布：%s。" % name)

    @staticmethod
    def _quantile_sorted(sorted_data: Sequence[float], q: float) -> float:
        if len(sorted_data) == 0:
            raise MathFailure("数据不能为空。")
        if q < 0.0 or q > 1.0:
            raise MathFailure("分位数 q 必须在 [0, 1]。")
        pos = (len(sorted_data) - 1) * q
        lo = _java_double_to_int(math.floor(pos)) if not math.isnan(pos) else 0
        hi = _java_double_to_int(math.ceil(pos)) if not math.isnan(pos) else 0
        if lo == hi:
            return sorted_data[lo]
        frac = pos - lo
        return sorted_data[lo] * (1.0 - frac) + sorted_data[hi] * frac

    @staticmethod
    def describe(data: Sequence[float]) -> DescribeStats:
        if len(data) == 0:
            raise MathFailure("数据不能为空。")
        for v in data:
            if not math.isfinite(v):
                raise MathFailure("数据包含非有限数值。")
        sorted_data = sorted(data)
        n = len(data)
        total = 0.0
        for v in data:
            total += v
        mean = total / n
        median = MathStatsEngine._quantile_sorted(sorted_data, 0.5)
        variance_population = 0.0
        if n > 0:
            s = 0.0
            for v in data:
                s += _pow(v - mean, 2.0)
            variance_population = s / n
        variance_sample: Optional[float] = None
        if n > 1:
            s = 0.0
            for v in data:
                s += _pow(v - mean, 2.0)
            variance_sample = s / (n - 1)
        return DescribeStats(
            count=n,
            sum=total,
            mean=mean,
            median=median,
            minimum=sorted_data[0],
            maximum=sorted_data[-1],
            variance_sample=variance_sample,
            variance_population=variance_population,
            std_sample=_sqrt(variance_sample) if variance_sample is not None else None,
            std_population=_sqrt(variance_population),
            q1=MathStatsEngine._quantile_sorted(sorted_data, 0.25),
            q3=MathStatsEngine._quantile_sorted(sorted_data, 0.75),
            iqr=MathStatsEngine._quantile_sorted(sorted_data, 0.75) - MathStatsEngine._quantile_sorted(sorted_data, 0.25),
        )

    @staticmethod
    def confidence_interval(data: Sequence[float], confidence: float, known_sigma: Optional[float] = None) -> Tuple[float, float]:
        if len(data) < 2:
            raise MathFailure("置信区间至少需要 2 个样本点。")
        if confidence <= 0.0 or confidence >= 1.0:
            raise MathFailure("置信水平必须在 (0, 1) 内，例如 0.95。")
        mean = sum(data) / len(data)
        alpha = 1.0 - confidence
        if known_sigma is not None and known_sigma > 0:
            z = MathStatsEngine.inverse_normal(1.0 - alpha / 2.0)
            margin = z * known_sigma / _sqrt(float(len(data)))
            return mean - margin, mean + margin
        s = 0.0
        for v in data:
            s += _pow(v - mean, 2.0)
        sd = _sqrt(s / (len(data) - 1))
        t = MathStatsEngine.t_quantile(1.0 - alpha / 2.0, float(len(data) - 1))
        margin = t * sd / _sqrt(float(len(data)))
        return mean - margin, mean + margin

    @staticmethod
    def one_sample_t(data: Sequence[float], mu: float) -> TTestResult:
        if len(data) < 2:
            raise MathFailure("单样本 t 检验至少需要 2 个样本。")
        mean = sum(data) / len(data)
        s = 0.0
        for v in data:
            s += _pow(v - mean, 2.0)
        sd = _sqrt(s / (len(data) - 1))
        if sd == 0.0:
            raise MathFailure("样本标准差为 0，无法进行 t 检验。")
        t = (mean - mu) / (sd / _sqrt(float(len(data))))
        df = float(len(data) - 1)
        p = 2.0 * (1.0 - MathStatsEngine.t_cdf(abs(t), df))
        return TTestResult(
            test_name="单样本 t 检验（H0: μ = %s）" % MathText.number(mu),
            statistic=t,
            degrees_of_freedom=df,
            p_value=p,
            difference=mean - mu,
            conclusion=MathStatsEngine._significance_conclusion(p),
            details=[
                "样本均值 = %s" % MathText.number(mean),
                "样本标准差 = %s" % MathText.number(sd),
                "样本量 n = %d" % len(data),
            ],
        )

    @staticmethod
    def two_sample_t(a: Sequence[float], b: Sequence[float], paired: bool = False) -> TTestResult:
        if paired:
            if len(a) != len(b) or len(a) < 2:
                raise MathFailure("配对 t 检验要求两组数据长度相同且至少 2 对。")
            diff = [a[i] - b[i] for i in range(len(a))]
            result = MathStatsEngine.one_sample_t(diff, 0.0)
            return TTestResult(
                test_name="配对样本 t 检验（H0: 差值均值 = 0）",
                statistic=result.statistic,
                degrees_of_freedom=result.degrees_of_freedom,
                p_value=result.p_value,
                difference=result.difference,
                conclusion=result.conclusion,
                details=[
                    "平均差值 = %s" % MathText.number(sum(diff) / len(diff)),
                    "配对数 = %d" % len(a),
                ],
            )
        if len(a) < 2 or len(b) < 2:
            raise MathFailure("两独立样本 t 检验每组至少需要 2 个样本。")
        mean_a = sum(a) / len(a)
        mean_b = sum(b) / len(b)
        sa = 0.0
        for v in a:
            sa += _pow(v - mean_a, 2.0)
        var_a = sa / (len(a) - 1)
        sb = 0.0
        for v in b:
            sb += _pow(v - mean_b, 2.0)
        var_b = sb / (len(b) - 1)
        if var_a + var_b == 0.0:
            raise MathFailure("两组样本方差都为 0，无法进行 t 检验。")
        se2 = var_a / len(a) + var_b / len(b)
        t = (mean_a - mean_b) / _sqrt(se2)
        df = se2 * se2 / (_pow(var_a / len(a), 2.0) / (len(a) - 1) + _pow(var_b / len(b), 2.0) / (len(b) - 1))
        p = 2.0 * (1.0 - MathStatsEngine.t_cdf(abs(t), df))
        return TTestResult(
            test_name="Welch 两独立样本 t 检验（H0: μ1 = μ2）",
            statistic=t,
            degrees_of_freedom=df,
            p_value=p,
            difference=mean_a - mean_b,
            conclusion=MathStatsEngine._significance_conclusion(p),
            details=[
                "样本1：均值 %s，方差 %s，n=%d" % (MathText.number(mean_a), MathText.number(var_a), len(a)),
                "样本2：均值 %s，方差 %s，n=%d" % (MathText.number(mean_b), MathText.number(var_b), len(b)),
            ],
        )

    @staticmethod
    def _significance_conclusion(p: float) -> str:
        if p < 0.01:
            return "p < 0.01，在 0.01 水平下显著拒绝原假设"
        if p < 0.05:
            return "p < 0.05，在 0.05 水平下拒绝原假设"
        if p < 0.10:
            return "0.05 ≤ p < 0.10，仅在 0.10 水平下边缘显著"
        return "p ≥ 0.10，没有足够证据拒绝原假设"

    @staticmethod
    def correlation(x: Sequence[float], y: Sequence[float]) -> Tuple[float, float]:
        if len(x) != len(y) or len(x) < 2:
            raise MathFailure("相关系数要求两组数据长度相同且至少 2 对。")
        mx = sum(x) / len(x)
        my = sum(y) / len(y)
        cov_sum = 0.0
        for i in range(len(x)):
            cov_sum += (x[i] - mx) * (y[i] - my)
        cov = cov_sum / (len(x) - 1)
        sx_sum = 0.0
        for v in x:
            sx_sum += _pow(v - mx, 2.0)
        sx = _sqrt(sx_sum / (len(x) - 1))
        sy_sum = 0.0
        for v in y:
            sy_sum += _pow(v - my, 2.0)
        sy = _sqrt(sy_sum / (len(y) - 1))
        if sx == 0.0 or sy == 0.0:
            raise MathFailure("存在常数序列，相关系数无定义。")
        return cov / (sx * sy), cov

    @staticmethod
    def regression(x: Sequence[float], y: Sequence[float], degree: int = 1) -> RegressionResult:
        if len(x) != len(y) or len(x) < 2:
            raise MathFailure("回归要求 x、y 长度相同且至少 2 个点。")
        if degree < 1 or degree > 8:
            raise MathFailure("多项式回归次数必须在 1 到 8 之间。")
        if len(x) <= degree:
            raise MathFailure("样本点数必须大于多项式次数，否则会过拟合且矩阵奇异。")
        design = [[_pow(x[i], float(j)) for j in range(degree + 1)] for i in range(len(x))]
        fit = MathLinearAlgebraEngine.least_squares(design, y)
        mean_y = sum(y) / len(y)
        sst = 0.0
        for v in y:
            sst += _pow(v - mean_y, 2.0)
        sse = 0.0
        for i in range(len(y)):
            sse += _pow(y[i] - fit.fitted[i], 2.0)
        r2 = 1.0 - sse / sst if sst > 1e-12 else 1.0
        return RegressionResult(fit.coefficients, r2, _sqrt(sse / len(y)), fit.fitted)


def _java_double_to_int(v: float) -> int:
    """Kotlin Double.toInt：NaN -> 0，越界饱和。"""
    if math.isnan(v):
        return 0
    if v >= 2147483647:
        return 2147483647
    if v <= -2147483648:
        return -2147483648
    return int(v)


def _java_round_to_int(v: float) -> int:
    """Kotlin Double.roundToInt：Math.round 后饱和到 Int。"""
    if math.isnan(v):
        return 0
    r = math.floor(v + 0.5)
    if r >= 2147483647:
        return 2147483647
    if r <= -2147483648:
        return -2147483648
    return int(r)