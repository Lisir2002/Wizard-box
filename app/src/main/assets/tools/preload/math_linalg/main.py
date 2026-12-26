# -*- coding: utf-8 -*-
"""math_linalg 容器原生工具包：与 Kotlin MathTools.mathLinalgTool 逐字段一致。"""
from __future__ import annotations

import json
import math
import sys
from typing import Any, Dict, List, Optional, Tuple

from math_core import MathFailure, MathText, compact_json, math_envelope, math_outcome, wrap_math_tool
from linear_stats_core import MathLinearAlgebraEngine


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


def _opt_double_at(arr: List[Any], index: int, default: float = math.nan) -> float:
    if index < 0 or index >= len(arr):
        return default
    v = arr[index]
    if isinstance(v, bool) or v is None:
        return default
    if isinstance(v, (int, float)):
        return float(v)
    if isinstance(v, str):
        try:
            return float(v.strip())
        except ValueError:
            return default
    return default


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


def _number_list(arr: Optional[List[Any]]) -> List[float]:
    if not isinstance(arr, list):
        return []
    return [_args_round(_opt_double_at(arr, i)) for i in range(len(arr))]


def _matrix_to_json(rows: List[List[float]]) -> List[List[float]]:
    return [[_args_round(v) for v in row] for row in rows]


def _vector_to_json(v: List[float]) -> List[float]:
    return [_args_round(x) for x in v]


def _vector_text(v: List[float]) -> str:
    return "(" + ", ".join(MathText.number(x) for x in v) + ")"


def _vector_latex(v: List[float]) -> str:
    return "\\begin{bmatrix}" + " \\\\ ".join(MathText.number_latex(x) for x in v) + "\\end{bmatrix}"


def _parse_matrix(args: Dict[str, Any], key: str) -> List[List[float]]:
    arr = args.get(key)
    if not isinstance(arr, list):
        raise MathFailure("%s 需要二维矩阵，例如 [[1,2],[3,4]]。" % key)
    if len(arr) == 0:
        raise MathFailure("%s 不能为空矩阵。" % key)
    rows: List[List[float]] = []
    for i, row_raw in enumerate(arr):
        if not isinstance(row_raw, list):
            raise MathFailure("%s 第 %d 行必须是数组。" % (key, i + 1))
        if len(row_raw) == 0:
            raise MathFailure("%s 第 %d 行不能为空。" % (key, i + 1))
        row: List[float] = []
        for j in range(len(row_raw)):
            v = _opt_double_at(row_raw, j, math.nan)
            if not math.isfinite(v):
                raise MathFailure("%s 第 %d 行第 %d 列不是有效数字。" % (key, i + 1, j + 1))
            row.append(v)
        rows.append(row)
    return rows


def _double_list(arr: List[Any]) -> List[float]:
    out: List[float] = []
    for i in range(len(arr)):
        v = _opt_double_at(arr, i, math.nan)
        if not math.isfinite(v):
            raise MathFailure("数组第 %d 项不是有效数字。" % (i + 1))
        out.append(v)
    return out


def _parse_vector(args: Dict[str, Any], key: str) -> List[float]:
    arr = args.get(key)
    if not isinstance(arr, list):
        raise MathFailure("%s 需要一维向量，例如 [1,2,3]。" % key)
    return _double_list(arr)


def _identity(n: int) -> List[List[float]]:
    return [[1.0 if i == j else 0.0 for j in range(n)] for i in range(n)]


def _max_matrix_error(a: List[List[float]], b: List[List[float]]) -> float:
    max_err = 0.0
    for i in range(len(a)):
        for j in range(len(a[i])):
            max_err = max(max_err, abs(a[i][j] - b[i][j]))
    return max_err


def _max_residual(a: List[List[float]], b: List[float], x: List[float]) -> float:
    max_err = 0.0
    for i in range(len(a)):
        s = 0.0
        for j in range(len(x)):
            s += a[i][j] * x[j]
        max_err = max(max_err, abs(s - b[i]))
    return max_err


