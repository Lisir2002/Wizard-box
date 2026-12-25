# Picnic / LowMC 保留资源

BouncyCastle `bcprov-jdk18on` 1.86 起移除了 Picnic 与 LowMC 的类与查表资源。
为遵守“保留密码学多样性资产、不因算法退场而清空演进线索”的设计约定，
这里按原路径保留 `bcprov-jdk18on` 1.78.1 的三份 LowMC 低层查表数据
（`lowmcL1/L3/L5.bin.properties`，SHA-256 见 `docs/post-quantum-signing.md`）。

它们不会被生产验签路径加载：当前生产双签为 Ed25519 + ML-DSA-44；
Picnic/LowMC 仅作为保留研究资产随包归档，期待未来若重新评估哈希签名路线时可直接取用。
