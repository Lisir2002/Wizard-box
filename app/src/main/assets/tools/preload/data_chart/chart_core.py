# -*- coding: utf-8 -*-
"""MathPlotChart.kt 的 MathChartEngine 完整移植（Python 3 标准库）。"""
from __future__ import annotations

import math
from dataclasses import dataclass, field
from typing import List, Optional, Sequence

from math_core import MathFailure, MathText
from linear_stats_core import MathStatsEngine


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