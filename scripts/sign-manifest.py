#!/usr/bin/env python3
"""清单离线签名工具（Ed25519 + ML-DSA-44 双签信封）。

清单（kernel.json / version.json / fonts/fonts.json）只带 SHA-256 摘要时，
摘要与清单同通道下发，镜像可以整套替换来绕过下载校验。
这里对清单做两层签名：

1. 旧版 `<name>.sig`：Ed25519 直接签清单原始字节，供旧客户端兼容；
2. 新版 `<name>.envelope.json`：域分离信封，Ed25519 与 ML-DSA-44 对同一份
   规范化消息双签；新客户端优先验信封，信封存在但无效时绝不回退旧签名。

规范化消息固定为四行 UTF-8 文本（末尾带换行）：

    WMB-MANIFEST-V2
    <domain>
    <manifest fileName>
    <payload sha256 lowercase hex>

用法：
  python3 scripts/sign-manifest.py generate-key [--out keys]      # Ed25519 密钥对
  python3 scripts/sign-manifest.py generate-pq-key [--out keys]   # ML-DSA-44 密钥对
  python3 scripts/sign-manifest.py sign <manifest.json> [...] [--key 私钥.pem]
  python3 scripts/sign-manifest.py sign-dual <manifest.json> [...]
      [--key 私钥.pem] [--pq-key keys/manifest_mldsa44.pem] [--domain kernel]
  python3 scripts/sign-manifest.py verify <public_ed.txt> <manifest.json> <sig>
  python3 scripts/sign-manifest.py verify-envelope <public_ed.txt> <public_pq.txt> \\
      <manifest.json> <envelope.json> [--domain kernel]

私钥只落本机 `keys/`（已 gitignore），绝不入库、不上云；公钥文件为单行 base64 裸钥。
"""

import argparse
import base64
import hashlib
import json
import subprocess
import sys
import tempfile
from pathlib import Path

try:
    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric.ed25519 import (
        Ed25519PrivateKey,
        Ed25519PublicKey,
    )

    HAS_CRYPTOGRAPHY = True
except ImportError:
    HAS_CRYPTOGRAPHY = False

try:
    from cryptography.hazmat.primitives.asymmetric import mldsa

    HAS_MLDSA = True
except ImportError:
    HAS_MLDSA = False

# Ed25519 的 SPKI DER 公钥头：302a300506032b6570032100 || 32 字节裸公钥
SPKI_PREFIX = bytes.fromhex("302a300506032b6570032100")

SIG_SUFFIX = ".sig"
ENVELOPE_SUFFIX = ".envelope.json"
ENVELOPE_FORMAT = "wmb-signature-v2"
ENVELOPE_PREFIX = "WMB-MANIFEST-V2"
MLDSA44_KEY_ID = "wmb-mldsa44-2026-12-25"
ED25519_KEY_IDS = {
    "DxaGt51oAwGeAPjOYFEbZRlnYE/U9exLLbi0jBowkvk=": "wmb-ed25519-2026-12-25",
    "gb1U2I4ZFqW5CAeHEofsbMrOi/0jo0xW/CCP+Vw2pYY=": "wmb-ed25519-2026-12-15",
}
DOMAIN_BY_FILE = {
    "kernel.json": "kernel",
    "fonts.json": "fonts",
    "version.json": "version",
    "rootfs.json": "rootfs",
}

MLDSA44_PUBLIC_BYTES = 1312
MLDSA44_SIGNATURE_BYTES = 2420


def die(message: str) -> "None":
    print(f"错误：{message}", file=sys.stderr)
    raise SystemExit(1)


def load_private_pem(path: Path) -> bytes:
    if not path.is_file():
        die(f"私钥不存在：{path}")
    return path.read_bytes()


def raw_public_from_pem(private_pem: bytes) -> bytes:
    """从 Ed25519 私钥 PEM 取出 32 字节裸公钥。"""
    if HAS_CRYPTOGRAPHY:
        key = serialization.load_pem_private_key(private_pem, password=None)
        return key.public_key().public_bytes(
            serialization.Encoding.Raw,
            serialization.PublicFormat.Raw,
        )
    with tempfile_private(private_pem) as pem_path:
        der = run_openssl(["pkey", "-in", str(pem_path), "-pubout", "-outform", "DER"])
    if len(der) != 44 or not der.startswith(SPKI_PREFIX):
        die("无法从私钥解析 Ed25519 公钥")
    return der[-32:]


