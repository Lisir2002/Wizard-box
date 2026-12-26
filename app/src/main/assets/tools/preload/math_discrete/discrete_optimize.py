# -*- coding: utf-8 -*-
"""MathDiscreteOptimize.kt 的完整移植：MathDiscreteEngine + MathOptimizeEngine（Python 3 标准库）。"""
from __future__ import annotations

import math
import sys
from dataclasses import dataclass, field
from typing import Any, Dict, List, Optional, Sequence, Tuple

from math_core import MathFailure, MathParser, eval_safe, variables

try:
    sys.set_int_max_str_digits(0)  # type: ignore[attr-defined]
except Exception:
    pass


# ———————————————————— 离散数学与数论 ————————————————————

@dataclass
class GraphEdge:
    u: str
    v: str
    weight: float = 1.0


@dataclass
class ShortestPathResult:
    path: List[str]
    distance: float

    def distance_text(self) -> str:
        from math_core import MathText
        return "不可达" if math.isinf(self.distance) else MathText.number(self.distance)


@dataclass
class GraphSummary:
    vertex_count: int
    edge_count: int
    is_connected: bool
    components: List[List[str]]
    bipartite: bool
    degree_sequence: List[Tuple[str, int]]


@dataclass
class TruthTable:
    variables: List[str]
    rows: List[Tuple[Dict[str, bool], bool]]
    is_tautology: bool
    is_contradiction: bool


def _int_to_signed32(n: int) -> int:
    v = n & 0xFFFFFFFF
    return v - 0x100000000 if v >= 0x80000000 else v


def _int_to_signed64(n: int) -> int:
    v = n & 0xFFFFFFFFFFFFFFFF
    return v - 0x10000000000000000 if v >= 0x8000000000000000 else v


def _is_probable_prime(n: int, rounds: int = 60) -> bool:
    if n < 2:
        return False
    small = (2, 3, 5, 7, 11, 13, 17, 19, 23, 29, 31, 37)
    for p in small:
        if n == p:
            return True
        if n % p == 0:
            return False
    d = n - 1
    s = 0
    while d % 2 == 0:
        d //= 2
        s += 1
    # 确定性小素数基 + 多轮固定基，覆盖实践中的素性判定（对应 BigInteger.isProbablePrime(rounds)）
    bases = list(small)
    b = 41
    while len(bases) < max(rounds, len(small)):
        # 取下一个素数候选（奇数即可，非素基也不影响 Miller-Rabin 正确性）
        candidate = b
        while candidate % 2 == 0:
            candidate += 1
        bases.append(candidate)
        b += 2
    for a in bases[:max(rounds, len(small))]:
        if a % n == 0:
            continue
        x = pow(a, d, n)
        if x == 1 or x == n - 1:
            continue
        composite = True
        for _ in range(s - 1):
            x = (x * x) % n
            if x == n - 1:
                composite = False
                break
        if composite:
            return False
    return True


