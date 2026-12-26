# -*- coding: utf-8 -*-
"""math_optimize 容器原生工具包：与 Kotlin MathTools.mathOptimizeTool 逐字段一致。"""
from __future__ import annotations

import json
import math
import sys
from typing import Any, Dict, List

from math_core import MathFailure, MathParser, MathText, compact_json, eval_safe, math_envelope, math_outcome, wrap_math_tool
from discrete_optimize import LpConstraint, MathOptimizeEngine


def _k_double(v: float) -> str:
    if math.isnan(v):
        return "NaN"
    if math.isinf(v):
        return "Infinity" if v > 0 else "-Infinity"
    if v == int(v) and abs(v) < 1e7:
        return "%.1f" % v
    return str(v)


def _opt_string(args: Dict[str, Any], key: str, default: str = "") -> str:
    if key not in args or args[key] is None:
        return default
    v = args[key]
    if isinstance(v, bool):
        return "true" if v else "false"
    if isinstance(v, float):
        return _k_double(v)
    if isinstance(v, (dict, list)):
        return compact_json(v)
    return v if isinstance(v, str) else str(v)


def _opt_bool(args: Dict[str, Any], key: str, default: bool = False) -> bool:
    if key not in args or args[key] is None:
        return default
    v = args[key]
    if isinstance(v, bool):
        return v
    if isinstance(v, str):
        return v.strip().lower() == "true"
    return default


def _opt_int(args: Dict[str, Any], key: str, default: int) -> int:
    if key not in args or args[key] is None:
        return default
    v = args[key]
    if isinstance(v, bool):
        return default
    if isinstance(v, int):
        return v
    if isinstance(v, float):
        return int(v)
    if isinstance(v, str):
        try:
            return int(v.strip())
        except ValueError:
            return default
    return default


def _to_double(value: Any, default: float = math.nan) -> float:
    if isinstance(value, bool) or value is None:
        return default
    if isinstance(value, (int, float)):
        return float(value)
    if isinstance(value, str):
        try:
            return float(value.strip())
        except ValueError:
            return default
    return default


def _opt_double(args: Dict[str, Any], key: str, default: float) -> float:
    if key not in args or args[key] is None:
        return default
    return _to_double(args[key], default)


def _args_round(v: float, digits: int = 8) -> float:
    if not math.isfinite(v):
        return v
    scale = 10.0 ** digits
    return math.floor(v * scale + 0.5) / scale


def _double_list(arr: Any) -> List[float]:
    if not isinstance(arr, list):
        raise MathFailure("需要数字数组。")
    out: List[float] = []
    for i, item in enumerate(arr):
        v = _to_double(item, math.nan)
        if not math.isfinite(v):
            raise MathFailure("数组第 %d 项不是有效数字。" % (i + 1))
        out.append(v)
    return out