def load_pq_private(path: Path):
    if not HAS_MLDSA:
        die("当前 Python cryptography 不支持 ML-DSA；请升级 cryptography 到包含 mldsa 的版本")
    pem = load_private_pem(path)
    key = serialization.load_pem_private_key(pem, password=None)
    if not isinstance(key, mldsa.MLDSA44PrivateKey):
        die(f"不是 ML-DSA-44 私钥：{path}")
    return key


def pq_public_raw(key) -> bytes:
    return key.public_key().public_bytes_raw()


def sign_mldsa44(key, payload: bytes) -> bytes:
    return key.sign(payload)


def verify_mldsa44(public_raw: bytes, payload: bytes, signature: bytes) -> bool:
    if len(public_raw) != MLDSA44_PUBLIC_BYTES or len(signature) != MLDSA44_SIGNATURE_BYTES:
        return False
    if not HAS_MLDSA:
        return False
    try:
        mldsa.MLDSA44PublicKey.from_public_bytes(public_raw).verify(signature, payload)
        return True
    except Exception:
        return False


class tempfile_private:
    """openssl 回退路径：把私钥临时落盘再调用命令行。"""

    def __init__(self, pem: bytes):
        self.pem = pem
        self.path = None

    def __enter__(self) -> Path:
        handle = tempfile.NamedTemporaryFile(suffix=".pem", delete=False)
        handle.write(self.pem)
        handle.close()
        self.path = Path(handle.name)
        self.path.chmod(0o600)
        return self.path

    def __exit__(self, *exc) -> None:
        if self.path is not None:
            self.path.unlink(missing_ok=True)


def run_openssl(args: "list[str]") -> bytes:
    try:
        result = subprocess.run(
            ["openssl", *args],
            check=True,
            capture_output=True,
        )
    except FileNotFoundError:
        die("既没有安装 Python cryptography，也没有 openssl 命令行")
    except subprocess.CalledProcessError as error:
        die(f"openssl 调用失败：{error.stderr.decode(errors='replace').strip()}")
    return result.stdout


def sign_raw(private_pem: bytes, payload: bytes) -> bytes:
    """对原文做 Ed25519 签名，返回 64 字节裸签名。"""
    if HAS_CRYPTOGRAPHY:
        key = serialization.load_pem_private_key(private_pem, password=None)
        return key.sign(payload)
    with tempfile_private(private_pem) as pem_path:
        msg = tempfile.NamedTemporaryFile(suffix=".bin", delete=False)
        msg.write(payload)
        msg.close()
        sig_path = Path(msg.name + ".sig")
        try:
            run_openssl(
                [
                    "pkeyutl",
                    "-sign",
                    "-inkey",
                    str(pem_path),
                    "-rawin",
                    "-in",
                    msg.name,
                    "-out",
                    str(sig_path),
                ]
            )
            return sig_path.read_bytes()
        finally:
            Path(msg.name).unlink(missing_ok=True)
            sig_path.unlink(missing_ok=True)


def verify_ed25519_raw(public_raw: bytes, payload: bytes, signature: bytes) -> bool:
    """验签：公钥是 32 字节裸公钥，签名是 64 字节。"""
    if len(public_raw) != 32 or len(signature) != 64:
        return False
    if HAS_CRYPTOGRAPHY:
        try:
            key = Ed25519PublicKey.from_public_bytes(public_raw)
            key.verify(signature, payload)
            return True
        except Exception:
            return False
    spki = SPKI_PREFIX + public_raw
    der_b64 = base64.b64encode(spki).decode()
    pem = (
        "-----BEGIN PUBLIC KEY-----\n"
        + "\n".join(der_b64[i : i + 64] for i in range(0, len(der_b64), 64))
        + "\n-----END PUBLIC KEY-----\n"
    )
    with tempfile.TemporaryDirectory() as tmp:
        tmpdir = Path(tmp)
        (tmpdir / "pub.pem").write_text(pem)
        (tmpdir / "msg.bin").write_bytes(payload)
        (tmpdir / "msg.sig").write_bytes(signature)
        result = subprocess.run(
            [
                "openssl",
                "pkeyutl",
                "-verify",
                "-pubin",
                "-inkey",
                str(tmpdir / "pub.pem"),
                "-rawin",
                "-in",
                str(tmpdir / "msg.bin"),
                "-sigfile",
                str(tmpdir / "msg.sig"),
            ],
            capture_output=True,
        )
        return result.returncode == 0


def canonical_message(domain: str, file_name: str, sha256_hex: str) -> bytes:
    return f"{ENVELOPE_PREFIX}\n{domain}\n{file_name}\n{sha256_hex}\n".encode("utf-8")


