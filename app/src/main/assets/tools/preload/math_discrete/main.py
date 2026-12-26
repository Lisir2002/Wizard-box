# -*- coding: utf-8 -*-
"""math_discrete 容器原生工具包：与 Kotlin MathTools.mathDiscreteTool 逐字段一致。"""
from __future__ import annotations

import json
import math
import re
import sys
from typing import Any, Dict, List

from math_core import MathFailure, MathText, compact_json, math_envelope, math_outcome, wrap_math_tool
from discrete_optimize import GraphEdge, MathDiscreteEngine, _int_to_signed32, _int_to_signed64

_INT_RE = re.compile(r"^[+-]?\d+$")


def _k_bool(v: bool) -> str:
    return "true" if v else "false"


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


def _opt_double(args: Dict[str, Any], key: str, default: float) -> float:
    if key not in args or args[key] is None:
        return default
    v = args[key]
    if isinstance(v, bool):
        return default
    if isinstance(v, (int, float)):
        return float(v)
    if isinstance(v, str):
        try:
            return float(v.strip())
        except ValueError:
            return default
    return default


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


def _opt_string_at(arr: List[Any], index: int) -> str:
    if index < 0 or index >= len(arr):
        return ""
    v = arr[index]
    if v is None:
        return ""
    if isinstance(v, bool):
        return "true" if v else "false"
    if isinstance(v, float):
        return _k_double(v)
    if isinstance(v, (dict, list)):
        return compact_json(v)
    return v if isinstance(v, str) else str(v)


def _args_round(v: float, digits: int = 8) -> float:
    if not math.isfinite(v):
        return v
    scale = 10.0 ** digits
    return math.floor(v * scale + 0.5) / scale


def _parse_big_int(value: Any) -> int:
    if isinstance(value, bool):
        raise MathFailure("需要整数参数。")
    if isinstance(value, int):
        return value
    if isinstance(value, float):
        if not math.isfinite(value):
            raise MathFailure("需要整数参数。")
        return int(value)
    if isinstance(value, str):
        s = value.strip()
        if _INT_RE.match(s):
            return int(s)
        raise MathFailure("「%s」不是整数。" % value)
    raise MathFailure("需要整数参数。")


def _opt_big_int(args: Dict[str, Any], key: str):
    if key not in args or args[key] is None:
        return None
    return _parse_big_int(args[key])


def _bigint_with_opt_string(args: Dict[str, Any], key: str, missing: str) -> int:
    s = _opt_string(args, key).strip()
    if _INT_RE.match(s):
        return int(s)
    if key not in args or args[key] is None:
        raise MathFailure(missing)
    return _parse_big_int(args[key])