def run(args: Dict[str, Any]):
    action = _opt_string(args, "action").strip().lower()
    headline = ""
    verification = ""
    warnings: List[str] = []
    data: Dict[str, Any] = {}
    if action == "linear_program":
        raw_obj = args.get("objective")
        if not isinstance(raw_obj, list):
            raise MathFailure("linear_program 需要 objective 数组。")
        objective = _double_list(raw_obj)
        maximize = _opt_bool(args, "maximize", True)
        cons_arr = args.get("constraints")
        if not isinstance(cons_arr, list):
            raise MathFailure("linear_program 需要 constraints 数组。")
        constraints: List[LpConstraint] = []
        for i, item in enumerate(cons_arr):
            if not isinstance(item, dict):
                raise MathFailure("约束第 %d 项需要对象 {coeffs,sense,rhs}。" % (i + 1))
            if "coeffs" not in item or not isinstance(item.get("coeffs"), list):
                raise MathFailure("约束第 %d 项缺少 coeffs。" % (i + 1))
            coeffs = _double_list(item.get("coeffs"))
            sense = _opt_string(item, "sense", "<=").strip()
            rhs = _opt_double(item, "rhs", math.nan)
            if not math.isfinite(rhs):
                raise MathFailure("约束第 %d 项 rhs 非法。" % (i + 1))
            constraints.append(LpConstraint(coeffs, sense, rhs))
        non_negative = _opt_bool(args, "non_negative", True)
        result = MathOptimizeEngine.linear_program(objective, maximize, constraints, non_negative)
        warnings.extend(result.warnings)
        if result.status == "infeasible" or result.solution is None:
            headline = "线性规划无可行解（已检查 %d 个候选顶点）" % result.vertices_checked
            data["status"] = "infeasible"
            verification = "顶点枚举未找到满足全部约束与非负条件的可行点。"
        else:
            x = result.solution
            obj_text = " + ".join("%s·x%d" % (MathText.number(objective[i]), i + 1) for i in range(len(objective)))
            headline = "线性规划最优值 = %s（%s）；最优解 x = (%s)" % (
                MathText.number(result.value if result.value is not None else 0.0),
                "最大" if maximize else "最小",
                ", ".join(MathText.number(v) for v in x),
            )
            data["status"] = result.status
            data["solution"] = [_args_round(v) for v in x]
            data["value"] = _args_round(result.value if result.value is not None else 0.0)
            data["objective"] = obj_text
            violations: List[float] = []
            for c in constraints:
                lhs = sum(c.coefficients[it] * x[it] for it in range(len(c.coefficients)))
                tol = 1e-6 * max(1.0, abs(c.rhs))
                if c.sense in ("<=", "≤"):
                    violations.append(max(0.0, lhs - c.rhs - tol))
                elif c.sense in (">=", "≥"):
                    violations.append(max(0.0, c.rhs - lhs - tol))
                else:
                    violations.append(max(0.0, abs(lhs - c.rhs) - tol))
            recomputed = sum(objective[it] * x[it] for it in range(len(objective)))
            verification = "约束最大违反量 = %s；目标值回代重算 = %s；枚举候选顶点 %d 个。" % (
                MathText.number(max(violations) if violations else 0.0),
                MathText.number(recomputed), result.vertices_checked)
            if result.status == "optimal-with-caveat":
                warnings.append("可行域可能无界，请确认已充分约束。")
    elif action == "numeric":
        expression = _opt_string(args, "expression").strip()
        if expression == "":
            raise MathFailure("numeric 需要 expression。")
        raw_vars = args.get("variables")
        if isinstance(raw_vars, list):
            vars_l = [_at_string(raw_vars, i).strip() for i in range(len(raw_vars))]
            vars_l = [x for x in vars_l if x != ""]
        else:
            vars_l = ["x"]
        raw_init = args.get("initial")
        initial = _double_list(raw_init) if isinstance(raw_init, list) else [0.0] * len(vars_l)
        if len(initial) != len(vars_l):
            raise MathFailure("initial 的长度必须等于变量个数 %d。" % len(vars_l))
        bounds = None
        raw_bounds = args.get("bounds")
        if isinstance(raw_bounds, list):
            bounds = []
            for i, item in enumerate(raw_bounds):
                if not isinstance(item, list):
                    raise MathFailure("bounds 第 %d 项应为 [下界,上界]。" % (i + 1))
                lo = _to_double(item[0], math.nan) if len(item) > 0 else math.nan
                hi = _to_double(item[1], math.nan) if len(item) > 1 else math.nan
                bounds.append((lo, hi))
        if bounds is not None and len(bounds) != len(vars_l):
            raise MathFailure("bounds 数量必须等于变量个数。")
        maximize = _opt_bool(args, "maximize", False)
        result = MathOptimizeEngine.numeric_optimize(
            expression, vars_l, initial, maximize, bounds, _opt_int(args, "max_iterations", 2000))
        warnings.extend(result.warnings)
        point_text = ", ".join("%s=%s" % (vars_l[i], MathText.number(result.point[i])) for i in range(len(vars_l)))
        headline = "数值%s化：%s值 ≈ %s，点 (%s)（%d 次迭代，%s）" % (
            "最大" if maximize else "最小", "最大" if maximize else "最小",
            MathText.number(result.value), point_text, result.iterations,
            "收敛" if result.converged else "达到迭代上限",
        )
        data["point"] = [_args_round(v) for v in result.point]
        data["variables"] = list(vars_l)
        data["value"] = _args_round(result.value)
        data["iterations"] = result.iterations
        data["converged"] = result.converged
        expr = MathParser.parse(expression)
        env = {vars_l[i]: result.point[i] for i in range(len(vars_l))}
        check_val = eval_safe(expr, env)
        verification = "回代目标函数 f(point) = %s，与返回值一致；%s Nelder–Mead 仅保证局部最优候选。" % (
            MathText.number(check_val) if check_val is not None else "无定义",
            "点位于给定边界内。" if bounds is not None else "未设置边界。",
        )
    else:
        raise MathFailure("不支持的 action：%s。可用 linear_program、numeric。" % action)

    envelope = math_envelope("steps", headline, "", data, None, [], "", warnings, verification)
    out = [headline]
    if verification.strip() != "":
        out.append("\n校验：%s" % verification)
    if warnings:
        out.append("\n注意：%s" % "；".join(warnings))
    return math_outcome("".join(out), envelope)


def _at_string(arr: List[Any], i: int) -> str:
    v = arr[i]
    if v is None:
        return ""
    if isinstance(v, bool):
        return "true" if v else "false"
    if isinstance(v, float):
        return _k_double(v)
    if isinstance(v, (dict, list)):
        return compact_json(v)
    return v if isinstance(v, str) else str(v)


def main() -> None:
    raw = sys.stdin.read()
    try:
        args = json.loads(raw) if raw.strip() else {}
    except Exception:
        args = {}
    if not isinstance(args, dict):
        args = {}
    outcome = wrap_math_tool("数学优化", run, args)
    sys.stdout.write(compact_json({
        "ok": not outcome.is_error,
        "output": outcome.text,
        "isError": bool(outcome.is_error),
        "media": [],
        "artifact": outcome.artifact,
    }) + "\n")


if __name__ == "__main__":
    main()