def resolve_domain(manifest: Path, explicit: "str | None") -> str:
    domain = explicit or DOMAIN_BY_FILE.get(manifest.name)
    if not domain:
        die(f"无法从文件名推断签名域：{manifest.name}，请用 --domain 指定")
    return domain


def load_public_b64(path: Path, label: str) -> bytes:
    if not path.is_file():
        die(f"{label}公钥不存在：{path}")
    token = path.read_text().strip()
    try:
        return base64.b64decode(token, validate=True)
    except Exception:
        die(f"{label}公钥不是合法 base64：{path}")


def cmd_keygen(out_dir: Path) -> None:
    """生成 Ed25519 发布密钥对。私钥只落本机，公钥打印为 Kotlin 常量。"""
    out_dir.mkdir(parents=True, exist_ok=True)
    private_path = out_dir / "manifest_ed25519.pem"
    public_path = out_dir / "manifest_ed25519.pub"
    if private_path.exists():
        die(f"{private_path} 已存在，先手动移走再生成新密钥")
    if HAS_CRYPTOGRAPHY:
        key = Ed25519PrivateKey.generate()
        private_pem = key.private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption(),
        )
    else:
        private_pem = run_openssl(["genpkey", "-algorithm", "ed25519"])
    private_path.write_bytes(private_pem)
    private_path.chmod(0o600)
    public_raw = raw_public_from_pem(private_pem)
    public_b64 = base64.b64encode(public_raw).decode()
    public_path.write_text(public_b64 + "\n")
    print(f"私钥：{private_path}（0600，绝不入库）")
    print(f"公钥：{public_path}")
    print("把下面这行替换进 ManifestVerifier.kt：")
    print(f'    const val MANIFEST_PUBLIC_KEY_BASE64: String = "{public_b64}"')


def cmd_generate_pq_key(out_dir: Path) -> None:
    """生成 ML-DSA-44 发布密钥对。私钥只落本机。"""
    if not HAS_MLDSA:
        die("当前 Python cryptography 不支持 ML-DSA；请升级 cryptography 到包含 mldsa 的版本")
    out_dir.mkdir(parents=True, exist_ok=True)
    private_path = out_dir / "manifest_mldsa44.pem"
    public_path = out_dir / "manifest_mldsa44.pub"
    if private_path.exists():
        die(f"{private_path} 已存在，先手动移走再生成新密钥")
    key = mldsa.MLDSA44PrivateKey.generate()
    private_pem = key.private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    )
    private_path.write_bytes(private_pem)
    private_path.chmod(0o600)
    public_raw = pq_public_raw(key)
    public_b64 = base64.b64encode(public_raw).decode()
    public_path.write_text(public_b64 + "\n")
    print(f"私钥：{private_path}（0600，绝不入库）")
    print(f"公钥：{public_path}（{len(public_raw)} 字节裸公钥）")
    print(f"签名 keyId：{MLDSA44_KEY_ID}")
    print("把公钥 base64 写入 ManifestVerifier.MANIFEST_MLDSA44_PUBLIC_KEY_BASE64。")


def cmd_pubkey(private_path: Path) -> None:
    private_pem = load_private_pem(private_path)
    public_b64 = base64.b64encode(raw_public_from_pem(private_pem)).decode()
    print(public_b64)
    print("Kotlin 常量：")
    print(f'    const val MANIFEST_PUBLIC_KEY_BASE64: String = "{public_b64}"')


def cmd_sign(private_path: Path, manifests: "list[Path]") -> None:
    private_pem = load_private_pem(private_path)
    for manifest in manifests:
        if not manifest.is_file():
            die(f"清单不存在：{manifest}")
        payload = manifest.read_bytes()
        signature = sign_raw(private_pem, payload)
        sig_path = Path(str(manifest) + SIG_SUFFIX)
        sig_path.write_text(base64.b64encode(signature).decode() + "\n")
        print(f"已签名（旧版 .sig）：{manifest} -> {sig_path.name}")


