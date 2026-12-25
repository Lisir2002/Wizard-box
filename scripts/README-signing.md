# 清单签名与验签（Ed25519 + ML-DSA-44 双签信封）

清单（`kernel.json`、`version.json`、`fonts/fonts.json`）只带 SHA-256 摘要时，
摘要与清单同通道下发，镜像可以整套替换来绕过校验。因此发布前对清单做两层签名，
客户端内置公钥，解析前验签；镜像只当传输通道。

- **旧版旁路签名** `<清单>.sig`：Ed25519 直接签清单原始字节，供旧客户端兼容；
- **新版双签信封** `<清单>.envelope.json`：域分离信封，Ed25519 与 ML-DSA-44 对同一份
  规范化消息双签，新客户端优先验证信封，两者缺一或任一失败即拒绝使用清单。

设计哲学与四阶段路线见 `docs/post-quantum-signing.md`。

## 依赖

- 生成 Ed25519 与旧版签名：Python `cryptography`（没有时回退 `openssl` 3.x）。
- 生成/验证 ML-DSA-44：需要包含 `cryptography.hazmat.primitives.asymmetric.mldsa`
  的 Python `cryptography`（本机为 51.0.1）；本机 `openssl` 3.0.2 不支持 ML-DSA，不做回退。

```bash
pip3 install cryptography
```

## 生成密钥对

```bash
python3 scripts/sign-manifest.py generate-key
python3 scripts/sign-manifest.py generate-pq-key
```

- Ed25519 私钥：`keys/manifest_ed25519.pem`（0600，PKCS8 PEM），公钥 `keys/manifest_ed25519.pub`
  （base64 单行 32 字节裸公钥）。
- ML-DSA-44 私钥：`keys/manifest_mldsa44.pem`（0600，128 字节 PKCS8 PEM），公钥
  `keys/manifest_mldsa44.pub`（base64 单行 1312 字节裸公钥）。
- `keys/` 已列入 `.gitignore`，**私钥绝不提交进仓库、不上云、不随构建分发**。
- 脚本不覆盖已有私钥；重新生成前先手动移走旧密钥。

## 双签清单

```bash
python3 scripts/sign-manifest.py sign-dual kernel.json fonts/fonts.json
```

- 默认读取 `keys/manifest_ed25519.pem` 与 `keys/manifest_mldsa44.pem`，可用 `--key` /
  `--pq-key` 指定；签名域按文件名推断（`kernel.json`→`kernel`、`version.json`→`version`、
  `fonts.json`→`fonts`），必要时用 `--domain` 显式指定。
- 轮换新密钥时用 `--ed-key-id` / `--pq-key-id` 显式指定新 keyId，并同步把新公钥与
  相同 keyId 加入 `ManifestVerifier.kt` 的信任表。
- 每个清单同时产出/覆盖两件旁路文件：

| 清单 | 旧版兼容签名 | 新版双签信封 |
| --- | --- | --- |
| `kernel.json` | `kernel.json.sig` | `kernel.json.envelope.json` |
| `version.json` | `version.json.sig` | `version.json.envelope.json` |
| `fonts/fonts.json` | `fonts/fonts.json.sig` | `fonts/fonts.json.envelope.json` |

- `version.json` 由发布流程（CI）在发版时生成到 `build/notes/version.json`，不入库，
  发版时对它执行：
  `python3 scripts/sign-manifest.py sign-dual build/notes/version.json --key ... --pq-key ...`。

### 信封格式 `wmb-signature-v2`

```json
{
  "format": "wmb-signature-v2",
  "payload": {
    "domain": "kernel",
    "file": "kernel.json",
    "sha256": "<清单原始字节的小写十六进制摘要>"
  },
  "signatures": [
    { "alg": "ed25519", "keyId": "wmb-ed25519-2026-12-25", "sig": "<base64>" },
    { "alg": "ml-dsa-44", "keyId": "wmb-mldsa44-2026-12-25", "sig": "<base64>" }
  ]
}
```

规范化签名字节固定为四行 UTF-8 文本（末尾带换行），避免 JSON 字段顺序差异：

```text
WMB-MANIFEST-V2
<domain>
<manifest fileName>
<payload sha256 lowercase hex>
```

`payload.sha256` 必须是清单原始字节摘要；域、文件名、摘要不匹配、未知或重复算法、
错误 `keyId`、任一签名缺失或验签失败都直接拒绝。Ed25519 签名 64 字节，
ML-DSA-44 公钥 1312 字节、签名 2420 字节。

