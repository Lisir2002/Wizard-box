# -*- coding: utf-8 -*-
"""math_stats 容器原生工具包：与 Kotlin MathTools.mathStatsTool 逐字段一致。"""
from __future__ import annotations

import json
import math
import sys
from typing import Any, Dict, List, Optional

from math_core import MathFailure, MathStep, MathText, compact_json, math_envelope, math_outcome, wrap_math_tool
from linear_stats_core import MathStatsEngine, _java_double_to_int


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


def _opt_double(args: Dict[str, Any], key: str, default: float) -> float:
    if key not in args or args[key] is None:
        return default
    return _opt_double_value(args[key], default)


def _opt_int(args: Dict[str, Any], key: str, default: int) -> int:
    if key not in args or args[key] is None:
        return default
    v = args[key]
    if isinstance(v, bool):
        return default
    if isinstance(v, int):
        return v
    if isinstance(v, float):
        if not math.isfinite(v):
            return default
        return _java_double_to_int(v)
    if isinstance(v, str):
        s = v.strip()
        try:
            return int(s)
        except ValueError:
            try:
                return _java_double_to_int(float(s))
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


def _parse_data_array(args: Dict[str, Any], key: str) -> List[float]:
    arr = args.get(key)
    if not isinstance(arr, list):
        raise MathFailure("%s 需要数字数组，例如 [1.2, 3.4, 5.6]。" % key)
    data = _double_list(arr)
    if len(data) == 0:
        raise MathFailure("%s 不能为空数组。" % key)
    return data


def _json_object_double_map(raw: Any) -> Dict[str, float]:
    if not isinstance(raw, dict):
        return {}
    out: Dict[str, float] = {}
    for k, v in raw.items():
        d = _opt_double_value(v, math.nan)
        if math.isfinite(d):
            out[str(k)] = d
    return out


def _quantile_sorted(sorted_data: List[float], q: float) -> float:
    if len(sorted_data) == 0:
        raise MathFailure("数据不能为空。")
    if q < 0.0 or q > 1.0:
        raise MathFailure("分位数 q 必须在 [0,1]。")
    pos = (len(sorted_data) - 1) * q
    lo = _java_double_to_int(math.floor(pos)) if not math.isnan(pos) else 0
    hi = _java_double_to_int(math.ceil(pos)) if not math.isnan(pos) else 0
    if lo == hi:
        return sorted_data[lo]
    frac = pos - lo
    return sorted_data[lo] * (1.0 - frac) + sorted_data[hi] * frac