class _BoolParser:
    def __init__(self, raw: str, variables_list: List[str]):
        self.variables = variables_list
        self.tokens = self._tokenize(raw)
        self.pos = 0
        self.values: Dict[str, bool] = {}

    def _tokenize(self, raw: str) -> List[str]:
        s = (raw.replace("¬", "!").replace("∧", "&&").replace("∨", "||")
             .replace("→", "->").replace("↔", "<->").replace("⇒", "->"))
        result: List[str] = []
        i = 0
        while i < len(s):
            c = s[i]
            if c.isspace():
                i += 1
            elif c in "()!":
                result.append(c)
                i += 1
            elif c == "&":
                result.append("&&")
                i += 2 if i + 1 < len(s) and s[i + 1] == "&" else 1
            elif c == "|":
                result.append("||")
                i += 2 if i + 1 < len(s) and s[i + 1] == "|" else 1
            elif c == "^":
                result.append("^")
                i += 1
            elif c == "-" and i + 1 < len(s) and s[i + 1] == ">":
                result.append("->")
                i += 2
            elif c == "<" and i + 2 < len(s) and s[i + 1] == "-" and s[i + 2] == ">":
                result.append("<->")
                i += 3
            elif c.isalnum() or c == "_":
                j = i
                while j < len(s) and (s[j].isalnum() or s[j] == "_"):
                    j += 1
                word = s[i:j]
                lower = word.lower()
                mixed = lower if lower in ("and", "not", "or", "xor", "true", "false") else word
                result.append(mixed)
                i = j
            else:
                raise MathFailure("命题逻辑表达式中出现无法识别的字符：%s" % c)
        return result

    def peek(self) -> Optional[str]:
        return self.tokens[self.pos] if self.pos < len(self.tokens) else None

    def next(self) -> str:
        if self.pos >= len(self.tokens):
            raise MathFailure("命题逻辑表达式不完整。")
        t = self.tokens[self.pos]
        self.pos += 1
        return t

    def parse(self) -> bool:
        v = self.parse_equiv()
        if self.pos != len(self.tokens):
            raise MathFailure("命题逻辑表达式在 %s 处无法解析。" % self.tokens[self.pos])
        return v

    def parse_equiv(self) -> bool:
        left = self.parse_implies()
        while self.peek() == "<->":
            self.next()
            right = self.parse_implies()
            left = left == right
        return left

    def parse_implies(self) -> bool:
        left = self.parse_or()
        if self.peek() == "->":
            self.next()
            right = self.parse_implies()
            return (not left) or right
        return left

    def parse_or(self) -> bool:
        left = self.parse_xor()
        while self.peek() == "||" or (self.peek() or "").lower() == "or":
            self.next()
            right = self.parse_xor()
            left = left or right
        return left

    def parse_xor(self) -> bool:
        left = self.parse_and()
        while self.peek() == "^" or (self.peek() or "").lower() == "xor":
            self.next()
            right = self.parse_and()
            left = left != right
        return left

    def parse_and(self) -> bool:
        left = self.parse_not()
        while self.peek() == "&&" or (self.peek() or "").lower() == "and":
            self.next()
            right = self.parse_not()
            left = left and right
        return left

    def parse_not(self) -> bool:
        p = self.peek()
        if p == "!" or (p or "").lower() == "not":
            self.next()
            return not self.parse_not()
        return self.parse_primary()

    def parse_primary(self) -> bool:
        token = self.next()
        if token == "(":
            v = self.parse_equiv()
            if self.next() != ")":
                raise MathFailure("命题逻辑表达式缺少右括号。")
            return v
        if token.lower() == "true" or token == "1":
            return True
        if token.lower() == "false" or token == "0":
            return False
        if token in self.variables:
            if token not in self.values:
                raise MathFailure("变量 %s 缺少赋值。" % token)
            return self.values[token]
        raise MathFailure("命题逻辑表达式中出现未知符号：%s。可用变量：%s。" % (token, ", ".join(self.variables)))


