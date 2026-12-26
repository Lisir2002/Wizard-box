#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""阶段九：math_calc / math_verify / unit_convert 容器预置工具自测。

运行：python3 -B scripts/tests/test_container_math_tools.py
覆盖三工具正常/边界/错误、artifact 结构、output=json 信封、标准库依赖，
阶段十一至十二：扩展 math_calculus / math_discrete / math_optimize / math_linalg / math_stats；
并将 Python 输出与真实 Kotlin 生成的 800 条 golden 逐项比对。
"""
import ast
import json
import math
import os
import shutil
import subprocess
import sys
import tempfile
import unittest

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
PRELOAD = os.path.join(REPO, "app", "src", "main", "assets", "tools", "preload")
TOOL = os.path.join(REPO, "app", "src", "main", "assets", "tools", "wmb-tool")
GOLDEN = os.path.join(os.path.dirname(__file__), "fixtures", "math_golden_kotlin.json")
PY = sys.executable
TOOLS = [
    "math_calc", "math_verify", "unit_convert", "math_algebra", "math_solve",
    "math_calculus", "math_discrete", "math_optimize", "math_linalg", "math_stats",
]


class ToolEnv:
    def __init__(self):
        self.tmp = tempfile.mkdtemp(prefix="wmb-math-test.")
        self.global_root = os.path.join(self.tmp, "global")
        self.workspace_root = os.path.join(self.tmp, "workspace")
        self.cwd = os.path.join(self.tmp, "cwd")
        os.makedirs(self.cwd)

    def env(self):
        env = dict(os.environ)
        env["WIZARD_GLOBAL_TOOLS"] = self.global_root
        env["WIZARD_WORKSPACE_TOOLS"] = self.workspace_root
        env["WIZARD_TOOL_CWD"] = self.cwd
        env["WMB_WORK_HOME"] = self.cwd
        return env

    def run_wmb(self, *args, stdin=None):
        return subprocess.run(
            [PY, "-B", TOOL, *args], input=stdin, capture_output=True,
            text=True, env=self.env(), cwd=self.cwd,
        )

    def cleanup(self):
        shutil.rmtree(self.tmp, ignore_errors=True)


def run_tool(name, args):
    pkg = os.path.join(PRELOAD, name)
    proc = subprocess.run(
        [PY, "-B", os.path.join(pkg, "main.py")],
        input=json.dumps(args, ensure_ascii=False),
        capture_output=True, text=True, cwd=pkg,
    )
    if proc.returncode != 0:
        raise AssertionError("%s exit=%d stderr=%s stdout=%s" % (name, proc.returncode, proc.stderr, proc.stdout))
    lines = [line for line in proc.stdout.splitlines() if line.strip()]
    envelope = json.loads(lines[-1])
    assert isinstance(envelope, dict)
    assert set(envelope.keys()) == {"ok", "output", "isError", "media", "artifact"}, envelope.keys()
    assert isinstance(envelope["output"], str)
    assert isinstance(envelope["isError"], bool)
    assert envelope["media"] == []
    assert isinstance(envelope["artifact"], str)
    assert envelope["ok"] == (not envelope["isError"])
    return envelope


def artifact(env):
    return json.loads(env["artifact"])


def assert_json_equal(test, left, right, path="$"):
    if isinstance(left, bool) or isinstance(right, bool):
        test.assertEqual(left, right, path)
        return
    if isinstance(left, (int, float)) and isinstance(right, (int, float)):
        if isinstance(left, float) and math.isnan(left):
            test.assertTrue(isinstance(right, float) and math.isnan(right), path)
        else:
            test.assertEqual(float(left), float(right), path)
        return
    if isinstance(left, dict) and isinstance(right, dict):
        test.assertEqual(set(left.keys()), set(right.keys()), path + " keys")
        for key in left:
            assert_json_equal(test, left[key], right[key], path + "." + key)
        return
    if isinstance(left, list) and isinstance(right, list):
        test.assertEqual(len(left), len(right), path + " length")
        for i, (a, b) in enumerate(zip(left, right)):
            assert_json_equal(test, a, b, "%s[%d]" % (path, i))
        return
    test.assertEqual(left, right, path)


class ManifestAndProtocolTests(unittest.TestCase):
    def test_manifest_contract(self):
        expected_timeout = {
            "math_calc": 60, "math_verify": 90, "unit_convert": 30, "math_algebra": 60, "math_solve": 90,
            "math_calculus": 90, "math_discrete": 60, "math_optimize": 60,
            "math_linalg": 60, "math_stats": 60,
        }
        for name in TOOLS:
            with open(os.path.join(PRELOAD, name, "tool.json"), encoding="utf-8") as f:
                m = json.load(f)
            self.assertEqual(m["name"], name)
            self.assertEqual(m["group"], "数学")
            self.assertEqual(m["runtime"], "python3")
            self.assertEqual(m["entry"], "main.py")
            self.assertEqual(m["output"], "json")
            self.assertTrue(m["readOnly"])
            self.assertFalse(m["stateChange"])
            self.assertEqual(m["approval"], "never")
            self.assertEqual(m["timeoutSec"], expected_timeout[name])
            self.assertGreaterEqual(len(m["keywords"]), 3)
            self.assertTrue(m["notFor"])
            self.assertTrue(m["aliases"])
            self.assertEqual(m["parameters"]["type"], "object")
            self.assertTrue(m["parameters"]["required"])

    def test_only_stdlib_and_local_modules(self):
        stdlib = getattr(sys, "stdlib_module_names", set())
        for name in TOOLS:
            pkg = os.path.join(PRELOAD, name)
            local = {os.path.splitext(fn)[0] for fn in os.listdir(pkg) if fn.endswith(".py")}
            for fn in os.listdir(pkg):
                if not fn.endswith(".py"):
                    continue
                with open(os.path.join(pkg, fn), encoding="utf-8") as src:
                    tree = ast.parse(src.read())
                for node in ast.walk(tree):
                    mods = []
                    if isinstance(node, ast.Import):
                        mods = [a.name.split(".")[0] for a in node.names]
                    elif isinstance(node, ast.ImportFrom) and node.module:
                        mods = [node.module.split(".")[0]]
                    for mod in mods:
                        self.assertTrue(
                            mod in stdlib or mod in local,
                            "%s/%s 导入了非标准库模块 %s" % (name, fn, mod),
                        )
            self.assertFalse(os.path.exists(os.path.join(pkg, "__pycache__")), "%s 不应带 __pycache__" % name)

    def test_wmb_tool_output_json_envelope_success_and_error(self):
        env = ToolEnv()
        try:
            for name in TOOLS:
                proc = env.run_wmb("install", os.path.join(PRELOAD, name), "--scope", "global")
                self.assertEqual(proc.returncode, 0, proc.stderr)
            ok = env.run_wmb("run", "math_calc", stdin=json.dumps({"expression": "2^10 + 4"}))
            self.assertEqual(ok.returncode, 0, ok.stderr)
            payload = json.loads(ok.stdout)
            self.assertEqual(set(payload.keys()), {"ok", "output", "isError", "media", "artifact"})
            self.assertTrue(payload["ok"])
            self.assertFalse(payload["isError"])
            self.assertIn("1028", payload["output"])
            self.assertEqual(json.loads(payload["artifact"])["kind"], "value")

            bad = env.run_wmb("run", "math_calc", stdin=json.dumps({"expression": "x+1"}))
            self.assertNotEqual(bad.returncode, 0)
            bad_payload = json.loads(bad.stdout)
            self.assertFalse(bad_payload["ok"])
            self.assertTrue(bad_payload["isError"])
            self.assertEqual(bad_payload["artifact"], "")
            self.assertIn("数值与精确计算 失败：", bad_payload["output"])
            self.assertIn("未赋值的变量：x", bad_payload["output"])

            unit = env.run_wmb("run", "unit_convert", stdin=json.dumps({"action": "list", "category": "温度"}))
            self.assertEqual(unit.returncode, 0, unit.stderr)
            unit_payload = json.loads(unit.stdout)
            self.assertEqual(list(json.loads(unit_payload["artifact"])["data"].keys()), ["temperature"])

            alg = env.run_wmb("run", "math_algebra", stdin=json.dumps({"action": "factor", "expression": "x^2-5*x+6"}))
            self.assertEqual(alg.returncode, 0, alg.stderr)
            alg_payload = json.loads(alg.stdout)
            self.assertTrue(alg_payload["ok"])
            self.assertEqual(json.loads(alg_payload["artifact"])["data"]["action"], "factor")

            sol = env.run_wmb("run", "math_solve", stdin=json.dumps({"action": "system", "equations": ["x+y=3", "2*x-y=0"]}))
            self.assertEqual(sol.returncode, 0, sol.stderr)
            sol_payload = json.loads(sol.stdout)
            self.assertTrue(sol_payload["ok"])
            self.assertEqual(json.loads(sol_payload["artifact"])["summary"], "唯一解")

            alg_bad = env.run_wmb("run", "math_algebra", stdin=json.dumps({"action": "expand", "expression": "sin(x+1)"}))
            self.assertNotEqual(alg_bad.returncode, 0)
            alg_bad_payload = json.loads(alg_bad.stdout)
            self.assertTrue(alg_bad_payload["isError"])
            self.assertEqual(alg_bad_payload["artifact"], "")
            self.assertIn("代数化简与变形 失败：展开目前只支持多项式", alg_bad_payload["output"])

            sol_bad = env.run_wmb("run", "math_solve", stdin=json.dumps({"action": "equation", "equation": "x+1"}))
            self.assertNotEqual(sol_bad.returncode, 0)
            sol_bad_payload = json.loads(sol_bad.stdout)
            self.assertTrue(sol_bad_payload["isError"])
            self.assertEqual(sol_bad_payload["artifact"], "")
            self.assertIn("解方程与不等式 失败：缺少关系运算符", sol_bad_payload["output"])

            calc = env.run_wmb("run", "math_calculus", stdin=json.dumps({"action": "derivative", "expression": "x^2*sin(x)"}))
            self.assertEqual(calc.returncode, 0, calc.stderr)
            calc_payload = json.loads(calc.stdout)
            self.assertTrue(calc_payload["ok"])
            self.assertEqual(json.loads(calc_payload["artifact"])["kind"], "steps")

            disc = env.run_wmb("run", "math_discrete", stdin=json.dumps({"action": "gcd_lcm", "numbers": [12, 18]}))
            self.assertEqual(disc.returncode, 0, disc.stderr)
            disc_payload = json.loads(disc.stdout)
            self.assertEqual(json.loads(disc_payload["artifact"])["data"]["gcd"], "6")

            opt = env.run_wmb("run", "math_optimize", stdin=json.dumps({"action": "linear_program", "objective": [3, 2], "constraints": [{"coeffs": [1, 1], "sense": "<=", "rhs": 4}, {"coeffs": [2, 1], "sense": "<=", "rhs": 5}]}))
            self.assertEqual(opt.returncode, 0, opt.stderr)
            opt_payload = json.loads(opt.stdout)
            self.assertEqual(json.loads(opt_payload["artifact"])["data"]["value"], 9)

            opt_bad = env.run_wmb("run", "math_optimize", stdin=json.dumps({"action": "numeric"}))
            self.assertNotEqual(opt_bad.returncode, 0)
            opt_bad_payload = json.loads(opt_bad.stdout)
            self.assertTrue(opt_bad_payload["isError"])
            self.assertEqual(opt_bad_payload["artifact"], "")
            self.assertIn("数学优化 失败：numeric 需要 expression", opt_bad_payload["output"])

            lin = env.run_wmb("run", "math_linalg", stdin=json.dumps({"action": "determinant", "matrix": [[2, 1], [1, 3]]}))
            self.assertEqual(lin.returncode, 0, lin.stderr)
            lin_payload = json.loads(lin.stdout)
            self.assertTrue(lin_payload["ok"])
            self.assertEqual(json.loads(lin_payload["artifact"])["data"]["determinant"], 5)

            lin_bad = env.run_wmb("run", "math_linalg", stdin=json.dumps({"action": "inverse", "matrix": [[1, 2], [2, 4]]}))
            self.assertNotEqual(lin_bad.returncode, 0)
            lin_bad_payload = json.loads(lin_bad.stdout)
            self.assertTrue(lin_bad_payload["isError"])
            self.assertEqual(lin_bad_payload["artifact"], "")
            self.assertIn("线性代数 失败：矩阵不可逆", lin_bad_payload["output"])

            st = env.run_wmb("run", "math_stats", stdin=json.dumps({"action": "describe", "data": [1, 2, 3, 4, 5]}))
            self.assertEqual(st.returncode, 0, st.stderr)
            st_payload = json.loads(st.stdout)
            self.assertEqual(json.loads(st_payload["artifact"])["data"]["mean"], 3)

            st_bad = env.run_wmb("run", "math_stats", stdin=json.dumps({"action": "describe", "data": []}))
            self.assertNotEqual(st_bad.returncode, 0)
            st_bad_payload = json.loads(st_bad.stdout)
            self.assertTrue(st_bad_payload["isError"])
            self.assertEqual(st_bad_payload["artifact"], "")
            self.assertIn("概率统计 失败：data 不能为空数组", st_bad_payload["output"])
        finally:
            env.cleanup()

    def test_golden_matches_kotlin_800_cases(self):
        with open(GOLDEN, encoding="utf-8") as f:
            cases = json.load(f)
        self.assertEqual(len(cases), 800)
        for case in cases:
            env = run_tool(case["tool"], case["args"])
            msg = case["name"] + " (" + case["tool"] + ")"
            self.assertEqual(env["isError"], case["isError"], msg + " isError")
            self.assertEqual(env["output"], case["output"], msg + " output")
            if case["isError"]:
                self.assertEqual(env["artifact"], "", msg + " error artifact")
            else:
                self.assertNotEqual(case["artifact"], "", msg)
                assert_json_equal(self, json.loads(case["artifact"]), artifact(env), msg)


class MathCalcTests(unittest.TestCase):
    def test_normal_exact_variables_and_artifact(self):
        env = run_tool("math_calc", {"expression": "1/3 + 1/6", "exact": True})
        self.assertFalse(env["isError"])
        self.assertEqual(env["output"], "1/3 + 1/6 = 1/2 ≈ 0.5\n表达式：1*3^-1 + 1*6^-1\n精确值：1/2\n近似值：0.5")
        art = artifact(env)
        self.assertEqual(
            list(art.keys()),
            ["v", "kind", "summary", "data", "steps", "warnings", "assumptions", "verification", "latex"],
        )
        self.assertEqual(art["v"], 1)
        self.assertEqual(art["kind"], "value")
        self.assertEqual(art["summary"], "1/3 + 1/6 = 1/2 ≈ 0.5")
        self.assertEqual(list(art["data"].keys()), ["value", "value_text", "expression", "variables", "exact"])
        self.assertEqual(art["data"]["exact"], "1/2")
        self.assertEqual(art["data"]["value_text"], "1/2 ≈ 0.5")
        self.assertEqual(art["data"]["value"], 0.5)
        self.assertEqual(art["data"]["variables"], {})
        self.assertEqual(art["steps"], [{
            "title": "代入求值", "latex": "\\frac{1}{3} + \\frac{1}{6}\\frac{1}{2} \\approx 0.5",
            "rule": "按运算符优先级与函数定义求值", "verified": True, "detail": "",
        }])
        self.assertEqual(art["warnings"], [])
        self.assertEqual(art["assumptions"], "")
        self.assertEqual(art["verification"], "双精度求值结果：0.5；精确有理数 1/2 与浮点结果之差 = 0")
        self.assertEqual(art["latex"], "\\frac{1}{2} \\approx 0.5")
        self.assertNotIn("spec", art)

        vars_env = run_tool("math_calc", {
            "expression": "a*x^2 + b",
            "variables": {"a": 2, "x": 3, "b": 1},
        })
        self.assertFalse(vars_env["isError"])
        self.assertEqual(vars_env["output"], "a*x^2 + b = 19（代入 a=2，x=3，b=1）\n表达式：a*x^2 + b\n近似值：19")
        vars_art = artifact(vars_env)
        self.assertEqual(vars_art["data"]["variables"], {"a": 2, "x": 3, "b": 1})
        self.assertEqual(vars_art["data"]["value"], 19)

        expr_vars = run_tool("math_calc", {
            "expression": "a*x + b",
            "variables": {"a": "1+1", "x": "2*3", "b": "-1/2"},
        })
        self.assertIn("11.5", expr_vars["output"])
        self.assertIn("b=-0.5", expr_vars["output"])

    def test_integer_exact_and_precision_formatting(self):
        int_env = run_tool("math_calc", {"expression": "2^10", "exact": True})
        art = artifact(int_env)
        self.assertEqual(art["data"]["exact"], "1024")
        self.assertEqual(art["data"]["value_text"], "1024")
        self.assertEqual(art["data"]["value"], 1024)
        self.assertEqual(art["verification"], "双精度求值结果：1024；精确有理数 1024 与浮点结果之差 = 0")
        self.assertEqual(int_env["output"], "2^10 = 1024\n表达式：2^10\n精确值：1024\n近似值：1024")

        sqrt_env = run_tool("math_calc", {"expression": "sqrt(2)", "exact": True})
        self.assertFalse(sqrt_env["isError"])
        self.assertNotIn("exact", artifact(sqrt_env)["data"])
        self.assertIn("近似值：1.4142136", sqrt_env["output"])

        for expr, want in [
            ("1/7", "0.14285714"),
            ("0.1+0.2", "0.3"),
            ("1e-12 + 1", "1"),
            ("123456789*987654321", "121932630000000000"),
            ("sin(0) + cos(0)", "1"),
            ("50% + 5!", "120.5"),
        ]:
            env = run_tool("math_calc", {"expression": expr})
            self.assertFalse(env["isError"], expr)
            self.assertTrue(env["output"].startswith("%s = %s" % (expr, want)), env["output"])

        tiny = run_tool("math_calc", {"expression": "1e-12 + 1"})
        self.assertIn("表达式：0 + 1", tiny["output"])

    def test_errors_have_no_artifact(self):
        cases = [
            ({}, "数值与精确计算 失败：expression 不能为空。"),
            ({"expression": "   "}, "数值与精确计算 失败：expression 不能为空。"),
            ({"expression": "x+1"}, "表达式含有未赋值的变量：x。"),
            ({"expression": "x+y"}, "表达式含有未赋值的变量：x, y。"),
            ({"expression": "x+1", "variables": {"x": "a+1"}}, "variables.x 必须是常数表达式，不能引用变量。"),
            ({"expression": "foo(2)"}, "不支持的函数「foo」。"),
            ({"expression": "1/0"}, "0 的负数次幂无定义。"),
            ({"expression": "sqrt(-1)"}, "负数不能开平方（实数范围内）。"),
            ({"expression": "exp(1000)"}, "结果不是有限实数（可能出现除以 0、负数开偶次方或溢出）。"),
            ({"expression": "2+"}, "表达式在「」附近无法解析。"),
        ]
        for args, needle in cases:
            env = run_tool("math_calc", args)
            self.assertTrue(env["isError"], args)
            self.assertEqual(env["artifact"], "")
            self.assertIn(needle, env["output"])


class MathVerifyTests(unittest.TestCase):
    def test_all_actions_pass_and_artifact_shape(self):
        cases = [
            ({"action": "solution", "equation": "x^2-5*x+6=0", "assignments": "x=2"}, "✓ 通过：代入成立。"),
            ({"action": "identity", "left": "(x+1)^2", "right": "x^2+2*x+1"}, "✓ 通过：符号化简未完全证出"),
            ({"action": "truth", "equation": "x>1", "assignments": "x=2"}, "✓ 通过：关系成立。"),
            ({"action": "derivative", "expression": "x^3+2*x", "claimed": "3*x^2+2"}, "✓ 通过：求导结果校验通过"),
            ({"action": "integral", "expression": "x^2", "lower": "0", "upper": "3", "claimed": "9"}, "✓ 通过：定积分声称值"),
            ({"action": "limit", "expression": "sin(x)/x", "point": "0", "claimed": "1"}, "✓ 通过：极限声称值"),
        ]
        for args, prefix in cases:
            env = run_tool("math_verify", args)
            self.assertFalse(env["isError"], env["output"])
            self.assertTrue(env["output"].startswith(prefix), env["output"])
            self.assertIn("\n方法：", env["output"])
            self.assertIn("；置信度：", env["output"])
            art = artifact(env)
            self.assertEqual(
                list(art.keys()),
                ["v", "kind", "summary", "data", "steps", "warnings", "assumptions", "verification"],
            )
            self.assertEqual(art["kind"], "verify")
            self.assertTrue(art["summary"].startswith("✓ 校验通过："))
            self.assertEqual(list(art["data"].keys()), ["passed", "method", "confidence", "details", "counterexample"])
            self.assertTrue(art["data"]["passed"])
            self.assertIsNone(art["data"]["counterexample"])
            self.assertIsInstance(art["data"]["details"], list)
            self.assertEqual(art["steps"], [])
            self.assertEqual(art["warnings"], [])
            self.assertNotIn("latex", art)
            self.assertEqual(art["verification"], "%s（置信度：%s）" % (art["data"]["method"], art["data"]["confidence"]))

    def test_failures_include_counterexample_or_details(self):
        identity = run_tool("math_verify", {"action": "identity", "left": "(x+1)^2", "right": "x^2+1"})
        self.assertFalse(identity["isError"])
        self.assertTrue(identity["output"].startswith("✗ 未通过：找到一个反例"))
        self.assertIn("反例/差异：", identity["output"])
        art = artifact(identity)
        self.assertFalse(art["data"]["passed"])
        self.assertTrue(art["data"]["counterexample"])
        self.assertTrue(art["summary"].startswith("✗ 校验未通过："))

        sol = run_tool("math_verify", {"action": "solution", "equation": "x^2-5*x+6=0", "assignments": "x=0"})
        self.assertIn("✗ 未通过：代入不成立。", sol["output"])
        self.assertIsNone(artifact(sol)["data"]["counterexample"])

        integral = run_tool("math_verify", {
            "action": "integral", "expression": "x^2", "lower": "0", "upper": "3", "claimed": "8",
        })
        self.assertIn("✗ 未通过：定积分声称值与数值计算结果不一致。", integral["output"])
        self.assertIn("反例/差异：数值积分 ≈ 9，与声称值 8 相差 1", integral["output"])
        self.assertTrue(artifact(integral)["data"]["counterexample"])

        lim = run_tool("math_verify", {"action": "limit", "expression": "sin(x)/x", "point": "0", "claimed": "2"})
        self.assertIn("✗ 未通过：极限声称值与数值分析不一致", lim["output"])
        self.assertEqual(artifact(lim)["data"]["counterexample"], "数值极限：1")

    def test_truth_and_solution_domain_and_relation_alias(self):
        truth = run_tool("math_verify", {"action": "truth", "equation": "x>1", "assignments": "x=0"})
        self.assertIn("✗ 未通过：关系不成立。", truth["output"])
        via_relation = run_tool("math_verify", {"action": "solution", "relation": "x^2=4", "assignments": "x=2"})
        self.assertFalse(via_relation["isError"])
        self.assertTrue(artifact(via_relation)["data"]["passed"])
        domain = run_tool("math_verify", {"action": "solution", "equation": "sqrt(x)=1", "assignments": "x=-1"})
        self.assertFalse(domain["isError"])
        self.assertIn("代入后超出定义域或无法求值", domain["output"])

    def test_errors_have_no_artifact(self):
        cases = [
            ({"action": "bogus"}, "可证伪校验 失败：不支持的 action：bogus。"),
            ({"action": "solution", "equation": "x>1", "assignments": "x=2"}, "solution 校验需要等式方程。"),
            ({"action": "solution", "equation": "x^2=4"}, "solution 需要 assignments，例如 x=2。"),
            ({"action": "identity", "equation": "x+1>0"}, "identity 需要等式。"),
            ({"action": "identity", "equation": "x+1"}, "缺少关系运算符："),
            ({"action": "truth", "equation": "x>1"}, "truth 需要 assignments。"),
            ({"action": "derivative", "expression": "min(x,1)", "claimed": "1"}, "函数 min 暂不支持符号求导。"),
            ({"action": "integral", "expression": "x^2", "upper": "3", "claimed": "9"}, "integral 需要 lower。"),
            ({"action": "integral", "expression": "x^2", "lower": "0", "upper": "3"}, "integral 需要 claimed 数值。"),
            ({"action": "limit", "expression": "sin(x)/x", "claimed": "1"}, "limit 需要 point。"),
            ({"action": "limit", "expression": "sin(x)/x", "point": "0"}, "limit 需要 claimed。"),
        ]
        for args, needle in cases:
            env = run_tool("math_verify", args)
            self.assertTrue(env["isError"], args)
            self.assertEqual(env["artifact"], "")
            self.assertIn(needle, env["output"])


class UnitConvertTests(unittest.TestCase):
    CATEGORY_ORDER = [
        "length", "mass", "time", "temperature", "area", "volume", "speed",
        "pressure", "energy", "power", "angle", "data", "frequency", "force", "density",
    ]

    def test_list_all_and_filters(self):
        env = run_tool("unit_convert", {"action": "list"})
        self.assertFalse(env["isError"])
        self.assertTrue(env["output"].startswith("单位分类（共 15 类）："))
        for cn in ["长度", "质量", "时间", "温度", "面积", "体积", "速度", "压强", "能量", "功率", "角度", "数据量", "频率", "力", "密度"]:
            self.assertIn("【%s】" % cn, env["output"])
        art = artifact(env)
        self.assertEqual(art["kind"], "value")
        self.assertEqual(art["summary"], "列出 15 个单位分类")
        self.assertEqual(art["verification"], "直接读取内置换算表。")
        self.assertEqual(list(art["data"].keys()), self.CATEGORY_ORDER)
        self.assertEqual(len(art["data"]["temperature"]), 4)
        self.assertIn("摄氏度 (°C)", art["data"]["temperature"])
        self.assertEqual(art["steps"], [])
        self.assertEqual(art["warnings"], [])
        self.assertNotIn("latex", art)

        for category, key in [("length", "length"), ("温度", "temperature"), ("temp", "temperature")]:
            one = run_tool("unit_convert", {"action": "list", "category": category})
            self.assertFalse(one["isError"])
            self.assertEqual(list(artifact(one)["data"].keys()), [key])
            self.assertIn("共 1 类", one["output"])

        unknown = run_tool("unit_convert", {"action": "list", "category": "foo"})
        self.assertTrue(unknown["isError"])
        self.assertEqual(unknown["artifact"], "")
        self.assertIn("没有分类「foo」，可用：长度(length)、质量(mass)、时间(time)、温度(temperature)", unknown["output"])

    def test_all_15_categories_convert(self):
        cases = [
            ("length", 1, "km", "m", "1000"),
            ("mass", 1, "kg", "g", "1000"),
            ("time", 1, "hour", "min", "60"),
            ("temperature", 100, "℃", "℉", "212"),
            ("area", 1, "m²", "cm²", "10000"),
            ("volume", 1, "L", "mL", "1000"),
            ("speed", 36, "km/h", "m/s", "10"),
            ("pressure", 1, "bar", "Pa", "100000"),
            ("energy", 1, "kWh", "J", "3600000"),
            ("power", 1, "kW", "W", "1000"),
            ("angle", 180, "deg", "rad", "3.1415926536"),
            ("data", 1, "GiB", "MiB", "1024"),
            ("frequency", 1, "kHz", "Hz", "1000"),
            ("force", 1, "kgf", "N", "9.80665"),
            ("density", 1, "g/cm3", "kg/m3", "1000"),
        ]
        for category, value, frm, to, formatted in cases:
            env = run_tool("unit_convert", {"action": "convert", "value": value, "from": frm, "to": to})
            self.assertFalse(env["isError"], env["output"])
            art = artifact(env)
            self.assertEqual(art["kind"], "value")
            self.assertEqual(list(art["data"].keys()), ["category", "formatted", "from", "to", "input", "formula"])
            self.assertEqual(art["data"]["category"], category)
            self.assertEqual(art["data"]["formatted"], formatted, "%s %s->%s" % (category, frm, to))
            self.assertEqual(art["data"]["from"], frm)
            self.assertEqual(art["data"]["to"], to)
            self.assertEqual(art["data"]["input"], value)
            self.assertEqual(art["data"]["formula"], art["latex"])
            self.assertTrue(env["output"].startswith(art["summary"]))
            self.assertIn("\n换算因子：" + art["data"]["formula"], env["output"])
            self.assertIn("\n步骤：", env["output"])
            self.assertIn("\n校验：正向换算：", env["output"])
            self.assertEqual(len(art["steps"]), 2)
            self.assertEqual(list(art["steps"][0].keys()), ["title", "latex", "rule", "verified", "detail"])

    def test_affine_data_time_speed_notes_and_alias(self):
        temp = run_tool("unit_convert", {"action": "convert", "value": 0, "from": "℃", "to": "K"})
        art = artifact(temp)
        self.assertEqual(art["data"]["formatted"], "273.15")
        self.assertEqual(art["assumptions"], "温度为仿射换算，零点不同")
        self.assertEqual(art["warnings"], ["温度换算为仿射变换，不能直接乘以比例因子。"])
        self.assertEqual(art["data"]["formula"], "仿射公式")
        self.assertEqual(art["latex"], "仿射公式")
        self.assertIn("公式：0 °C → 273.15 开尔文 (K)", temp["output"])
        self.assertIn("（一致）", temp["output"])

        data = run_tool("unit_convert", {"action": "convert", "value": 1, "from": "GB", "to": "MB"})
        self.assertIn("KB/MB/GB/TB 按十进制（1000 进制），KiB/MiB/GiB/TiB 按二进制（1024 进制）。", artifact(data)["warnings"])
        bits = run_tool("unit_convert", {"action": "convert", "value": 1, "from": "Byte", "to": "bit"})
        self.assertEqual(artifact(bits)["data"]["formatted"], "8")

        month = run_tool("unit_convert", {"action": "convert", "value": 1, "from": "月", "to": "天"})
        self.assertEqual(artifact(month)["data"]["category"], "time")
        self.assertIn("月和年按平均长度（30 天 / 365.25 天）换算。", artifact(month)["warnings"])
        self.assertIn("月（按 30 天）", month["output"])

        mach = run_tool("unit_convert", {"action": "convert", "value": 1, "from": "Ma", "to": "m/s"})
        self.assertIn("马赫以 1 马赫 = 340.3 m/s（海平面标准声速近似）换算。", artifact(mach)["warnings"])
        self.assertEqual(artifact(mach)["data"]["formatted"], "340.3")

        alias = run_tool("unit_convert", {"action": "convert", "value": 1, "from": " KM ", "to": "米"})
        self.assertEqual(artifact(alias)["data"]["formatted"], "1000")
        full = run_tool("unit_convert", {"action": "convert", "value": 1, "from": "米／秒", "to": "米每秒"})
        self.assertEqual(artifact(full)["data"]["formatted"], "1")

    def test_digits_reverse_check_and_overflow(self):
        consistent = run_tool("unit_convert", {"action": "convert", "value": 1, "from": "km", "to": "m", "digits": 10})
        self.assertIn("反向换算回原值的相对误差 = 0（一致）", consistent["output"])
        imprecise = run_tool("unit_convert", {"action": "convert", "value": 1, "from": "m", "to": "里", "digits": 2})
        self.assertEqual(artifact(imprecise)["data"]["formatted"], "0")
        self.assertIn("相对误差 = 1（请检查精度）", imprecise["output"])
        clamped_low = run_tool("unit_convert", {"action": "convert", "value": 1, "from": "km", "to": "mi", "digits": 1})
        clamped_high = run_tool("unit_convert", {"action": "convert", "value": 1, "from": "km", "to": "mi", "digits": 20})
        self.assertEqual(artifact(clamped_low)["data"]["formatted"], "0.62")
        self.assertEqual(artifact(clamped_high)["data"]["formatted"], "0.621371192237")
        overflow = run_tool("unit_convert", {"action": "convert", "value": 1e308, "from": "ly", "to": "m"})
        self.assertFalse(overflow["isError"])
        self.assertEqual(artifact(overflow)["data"]["formatted"], "Infinity")
        self.assertIn("反向换算未能验证。", overflow["output"])

    def test_errors_have_no_artifact(self):
        cases = [
            ({"action": "bogus"}, "单位换算 失败：action 只能是 convert 或 list。"),
            ({}, "单位换算 失败：convert 需要有限数值 value。"),
            ({"action": "convert", "value": "abc", "from": "km", "to": "m"}, "convert 需要有限数值 value。"),
            ({"action": "convert", "value": 1, "to": "m"}, "convert 需要 from 单位。"),
            ({"action": "convert", "value": 1, "from": "m"}, "convert 需要 to 单位。"),
            ({"action": "convert", "value": 1, "from": "foo", "to": "m"}, "不认识单位「foo」。"),
            ({"action": "convert", "value": 1, "from": "m", "to": "foo"}, "不认识单位「foo」。"),
            ({"action": "convert", "value": 1, "from": "km", "to": "kg"}, "量纲不匹配：千米 (km) 属于长度，千克 (kg) 属于质量，不能直接换算。"),
        ]
        for args, needle in cases:
            env = run_tool("unit_convert", args)
            self.assertTrue(env["isError"], args)
            self.assertEqual(env["artifact"], "")
            self.assertIn(needle, env["output"])


class MathAlgebraTests(unittest.TestCase):
    def test_actions_text_and_artifact_shape(self):
        cases = [
            ({"action": "simplify", "expression": "x+x+0*y"}, "化简结果：2*x"),
            ({"action": "expand", "expression": "(x+2)^3"}, "展开结果："),
            ({"action": "factor", "expression": "x^2-5*x+6"}, r"\left(x + -2\right) \cdot \left(x + -3\right)"),
            ({"action": "complete_square", "expression": "2*x^2+4*x+1"}, "配方结果："),
            ({"action": "substitute", "expression": "(x+1)^2", "variable": "x", "value": "y+2"}, "代入结果："),
        ]
        for args, prefix in cases:
            env = run_tool("math_algebra", args)
            self.assertFalse(env["isError"], env["output"])
            self.assertTrue(env["output"].startswith(prefix), env["output"])
            art = artifact(env)
            self.assertEqual(
                list(art.keys()),
                ["v", "kind", "summary", "data", "steps", "warnings", "assumptions", "verification", "latex"],
            )
            self.assertEqual(art["kind"], "steps")
            self.assertEqual(art["v"], 1)
            self.assertEqual(list(art["data"].keys()), ["action", "input", "result", "result_latex"])
            self.assertEqual(art["data"]["action"], args["action"])
            self.assertEqual(art["data"]["input"], args["expression"])
            self.assertTrue(art["summary"].startswith(prefix))
            self.assertTrue(art["verification"].startswith("恒等校验"))
            self.assertEqual(art["steps"][0]["title"], "原式")
            self.assertEqual(list(art["steps"][0].keys()), ["title", "latex", "rule", "verified", "detail"])

        factor = artifact(run_tool("math_algebra", {"action": "factor", "expression": "x^2-5*x+6"}))
        self.assertEqual(factor["data"]["result"], "(x - 2)*(x - 3)")
        self.assertEqual(factor["assumptions"], "有理数域内因式分解；复杂代数扩域因式可能保留为不可约因式。")
        self.assertEqual(factor["verification"], "恒等校验通过：" + factor["verification"].split("：", 1)[1])

        no_steps = run_tool("math_algebra", {"action": "expand", "expression": "(x+2)^3", "with_steps": False})
        self.assertNotIn("\n步骤：", no_steps["output"])

        subst = run_tool("math_algebra", {"action": "substitute", "expression": "x^2+y", "variable": "y", "value": "1/x"})
        self.assertIn("代入结果：", subst["output"])
        self.assertIn("校验：恒等校验", subst["output"])

        multi = run_tool("math_algebra", {"action": "factor", "expression": "x*y+x"})
        self.assertIn("多元多项式暂时只做合并同类项", multi["output"])
        self.assertIn("说明：多元多项式暂时只做合并同类项", multi["output"])

        zero = run_tool("math_algebra", {"action": "factor", "expression": "0*x"})
        self.assertIn("说明：零多项式", zero["output"])
        const = run_tool("math_algebra", {"action": "factor", "expression": "5"})
        self.assertIn("说明：常数", const["output"])

    def test_boundaries_and_errors_have_no_artifact(self):
        for expr in ["x^2+1", "x^2+2*x+2", "x^3-x", "2*x^3-3*x^2-8*x+12"]:
            env = run_tool("math_algebra", {"action": "factor", "expression": expr})
            self.assertFalse(env["isError"], env["output"])
            self.assertEqual(artifact(env)["kind"], "steps")

        for args, needle in [
            ({}, "代数化简与变形 失败：expression 不能为空。"),
            ({"action": "simplify", "expression": "   "}, "expression 不能为空。"),
            ({"action": "bogus", "expression": "x"}, "不支持的 action：bogus。可用 simplify、expand、factor、complete_square、substitute。"),
            ({"action": "expand", "expression": "sin(x+1)"}, "展开目前只支持多项式"),
            ({"action": "factor", "expression": "sin(x)"}, "因式分解目前只支持有理系数多项式。"),
            ({"action": "complete_square", "expression": "x^3+1"}, "配方只支持二次多项式，当前次数为 3。"),
            ({"action": "complete_square", "expression": "x^2+y"}, "配方只支持单变量多项式"),
            ({"action": "substitute", "expression": "x+1", "value": "2"}, "substitute 需要 variable"),
            ({"action": "substitute", "expression": "x+1", "variable": "x"}, "substitute 需要 value"),
            ({"action": "substitute", "expression": "x+", "variable": "x", "value": "1"}, "无法解析"),
        ]:
            env = run_tool("math_algebra", args)
            self.assertTrue(env["isError"], args)
            self.assertEqual(env["artifact"], "")
            self.assertIn(needle, env["output"])


class MathSolveTests(unittest.TestCase):
    def test_equation_inequality_system_and_artifact_shape(self):
        eq = run_tool("math_solve", {"action": "equation", "equation": "x^2-5*x+6=0"})
        self.assertFalse(eq["isError"], eq["output"])
        self.assertTrue(eq["output"].startswith("解得 2 个根\nx = 3，x = 2"))
        self.assertIn("\n验根：x=3 成立；x=2 成立", eq["output"])
        art = artifact(eq)
        self.assertEqual(
            list(art.keys()),
            ["v", "kind", "summary", "data", "steps", "warnings", "assumptions", "verification", "latex"],
        )
        self.assertEqual(art["kind"], "steps")
        self.assertEqual(list(art["data"].keys()), ["action", "headline", "solution", "solution_latex", "kind"])
        self.assertEqual(art["data"]["action"], "equation")
        self.assertEqual(art["data"]["kind"], "equation")
        self.assertEqual(art["data"]["solution"], "x = 3，x = 2")
        self.assertEqual(art["data"]["solution_latex"], "x = 3,\\quad x = 2")
        self.assertEqual(art["assumptions"], "实数域")
        self.assertTrue(art["verification"].startswith("x=3 成立；x=2 成立"))
        self.assertEqual(art["steps"][0]["title"], "原方程")

        complex_env = run_tool("math_solve", {"action": "equation", "equation": "x^2-2*x+5=0", "domain": "complex"})
        self.assertFalse(complex_env["isError"])
        self.assertIn("i", artifact(complex_env)["data"]["solution"])
        self.assertEqual(artifact(complex_env)["assumptions"], "复数域")
        no_real = run_tool("math_solve", {"action": "equation", "equation": "x^2-2*x+5=0"})
        self.assertIn("无实数解", no_real["output"])

        ineq = run_tool("math_solve", {"action": "inequality", "equation": "2*x+1<=5"})
        self.assertFalse(ineq["isError"], ineq["output"])
        iart = artifact(ineq)
        self.assertEqual(iart["data"]["kind"], "inequality")
        self.assertTrue(ineq["output"].startswith("解集已求出"))
        self.assertIn("解集区间抽样：", iart["verification"])
        self.assertEqual(iart["warnings"], [])

        singleton = run_tool("math_solve", {"action": "inequality", "equation": "(x-1)^2<=0"})
        self.assertIn("x = 1", artifact(singleton)["data"]["solution"])
        none = run_tool("math_solve", {"action": "inequality", "equation": "(x-1)^2<0"})
        self.assertEqual(artifact(none)["data"]["solution"], "无解")
        self.assertEqual(artifact(none)["verification"], "解集为空，未抽样")

        not_equal = run_tool("math_solve", {"action": "inequality", "equation": "x!=2"})
        self.assertIn("x < 2 ∪ x > 2", artifact(not_equal)["data"]["solution"])
        rational = run_tool("math_solve", {"action": "inequality", "equation": "1/(x-1)>0"})
        self.assertIn("x > 1", artifact(rational)["data"]["solution"])
        self.assertTrue(artifact(rational)["warnings"])

        sys_env = run_tool("math_solve", {"action": "system", "equations": ["x+y=3", "2*x-y=0"]})
        self.assertFalse(sys_env["isError"], sys_env["output"])
        sart = artifact(sys_env)
        self.assertEqual(sart["summary"], "唯一解")
        self.assertEqual(sart["data"]["kind"], "system")
        self.assertEqual(sart["data"]["solution"], "x = 1，y = 2")
        self.assertEqual(sart["verification"], "方程1成立；方程2成立")

        infinite = run_tool("math_solve", {"action": "system", "equations": ["x+y=3", "2*x+2*y=6"]})
        self.assertEqual(artifact(infinite)["summary"], "方程组有无穷多解")
        self.assertTrue(artifact(infinite)["warnings"][0].startswith("自由变量："))
        inconsistent = run_tool("math_solve", {"action": "system", "equations": ["x+y=3", "x+y=4"]})
        self.assertEqual(artifact(inconsistent)["summary"], "方程组无解")
        self.assertTrue(inconsistent["output"].startswith("方程组无解\n无解"))

        no_steps = run_tool("math_solve", {"action": "equation", "equation": "x^2-9=0", "with_steps": False})
        self.assertNotIn("\n步骤：", no_steps["output"])
        self.assertEqual(artifact(no_steps)["steps"], [])

    def test_numeric_and_errors(self):
        numeric = run_tool("math_solve", {"action": "equation", "equation": "sin(x)=0", "x_min": -4, "x_max": 4})
        self.assertFalse(numeric["isError"], numeric["output"])
        self.assertEqual(artifact(numeric)["data"]["kind"], "equation")
        self.assertIn("≈", artifact(numeric)["data"]["solution"])
        self.assertIn("数值", numeric["output"])

        missing = run_tool("math_solve", {"action": "equation", "equation": "x+1"})
        self.assertTrue(missing["isError"])
        self.assertEqual(missing["artifact"], "")
        self.assertIn("解方程与不等式 失败：缺少关系运算符", missing["output"])

        for args, needle in [
            ({"action": "equation", "equation": "  "}, "equation 不能为空。"),
            ({"action": "equation", "equation": "x+y=1"}, "方程包含多个变量（x、y）"),
            ({"action": "equation", "equation": "x+y=1", "variable": "x"}, "方程还含有其他变量（y）"),
            ({"action": "equation", "equation": "sin(x)=0", "domain": "complex"}, "含有超越函数/根式的方程目前只做实数域数值求根。"),
            ({"action": "equation", "equation": "sin(x)=0", "x_min": 2, "x_max": 2}, "数值求根区间必须满足 x_min < x_max。"),
            ({"action": "inequality", "equation": "x=2"}, "这是等式，请用方程求解。"),
            ({"action": "inequality", "equation": "sin(x)>0"}, "目前不等式求解支持多项式与有理不等式"),
            ({"action": "inequality", "equation": "x+y>1", "variable": "x"}, "不等式还包含其他变量：y。"),
            ({"action": "inequality", "equation": ""}, "inequality 不能为空。"),
            ({"action": "system", "equations": ["x^2+y=1"]}, "方程组目前只支持线性方程组；当前方程次数为 2。"),
            ({"action": "system", "equations": ["x+y<=3"]}, "方程组目前只支持等式"),
            ({"action": "system", "equations": ["x+y=3"], "variables": ["x"]}, "方程组出现未声明的变量：y。"),
            ({"action": "system"}, "system 需要 equations 数组。"),
            ({"action": "system", "equations": ["", " "]}, "equations 不能为空。"),
            ({"action": "bogus", "equation": "x=1"}, "不支持的 action：bogus。可用 equation、inequality、system。"),
        ]:
            env = run_tool("math_solve", args)
            self.assertTrue(env["isError"], args)
            self.assertEqual(env["artifact"], "")
            self.assertIn(needle, env["output"])





class MathCalculusTests(unittest.TestCase):
    def test_all_actions_and_artifact_shape(self):
        derivative = run_tool("math_calculus", {"action": "derivative", "expression": "x^2*sin(x)"})
        self.assertFalse(derivative["isError"])
        self.assertIn("导数：d/dx (x^2*sin(x))", derivative["output"])
        self.assertIn("\n校验：", derivative["output"])
        art = artifact(derivative)
        self.assertEqual(art["kind"], "steps")
        self.assertEqual(list(art["data"].keys()), ["derivative", "derivative_latex"])
        self.assertEqual(len(art["steps"]), 2)
        self.assertEqual(art["assumptions"], "对 x 求导，其余字母视为常数参数")

        definite = run_tool("math_calculus", {"action": "integrate", "expression": "x^2", "lower": "0", "upper": "1"})
        self.assertFalse(definite["isError"])
        self.assertIn("\n原函数：", definite["output"])
        self.assertIn("\n数值：0.33333333", definite["output"])
        self.assertIn("\n方法：牛顿-莱布尼茨公式（符号原函数）", definite["output"])
        d_art = artifact(definite)
        self.assertEqual(d_art["data"]["value"], 1 / 3)
        self.assertTrue(d_art["data"]["definite"])

        numeric = run_tool("math_calculus", {"action": "integrate", "expression": "exp(-x^2)", "lower": "0", "upper": "1"})
        self.assertFalse(numeric["isError"])
        self.assertEqual(artifact(numeric)["data"]["method"], "自适应辛普森数值积分")
        self.assertTrue(artifact(numeric)["warnings"])

        indefinite = run_tool("math_calculus", {"action": "integrate", "expression": "sin(2*x+1)"})
        self.assertFalse(indefinite["isError"])
        self.assertEqual(list(artifact(indefinite)["data"].keys()), ["antiderivative", "antiderivative_latex"])
        self.assertIn("\n方法：符号积分", indefinite["output"])

        lim = run_tool("math_calculus", {"action": "limit", "expression": "1/x", "point": "0", "direction": "left"})
        self.assertFalse(lim["isError"])
        self.assertFalse(artifact(lim)["data"]["value_text"] in ("∞", "-∞") or False)
        both = run_tool("math_calculus", {"action": "limit", "expression": "sin(x)/x", "point": "0"})
        self.assertEqual(artifact(both)["data"]["value_text"], "1")
        inf = run_tool("math_calculus", {"action": "limit", "expression": "1/x", "point": "inf"})
        self.assertLess(abs(float(artifact(inf)["data"]["value_text"])), 1e-5)

        taylor = run_tool("math_calculus", {"action": "taylor", "expression": "sin(x)", "order": 5})
        self.assertFalse(taylor["isError"])
        self.assertEqual(len(artifact(taylor)["data"]["coefficients"]), 6)
        self.assertIn("\n多项式：", taylor["output"])

        analyze = run_tool("math_calculus", {"action": "analyze", "expression": "1/(x-1)", "x_min": -2, "x_max": 3})
        self.assertFalse(analyze["isError"])
        self.assertIn("垂直渐近线 x=1", artifact(analyze)["data"]["asymptotes"])
        self.assertIn("\n渐近线：垂直渐近线 x=1", analyze["output"])

    def test_boundaries_and_errors(self):
        cases = [
            ({"action": "bogus", "expression": "x"}, "微积分与函数分析 失败：不支持的 action：bogus。"),
            ({"action": "derivative", "expression": "erf(x)"}, "不支持的函数「erf」"),
            ({"action": "integrate", "expression": "sin(x^2)"}, "该被积函数超出了当前符号积分规则"),
            ({"action": "integrate", "expression": "x^2", "lower": "0"}, "计算定积分需要同时提供 lower 和 upper"),
            ({"action": "integrate", "expression": "x^2", "lower": "0", "upper": "inf"}, "上下限必须是常数表达式"),
            ({"action": "integrate", "expression": "1/(x-2)", "lower": "1", "upper": "2"}, "数值积分在 x=2 处无定义"),
            ({"action": "limit", "expression": "x"}, "limit 需要 point。"),
            ({"action": "taylor", "expression": "sin(x)", "order": 13}, "泰勒展开阶数必须在 0 到 12 之间。"),
            ({"action": "taylor", "expression": "sqrt(x)", "center": "0", "order": 1}, "第 1 阶导数无法求值"),
            ({"action": "analyze", "expression": "x^2", "x_min": 2, "x_max": 2}, "分析区间必须满足 x_min < x_max。"),
        ]
        for args, needle in cases:
            env = run_tool("math_calculus", args)
            self.assertTrue(env["isError"], args)
            self.assertEqual(env["artifact"], "")
            self.assertIn(needle, env["output"])


class MathDiscreteTests(unittest.TestCase):
    def test_actions_and_artifact_shape(self):
        gcd = run_tool("math_discrete", {"action": "gcd_lcm", "numbers": [12, 18, 24]})
        self.assertEqual(artifact(gcd)["data"], {"gcd": "6", "lcm": "72"})
        factor = run_tool("math_discrete", {"action": "factorize", "n": 360})
        self.assertIn("360 = 2^3 × 3^2 × 5", factor["output"])
        self.assertEqual(artifact(factor)["data"]["factors"], [["2", 3], ["3", 2], ["5", 1]])
        prime = run_tool("math_discrete", {"action": "is_prime", "n": 97})
        self.assertTrue(artifact(prime)["data"]["prime"])
        inv = run_tool("math_discrete", {"action": "mod_inverse", "a": 3, "modulus": 11})
        self.assertEqual(artifact(inv)["data"]["inverse"], "4")
        pw = run_tool("math_discrete", {"action": "mod_pow", "a": 2, "exponent": 10, "modulus": 1000})
        self.assertEqual(artifact(pw)["data"]["value"], "24")
        crt = run_tool("math_discrete", {"action": "crt", "congruences": [[2, 3], [3, 5]]})
        self.assertEqual(artifact(crt)["data"]["x"], "8")
        fact = run_tool("math_discrete", {"action": "factorial", "n": 20})
        self.assertEqual(artifact(fact)["data"]["digits"], 19)
        comb = run_tool("math_discrete", {"action": "combinations", "n": 5, "k": 2, "kind": "nPr"})
        self.assertEqual(artifact(comb)["data"]["value"], "20")
        self.assertEqual(artifact(comb)["latex"], "P(5,2) = 20")
        row = run_tool("math_discrete", {"action": "binomial_row", "n": 5})
        self.assertEqual(artifact(row)["data"]["row"], ["1", "5", "10", "10", "5", "1"])
        fib = run_tool("math_discrete", {"action": "sequence", "sequence": "fibonacci", "n": 100})
        self.assertEqual(artifact(fib)["data"]["term"], "354224848179261915075")
        arith = run_tool("math_discrete", {"action": "sequence", "sequence": "arithmetic", "n": 5, "first": 2, "diff": 3})
        self.assertEqual(artifact(arith)["data"]["term"], 14)
        table = run_tool("math_discrete", {"action": "truth_table", "expression": "(p and q) -> p"})
        self.assertEqual(artifact(table)["kind"], "table")
        self.assertTrue(artifact(table)["data"]["tautology"])
        self.assertIn("p | q | 结果\nF | F | T", table["output"])
        self.assertIn("T | T | T", table["output"])
        sets = run_tool("math_discrete", {"action": "sets", "set_a": "1,2,3", "set_b": "2,3,4", "set_op": "union"})
        self.assertEqual(artifact(sets)["data"]["result"], ["1", "2", "3", "4"])
        graph = run_tool("math_discrete", {"action": "graph", "graph_op": "shortest_path", "edges": ["A-B:1", "B-C:2"], "start": "A", "end": "C"})
        self.assertEqual(artifact(graph)["data"]["path"], ["A", "B", "C"])
        self.assertEqual(artifact(graph)["data"]["distance"], 3)
        mst = run_tool("math_discrete", {"action": "graph", "graph_op": "mst", "vertices": ["A", "B", "C"], "edges": [["A", "B", 1], ["B", "C", 2], ["A", "C", 3]]})
        self.assertEqual(artifact(mst)["data"]["total_weight"], 3)
        summary = run_tool("math_discrete", {"action": "graph", "graph_op": "summary", "vertices": ["A", "B", "C"], "edges": [["A", "B", 1]]})
        self.assertIn("不连通（2 个连通分量）", summary["output"])
        self.assertIn("\n连通分量：{A,B}；{C}", summary["output"])

    def test_big_integer_and_boundaries(self):
        gcd = run_tool("math_discrete", {"action": "gcd_lcm", "numbers": ["123456789012345678901234567890", "9876543210"]})
        self.assertFalse(gcd["isError"])
        self.assertEqual(artifact(gcd)["data"]["gcd"], "90")
        factor = run_tool("math_discrete", {"action": "factorize", "n": "600851475143"})
        self.assertIn("600851475143 = 71 × 839 × 1471 × 6857", factor["output"])
        prime = run_tool("math_discrete", {"action": "is_prime", "n": "9999999967"})
        self.assertTrue(artifact(prime)["data"]["prime"])
        conflict = run_tool("math_discrete", {"action": "crt", "congruences": [[0, 2], [1, 4]]})
        self.assertTrue(conflict["isError"])
        self.assertIn("该同余方程组无解", conflict["output"])
        unreachable = run_tool("math_discrete", {"action": "graph", "graph_op": "shortest_path", "vertices": ["A", "B", "C"], "edges": [["A", "B", 1]], "start": "A", "end": "C"})
        self.assertFalse(unreachable["isError"])
        self.assertIsNone(artifact(unreachable)["data"]["distance"])
        self.assertIn("不可达", unreachable["output"])

    def test_errors(self):
        cases = [
            ({"action": "integral"}, "离散数学与数论 失败：不支持的 action：integral。"),
            ({}, "离散数学与数论 失败：不支持的 action：。"),
            ({"action": "factorial", "n": 100001}, "阶乘参数需在 0 到 100000 之间。"),
            ({"action": "binomial_row", "n": 201}, "binomial_row 的 n 需在 0 到 200 之间。"),
            ({"action": "sequence", "sequence": "fibonacci", "n": 0}, "sequence 的 n 必须为正整数"),
            ({"action": "truth_table", "expression": "p @ q"}, "无法识别的字符：@"),
            ({"action": "graph", "graph_op": "shortest_path", "vertices": ["A", "B"], "edges": [["A", "B", -1]], "start": "A", "end": "B"}, "Dijkstra 算法不支持负权边"),
        ]
        for args, needle in cases:
            env = run_tool("math_discrete", args)
            self.assertTrue(env["isError"], args)
            self.assertEqual(env["artifact"], "")
            self.assertIn(needle, env["output"])


class MathOptimizeTests(unittest.TestCase):
    def test_linear_program_and_numeric(self):
        lp = run_tool("math_optimize", {
            "action": "linear_program", "objective": [3, 2],
            "constraints": [{"coeffs": [1, 1], "sense": "<=", "rhs": 4}, {"coeffs": [2, 1], "sense": "<=", "rhs": 5}],
        })
        self.assertFalse(lp["isError"])
        art = artifact(lp)
        self.assertEqual(art["kind"], "steps")
        self.assertEqual(art["data"]["value"], 9)
        self.assertEqual(art["data"]["solution"], [1, 3])
        self.assertEqual(art["data"]["status"], "optimal")
        self.assertEqual(art["data"]["objective"], "3·x1 + 2·x2")
        self.assertIn("约束最大违反量 = 0", lp["output"])
        self.assertIn("枚举候选顶点 4 个", lp["output"])

        infeasible = run_tool("math_optimize", {
            "action": "linear_program", "objective": [1, 1],
            "constraints": [{"coeffs": [1, 1], "sense": "<=", "rhs": -1}],
        })
        self.assertFalse(infeasible["isError"])
        self.assertEqual(artifact(infeasible)["data"]["status"], "infeasible")
        self.assertIn("线性规划无可行解", infeasible["output"])

        numeric = run_tool("math_optimize", {
            "action": "numeric", "expression": "(x-1)^2 + (y+2)^2",
            "variables": ["x", "y"], "initial": [0, 0],
        })
        self.assertFalse(numeric["isError"])
        n_art = artifact(numeric)
        self.assertTrue(n_art["data"]["converged"])
        self.assertAlmostEqual(n_art["data"]["point"][0], 1.0, places=3)
        self.assertAlmostEqual(n_art["data"]["point"][1], -2.0, places=3)
        self.assertIn("收敛", numeric["output"])
        self.assertIn("回代目标函数 f(point) = 0", numeric["output"])

        bounded = run_tool("math_optimize", {
            "action": "numeric", "expression": "-(x-2)^2", "variables": ["x"], "initial": [0], "maximize": True, "bounds": [[-5, 5]],
        })
        self.assertFalse(bounded["isError"])
        self.assertIn("数值最大化", bounded["output"])
        self.assertIn("点位于给定边界内。", bounded["output"])

    def test_errors(self):
        cases = [
            ({"action": "bogus"}, "数学优化 失败：不支持的 action：bogus。"),
            ({}, "数学优化 失败：不支持的 action：。"),
            ({"action": "linear_program", "objective": [1, 2, 3, 4, 5], "constraints": []}, "最多支持 4 个决策变量"),
            ({"action": "linear_program", "objective": [1], "constraints": [{"coeffs": [1], "sense": "<", "rhs": 2}]}, "不支持的约束关系：<"),
            ({"action": "linear_program", "objective": [1], "constraints": [{"coeffs": [1], "sense": "<=", "rhs": "abc"}]}, "rhs 非法"),
            ({"action": "numeric"}, "numeric 需要 expression。"),
            ({"action": "numeric", "expression": "x+y", "variables": ["x"], "initial": [0]}, "表达式包含未声明变量：y"),
            ({"action": "numeric", "expression": "x^2", "variables": ["x"], "initial": [0], "bounds": [[1, -1]]}, "边界下界不能大于上界"),
        ]
        for args, needle in cases:
            env = run_tool("math_optimize", args)
            self.assertTrue(env["isError"], args)
            self.assertEqual(env["artifact"], "")
            self.assertIn(needle, env["output"])


class MathLinalgTests(unittest.TestCase):
    def test_determinant_inverse_and_artifact(self):
        env = run_tool("math_linalg", {"action": "determinant", "matrix": [[2, 1], [1, 3]]})
        self.assertFalse(env["isError"])
        self.assertEqual(env["output"], "行列式 det(A) = 5\n校验：det(A)·det(A⁻¹) 与 A·A⁻¹=I 校验通过（最大误差 0）。")
        art = artifact(env)
        self.assertEqual(art["kind"], "steps")
        self.assertEqual(art["latex"], "\\det A = 5")
        self.assertEqual(art["data"], {"determinant": 5})
        self.assertEqual(
            list(art.keys()),
            ["v", "kind", "summary", "data", "steps", "warnings", "assumptions", "verification", "latex"],
        )

        inv = run_tool("math_linalg", {"action": "inverse", "matrix": [[2, 1], [1, 3]]})
        self.assertFalse(inv["isError"])
        self.assertEqual(inv["output"], "逆矩阵 A⁻¹ 已求出\n[0.6, -0.2]\n[-0.2, 0.4]\n校验：A·A⁻¹ 与单位矩阵的最大元素误差 = 0。")
        inv_art = artifact(inv)
        self.assertEqual(inv_art["data"]["inverse"], [[0.6, -0.2], [-0.2, 0.4]])
        self.assertEqual(inv_art["latex"], "\\left[\\begin{matrix}0.6 & -0.2 \\\\ -0.2 & 0.4\\end{matrix}\\right]")

        bad = run_tool("math_linalg", {"action": "inverse", "matrix": [[1, 2], [2, 4]]})
        self.assertTrue(bad["isError"])
        self.assertEqual(bad["artifact"], "")
        self.assertEqual(bad["output"], "线性代数 失败：矩阵不可逆（行列式为 0 或数值奇异）。")

    def test_solve_three_statuses_and_output(self):
        unique = run_tool("math_linalg", {"action": "solve", "matrix": [[2, 1], [1, 3]], "vector": [1, 2]})
        self.assertFalse(unique["isError"])
        self.assertEqual(unique["output"], "线性方程组有唯一解：x = (0.2, 0.6)\n解向量：[0.2, 0.6]\n校验：残差 max_i |(Ax-b)_i| = 0。")
        self.assertEqual(artifact(unique)["data"], {"status": "unique", "solution": [0.2, 0.6]})

        infinite = run_tool("math_linalg", {"action": "solve", "matrix": [[1, 2], [2, 4]], "vector": [3, 6]})
        self.assertFalse(infinite["isError"])
        self.assertIn("无穷多解", infinite["output"])
        self.assertIn("特解：[3, 0]", infinite["output"])
        inf_art = artifact(infinite)
        self.assertEqual(inf_art["data"]["status"], "infinite")
        self.assertEqual(inf_art["data"]["particular"], [3, 0])
        self.assertEqual(inf_art["data"]["nullspace"], [[-2, 1]])
        self.assertEqual(inf_art["data"]["free_variables"], [2])

        inconsistent = run_tool("math_linalg", {"action": "solve", "matrix": [[1, 1], [2, 2]], "vector": [1, 3]})
        self.assertFalse(inconsistent["isError"])
        self.assertEqual(inconsistent["output"], "线性方程组无解（RREF 中出现 0 = 非零 的行）\n校验：增广矩阵 RREF：\\left[\\begin{matrix}1 & 1 & 1.5 \\\\ 0 & 0 & -0.5\\end{matrix}\\right]")
        self.assertEqual(artifact(inconsistent)["data"], {"status": "inconsistent"})
        self.assertEqual(artifact(inconsistent)["latex"], "\\text{无解}")

    def test_eigen_least_squares_and_matrix_actions(self):
        eig = run_tool("math_linalg", {"action": "eigen", "matrix": [[0, -1], [1, 0]]})
        self.assertFalse(eig["isError"])
        self.assertIn("0 ± 1i", eig["output"])
        eig_art = artifact(eig)
        self.assertEqual(eig_art["data"]["eigenvalues"], ["0 ± 1i", "0 ± 1i"])
        self.assertEqual(eig_art["data"]["pairs"][1]["eigenvalue"], "0+-1i")
        self.assertEqual(eig_art["latex"], "\\lambda^{2} + 1 = 0")

        fit = run_tool("math_linalg", {"action": "least_squares", "matrix": [[1, 1], [1, 2], [1, 3]], "vector": [3, 5, 7]})
        self.assertFalse(fit["isError"])
        self.assertEqual(fit["output"], "最小二乘解：x = (1, 2)，残差范数 = 0\n系数：1, 2\n校验：正规方程残差 max|Aᵀ(Ax-b)| = 0；残差范数 = 0。")
        self.assertEqual(artifact(fit)["data"], {"coefficients": [1, 2], "residual_norm": 0})

        mul = run_tool("math_linalg", {"action": "multiply", "matrix": [[1, 2], [3, 4]], "matrix_b": [[5, 6], [7, 8]]})
        self.assertEqual(mul["output"], "矩阵乘积 C = A·B 已求出（2×2）\n[19, 22]\n[43, 50]\n校验：逐元素按行列内积计算。")
        self.assertEqual(artifact(mul)["data"]["product"], [[19, 22], [43, 50]])
        rref = run_tool("math_linalg", {"action": "rref", "matrix": [[1, 2, -1, 1], [2, 4, -2, 2], [3, 6, -3, 3]]})
        self.assertFalse(rref["isError"])
        self.assertIn("秩 = 1，主元列 = 1", rref["output"])
        self.assertEqual(artifact(rref)["data"]["pivots"], [1])
        rank = run_tool("math_linalg", {"action": "rank", "matrix": [[1, 2, 3], [2, 4, 6]]})
        self.assertIn("rank(A) = 1", rank["output"])
        trace = run_tool("math_linalg", {"action": "trace", "matrix": [[1, 2, 3], [4, 5, 6]]})
        self.assertEqual(trace["output"], "迹 tr(A) = 6\n校验：主对角线元素之和。")
        trans = run_tool("math_linalg", {"action": "transpose", "matrix": [[1, 2, 3], [4, 5, 6]]})
        self.assertEqual(trans["output"], "转置矩阵已求出（3×2）\n[1, 4]\n[2, 5]\n[3, 6]\n校验：转置两次恢复原矩阵。")

    def test_vectors_and_errors(self):
        dot = run_tool("math_linalg", {"action": "dot", "vector": [1, 2, 3], "vector_b": [4, 5, 6]})
        self.assertEqual(dot["output"], "点积 a·b = 32\n校验：Σa_i b_i 直接求和。")
        self.assertEqual(artifact(dot)["data"], {"dot": 32})
        cross = run_tool("math_linalg", {"action": "cross", "vector": [1, 0, 0], "vector_b": [0, 1, 0]})
        self.assertEqual(cross["output"], "叉积 a×b = (0, 0, 1)\n校验：与 a、b 的正交性：a·c = 0，b·c = 0。")
        self.assertEqual(artifact(cross)["data"], {"cross": [0, 0, 1]})
        norm = run_tool("math_linalg", {"action": "norm", "vector": [3, 4]})
        self.assertEqual(norm["output"], "向量范数 ‖v‖ = 5；向量 = (3, 4)\n校验：欧几里得范数 √(Σv_i²)。")

        cases = [
            ({"action": "determinant"}, "matrix 需要二维矩阵"),
            ({"action": "determinant", "matrix": [[1, 2], [3]]}, "矩阵各行列数必须一致。"),
            ({"action": "determinant", "matrix": [[1, "x"]]}, "第 1 行第 2 列不是有效数字"),
            ({"action": "inverse", "matrix": [[1, 2, 3], [4, 5, 6]]}, "逆矩阵只适用于方阵。"),
            ({"action": "eigen", "matrix": [[1 if i == j else 0 for j in range(7)] for i in range(7)]}, "支持 6 阶以内矩阵"),
            ({"action": "solve", "matrix": [[1, 2]], "vector": ["x", 2]}, "数组第 1 项不是有效数字。"),
            ({"action": "multiply", "matrix": [[1, 2], [3, 4]], "matrix_b": [[1, 2, 3], [4, 5, 6], [7, 8, 9]]}, "矩阵乘法维度不匹配：左矩阵列数 2，右矩阵行数 3。"),
            ({"action": "cross", "vector": [1, 2], "vector_b": [3, 4]}, "叉积仅适用于三维向量。"),
            ({"action": "least_squares", "matrix": [[1, 1], [2, 2], [3, 3]], "vector": [1, 2, 3]}, "正规方程奇异或欠定"),
            ({"action": "bogus"}, "不支持的 action：bogus。可用 determinant"),
        ]
        for args, needle in cases:
            env = run_tool("math_linalg", args)
            self.assertTrue(env["isError"], args)
            self.assertEqual(env["artifact"], "", args)
            self.assertIn("线性代数 失败：", env["output"], args)
            self.assertIn(needle, env["output"], args)


class MathStatsTests(unittest.TestCase):
    def test_describe_quantile_and_single_sample_null_fields(self):
        env = run_tool("math_stats", {"action": "describe", "data": [1, 2, 3, 4, 5]})
        self.assertFalse(env["isError"])
        self.assertEqual(env["output"], "样本量 n=5，均值 3，中位数 3，标准差 1.5811388，极差 4\n校验：Σx = 15 = mean×n = 15；Q1=2，Q3=4，IQR=2。")
        art = artifact(env)
        self.assertEqual(art["data"]["mean"], 3)
        self.assertEqual(art["data"]["std_sample"], 1.58113883)
        self.assertEqual(art["data"]["variance_population"], 2)
        self.assertEqual(art["latex"], "\\bar{x}=3,\\quad s=1.5811388")
        self.assertEqual(art["assumptions"], "")

        single = run_tool("math_stats", {"action": "describe", "data": [7]})
        self.assertFalse(single["isError"])
        self.assertIn("标准差 —", single["output"])
        single_data = artifact(single)["data"]
        self.assertNotIn("variance_sample", single_data)
        self.assertNotIn("std_sample", single_data)
        self.assertEqual(single_data["count"], 1)
        self.assertEqual(artifact(single)["latex"], "\\bar{x}=7,\\quad s=\\text{—")

        quant = run_tool("math_stats", {"action": "quantile", "data": [1, 10, 100, 1000], "q": 0.4})
        self.assertEqual(quant["output"], "0.4 分位数 = 28\n校验：位于排序后第 1.2000000000000002 个插值位置（0 起始），共 4 个数据。")
        self.assertEqual(artifact(quant)["data"], {"quantile": 0.4, "value": 28})
        self.assertNotIn("latex", artifact(quant))

    def test_distribution_modes_and_errors(self):
        normal = run_tool("math_stats", {"action": "distribution", "distribution": "normal", "mode": "cdf", "x": 1})
        self.assertEqual(normal["output"], "NORMAL 分布：累积概率 F(1.0) = 0.84134474\n校验：CDF 值应在 [0,1] 内：实际 0.84134474，满足。")
        self.assertEqual(artifact(normal)["data"]["value"], 0.8413447362)
        self.assertEqual(artifact(normal)["latex"], "normal\\text{ 分布},\\ cdf = 0.84134474")
        q = run_tool("math_stats", {"action": "distribution", "distribution": "normal", "mode": "quantile", "p": 0.975})
        self.assertFalse(q["isError"])
        self.assertAlmostEqual(artifact(q)["data"]["value"], 1.9599628033, places=9)
        between = run_tool("math_stats", {"action": "distribution", "distribution": "normal", "mode": "probability_between", "lower": -1, "upper": 1})
        self.assertFalse(between["isError"])
        self.assertEqual(artifact(between)["data"]["lower"], -1)
        self.assertIn("概率 P(-1.0 ≤ X ≤ 1.0)", between["output"])

        binom = run_tool("math_stats", {"action": "distribution", "distribution": "binomial", "mode": "pdf", "x": 2, "dist_params": {"n": 5, "p": 0.5}})
        self.assertEqual(artifact(binom)["data"]["value"], 0.3125)
        poisson = run_tool("math_stats", {"action": "distribution", "distribution": "poisson", "mode": "cdf", "x": 2, "dist_params": {"lambda": 2}})
        self.assertFalse(poisson["isError"])
        self.assertEqual(artifact(poisson)["data"]["value"], 0.6766764162)
        uniform = run_tool("math_stats", {"action": "distribution", "distribution": "uniform", "mode": "quantile", "p": 0.25, "dist_params": {"a": 2, "b": 10}})
        self.assertEqual(artifact(uniform)["data"]["value"], 4)
        exp = run_tool("math_stats", {"action": "distribution", "distribution": "exponential", "mode": "cdf", "x": 1, "dist_params": {"lambda": 2}})
        self.assertFalse(exp["isError"])
        self.assertIn("EXPONENTIAL 分布", exp["output"])
        t = run_tool("math_stats", {"action": "distribution", "distribution": "t", "mode": "quantile", "p": 0.975, "dist_params": {"df": 10}})
        self.assertFalse(t["isError"])
        self.assertGreater(artifact(t)["data"]["value"], 2.0)
        chi = run_tool("math_stats", {"action": "distribution", "distribution": "chi2", "mode": "cdf", "x": 5, "dist_params": {"df": 3}})
        self.assertFalse(chi["isError"])
        self.assertIn("CHI2 分布", chi["output"])

        # 原 Kotlin inverseNormal 在 p<=0.02425 或 p>=0.97575 时越界，Python 保持一致错误文案
        tail = run_tool("math_stats", {"action": "distribution", "distribution": "normal", "mode": "quantile", "p": 0.99})
        self.assertTrue(tail["isError"])
        self.assertEqual(tail["output"], "概率统计 内部错误：Index 4 out of bounds for length 4")
        self.assertEqual(tail["artifact"], "")

        cases = [
            ({"action": "distribution", "mode": "cdf", "x": 0}, "distribution 需要 distribution 名称。"),
            ({"action": "distribution", "distribution": "beta", "mode": "cdf", "x": 0.5}, "不支持的分布：beta。"),
            ({"action": "distribution", "distribution": "normal", "mode": "median", "x": 0}, "不支持的 mode：median。"),
            ({"action": "distribution", "distribution": "normal", "mode": "pdf"}, "pdf 需要 x。"),
            ({"action": "distribution", "distribution": "normal", "mode": "probability_between", "lower": 2, "upper": 1}, "upper 必须不小于 lower。"),
            ({"action": "distribution", "distribution": "normal", "mode": "cdf", "x": 0, "dist_params": {"sigma": 0}}, "正态分布的标准差必须为正。"),
            ({"action": "distribution", "distribution": "binomial", "mode": "pdf", "x": 2, "dist_params": {"n": 5, "p": 1.5}}, "二项分布的 p 必须在 [0, 1]。"),
            ({"action": "distribution", "distribution": "poisson", "mode": "cdf", "x": 1, "dist_params": {"lambda": 0}}, "泊松分布的 λ 必须为正。"),
            ({"action": "distribution", "distribution": "t", "mode": "pdf", "x": 0, "dist_params": {"df": 0}}, "t 分布自由度必须为正。"),
            ({"action": "distribution", "distribution": "chi2", "mode": "cdf", "x": 1, "dist_params": {"df": 0}}, "卡方分布自由度必须为正。"),
        ]
        for args, needle in cases:
            env = run_tool("math_stats", args)
            self.assertTrue(env["isError"], args)
            self.assertEqual(env["artifact"], "", args)
            self.assertIn("概率统计 失败：", env["output"], args)
            self.assertIn(needle, env["output"], args)

    def test_interval_and_t_tests(self):
        interval = run_tool("math_stats", {"action": "interval", "data": [10, 12, 13, 11, 14]})
        self.assertEqual(interval["output"], "95% 置信区间：[10.036757, 13.963243]\n校验：样本均值 12 位于区间中点；使用样本标准差与 t 分布（df=4）。")
        art = artifact(interval)
        self.assertEqual(art["data"]["confidence"], 0.95)
        self.assertEqual(art["data"]["margin"], 1.96324316)
        self.assertEqual(art["assumptions"], "默认使用双侧检验/样本统计量；请结合数据来源判断显著性。")
        known = run_tool("math_stats", {"action": "interval", "data": [10, 12, 13, 11, 14], "sigma": 2})
        self.assertFalse(known["isError"])
        self.assertIn("已知 σ=2，使用正态分位数", known["output"])

        one = run_tool("math_stats", {"action": "t_test", "test": "one_sample", "data": [10, 11, 12, 10.5, 11.5], "mu": 10})
        self.assertEqual(one["output"], "单样本 t 检验（H0: μ = 10）：t = 2.8284271，df = 4，p = 0.047420656；p < 0.05，在 0.05 水平下拒绝原假设\n· 样本均值 = 11\n· 样本标准差 = 0.79056942\n· 样本量 n = 5\n校验：p 值由 t 分布双侧尾部概率计算：2(1-F_t(|t|,df))；p∈[0,1]，实际 p=0.047420656。")
        one_art = artifact(one)
        self.assertEqual(one_art["steps"][0], {"title": "检验细节", "latex": "样本均值 = 11", "rule": "统计检验", "verified": True, "detail": ""})
        self.assertEqual(len(one_art["steps"]), 3)
        two = run_tool("math_stats", {"action": "t_test", "test": "two_sample", "data": [1, 2, 3, 4, 5], "data2": [2, 4, 6, 8, 10]})
        self.assertFalse(two["isError"])
        self.assertIn("Welch 两独立样本 t 检验", two["output"])
        paired = run_tool("math_stats", {"action": "t_test", "test": "paired", "data": [10, 12, 14, 16, 18], "data2": [8, 11, 12, 13, 15]})
        self.assertEqual(paired["output"], "配对样本 t 检验（H0: 差值均值 = 0）：t = 5.8797473，df = 4，p = 0.0041810721；p < 0.01，在 0.01 水平下显著拒绝原假设\n· 平均差值 = 2.2\n· 配对数 = 5\n校验：p 值由 t 分布双侧尾部概率计算：2(1-F_t(|t|,df))；p∈[0,1]，实际 p=0.0041810721。")

        cases = [
            ({"action": "interval", "data": [1]}, "置信区间至少需要 2 个样本点。"),
            ({"action": "interval", "data": [1, 2, 3], "confidence": 1}, "置信水平必须在 (0, 1) 内"),
            ({"action": "t_test", "test": "anova", "data": [1, 2, 3]}, "test 需为 one_sample、two_sample 或 paired。"),
            ({"action": "t_test", "test": "one_sample", "data": [2, 2, 2]}, "样本标准差为 0，无法进行 t 检验。"),
            ({"action": "t_test", "test": "paired", "data": [1, 2, 3], "data2": [1, 2]}, "配对 t 检验要求两组数据长度相同且至少 2 对。"),
            ({"action": "t_test", "test": "two_sample", "data": [1, 1, 1], "data2": [2, 2, 2]}, "两组样本方差都为 0，无法进行 t 检验。"),
        ]
        for args, needle in cases:
            env = run_tool("math_stats", args)
            self.assertTrue(env["isError"], args)
            self.assertEqual(env["artifact"], "", args)
            self.assertIn(needle, env["output"], args)

    def test_correlation_regression_and_errors(self):
        corr = run_tool("math_stats", {"action": "correlation", "data": [1, 2, 3, 4, 5], "data2": [2, 4, 6, 8, 10]})
        self.assertEqual(corr["output"], "Pearson 相关系数 r = 1（正强相关），样本协方差 = 5\n校验：|r| ≤ 1 检查：|r|=1；协方差用 n-1 分母。")
        self.assertEqual(artifact(corr)["data"], {"r": 1, "covariance": 5, "n": 5})
        negative = run_tool("math_stats", {"action": "correlation", "data": [1, 2, 3, 4, 5], "data2": [5, 4, 3, 2, 1]})
        self.assertIn("r = -1（负强相关）", negative["output"])

        reg = run_tool("math_stats", {"action": "regression", "data": [0, 1, 2, 3], "data2": [1, 3, 7, 13], "degree": 2})
        self.assertEqual(reg["output"], "2 次多项式回归：y ≈ 1 + 1x + 1x^2；R² = 1，RMSE = 0\n校验：R² = 1 - SSE/SST = 1；残差均方根 RMSE = 0（样本 n=4）。")
        reg_art = artifact(reg)
        self.assertEqual(reg_art["data"], {"coefficients": [1, 1, 1], "r_squared": 1, "rmse": 0, "polynomial": "1 + 1x + 1x^2"})
        self.assertEqual(reg_art["latex"], "1 + 1x + 1x^2")

        cases = [
            ({"action": "correlation", "data": [1, 2, 3], "data2": [1, 2]}, "correlation 要求 data 与 data2 长度相同。"),
            ({"action": "correlation", "data": [1, 1, 1], "data2": [1, 2, 3]}, "存在常数序列，相关系数无定义。"),
            ({"action": "regression", "data": [1, 2, 3], "data2": [1, 2], "degree": 1}, "regression 要求 data(x) 与 data2(y) 长度相同。"),
            ({"action": "regression", "data": [1, 2, 3], "data2": [1, 2, 3], "degree": 0}, "多项式回归次数必须在 1 到 8 之间。"),
            ({"action": "regression", "data": [1, 2, 3], "data2": [1, 2, 3], "degree": 3}, "样本点数必须大于多项式次数"),
            ({"action": "regression", "data": [1, 1, 1], "data2": [1, 2, 3], "degree": 1}, "正规方程奇异或欠定"),
            ({"action": "describe", "data": []}, "data 不能为空数组。"),
            ({"action": "bogus"}, "不支持的 action：bogus。可用 describe"),
        ]
        for args, needle in cases:
            env = run_tool("math_stats", args)
            self.assertTrue(env["isError"], args)
            self.assertEqual(env["artifact"], "", args)
            self.assertIn("概率统计 失败：", env["output"], args)
            self.assertIn(needle, env["output"], args)


if __name__ == "__main__":
    unittest.main()