def run(args: Dict[str, Any]):
    action = _opt_string(args, "action").strip().lower()
    headline = ""
    latex = ""
    verification = ""
    warnings: List[str] = []
    data: Dict[str, Any] = {}
    if action == "describe":
        d = _parse_data_array(args, "data")
        s = MathStatsEngine.describe(d)
        std_text = MathText.number(s.std_sample) if s.std_sample is not None else "—"
        std_latex = MathText.number_latex(s.std_sample) if s.std_sample is not None else "\\text{—"
        headline = "样本量 n=%d，均值 %s，中位数 %s，标准差 %s，极差 %s" % (
            s.count, MathText.number(s.mean), MathText.number(s.median), std_text, MathText.number(s.maximum - s.minimum))
        latex = "\\bar{x}=%s,\\quad s=%s" % (MathText.number_latex(s.mean), std_latex)
        verification = "Σx = %s = mean×n = %s；Q1=%s，Q3=%s，IQR=%s。" % (
            MathText.number(s.sum), MathText.number(s.mean * s.count),
            MathText.number(s.q1), MathText.number(s.q3), MathText.number(s.iqr))
        data["count"] = s.count
        data["sum"] = _args_round(s.sum)
        data["mean"] = _args_round(s.mean)
        data["median"] = _args_round(s.median)
        data["min"] = s.minimum
        data["max"] = s.maximum
        if s.variance_sample is not None:
            data["variance_sample"] = _args_round(s.variance_sample)
        data["variance_population"] = _args_round(s.variance_population)
        if s.std_sample is not None:
            data["std_sample"] = _args_round(s.std_sample)
        data["std_population"] = _args_round(s.std_population)
        data["q1"] = _args_round(s.q1)
        data["q3"] = _args_round(s.q3)
        data["iqr"] = _args_round(s.iqr)
    elif action == "quantile":
        d = sorted(_parse_data_array(args, "data"))
        q = _opt_double(args, "q", 0.5)
        value = _quantile_sorted(d, q)
        headline = "%s 分位数 = %s" % (_java_double_str(q), MathText.number(value))
        data["quantile"] = q
        data["value"] = _args_round(value)
        verification = "位于排序后第 %s 个插值位置（0 起始），共 %d 个数据。" % (_java_double_str(q * (len(d) - 1)), len(d))
    elif action == "distribution":
        name = _opt_string(args, "distribution").strip().lower()
        if name == "":
            raise MathFailure("distribution 需要 distribution 名称。")
        raw_params = args.get("dist_params")
        if not isinstance(raw_params, dict):
            raw_params = args.get("params")
        params = _json_object_double_map(raw_params)
        mode = _opt_string(args, "mode", "cdf").strip().lower()
        if mode in ("pdf", "pmf", "density"):
            x = _opt_double(args, "x", math.nan)
            if not math.isfinite(x):
                raise MathFailure("pdf 需要 x。")
            value = MathStatsEngine.distribution_pdf(name, params, x)
            what = "密度/概率质量 f(%s)" % _java_double_str(x)
            data["x"] = x
        elif mode == "cdf":
            x = _opt_double(args, "x", math.nan)
            if not math.isfinite(x):
                raise MathFailure("cdf 需要 x。")
            value = MathStatsEngine.distribution_cdf(name, params, x)
            what = "累积概率 F(%s)" % _java_double_str(x)
            data["x"] = x
        elif mode == "quantile":
            p = _opt_double(args, "p", math.nan)
            if not math.isfinite(p):
                raise MathFailure("quantile 需要 p。")
            value = MathStatsEngine.distribution_quantile(name, params, p)
            what = "分位点 Q(%s)" % _java_double_str(p)
            data["p"] = p
        elif mode == "probability_between":
            lower = _opt_double(args, "lower", math.nan)
            upper = _opt_double(args, "upper", math.nan)
            if not math.isfinite(lower) or not math.isfinite(upper):
                raise MathFailure("probability_between 需要 lower 与 upper。")
            if upper < lower:
                raise MathFailure("upper 必须不小于 lower。")
            lo = MathStatsEngine.distribution_cdf(name, params, lower)
            hi = MathStatsEngine.distribution_cdf(name, params, upper)
            value = max(0.0, min(1.0, hi - lo))
            what = "概率 P(%s ≤ X ≤ %s)" % (_java_double_str(lower), _java_double_str(upper))
            data["lower"] = lower
            data["upper"] = upper
        else:
            raise MathFailure("不支持的 mode：%s。可用 pdf、cdf、quantile、probability_between。" % mode)
        if not math.isfinite(value):
            raise MathFailure("分布计算得到非有限值，请检查参数（如 sigma>0、df>0、0≤p≤1）。")
        headline = "%s 分布：%s = %s" % (name.upper(), what, MathText.number(value))
        data["distribution"] = name
        data["mode"] = mode
        data["value"] = _args_round(value, 10)
        if mode == "cdf":
            verification = "CDF 值应在 [0,1] 内：实际 %s，%s。" % (
                MathText.number(value), "满足" if 0.0 <= value <= 1.0 else "异常")
        elif mode == "pdf":
            verification = "非负性检查：f=%s，%s。" % (
                MathText.number(value), "满足" if value >= -1e-12 else "异常")
        elif mode == "quantile":
            cdf_back = MathStatsEngine.distribution_cdf(name, params, value)
            target_p = _opt_double(args, "p", math.nan)
            verification = "由分位点反算 CDF = %s（目标 p=%s），误差 %s。" % (
                MathText.number(cdf_back), _java_double_str(target_p), MathText.number(abs(cdf_back - target_p)))
        else:
            verification = "概率值应在 [0,1] 内：实际 %s。" % MathText.number(value)
        latex = "%s\\text{ 分布},\\ %s = %s" % (name, mode, MathText.number_latex(value))
    elif action == "interval":
        d = _parse_data_array(args, "data")
        confidence = _opt_double(args, "confidence", 0.95)
        sigma: Optional[float] = None
        if "sigma" in args and args["sigma"] is not None:
            sigma = _opt_double(args, "sigma", math.nan)
        lo, hi = MathStatsEngine.confidence_interval(d, confidence, sigma)
        headline = "%s%% 置信区间：[%s, %s]" % (
            MathText.number(confidence * 100), MathText.number(lo), MathText.number(hi))
        latex = "\\left[%s,\\ %s\\right]" % (MathText.number_latex(lo), MathText.number_latex(hi))
        data["lower"] = _args_round(lo)
        data["upper"] = _args_round(hi)
        data["confidence"] = confidence
        data["margin"] = _args_round((hi - lo) / 2.0)
        mean = sum(d) / len(d)
        if sigma is not None:
            verification = "样本均值 %s 位于区间中点；已知 σ=%s，使用正态分位数。" % (
                MathText.number(mean), MathText.number(sigma))
        else:
            verification = "样本均值 %s 位于区间中点；使用样本标准差与 t 分布（df=%d）。" % (
                MathText.number(mean), len(d) - 1)
    elif action == "t_test":
        test = _opt_string(args, "test", "one_sample").strip().lower()
        d1 = _parse_data_array(args, "data")
        if test == "one_sample":
            result = MathStatsEngine.one_sample_t(d1, _opt_double(args, "mu", 0.0))
        elif test == "two_sample":
            result = MathStatsEngine.two_sample_t(d1, _parse_data_array(args, "data2"), False)
        elif test == "paired":
            result = MathStatsEngine.two_sample_t(d1, _parse_data_array(args, "data2"), True)
        else:
            raise MathFailure("test 需为 one_sample、two_sample 或 paired。")
        headline = "%s：t = %s，df = %s，p = %s；%s" % (
            result.test_name, MathText.number(result.statistic), MathText.number(result.degrees_of_freedom),
            MathText.number(result.p_value), result.conclusion)
        latex = "t=%s,\\quad df=%s,\\quad p=%s" % (
            MathText.number_latex(result.statistic), MathText.number_latex(result.degrees_of_freedom),
            MathText.number_latex(result.p_value))
        verification = "p 值由 t 分布双侧尾部概率计算：2(1-F_t(|t|,df))；p∈[0,1]，实际 p=%s。" % MathText.number(result.p_value)
        data["test"] = test
        data["statistic"] = _args_round(result.statistic)
        data["df"] = _args_round(result.degrees_of_freedom)
        data["p_value"] = _args_round(result.p_value, 10)
        data["conclusion"] = result.conclusion
        data["details"] = list(result.details)
    elif action == "correlation":
        x = _parse_data_array(args, "data")
        y = _parse_data_array(args, "data2")
        if len(x) != len(y):
            raise MathFailure("correlation 要求 data 与 data2 长度相同。")
        r, cov = MathStatsEngine.correlation(x, y)
        ab = abs(r)
        if 0.0 <= ab <= 0.3:
            strength = "弱"
        elif 0.3 <= ab <= 0.7:
            strength = "中等"
        else:
            strength = "强"
        headline = "Pearson 相关系数 r = %s（%s%s相关），样本协方差 = %s" % (
            MathText.number(r), "正" if r >= 0 else "负", strength, MathText.number(cov))
        latex = "r = %s" % MathText.number_latex(r)
        verification = "|r| ≤ 1 检查：|r|=%s；协方差用 n-1 分母。" % MathText.number(abs(r))
        data["r"] = _args_round(r, 10)
        data["covariance"] = _args_round(cov)
        data["n"] = len(x)
    elif action == "regression":
        x = _parse_data_array(args, "data")
        y = _parse_data_array(args, "data2")
        if len(x) != len(y):
            raise MathFailure("regression 要求 data(x) 与 data2(y) 长度相同。")
        degree = _opt_int(args, "degree", 1)
        fit = MathStatsEngine.regression(x, y, degree)
        parts = []
        for i, c in enumerate(fit.coefficients):
            if i == 0:
                parts.append(MathText.number(c))
            elif i == 1:
                parts.append("%sx" % MathText.number(c))
            else:
                parts.append("%sx^%d" % (MathText.number(c), i))
        poly_text = " + ".join(parts).replace("+ -", "- ")
        headline = "%d 次多项式回归：y ≈ %s；R² = %s，RMSE = %s" % (
            degree, poly_text, MathText.number(fit.r_squared), MathText.number(fit.rmse))
        latex = poly_text
        verification = "R² = 1 - SSE/SST = %s；残差均方根 RMSE = %s（样本 n=%d）。" % (
            MathText.number(fit.r_squared), MathText.number(fit.rmse), len(x))
        data["coefficients"] = [_args_round(c, 10) for c in fit.coefficients]
        data["r_squared"] = _args_round(fit.r_squared, 10)
        data["rmse"] = _args_round(fit.rmse)
        data["polynomial"] = poly_text
        if degree >= len(x):
            warnings = ["样本点数不足以支持高阶回归，结果可能过拟合或奇异。"]
    else:
        raise MathFailure("不支持的 action：%s。可用 describe、quantile、distribution、interval、t_test、correlation、regression。" % action)

    steps: List[MathStep] = []
    if action == "t_test":
        details = data.get("details")
        if isinstance(details, list):
            steps = [MathStep("检验细节", str(d), "统计检验") for d in details]
    assumptions = "默认使用双侧检验/样本统计量；请结合数据来源判断显著性。" if action in ("interval", "t_test", "correlation", "regression") else ""
    envelope = math_envelope("steps", headline, latex, data, None, steps, assumptions, warnings, verification)
    out = [headline]
    if action == "t_test":
        details = data.get("details")
        if isinstance(details, list):
            out.append("\n" + "\n".join("· " + str(d) for d in details))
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
    outcome = wrap_math_tool("概率统计", run, args)
    sys.stdout.write(compact_json({
        "ok": not outcome.is_error,
        "output": outcome.text,
        "isError": bool(outcome.is_error),
        "media": [],
        "artifact": outcome.artifact,
    }) + "\n")


if __name__ == "__main__":
    main()