class MathDiscreteEngine:
    @staticmethod
    def gcd(a: int, b: int) -> int:
        x = abs(a)
        y = abs(b)
        while y != 0:
            t = x % y
            x = y
            y = t
        return x

    @staticmethod
    def extended_gcd(a: int, b: int) -> Tuple[int, int, int]:
        old_r, r = a, b
        old_s, s = 1, 0
        old_t, t = 0, 1
        while r != 0:
            # Kotlin BigInteger / 为向零截断
            q = _trunc_div(old_r, r)
            tr = old_r - q * r
            old_r, r = r, tr
            ts = old_s - q * s
            old_s, s = s, ts
            tt = old_t - q * t
            old_t, t = t, tt
        return old_r, old_s, old_t

    @staticmethod
    def mod_inverse(a: int, m: int) -> int:
        if m <= 1:
            raise MathFailure("模数 m 必须大于 1。")
        g, x, _ = MathDiscreteEngine.extended_gcd(a, m)
        if g != 1:
            raise MathFailure("%s 在模 %s 下没有乘法逆元（gcd=%s）。" % (a, m, g))
        return x % m

    @staticmethod
    def mod_pow(base: int, exponent: int, modulus: int) -> int:
        if modulus <= 0:
            raise MathFailure("模数必须为正。")
        if exponent < 0:
            raise MathFailure("模幂指数必须为非负整数。")
        return pow(base % modulus, exponent, modulus)

    @staticmethod
    def crt(congruences: List[Tuple[int, int]]) -> Optional[Tuple[int, int]]:
        if not congruences:
            raise MathFailure("至少需要一个同余式。")
        a0, mod0 = congruences[0]
        if mod0 <= 1:
            raise MathFailure("模数必须大于 1。")
        x = a0 % mod0
        m = mod0
        for i in range(1, len(congruences)):
            a, n = congruences[i]
            if n <= 1:
                raise MathFailure("模数必须大于 1。")
            g = MathDiscreteEngine.gcd(m, n)
            diff = a - x
            if diff % g != 0:
                return None
            m1 = m // g
            n1 = n // g
            k = ((diff // g) % n1) * MathDiscreteEngine.mod_inverse(m1 % n1, n1) % n1
            x += m * k
            m = m1 * n * g
            x %= m
        return x, m

    @staticmethod
    def is_prime(n: int) -> bool:
        return n >= 2 and _is_probable_prime(n, 60)

    @staticmethod
    def factorize(n_raw: int) -> List[Tuple[int, int]]:
        if n_raw <= 1:
            raise MathFailure("分解质因数需要整数 n ≥ 2。")
        factors: List[int] = []
        n = n_raw

        def factor_rec(value: int) -> None:
            if value == 1:
                return
            if _is_probable_prime(value, 50):
                factors.append(value)
                return
            d = MathDiscreteEngine._pollard_rho(value)
            factor_rec(d)
            factor_rec(value // d)

        small_primes = [2, 3, 5, 7, 11, 13, 17, 19, 23, 29, 31, 37, 41, 43, 47]
        for p in small_primes:
            while n % p == 0:
                factors.append(p)
                n //= p
        if n > 1:
            factor_rec(n)
        counts: Dict[int, int] = {}
        for p in factors:
            counts[p] = counts.get(p, 0) + 1
        return sorted(counts.items(), key=lambda kv: kv[0])

    @staticmethod
    def _pollard_rho(n: int) -> int:
        if n % 2 == 0:
            return 2
        c = 1
        while True:
            x = 2
            y = 2
            d = 1
            steps = 0
            while d == 1 and steps < 200000:
                x = (x * x + c) % n
                y = (y * y + c) % n
                y = (y * y + c) % n
                d = MathDiscreteEngine.gcd(abs(x - y), n)
                steps += 1
            if d != n and d != 1:
                return d
            c += 1

    @staticmethod
    def factorial_big(n: int) -> int:
        if n < 0 or n > 100000:
            raise MathFailure("阶乘参数需在 0 到 100000 之间。")
        result = 1
        for i in range(2, n + 1):
            result *= i
        return result

    @staticmethod
    def n_cr(n: int, k: int) -> int:
        if n < 0 or k < 0 or k > n:
            raise MathFailure("组合数要求 0 ≤ k ≤ n。")
        kk = min(k, n - k)
        result = 1
        for i in range(1, kk + 1):
            result = result * (n - kk + i) // i
        return result

    @staticmethod
    def n_pr(n: int, k: int) -> int:
        if n < 0 or k < 0 or k > n:
            raise MathFailure("排列数要求 0 ≤ k ≤ n。")
        result = 1
        for i in range(k):
            result *= (n - i)
        return result

    @staticmethod
    def fibonacci_pair(n: int) -> Tuple[int, int]:
        if n < 0:
            raise MathFailure("斐波那契下标必须为非负整数。")
        if n == 0:
            return 0, 1
        a, b = MathDiscreteEngine.fibonacci_pair(n // 2)
        c = a * (b * 2 - a)
        d = a * a + b * b
        if n % 2 == 0:
            return c, d
        return d, c + d

    @staticmethod
    def parse_set(text: str) -> List[str]:
        s = text.strip()
        if s.startswith("{"):
            s = s[1:]
        if s.endswith("}"):
            s = s[:-1]
        parts = []
        buf = ""
        for ch in s:
            if ch in (",", "，", " "):
                parts.append(buf)
                buf = ""
            else:
                buf += ch
        parts.append(buf)
        vals = [p.strip() for p in parts if p.strip() != ""]
        return sorted(set(vals))

    @staticmethod
    def set_operation(a_text: str, b_text: str, op: str) -> List[str]:
        a = set(MathDiscreteEngine.parse_set(a_text))
        b = set(MathDiscreteEngine.parse_set(b_text))
        o = op.lower()
        if o in ("union", "并", "并集"):
            return sorted(a | b)
        if o in ("intersection", "交", "交集"):
            return sorted(a & b)
        if o in ("difference", "差", "差集"):
            return sorted(a - b)
        if o in ("symmetric_difference", "对称差"):
            return sorted((a - b) | (b - a))
        if o in ("cartesian", "笛卡尔积"):
            return ["(%s, %s)" % (x, y) for x in sorted(a) for y in sorted(b)]
        raise MathFailure("不支持的集合运算：%s。支持 union、intersection、difference、symmetric_difference、cartesian。" % op)

    @staticmethod
    def truth_table(expression: str) -> TruthTable:
        cleaned = (expression.replace("¬", "!").replace("∧", "&&").replace("∨", "||")
                   .replace("→", "->").replace("↔", "<->"))
        import re
        var_regex = re.compile(r"[A-Za-z_][A-Za-z0-9_]*")
        keywords = {"and", "or", "not", "xor", "true", "false"}
        variables_list: List[str] = []
        for m in var_regex.finditer(cleaned):
            w = m.group(0)
            if w.lower() not in keywords and w not in variables_list:
                variables_list.append(w)
        variables_list = sorted(variables_list)
        if len(variables_list) > 12:
            raise MathFailure("真值表最多支持 12 个变量（当前 %d 个）。" % len(variables_list))
        rows: List[Tuple[Dict[str, bool], bool]] = []
        total = 1 << len(variables_list)
        for mask in range(total):
            assignment: Dict[str, bool] = {}
            for i, name in enumerate(variables_list):
                assignment[name] = ((mask >> (len(variables_list) - 1 - i)) & 1) == 1
            parser = _BoolParser(cleaned, variables_list)
            parser.values = assignment
            rows.append((assignment, parser.parse()))
        return TruthTable(
            variables_list, rows,
            all(v for _, v in rows),
            not any(v for _, v in rows),
        )

    @staticmethod
    def graph_summary(vertices_input: List[str], edges: List[GraphEdge]) -> GraphSummary:
        vertices = list(vertices_input) if vertices_input else []
        if not vertices_input:
            for e in edges:
                vertices.append(e.u)
                vertices.append(e.v)
        vertices = _distinct(vertices)
        if not vertices:
            raise MathFailure("图至少需要一个顶点。")
        adjacency: Dict[str, List[Tuple[str, float]]] = {v: [] for v in vertices}
        for e in edges:
            if e.u not in vertices or e.v not in vertices:
                raise MathFailure("边 (%s, %s) 引用了不存在的顶点。" % (e.u, e.v))
            adjacency[e.u].append((e.v, e.weight))
            if e.u != e.v:
                adjacency[e.v].append((e.u, e.weight))
        visited = set()
        components: List[List[str]] = []
        color: Dict[str, int] = {}
        bipartite = True
        for start in vertices:
            if start in visited:
                continue
            comp: List[str] = []
            queue: List[str] = [start]
            visited.add(start)
            color[start] = 0
            qi = 0
            while qi < len(queue):
                u = queue[qi]
                qi += 1
                comp.append(u)
                for v, _ in adjacency[u]:
                    if v not in visited:
                        visited.add(v)
                        queue.append(v)
                    expected = 1 - (color.get(u, 0))
                    if v not in color:
                        color[v] = expected
                    elif color[v] == color.get(u, 0):
                        bipartite = False
            components.append(sorted(comp))
        degrees = sorted(((v, len(adjacency[v])) for v in vertices), key=lambda kv: kv[1], reverse=True)
        return GraphSummary(
            len(vertices), len(edges), len(components) <= 1,
            components, bipartite, degrees,
        )

    @staticmethod
    def shortest_path(vertices_input: List[str], edges: List[GraphEdge], start: str, end: str,
                      directed: bool = False) -> ShortestPathResult:
        import heapq
        vertices = list(vertices_input) if vertices_input else []
        if not vertices_input:
            for e in edges:
                vertices.append(e.u)
                vertices.append(e.v)
        vertices = _distinct(vertices)
        if start not in vertices or end not in vertices:
            raise MathFailure("起点或终点不在顶点集中。")
        for e in edges:
            if e.u not in vertices or e.v not in vertices:
                raise MathFailure("边 (%s, %s) 引用了不存在的顶点。" % (e.u, e.v))
            if e.weight < 0:
                raise MathFailure("Dijkstra 算法不支持负权边；请改用 Bellman–Ford。")
        adjacency: Dict[str, List[Tuple[str, float]]] = {v: [] for v in vertices}
        for e in edges:
            adjacency[e.u].append((e.v, e.weight))
            if not directed and e.u != e.v:
                adjacency[e.v].append((e.u, e.weight))
        dist: Dict[str, float] = {v: float("inf") for v in vertices}
        previous: Dict[str, str] = {}
        done = set()
        dist[start] = 0.0
        queue: List[Tuple[float, int, str]] = [(0.0, 0, start)]
        counter = 1
        while queue:
            d, _, u = heapq.heappop(queue)
            if u in done:
                continue
            done.add(u)
            if u == end:
                break
            for v, w in adjacency[u]:
                nd = d + w
                if nd < dist[v] - 1e-12:
                    dist[v] = nd
                    previous[v] = u
                    heapq.heappush(queue, (nd, counter, v))
                    counter += 1
        total = dist[end]
        if not math.isfinite(total):
            return ShortestPathResult([], total)
        path: List[str] = []
        cur: Optional[str] = end
        while cur is not None:
            path.append(cur)
            cur = None if cur == start else previous.get(cur)
        return ShortestPathResult(list(reversed(path)), total)

    @staticmethod
    def minimum_spanning_tree(vertices_input: List[str], edges: List[GraphEdge]) -> Tuple[float, List[GraphEdge]]:
        vertices = list(vertices_input) if vertices_input else []
        if not vertices_input:
            for e in edges:
                vertices.append(e.u)
                vertices.append(e.v)
        vertices = _distinct(vertices)
        if not vertices:
            raise MathFailure("图至少需要一个顶点。")
        parent: Dict[str, str] = {v: v for v in vertices}

        def find(x: str) -> str:
            r = x
            while parent[r] != r:
                r = parent[r]
            cur = x
            while parent[cur] != r:
                nxt = parent[cur]
                parent[cur] = r
                cur = nxt
            return r

        selected: List[GraphEdge] = []
        total = 0.0
        for e in sorted(edges, key=lambda x: x.weight):
            if e.u not in parent or e.v not in parent:
                raise MathFailure("边 (%s, %s) 引用了不存在的顶点。" % (e.u, e.v))
            ru = find(e.u)
            rv = find(e.v)
            if ru != rv:
                parent[ru] = rv
                selected.append(e)
                total += e.weight
        return total, selected

    @staticmethod
    def fibonacci(n: int) -> int:
        return MathDiscreteEngine.fibonacci_pair(n)[0]

    @staticmethod
    def fibonacci_sum(n: int) -> int:
        if n < 0:
            raise MathFailure("n 必须为非负整数。")
        return MathDiscreteEngine.fibonacci_pair(n + 2)[0] - 1


def _trunc_div(a: int, b: int) -> int:
    q = abs(a) // abs(b)
    return -q if (a < 0) != (b < 0) else q


def _distinct(items: Sequence[str]) -> List[str]:
    out: List[str] = []
    for x in items:
        if x not in out:
            out.append(x)
    return out


# ———————————————————— 数学优化 ————————————————————

@dataclass
class LpConstraint:
    coefficients: List[float]
    sense: str
    rhs: float


@dataclass
class LinearProgramResult:
    status: str
    solution: Optional[List[float]]
    value: Optional[float]
    vertices_checked: int
    warnings: List[str] = field(default_factory=list)


@dataclass
class NumericOptimizeResult:
    point: List[float]
    value: float
    iterations: int
    converged: bool
    warnings: List[str] = field(default_factory=list)


def _solve_linear_unique(a_input: List[List[float]], b: List[float]) -> Optional[List[float]]:
    m = len(a_input)
    if m == 0:
        raise MathFailure("矩阵不能为空。")
    vars_n = len(a_input[0])
    aug = [[a_input[i][j] if j < vars_n else b[i] for j in range(vars_n + 1)] for i in range(m)]
    total_cols = vars_n + 1
    pivots: List[int] = []
    row = 0
    for col in range(vars_n):
        if row >= m:
            break
        pivot = row
        for r in range(row + 1, m):
            if abs(aug[r][col]) > abs(aug[pivot][col]):
                pivot = r
        if abs(aug[pivot][col]) < 1e-10:
            continue
        if pivot != row:
            aug[pivot], aug[row] = aug[row], aug[pivot]
        p = aug[row][col]
        for c in range(total_cols):
            aug[row][c] /= p
        for r in range(m):
            if r != row:
                f = aug[r][col]
                if abs(f) > 1e-14:
                    for c in range(total_cols):
                        aug[r][c] -= f * aug[row][c]
        pivots.append(col)
        row += 1
    for r in range(m):
        coeff_zero = all(abs(aug[r][it]) < 1e-9 for it in range(vars_n))
        if coeff_zero and abs(aug[r][vars_n]) > 1e-7:
            return None
    free = [it for it in range(vars_n) if it not in pivots]
    if free:
        return None
    x = [0.0] * vars_n
    for r, col in enumerate(pivots):
        x[col] = aug[r][vars_n]
    return x


class MathOptimizeEngine:
    @staticmethod
    def linear_program(objective: List[float], maximize: bool, constraints: List[LpConstraint],
                       non_negative: bool = True) -> LinearProgramResult:
        n = len(objective)
        if n == 0:
            raise MathFailure("目标函数系数不能为空。")
        if n > 4:
            raise MathFailure("顶点枚举法最多支持 4 个决策变量；更高维线性规划请使用单纯形求解器。")
        if len(constraints) > 12:
            raise MathFailure("约束数量过多（最多 12 条），请精简约束。")
        for c in constraints:
            if len(c.coefficients) != n:
                raise MathFailure("约束系数维度必须与目标函数变量个数一致。")
            if not math.isfinite(c.rhs):
                raise MathFailure("约束右端项必须为有限数。")
            if c.sense not in ("<=", ">=", "=", "≤", "≥", "=="):
                raise MathFailure("不支持的约束关系：%s。" % c.sense)
        norm_sense = [("<=" if c.sense == "≤" else ">=" if c.sense == "≥" else "=" if c.sense == "==" else c.sense)
                      for c in constraints]
        boundaries: List[Tuple[List[float], float]] = [(list(c.coefficients), c.rhs) for c in constraints]
        if non_negative:
            for j in range(n):
                row = [0.0] * n
                row[j] = 1.0
                boundaries.append((row, 0.0))
        best_score = float("-inf")
        best_value: Optional[float] = None
        best_point: Optional[List[float]] = None
        checked = 0

        def evaluate(point: List[float]) -> None:
            nonlocal best_score, best_value, best_point, checked
            for i, c in enumerate(constraints):
                lhs = 0.0
                for j in range(n):
                    lhs += c.coefficients[j] * point[j]
                rhs = c.rhs
                tolerance = 1e-7 * max(1.0, abs(rhs))
                sense = norm_sense[i]
                if sense == "<=":
                    if lhs > rhs + tolerance:
                        return
                elif sense == ">=":
                    if lhs < rhs - tolerance:
                        return
                elif sense == "=":
                    if abs(lhs - rhs) > tolerance:
                        return
            if non_negative and any(v < -1e-7 for v in point):
                return
            checked += 1
            value = 0.0
            for j in range(n):
                value += objective[j] * point[j]
            score = value if maximize else -value
            if score > best_score + 1e-10:
                best_score = score
                best_value = value
                best_point = list(point)

        def search(depth: int, start: int, chosen: List[int]) -> None:
            if depth == n:
                a = [list(boundaries[chosen[i]][0]) for i in range(n)]
                b = [boundaries[chosen[i]][1] for i in range(n)]
                try:
                    res = _solve_linear_unique(a, b)
                    if res is not None:
                        evaluate(res)
                except MathFailure:
                    pass
                return
            for i in range(start, len(boundaries) - (n - depth) + 1):
                chosen[depth] = i
                search(depth + 1, i + 1, chosen)

        if len(boundaries) >= n:
            search(0, 0, [0] * n)
        warnings = ["采用顶点枚举法（精确覆盖有界线性规划的顶点）；若可行域无界且目标无界，请补充约束或使用单纯形法。"]
        if best_point is None:
            return LinearProgramResult("infeasible", None, None, checked, warnings)
        return LinearProgramResult("optimal", best_point, best_value, checked, warnings)

    @staticmethod
    def numeric_optimize(expression: str, variables_list: List[str], initial: List[float],
                         maximize: bool = False,
                         bounds: Optional[List[Tuple[float, float]]] = None,
                         max_iterations: int = 2000,
                         tolerance: float = 1e-9) -> NumericOptimizeResult:
        vars_l = list(variables_list) if variables_list else ["x"]
        expr = MathParser.parse(expression)
        actual_vars = list(variables(expr))
        undeclared = [v for v in actual_vars if v not in vars_l]
        if undeclared:
            raise MathFailure("表达式包含未声明变量：%s。" % ", ".join(undeclared))
        if len(initial) != len(vars_l):
            raise MathFailure("初始点维度（%d）必须等于变量个数（%d）。" % (len(initial), len(vars_l)))
        if bounds is not None:
            if len(bounds) != len(vars_l):
                raise MathFailure("边界数量必须等于变量个数。")
            for lo, hi in bounds:
                if hi < lo:
                    raise MathFailure("边界下界不能大于上界。")

        def clip(x: List[float]) -> List[float]:
            out = []
            for i in range(len(x)):
                b = bounds[i] if bounds is not None and i < len(bounds) else None
                if b is None:
                    out.append(x[i])
                else:
                    out.append(min(max(x[i], b[0]), b[1]))
            return out

        def raw_eval(x: List[float]) -> float:
            if bounds is not None:
                for i in range(len(vars_l)):
                    if x[i] < bounds[i][0] - 1e-12 or x[i] > bounds[i][1] + 1e-12:
                        return float("inf")
            env = {vars_l[i]: x[i] for i in range(len(vars_l))}
            value = eval_safe(expr, env)
            if value is None:
                return float("inf")
            if not math.isfinite(value):
                return float("inf")
            return -value if maximize else value

        n = len(vars_l)
        simplex: List[List[float]] = []
        for i in range(n + 1):
            p = list(initial)
            if i > 0:
                p[i - 1] += 0.15 * max(1.0, abs(p[i - 1]))
            simplex.append(clip(p))
        values: List[float] = [raw_eval(p) for p in simplex]
        alpha, gamma, rho, sigma = 1.0, 2.0, 0.5, 0.5
        iterations = 0
        converged = False
        while iterations < max_iterations:
            iterations += 1
            order = sorted(range(n + 1), key=lambda idx: values[idx])
            simplex = [simplex[order[i]] for i in range(n + 1)]
            values = [values[order[i]] for i in range(n + 1)]
            spread = max(abs(values[i] - values[0]) for i in range(n + 1))
            x_spread = max(abs(simplex[i][j] - simplex[0][j]) for i in range(n + 1) for j in range(n))
            if spread < tolerance and x_spread < math.sqrt(tolerance):
                converged = True
                break
            centroid = [sum(simplex[i][j] for i in range(n)) / n for j in range(n)]
            worst = simplex[n]
            reflected_raw = [centroid[j] + alpha * (centroid[j] - worst[j]) for j in range(n)]
            reflected = clip(reflected_raw)
            reflected_value = raw_eval(reflected)
            if reflected_value < values[0]:
                expanded = clip([centroid[j] + gamma * (reflected[j] - centroid[j]) for j in range(n)])
                expanded_value = raw_eval(expanded)
                if expanded_value < reflected_value:
                    simplex[n] = expanded
                    values[n] = expanded_value
                else:
                    simplex[n] = reflected
                    values[n] = reflected_value
            elif reflected_value < values[n - 1]:
                simplex[n] = reflected
                values[n] = reflected_value
            else:
                if reflected_value < values[n]:
                    contracted_raw = [centroid[j] + rho * (reflected[j] - centroid[j]) for j in range(n)]
                else:
                    contracted_raw = [centroid[j] + rho * (worst[j] - centroid[j]) for j in range(n)]
                contracted = clip(contracted_raw)
                contracted_value = raw_eval(contracted)
                if contracted_value < min(values[n], reflected_value):
                    simplex[n] = contracted
                    values[n] = contracted_value
                else:
                    for i in range(1, n + 1):
                        simplex[i] = clip([simplex[0][j] + sigma * (simplex[i][j] - simplex[0][j]) for j in range(n)])
                        values[i] = raw_eval(simplex[i])
        best_index = min(range(n + 1), key=lambda idx: values[idx])
        best_point = simplex[best_index]
        real_value = -values[best_index] if maximize else values[best_index]
        if not math.isfinite(real_value):
            raise MathFailure("目标函数在初始点附近无有限取值，无法优化。")
        return NumericOptimizeResult(
            list(best_point), real_value, iterations, converged,
            ["Nelder–Mead 是局部无导数优化方法，结果为局部最优候选；多峰问题请尝试多个初始点。"],
        )