def cmd_sign_dual(
    ed_key_path: Path,
    pq_key_path: Path,
    manifests: "list[Path]",
    explicit_domain: "str | None" = None,
    ed_key_id_override: "str | None" = None,
    pq_key_id: str = MLDSA44_KEY_ID,
) -> None:
    ed_pem = load_private_pem(ed_key_path)
    ed_public_b64 = base64.b64encode(raw_public_from_pem(ed_pem)).decode()
    ed_key_id = ed_key_id_override or ED25519_KEY_IDS.get(ed_public_b64)
    if not ed_key_id:
        die(f"Ed25519 公钥没有登记 keyId：{ed_public_b64}；轮换时请用 --ed-key-id 显式指定")
    if not pq_key_id:
        die("ML-DSA-44 keyId 不能为空")
    pq_key = load_pq_private(pq_key_path)
    for manifest in manifests:
        if not manifest.is_file():
            die(f"清单不存在：{manifest}")
        payload = manifest.read_bytes()
        domain = resolve_domain(manifest, explicit_domain)

        legacy_sig = sign_raw(ed_pem, payload)
        sig_path = Path(str(manifest) + SIG_SUFFIX)
        sig_path.write_text(base64.b64encode(legacy_sig).decode() + "\n")

        sha256_hex = hashlib.sha256(payload).hexdigest()
        message = canonical_message(domain, manifest.name, sha256_hex)
        ed_sig = sign_raw(ed_pem, message)
        pq_sig = sign_mldsa44(pq_key, message)
        envelope = {
            "format": ENVELOPE_FORMAT,
            "payload": {
                "domain": domain,
                "file": manifest.name,
                "sha256": sha256_hex,
            },
            "signatures": [
                {
                    "alg": "ed25519",
                    "keyId": ed_key_id,
                    "sig": base64.b64encode(ed_sig).decode(),
                },
                {
                    "alg": "ml-dsa-44",
                    "keyId": pq_key_id,
                    "sig": base64.b64encode(pq_sig).decode(),
                },
            ],
        }
        envelope_path = Path(str(manifest) + ENVELOPE_SUFFIX)
        envelope_path.write_text(
            json.dumps(envelope, ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
        )
        print(f"已双签：{manifest} -> {sig_path.name} + {envelope_path.name}")


def cmd_verify(public_path: Path, manifest: Path, sig_path: Path) -> None:
    if not manifest.is_file():
        die(f"清单不存在：{manifest}")
    if not sig_path.is_file():
        die(f"签名不存在：{sig_path}")
    token = public_path.read_text().strip()
    if token.startswith("-----"):
        die(f"公钥文件须是 base64 单行裸公钥：{public_path}")
    public_raw = base64.b64decode(token)
    try:
        signature = base64.b64decode(sig_path.read_text().strip(), validate=True)
    except Exception:
        die(f"签名文件不是合法 base64：{sig_path}")
    if verify_ed25519_raw(public_raw, manifest.read_bytes(), signature):
        print(f"验签通过：{manifest}")
    else:
        die(f"验签失败：{manifest}")


def cmd_verify_envelope(
    ed_public_path: Path,
    pq_public_path: Path,
    manifest: Path,
    envelope_path: Path,
    explicit_domain: "str | None" = None,
) -> None:
    if not manifest.is_file():
        die(f"清单不存在：{manifest}")
    if not envelope_path.is_file():
        die(f"签名信封不存在：{envelope_path}")
    ed_public = load_public_b64(ed_public_path, "Ed25519")
    pq_public = load_public_b64(pq_public_path, "ML-DSA-44")
    try:
        envelope = json.loads(envelope_path.read_text(encoding="utf-8"))
    except Exception as error:
        die(f"签名信封不是合法 JSON：{error}")
    if envelope.get("format") != ENVELOPE_FORMAT:
        die(f"信封格式不是 {ENVELOPE_FORMAT}")
    payload = envelope.get("payload") or {}
    domain = resolve_domain(manifest, explicit_domain)
    if payload.get("domain") != domain or payload.get("file") != manifest.name:
        die(f"信封域不匹配：期望 {domain}/{manifest.name}，实际 {payload.get('domain')}/{payload.get('file')}")
    raw = manifest.read_bytes()
    sha256_hex = hashlib.sha256(raw).hexdigest()
    if payload.get("sha256") != sha256_hex:
        die("信封摘要与清单原文不匹配")
    by_alg = {}
    for item in envelope.get("signatures") or []:
        alg = item.get("alg")
        if alg in by_alg:
            die(f"信封重复声明算法：{alg}")
        by_alg[alg] = item
    message = canonical_message(domain, manifest.name, sha256_hex)
    ed = by_alg.get("ed25519")
    pq = by_alg.get("ml-dsa-44")
    if ed is None or pq is None:
        die("信封缺少 ed25519 或 ml-dsa-44 签名")
    try:
        ed_sig = base64.b64decode(ed.get("sig", ""), validate=True)
        pq_sig = base64.b64decode(pq.get("sig", ""), validate=True)
    except Exception:
        die("信封签名不是合法 base64")
    if not verify_ed25519_raw(ed_public, message, ed_sig):
        die("Ed25519 双签验签失败")
    if not verify_mldsa44(pq_public, message, pq_sig):
        die("ML-DSA-44 双签验签失败")
    print(f"双签验签通过：{manifest}")
    print(f"  domain={domain} file={manifest.name} sha256={sha256_hex}")
    print(f"  ed25519 keyId={ed.get('keyId')}  ml-dsa-44 keyId={pq.get('keyId')}")


def main() -> int:
    parser = argparse.ArgumentParser(description="清单 Ed25519 + ML-DSA-44 签名工具")
    sub = parser.add_subparsers(dest="command", required=True)

    p_keygen = sub.add_parser(
        "generate-key",
        aliases=["keygen"],
        help="生成 Ed25519 密钥对（私钥仅存本机）",
    )
    p_keygen.add_argument("--out", default="keys", help="输出目录，默认 keys/")

    p_pqgen = sub.add_parser("generate-pq-key", help="生成 ML-DSA-44 密钥对（私钥仅存本机）")
    p_pqgen.add_argument("--out", default="keys", help="输出目录，默认 keys/")

    p_sign = sub.add_parser("sign", help="给清单签名，输出旧版 <name>.sig")
    p_sign.add_argument("manifests", nargs="+", type=Path, help="清单 JSON 文件")
    p_sign.add_argument(
        "--key",
        type=Path,
        default=Path("keys/manifest_ed25519.pem"),
        help="Ed25519 私钥 PEM，默认 keys/manifest_ed25519.pem",
    )

    p_dual = sub.add_parser("sign-dual", help="同时生成旧版 .sig 与双签信封 .envelope.json")
    p_dual.add_argument("manifests", nargs="+", type=Path, help="清单 JSON 文件")
    p_dual.add_argument(
        "--key",
        type=Path,
        default=Path("keys/manifest_ed25519.pem"),
        help="Ed25519 私钥 PEM，默认 keys/manifest_ed25519.pem",
    )
    p_dual.add_argument(
        "--pq-key",
        type=Path,
        default=Path("keys/manifest_mldsa44.pem"),
        help="ML-DSA-44 私钥 PEM，默认 keys/manifest_mldsa44.pem",
    )
    p_dual.add_argument("--domain", default=None, help="签名域；默认按文件名推断")
    p_dual.add_argument("--ed-key-id", default=None, help="覆盖 Ed25519 keyId（轮换时显式指定）")
    p_dual.add_argument(
        "--pq-key-id",
        default=MLDSA44_KEY_ID,
        help=f"ML-DSA-44 keyId，默认 {MLDSA44_KEY_ID}",
    )

    p_pubkey = sub.add_parser("pubkey", help="打印 Ed25519 公钥与 Kotlin 常量")
    p_pubkey.add_argument("private", type=Path)

    p_verify = sub.add_parser("verify", help="校验旧版 .sig 清单签名")
    p_verify.add_argument("public", type=Path, help="base64 裸公钥文件")
    p_verify.add_argument("manifest", type=Path)
    p_verify.add_argument("sig", type=Path)

    p_verify_env = sub.add_parser("verify-envelope", help="校验双签信封")
    p_verify_env.add_argument("public_ed", type=Path, help="Ed25519 公钥文件")
    p_verify_env.add_argument("public_pq", type=Path, help="ML-DSA-44 公钥文件")
    p_verify_env.add_argument("manifest", type=Path)
    p_verify_env.add_argument("envelope", type=Path)
    p_verify_env.add_argument("--domain", default=None, help="签名域；默认按文件名推断")

    args = parser.parse_args()
    if args.command in ("generate-key", "keygen"):
        cmd_keygen(Path(args.out))
    elif args.command == "generate-pq-key":
        cmd_generate_pq_key(Path(args.out))
    elif args.command == "sign":
        cmd_sign(args.key, args.manifests)
    elif args.command == "sign-dual":
        cmd_sign_dual(
            args.key,
            args.pq_key,
            args.manifests,
            args.domain,
            args.ed_key_id,
            args.pq_key_id,
        )
    elif args.command == "pubkey":
        cmd_pubkey(args.private)
    elif args.command == "verify":
        cmd_verify(args.public, args.manifest, args.sig)
    elif args.command == "verify-envelope":
        cmd_verify_envelope(
            args.public_ed,
            args.public_pq,
            args.manifest,
            args.envelope,
            args.domain,
        )
    return 0


if __name__ == "__main__":
    sys.exit(main())