## 客户端行为

- **强制双签阈值**：`ManifestVerifier.DUAL_SIGN_REQUIRED_VERSION_CODE = 1`，当前 app
  版本（versionCode 1）起不再接受仅旧版 `.sig` 的清单；`legacyFallbackAllowed()` 为
  false 时，信封返回 404 直接判该线路失败，不下载、不验证 `.sig`。
- 三个下载器（`KernelUpdater`、`AppUpdater`、`FontCatalog`）统一走 `ManifestVerifier.verifyManifest`：
  先按 `<清单 URL>.envelope.json` 拉双签信封；信封缺失即失败。
- 信封存在但无效时**绝不回退** `.sig`；其他网络错误不静默降级。旧 `.sig` 仍随清单发布，
  只供旧客户端读取，不参与新客户端的降级路径。
- 字体目录本地缓存同样要求 `catalog.json.envelope.json`；只有旧 `.sig` 的缓存会被忽略并重新拉取。
- 验签使用下载的**原始字节**；失败记 `WizardLogger` 日志并走失败路径，不静默继续。
- 每次双签通过会记录 `Ed25519 x ms，ML-DSA-44 y ms，合计 z ms`，真机耗时可直接从运行日志采集。

## 本地自查

```bash
python3 scripts/sign-manifest.py verify keys/manifest_ed25519.pub kernel.json kernel.json.sig
python3 scripts/sign-manifest.py verify-envelope \
  keys/manifest_ed25519.pub keys/manifest_mldsa44.pub \
  kernel.json kernel.json.envelope.json
```

## 公钥状态与密钥轮换

`ManifestVerifier.kt` 内置：

- **信封信任表（仅 ACTIVE）**：
  - Ed25519 公钥 `2026-12-25`（`wmb-ed25519-2026-12-25`）：当前 `kernel.json`、
    `fonts/fonts.json`、`version.json` 双签信封使用；
  - ML-DSA-44 公钥 `2026-12-25`（`wmb-mldsa44-2026-12-25`）：当前双签信封使用。
- **旧 `.sig` 兼容集合**：Ed25519 `2026-12-15`（`wmb-ed25519-2026-12-15`）与
  `2026-12-25`。`2026-12-15` 已退出新信封签发，只用于验证历史 `.sig`。
- 信任窗口以 app 版本和信任表状态为准，不读取设备本地时间。

只有**轮换密钥**（私钥泄露、合规换钥等）时才替换公钥：

1. `generate-key` / `generate-pq-key` 生成新密钥对（先移走旧私钥），私钥离线妥善保管；
2. 把新公钥以新 `keyId` 加入 `ManifestVerifier.kt` 的 `ED25519_ENVELOPE_KEYS_BY_ID` /
   `MLDSA44_ENVELOPE_KEYS_BY_ID` 信任表，旧钥暂时保留（重叠窗口）；
3. 用新私钥 `sign-dual --ed-key-id <新> --pq-key-id <新>` 重签全部清单
   （含发版时的 `version.json`）并提交/上传 `.sig` 与 `.envelope.json`；
4. 待旧版本用户覆盖率达标后，把旧钥从信封信任表移到退场状态，仅留 `.sig` 兼容集合；
5. `git status` 确认没有 `keys/` 或任何私钥文件出现在变更里。

## 密钥应急处置

### 私钥疑似泄露

1. 立即停止发版：暂停 Release 工作流，吊销泄露的 GitHub 凭据并轮换 Actions Secrets
   （`release` 环境下的 `MANIFEST_SIGNING_KEY`、`MANIFEST_MLDSA44_KEY`、keystore 相关密钥）。
2. 用 `generate-key` / `generate-pq-key` 生成新密钥对，按上文替换 `ManifestVerifier.kt` 公钥常量与 `keyId`。
3. 用新私钥 `sign-dual` 重签 `kernel.json`、`fonts/fonts.json`，提交新公钥与 `.sig` / `.envelope.json`。
4. 提升 `versionCode` 发布强制升级版本（必要时在客户端增加最低版本提示）。
5. 在 Release 页面公告换钥原因与新公钥指纹。

### 计划内轮换

客户端按 `keyId` 选择内置公钥，已支持新旧公钥并存：先发布同时信任新旧两套密钥的版本，
新签名同时写入新 `keyId`，待旧版本用户覆盖率达标后再从内置信任列表移除旧公钥。
旧 Ed25519 公钥 `2026-12-15` 已按此流程退出信封信任表，仅保留旧 `.sig` 兼容验签。