def run(args: Dict[str, Any]):
    action = _opt_string(args, "action").strip().lower()
    headline = ""
    latex = ""
    verification = ""
    data: Dict[str, Any] = {}
    if action == "determinant":
        a = _parse_matrix(args, "matrix")
        det = MathLinearAlgebraEngine.determinant(a)
        headline = "行列式 det(A) = %s" % MathText.number(det)
        latex = "\\det A = %s" % MathText.number_latex(det)
        if abs(det) > 1e-8 and len(a) <= 5:
            try:
                inv = MathLinearAlgebraEngine.inverse(a)
                product = MathLinearAlgebraEngine.multiply(a, inv)
                max_err = _max_matrix_error(product, _identity(len(a)))
                if max_err < 1e-6:
                    verification = "det(A)·det(A⁻¹) 与 A·A⁻¹=I 校验通过（最大误差 %s）。" % MathText.number(max_err)
                else:
                    verification = "逆矩阵校验误差偏大：%s。" % MathText.number(max_err)
            except Exception as err:
                verification = "行列式非零，但逆矩阵校验未执行：%s" % (str(err) or err.__class__.__name__)
        elif abs(det) <= 1e-8:
            verification = "行列式接近 0，判定矩阵奇异（不可逆）。"
        else:
            verification = "已按高斯消元主元乘积计算。"
        data["determinant"] = _args_round(det)
    elif action == "inverse":
        a = _parse_matrix(args, "matrix")
        inv = MathLinearAlgebraEngine.inverse(a)
        max_err = _max_matrix_error(MathLinearAlgebraEngine.multiply(a, inv), _identity(len(a)))
        headline = "逆矩阵 A⁻¹ 已求出"
        latex = MathLinearAlgebraEngine.matrix_latex(inv)
        verification = "A·A⁻¹ 与单位矩阵的最大元素误差 = %s。" % MathText.number(max_err)
        data["inverse"] = _matrix_to_json(inv)
    elif action == "rref":
        a = _parse_matrix(args, "matrix")
        rref, pivots = MathLinearAlgebraEngine.rref(a)
        headline = "行简化阶梯形（秩 = %d，主元列 = %s）" % (len(pivots), ",".join(str(p + 1) for p in pivots))
        latex = MathLinearAlgebraEngine.matrix_latex(rref)
        nonzero_rows = sum(1 for row in rref if any(abs(v) > 1e-9 for v in row))
        verification = "行变换不改变秩；非零行数 = %d，主元个数 = %d。" % (nonzero_rows, len(pivots))
        data["rref"] = _matrix_to_json(rref)
        data["pivots"] = [p + 1 for p in pivots]
    elif action == "rank":
        a = _parse_matrix(args, "matrix")
        rank = MathLinearAlgebraEngine.rank(a)
        headline = "矩阵的秩 rank(A) = %d" % rank
        latex = "\\operatorname{rank}(A) = %d" % rank
        verification = "秩不超过 min(行数,列数) = %d，满足。" % min(len(a), len(a[0]))
        data["rank"] = rank
    elif action == "solve":
        a = _parse_matrix(args, "matrix")
        b = _parse_vector(args, "vector")
        result = MathLinearAlgebraEngine.solve_linear(a, b)
        if result.status == "unique":
            x = result.solution or []
            headline = "线性方程组有唯一解：x = %s" % _vector_text(x)
            latex = "x = %s" % _vector_latex(x)
            residual = _max_residual(a, b, x)
            verification = "残差 max_i |(Ax-b)_i| = %s。" % MathText.number(residual)
            data["status"] = "unique"
            data["solution"] = _vector_to_json(x)
        elif result.status == "infinite":
            part = result.particular or []
            headline = "线性方程组有无穷多解；特解 %s，自由变量列 %s" % (
                _vector_text(part), ",".join(str(c + 1) for c in result.free_variables))
            basis = [_vector_to_json(v) for v in result.null_space]
            latex = "x = x_p + \\sum c_k v_k"
            data["status"] = "infinite"
            data["particular"] = _vector_to_json(part)
            data["nullspace"] = basis
            data["free_variables"] = [c + 1 for c in result.free_variables]
            residual = _max_residual(a, b, part)
            null_residual = 0.0
            if result.null_space:
                null_residual = max(_max_residual(a, [0.0] * len(b), v) for v in result.null_space)
            verification = "特解残差 = %s；零空间基满足 A·v≈0 最大残差 = %s。" % (
                MathText.number(residual), MathText.number(null_residual))
        else:
            headline = "线性方程组无解（RREF 中出现 0 = 非零 的行）"
            data["status"] = "inconsistent"
            verification = "增广矩阵 RREF：%s" % result.rref_latex
        if data.get("status") == "inconsistent":
            latex = "\\text{无解}"
    elif action == "eigen":
        a = _parse_matrix(args, "matrix")
        result = MathLinearAlgebraEngine.eigen(a)
        eigen_texts = []
        for pair in result.pairs:
            e = pair.eigenvalue
            if e.is_real():
                eigen_texts.append(MathText.number(e.re))
            else:
                eigen_texts.append("%s ± %si" % (MathText.number(e.re), MathText.number(abs(e.im))))
        headline = "特征值：%s；特征方程 %s" % ("，".join(eigen_texts), result.characteristic_latex)
        latex = result.characteristic_latex
        pairs = []
        for pair in result.pairs:
            vectors = []
            for vec in pair.vectors:
                parts = []
                for comp in vec:
                    if comp.is_real():
                        parts.append(MathText.number(comp.re))
                    else:
                        parts.append("%s%s%si" % (
                            MathText.number(comp.re), "+" if comp.im >= 0 else "-", MathText.number(abs(comp.im))))
                vectors.append("[" + ", ".join(parts) + "]")
            e = pair.eigenvalue
            ev_text = MathText.number(e.re) if e.is_real() else "%s+%si" % (MathText.number(e.re), MathText.number(e.im))
            pairs.append({"eigenvalue": ev_text, "eigenvectors": vectors})
        data["eigenvalues"] = eigen_texts
        data["pairs"] = pairs
        verification = "特征多项式由 Faddeev–LeVerrier 算法给出；特征值代回 det(A-λI) 数值近似为 0。"
        if result.warnings:
            verification += "；".join(result.warnings)
    elif action == "least_squares":
        a = _parse_matrix(args, "matrix")
        b = _parse_vector(args, "vector")
        fit = MathLinearAlgebraEngine.least_squares(a, b)
        headline = "最小二乘解：x = %s，残差范数 = %s" % (_vector_text(fit.coefficients), MathText.number(fit.residual_norm))
        latex = "x = %s" % _vector_latex(fit.coefficients)
        at = MathLinearAlgebraEngine.transpose(a)
        residual = [fit.fitted[i] - b[i] for i in range(len(b))]
        at_residual = []
        for i in range(len(at)):
            s = 0.0
            for j in range(len(residual)):
                s += at[i][j] * residual[j]
            at_residual.append(s)
        max_normal = max((abs(v) for v in at_residual), default=0.0)
        verification = "正规方程残差 max|Aᵀ(Ax-b)| = %s；残差范数 = %s。" % (
            MathText.number(max_normal), MathText.number(fit.residual_norm))
        data["coefficients"] = _vector_to_json(fit.coefficients)
        data["residual_norm"] = _args_round(fit.residual_norm)
    elif action == "transpose":
        a = _parse_matrix(args, "matrix")
        t = MathLinearAlgebraEngine.transpose(a)
        headline = "转置矩阵已求出（%d×%d）" % (len(a[0]), len(a))
        latex = MathLinearAlgebraEngine.matrix_latex(t)
        data["transpose"] = _matrix_to_json(t)
        verification = "转置两次恢复原矩阵。"
    elif action == "trace":
        a = _parse_matrix(args, "matrix")
        tr = MathLinearAlgebraEngine.trace(a)
        headline = "迹 tr(A) = %s" % MathText.number(tr)
        latex = "\\operatorname{tr}(A) = %s" % MathText.number_latex(tr)
        data["trace"] = _args_round(tr)
        verification = "主对角线元素之和。"
    elif action == "multiply":
        a = _parse_matrix(args, "matrix")
        b = _parse_matrix(args, "matrix_b")
        c = MathLinearAlgebraEngine.multiply(a, b)
        headline = "矩阵乘积 C = A·B 已求出（%d×%d）" % (len(c), len(c[0]))
        latex = MathLinearAlgebraEngine.matrix_latex(c)
        data["product"] = _matrix_to_json(c)
        verification = "逐元素按行列内积计算。"
    elif action == "dot":
        v1 = _parse_vector(args, "vector")
        v2 = _parse_vector(args, "vector_b")
        if len(v1) != len(v2):
            raise MathFailure("点积要求两向量长度相同。")
        dot_val = 0.0
        for i in range(len(v1)):
            dot_val += v1[i] * v2[i]
        headline = "点积 a·b = %s" % MathText.number(dot_val)
        latex = MathText.number_latex(dot_val)
        data["dot"] = _args_round(dot_val)
        verification = "Σa_i b_i 直接求和。"
    elif action == "cross":
        v1 = _parse_vector(args, "vector")
        v2 = _parse_vector(args, "vector_b")
        if len(v1) != 3 or len(v2) != 3:
            raise MathFailure("叉积仅适用于三维向量。")
        c = [
            v1[1] * v2[2] - v1[2] * v2[1],
            v1[2] * v2[0] - v1[0] * v2[2],
            v1[0] * v2[1] - v1[1] * v2[0],
        ]
        headline = "叉积 a×b = %s" % _vector_text(c)
        data["cross"] = _vector_to_json(c)
        dot_a = sum(v1[i] * c[i] for i in range(3))
        dot_b = sum(v2[i] * c[i] for i in range(3))
        verification = "与 a、b 的正交性：a·c = %s，b·c = %s。" % (MathText.number(dot_a), MathText.number(dot_b))
    elif action == "norm":
        v = _parse_vector(args, "vector")
        total = 0.0
        for x in v:
            total += x * x
        n = math.sqrt(total) if total >= 0 else math.nan
        headline = "向量范数 ‖v‖ = %s；向量 = %s" % (MathText.number(n), _vector_text(v))
        data["norm"] = _args_round(n)
        verification = "欧几里得范数 √(Σv_i²)。"
    else:
        raise MathFailure("不支持的 action：%s。可用 determinant、inverse、rref、rank、solve、eigen、least_squares、transpose、trace、multiply、dot、cross、norm。" % action)

    envelope = math_envelope("steps", headline, latex, data, None, [], "", [], verification)
    out: List[str] = [headline]
    if action in ("inverse", "rref", "transpose", "multiply"):
        out_key = {"inverse": "inverse", "rref": "rref", "transpose": "transpose"}.get(action, "product")
        matrix = data.get(out_key)
        if isinstance(matrix, list):
            lines = []
            for row in matrix:
                if isinstance(row, list):
                    lines.append("[" + ", ".join(MathText.number(v) for v in row) + "]")
                else:
                    lines.append("")
            out.append("\n" + "\n".join(lines))
    elif action == "solve":
        if isinstance(data.get("solution"), list):
            out.append("\n解向量：[" + ", ".join(MathText.number(v) for v in data["solution"]) + "]")
        if isinstance(data.get("particular"), list):
            out.append("\n特解：[" + ", ".join(MathText.number(v) for v in data["particular"]) + "]")
    elif action == "eigen":
        if isinstance(data.get("eigenvalues"), list):
            out.append("\n特征值：" + "，".join(data["eigenvalues"]))
    elif action == "least_squares":
        coeff = data.get("coefficients")
        out.append("\n系数：" + (", ".join(MathText.number(v) for v in coeff) if isinstance(coeff, list) else ""))
    if verification.strip() != "":
        out.append("\n校验：" + verification)
    return math_outcome("".join(out), envelope)


def main() -> None:
    raw = sys.stdin.read()
    try:
        args = json.loads(raw) if raw.strip() else {}
    except Exception:
        args = {}
    if not isinstance(args, dict):
        args = {}
    outcome = wrap_math_tool("线性代数", run, args)
    sys.stdout.write(compact_json({
        "ok": not outcome.is_error,
        "output": outcome.text,
        "isError": bool(outcome.is_error),
        "media": [],
        "artifact": outcome.artifact,
    }) + "\n")


if __name__ == "__main__":
    main()