def run(args: Dict[str, Any]):
    action = _opt_string(args, "action").strip().lower()
    headline = ""
    latex = ""
    verification = ""
    kind = "value"
    data: Dict[str, Any] = {}
    if action == "gcd_lcm":
        raw = args.get("numbers")
        if not isinstance(raw, list):
            raise MathFailure("gcd_lcm 需要 numbers 数组。")
        nums = [_parse_big_int(x) for x in raw]
        if len(nums) < 2:
            raise MathFailure("gcd_lcm 至少需要 2 个整数。")
        g = nums[0]
        for v in nums[1:]:
            g = MathDiscreteEngine.gcd(g, v)
        l = abs(nums[0])
        for v in nums[1:]:
            l = abs(l) // MathDiscreteEngine.gcd(l, v) * abs(v)
        headline = "gcd(%s) = %s；lcm = %s" % (", ".join(str(x) for x in nums), g, l)
        data["gcd"] = str(g)
        data["lcm"] = str(l)
        verification = "gcd·lcm 关系校验：gcd 整除所有数且 lcm 为所有数倍数。"
    elif action == "factorize":
        n = _opt_big_int(args, "n")
        if n is None:
            raise MathFailure("factorize 需要 n。")
        factors = MathDiscreteEngine.factorize(n)
        text = " × ".join(str(p) if e == 1 else "%s^%d" % (p, e) for p, e in factors)
        headline = "%s = %s" % (n, text)
        latex = "%s = %s" % (n, text)
        product = 1
        for p, e in factors:
            for _ in range(e):
                product *= p
        verification = "质因数相乘回代与原数相等：%s。" % _k_bool(product == n)
        data["n"] = str(n)
        data["factors"] = [[str(p), e] for p, e in factors]
    elif action == "is_prime":
        n = _opt_big_int(args, "n")
        if n is None:
            raise MathFailure("is_prime 需要 n。")
        prime = MathDiscreteEngine.is_prime(n)
        headline = "%s %s" % (n, "是素数" if prime else "不是素数")
        data["prime"] = prime
        data["n"] = str(n)
        verification = "Miller–Rabin 60 轮概率素性检验（误判概率可忽略）" + ("；合数性检测为确定性。" if not prime else "。")
    elif action == "mod_inverse":
        a = _bigint_with_opt_string(args, "a", "mod_inverse 需要整数 a。")
        m = _bigint_with_opt_string(args, "modulus", "mod_inverse 需要整数 modulus。")
        inv = MathDiscreteEngine.mod_inverse(a, m)
        headline = "%s 在模 %s 下的逆元 = %s" % (a, m, inv)
        data["inverse"] = str(inv)
        data["a"] = str(a)
        data["modulus"] = str(m)
        verification = "a·inv mod m = %s（应为 1）。" % ((a % m * (inv % m)) % m)
    elif action == "mod_pow":
        a = _bigint_with_opt_string(args, "a", "mod_pow 需要底数 a。")
        e = _bigint_with_opt_string(args, "exponent", "mod_pow 需要指数 exponent。")
        m = _bigint_with_opt_string(args, "modulus", "mod_pow 需要模数 modulus。")
        value = MathDiscreteEngine.mod_pow(a, e, m)
        headline = "%s^%s mod %s = %s" % (a, e, m, value)
        data["value"] = str(value)
        verification = "快速幂（二进制平方乘）计算；结果已取模到 [0,m)。"
    elif action == "crt":
        arr = args.get("congruences")
        if not isinstance(arr, list):
            raise MathFailure("crt 需要 congruences: [[a1,m1],...]。")
        pairs = []
        for i, item in enumerate(arr):
            if not isinstance(item, list):
                raise MathFailure("第 %d 个同余式需要 [a,m]。" % (i + 1))
            pairs.append((_parse_big_int(item[0] if len(item) > 0 else None),
                          _parse_big_int(item[1] if len(item) > 1 else None)))
        result = MathDiscreteEngine.crt(pairs)
        if result is None:
            raise MathFailure("该同余方程组无解（模数不两两互素时可能冲突）。")
        x, m = result
        headline = "同余方程组解：x ≡ %s (mod %s)" % (x, m)
        data["x"] = str(x)
        data["modulus"] = str(m)
        ok = all((x - a) % mod == 0 for a, mod in pairs)
        verification = "所有同余式代回校验：%s。" % ("全部成立" if ok else "存在不成立项")
    elif action == "factorial":
        n_big = _opt_big_int(args, "n")
        if n_big is None:
            raise MathFailure("factorial 需要 n。")
        n = _int_to_signed32(n_big)
        f = MathDiscreteEngine.factorial_big(n)
        headline = "%s! = %s" % (n, f)
        if len(str(f)) > 600:
            kind = "value"
        data["value"] = str(f)
        data["digits"] = len(str(f))
        verification = "阶乘定义 1×2×…×n 精确计算（BigInteger，共 %d 位）。" % len(str(f))
    elif action == "combinations":
        n_big = _opt_big_int(args, "n")
        if n_big is None:
            raise MathFailure("combinations 需要 n。")
        k_big = _opt_big_int(args, "k")
        if k_big is None:
            raise MathFailure("combinations 需要 k。")
        n = _int_to_signed32(n_big)
        k = _int_to_signed32(k_big)
        kk = (_opt_string(args, "kind", "nCr")).strip().lower()
        value = MathDiscreteEngine.n_pr(n, k) if kk == "npr" else MathDiscreteEngine.n_cr(n, k)
        headline = ("P(%d,%d) = %s" if kk == "npr" else "C(%d,%d) = %s") % (n, k, value)
        data["value"] = str(value)
        data["n"] = n
        data["k"] = k
        data["kind"] = kk
        verification = "组合数/排列数用精确大整数递推计算。"
        latex = ("P(%d,%d) = %s" if kk == "npr" else "\\binom{%d}{%d} = %s") % (n, k, value)
    elif action == "binomial_row":
        n_big = _opt_big_int(args, "n")
        if n_big is None:
            raise MathFailure("binomial_row 需要 n。")
        n = _int_to_signed32(n_big)
        if n < 0 or n > 200:
            raise MathFailure("binomial_row 的 n 需在 0 到 200 之间。")
        row = [MathDiscreteEngine.n_cr(n, it) for it in range(0, n + 1)]
        headline = "第 %d 行二项式系数：%s" % (n, ", ".join(str(x) for x in row))
        latex = "(x+y)^%d = " % n + "".join(
            "" if (c == 1 and i != 0 and i != n) else str(c) for i, c in enumerate(row))
        data["row"] = [str(x) for x in row]
        verification = "首尾为 1，中间满足 C(n,k)=C(n-1,k-1)+C(n-1,k)；逐项精确计算。"
    elif action == "sequence":
        seq = _opt_string(args, "sequence", "fibonacci").strip().lower()
        n_big = _opt_big_int(args, "n")
        if n_big is None:
            raise MathFailure("sequence 需要 n。")
        n = _int_to_signed64(n_big)
        if n <= 0:
            raise MathFailure("sequence 的 n 必须为正整数（从第 1 项开始）。")
        if seq == "fibonacci":
            fn = MathDiscreteEngine.fibonacci(n)
            ssum = MathDiscreteEngine.fibonacci_sum(n)
            headline = "斐波那契 F(%d) = %s；前 %d 项和 S(%d) = %s" % (n, fn, n, n, ssum)
            latex = "F_{%d} = %s,\\quad S_{%d} = %s" % (n, fn, n, ssum)
            data["term"] = str(fn)
            data["sum"] = str(ssum)
            data["n"] = n
            verification = "快速倍增法；求和恒等式 ΣF_k = F(n+2)-1 校验：F(n+2)=%s。" % MathDiscreteEngine.fibonacci(n + 2)
        elif seq in ("arithmetic", "geometric"):
            first = _opt_double(args, "first", 1.0)
            num = _opt_double(args, "diff", 1.0) if seq == "arithmetic" else _opt_double(args, "ratio", 2.0)
            try:
                if seq == "arithmetic":
                    term = first + (n - 1) * num
                else:
                    term = first * math.pow(num, float(n - 1))
                if seq == "arithmetic":
                    ssum = n * (2 * first + (n - 1) * num) / 2.0
                elif abs(num - 1.0) < 1e-12:
                    ssum = first * n
                else:
                    ssum = first * (math.pow(num, float(n)) - 1.0) / (num - 1.0)
            except OverflowError:
                term = float("inf")
                ssum = float("inf")
            if seq == "arithmetic":
                headline = "等差数列第 %d 项 a_n = %s，前 %d 项和 S_n = %s" % (n, MathText.number(term), n, MathText.number(ssum))
            else:
                headline = "等比数列第 %d 项 a_n = %s，前 %d 项和 S_n = %s" % (n, MathText.number(term), n, MathText.number(ssum))
            data["term"] = _args_round(term)
            data["sum"] = _args_round(ssum)
            data["n"] = n
            if seq == "arithmetic":
                verification = "通项公式 a_n=a_1+(n-1)d；求和公式 S_n=n(2a_1+(n-1)d)/2 代入校验。"
            else:
                verification = "通项公式 a_n=a_1·r^(n-1)；求和公式 S_n=a_1(r^n-1)/(r-1)（r=1 时取 na_1）代入校验。"
        else:
            raise MathFailure("sequence 需为 fibonacci、arithmetic 或 geometric。")
    elif action == "truth_table":
        expression = _opt_string(args, "expression").strip()
        if expression == "":
            raise MathFailure("truth_table 需要 expression。")
        table = MathDiscreteEngine.truth_table(expression)
        rows_json = [{"assignment": {k: v for k, v in assign.items()}, "value": val} for assign, val in table.rows]
        data["variables"] = table.variables
        data["rows"] = rows_json
        data["tautology"] = table.is_tautology
        data["contradiction"] = table.is_contradiction
        if table.is_tautology:
            tail = "重言式（永真）"
        elif table.is_contradiction:
            tail = "矛盾式（永假）"
        else:
            tail = "可满足式（有真有假）"
        headline = "真值表：%s ⇒ 共 %d 行；%s" % (",".join(table.variables), len(table.rows), tail)
        kind = "table"
        verification = "逐行穷举 %d 个变量的全部 2^%d = %d 种赋值并递归求值。" % (
            len(table.variables), len(table.variables), len(table.rows))
    elif action == "sets":
        a = _opt_string(args, "set_a").strip()
        b = _opt_string(args, "set_b").strip()
        op = _opt_string(args, "set_op", "union").strip().lower()
        result = MathDiscreteEngine.set_operation(a, b, op)
        headline = "%s(%s, %s) = {%s}" % (op, a, b, ", ".join(result))
        data["result"] = result
        verification = "集合元素去重并按字典序排列。"
    elif action == "graph":
        graph_op = _opt_string(args, "graph_op", "summary").strip().lower()
        vertices_arr = args.get("vertices")
        vertices: List[str] = []
        if isinstance(vertices_arr, list):
            vertices = [_opt_string_at(vertices_arr, i).strip() for i in range(len(vertices_arr))]
            vertices = [x for x in vertices if x != ""]
        edges_arr = args.get("edges")
        if not isinstance(edges_arr, list):
            raise MathFailure("graph 需要 edges 数组。")
        edges: List[GraphEdge] = []
        for i, item in enumerate(edges_arr):
            if isinstance(item, list):
                if len(item) < 2:
                    raise MathFailure("edges 第 %d 项至少需要 [u,v]。" % (i + 1))
                w = _opt_double_at(item, 2, 1.0) if len(item) > 2 else 1.0
                edges.append(GraphEdge(_opt_string_at(item, 0), _opt_string_at(item, 1), w))
            elif isinstance(item, dict):
                u = _opt_string(item, "from", _opt_string(item, "u"))
                v = _opt_string(item, "to", _opt_string(item, "v"))
                w = _opt_double(item, "weight", 1.0)
                edges.append(GraphEdge(u, v, w))
            elif isinstance(item, str):
                parts = item.split(":")
                ends = [x.strip() for x in re.split(r"[-— ]", parts[0]) if x.strip() != ""]
                if len(ends) < 2:
                    raise MathFailure("边「%s」格式不正确，应为 \"A-B\" 或 \"A-B:权重\"。" % item)
                weight = 1.0
                if len(parts) > 1:
                    try:
                        weight = float(parts[1].strip())
                    except ValueError:
                        weight = 1.0
                edges.append(GraphEdge(ends[0], ends[1], weight))
            else:
                raise MathFailure("edges 第 %d 项格式不正确。" % (i + 1))
        if graph_op == "summary":
            summary = MathDiscreteEngine.graph_summary(vertices, edges)
            headline = "图：%d 个顶点，%d 条边；%s；%s" % (
                summary.vertex_count, summary.edge_count,
                "连通" if summary.is_connected else "不连通（%d 个连通分量）" % len(summary.components),
                "二分图" if summary.bipartite else "非二分图",
            )
            data["vertices"] = summary.vertex_count
            data["edges"] = summary.edge_count
            data["connected"] = summary.is_connected
            data["bipartite"] = summary.bipartite
            data["components"] = [list(c) for c in summary.components]
            data["degrees"] = {k: v for k, v in summary.degree_sequence}
            verification = "连通分量由 BFS/DFS 遍历；二分性由 2 染色冲突检测。"
        elif graph_op == "shortest_path":
            start = _opt_string(args, "start").strip()
            end = _opt_string(args, "end").strip()
            if start == "" or end == "":
                raise MathFailure("shortest_path 需要 start 与 end。")
            result = MathDiscreteEngine.shortest_path(vertices, edges, start, end, _opt_bool(args, "directed", False))
            if not result.path:
                headline = "从 %s 到 %s 不可达" % (start, end)
            else:
                headline = "从 %s 到 %s 的最短路：%s，距离 %s" % (
                    start, end, " → ".join(result.path), result.distance_text())
            data["path"] = list(result.path)
            data["distance"] = _args_round(result.distance) if math.isfinite(result.distance) else None
            if not result.path:
                verification = "Dijkstra 遍历完可达分量未到达终点。"
            else:
                verification = "路径首尾为起点/终点，相邻顶点均为图中边，权重和 = %s。" % result.distance_text()
        elif graph_op == "mst":
            total, selected = MathDiscreteEngine.minimum_spanning_tree(vertices, edges)
            headline = "最小生成树总权重 = %s；选边：%s" % (
                MathText.number(total),
                "，".join("%s-%s(%s)" % (e.u, e.v, MathText.number(e.weight)) for e in selected),
            )
            data["total_weight"] = _args_round(total)
            data["edges"] = [[e.u, e.v, e.weight] for e in selected]
            verification = "Kruskal 按权升序加边并查集判环；选中 %d 条边，总权重 = %s。" % (
                len(selected), MathText.number(total))
        else:
            raise MathFailure("graph_op 需为 summary、shortest_path 或 mst。")
    else:
        raise MathFailure("不支持的 action：%s。" % action)

    envelope = math_envelope(kind, headline, latex, data, None, [], "", [], verification)
    out = [headline]
    if action == "truth_table":
        vars_list = data.get("variables") or []
        rows_list = data.get("rows") or []
        out.append("\n" + " | ".join(str(v) for v in vars_list) + " | 结果")
        for row in rows_list:
            assignment = row.get("assignment") or {}
            out.append("\n" + " | ".join("T" if assignment.get(name) else "F" for name in vars_list)
                       + " | " + ("T" if row.get("value") else "F"))
    if action == "graph" and "components" in data and _k_bool(bool(data.get("connected"))) == "false":
        comps = data.get("components") or []
        out.append("\n连通分量：" + "；".join("{" + ",".join(c) + "}" for c in comps))
    if verification.strip() != "":
        out.append("\n校验：%s" % verification)
    return math_outcome("".join(out), envelope)


def main() -> None:
    raw = sys.stdin.read()
    try:
        args = json.loads(raw) if raw.strip() else {}
    except Exception:
        args = {}
    if not isinstance(args, dict):
        args = {}
    outcome = wrap_math_tool("离散数学与数论", run, args)
    sys.stdout.write(compact_json({
        "ok": not outcome.is_error,
        "output": outcome.text,
        "isError": bool(outcome.is_error),
        "media": [],
        "artifact": outcome.artifact,
    }) + "\n")


if __name__ == "__main__":
    main()
