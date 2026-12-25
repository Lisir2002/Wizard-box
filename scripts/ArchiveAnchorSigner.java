import org.bouncycastle.crypto.AsymmetricCipherKeyPair;
import org.bouncycastle.crypto.generators.SLHDSAKeyPairGenerator;
import org.bouncycastle.crypto.params.MLDSAParameters;
import org.bouncycastle.crypto.params.MLDSAPrivateKeyParameters;
import org.bouncycastle.crypto.params.MLDSAPublicKeyParameters;
import org.bouncycastle.crypto.params.SLHDSAParameters;
import org.bouncycastle.crypto.params.SLHDSAPrivateKeyParameters;
import org.bouncycastle.crypto.params.SLHDSAPublicKeyParameters;
import org.bouncycastle.crypto.params.SLHDSAKeyGenerationParameters;
import org.bouncycastle.crypto.signers.Ed25519Signer;
import org.bouncycastle.crypto.signers.MLDSASigner;
import org.bouncycastle.crypto.signers.SLHDSASigner;
import org.bouncycastle.crypto.util.PrivateKeyFactory;
import org.bouncycastle.crypto.util.PrivateKeyInfoFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 归档锚点离线三签工具（Ed25519 + ML-DSA-44 + SLH-DSA-SHA2-192s）。
 *
 * 单文件 Java 17 源码启动，依赖 BouncyCastle 1.86：
 *   java -cp bcprov-jdk18on-1.86.jar scripts/ArchiveAnchorSigner.java <command> ...
 *
 * 命令：
 *   keygen [--out keys]
 *   sign --anchor archive-anchor.json [--out <anchor>.envelope.json]
 *        [--ed-key keys/manifest_ed25519.pem] [--ml-key keys/manifest_mldsa44.pem]
 *        [--slh-key keys/archive_slhdsa192s.pem]
 *        [--ed-key-id ...] [--ml-key-id ...] [--slh-key-id ...]
 *   verify --anchor archive-anchor.json --envelope archive-anchor.json.envelope.json
 *        --ed-pub keys/manifest_ed25519.pub --ml-pub keys/manifest_mldsa44.pub
 *        --slh-pub keys/archive_slhdsa192s.pub
 *
 * 私钥只落本机 keys/（已 gitignore），绝不入库、不上云。
 */
public class ArchiveAnchorSigner {

    static final String ANCHOR_FORMAT = "wmb-archive-anchor-v1";
    static final String ENVELOPE_FORMAT = "wmb-anchor-envelope-v1";
    static final String DOMAIN = "archive";
    static final String FILE_NAME = "archive-anchor.json";
    static final String MESSAGE_PREFIX = "WMB-ARCHIVE-ANCHOR-V1";

    static final String ALG_ED25519 = "ed25519";
    static final String ALG_ML_DSA_44 = "ml-dsa-44";
    static final String ALG_SLH_DSA_192S = "slh-dsa-sha2-192s";

    static final String DEFAULT_ED_KEY_ID = "wmb-ed25519-2026-12-25";
    static final String DEFAULT_ML_KEY_ID = "wmb-mldsa44-2026-12-25";
    static final String DEFAULT_SLH_KEY_ID = "wmb-slhdsa192s-2026-12-25";

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            usage();
            System.exit(2);
        }
        switch (args[0]) {
            case "keygen":
                keygen(parseOptions(args, 1));
                break;
            case "sign":
                sign(parseOptions(args, 1));
                break;
            case "verify":
                verify(parseOptions(args, 1));
                break;
            default:
                usage();
                System.exit(2);
        }
    }

    static void usage() {
        System.err.println("用法：ArchiveAnchorSigner.java <keygen|sign|verify> [--选项 值]");
        System.err.println("  keygen  [--out keys]");
        System.err.println("  sign    --anchor archive-anchor.json [--out <anchor>.envelope.json]");
        System.err.println("  verify  --anchor archive-anchor.json --envelope <anchor>.envelope.json");
        System.err.println("          [--ed-key-id ...] [--ml-key-id ...] [--slh-key-id ...]");
    }

    static Map<String, String> parseOptions(String[] args, int start) {
        Map<String, String> options = new HashMap<>();
        for (int i = start; i < args.length; i++) {
            String arg = args[i];
            if (!arg.startsWith("--") || i + 1 >= args.length) {
                throw new IllegalArgumentException("参数格式错误：" + arg);
            }
            options.put(arg.substring(2), args[++i]);
        }
        return options;
    }

    static String option(Map<String, String> options, String key, String fallback) {
        return options.getOrDefault(key, fallback);
    }

    static String required(Map<String, String> options, String key) {
        String value = options.get(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("缺少参数 --" + key);
        }
        return value;
    }

    static byte[] readPemDer(String path) throws Exception {
        String pem = Files.readString(Path.of(path));
        StringBuilder body = new StringBuilder();
        for (String line : pem.split("\\R")) {
            if (!line.startsWith("-----")) {
                body.append(line.trim());
            }
        }
        if (body.length() == 0) {
            throw new IllegalArgumentException("PEM 内容为空：" + path);
        }
        return Base64.getDecoder().decode(body.toString());
    }

    static org.bouncycastle.crypto.params.AsymmetricKeyParameter readPrivateKey(String path) throws Exception {
        return PrivateKeyFactory.createKey(readPemDer(path));
    }

    static byte[] readPublicBase64(String path) throws Exception {
        String text = Files.readString(Path.of(path)).trim();
        if (text.contains("-----BEGIN")) {
            throw new IllegalArgumentException("公钥文件须是单行 base64 裸公钥：" + path);
        }
        return Base64.getDecoder().decode(text);
    }

    static String base64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    static String sha256Hex(byte[] bytes) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder out = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            out.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        }
        return out.toString();
    }

    static byte[] canonicalMessage(String domain, String fileName, String sha256Hex) {
        String text = MESSAGE_PREFIX + "\n" + domain + "\n" + fileName + "\n" + sha256Hex + "\n";
        return text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    static String pem(String type, byte[] der) {
        String body = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(der);
        return "-----BEGIN " + type + "-----\n" + body + "\n-----END " + type + "-----\n";
    }

    static String jsonEscape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    static void keygen(Map<String, String> options) throws Exception {
        Path outDir = Path.of(option(options, "out", "keys")).toAbsolutePath();
        Files.createDirectories(outDir);
        Path privatePath = outDir.resolve("archive_slhdsa192s.pem");
        Path publicPath = outDir.resolve("archive_slhdsa192s.pub");
        if (Files.exists(privatePath)) {
            throw new IllegalStateException(privatePath + " 已存在，先手动移走再生成新密钥");
        }
        SLHDSAKeyPairGenerator generator = new SLHDSAKeyPairGenerator();
        generator.init(new SLHDSAKeyGenerationParameters(new SecureRandom(), SLHDSAParameters.sha2_192s));
        AsymmetricCipherKeyPair pair = generator.generateKeyPair();
        SLHDSAPrivateKeyParameters privateKey = (SLHDSAPrivateKeyParameters) pair.getPrivate();
        SLHDSAPublicKeyParameters publicKey = (SLHDSAPublicKeyParameters) pair.getPublic();
        byte[] der = PrivateKeyInfoFactory.createPrivateKeyInfo(privateKey).getEncoded();
        Files.writeString(privatePath, pem("PRIVATE KEY", der));
        try {
            Files.setPosixFilePermissions(privatePath, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) {
            // 非 POSIX 文件系统退化为默认权限
        }
        String publicB64 = base64(publicKey.getEncoded());
        Files.writeString(publicPath, publicB64 + "\n");
        System.out.println("私钥：" + privatePath + "（0600，绝不入库）");
        System.out.println("公钥：" + publicPath + "（" + publicKey.getEncoded().length + " 字节裸公钥）");
        System.out.println("keyId：" + DEFAULT_SLH_KEY_ID);
        System.out.println("公钥 base64：");
        System.out.println(publicB64);
    }

    static void sign(Map<String, String> options) throws Exception {
        Path anchorPath = Path.of(required(options, "anchor"));
        if (!Files.isRegularFile(anchorPath)) {
            throw new IllegalArgumentException("锚点原文不存在：" + anchorPath);
        }
        Path outPath = Path.of(option(options, "out", anchorPath + ".envelope.json"));
        String edKeyPath = option(options, "ed-key", "keys/manifest_ed25519.pem");
        String mlKeyPath = option(options, "ml-key", "keys/manifest_mldsa44.pem");
        String slhKeyPath = option(options, "slh-key", "keys/archive_slhdsa192s.pem");
        String edKeyId = option(options, "ed-key-id", DEFAULT_ED_KEY_ID);
        String mlKeyId = option(options, "ml-key-id", DEFAULT_ML_KEY_ID);
        String slhKeyId = option(options, "slh-key-id", DEFAULT_SLH_KEY_ID);

        byte[] raw = Files.readAllBytes(anchorPath);
        String sha = sha256Hex(raw);
        byte[] message = canonicalMessage(DOMAIN, FILE_NAME, sha);

        var edKey = readPrivateKey(edKeyPath);
        if (!(edKey instanceof org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters)) {
            throw new IllegalArgumentException("不是 Ed25519 私钥：" + edKeyPath);
        }
        Ed25519Signer edSigner = new Ed25519Signer();
        edSigner.init(true, edKey);
        edSigner.update(message, 0, message.length);
        byte[] edSig = edSigner.generateSignature();

        var mlKey = readPrivateKey(mlKeyPath);
        if (!(mlKey instanceof MLDSAPrivateKeyParameters)) {
            throw new IllegalArgumentException("不是 ML-DSA-44 私钥：" + mlKeyPath);
        }
        MLDSASigner mlSigner = new MLDSASigner();
        mlSigner.init(true, mlKey);
        mlSigner.update(message, 0, message.length);
        byte[] mlSig = mlSigner.generateSignature();

        var slhKey = readPrivateKey(slhKeyPath);
        if (!(slhKey instanceof SLHDSAPrivateKeyParameters)) {
            throw new IllegalArgumentException("不是 SLH-DSA-SHA2-192s 私钥：" + slhKeyPath);
        }
        SLHDSASigner slhSigner = new SLHDSASigner();
        slhSigner.init(true, slhKey);
        byte[] slhSig = slhSigner.generateSignature(message);

        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"format\": \"").append(ENVELOPE_FORMAT).append("\",\n");
        sb.append("  \"payload\": {\n");
        sb.append("    \"domain\": \"").append(DOMAIN).append("\",\n");
        sb.append("    \"file\": \"").append(FILE_NAME).append("\",\n");
        sb.append("    \"sha256\": \"").append(sha).append("\"\n");
        sb.append("  },\n");
        sb.append("  \"signatures\": [\n");
        appendSignature(sb, ALG_ED25519, edKeyId, edSig, true);
        appendSignature(sb, ALG_ML_DSA_44, mlKeyId, mlSig, true);
        appendSignature(sb, ALG_SLH_DSA_192S, slhKeyId, slhSig, false);
        sb.append("  ]\n");
        sb.append("}\n");
        Files.writeString(outPath, sb.toString());
        System.out.println("已生成归档锚点三签信封：" + anchorPath + " -> " + outPath);
        System.out.printf(
            Locale.US,
            "sha256=%s  ed25519=%d B  ml-dsa-44=%d B  slh-dsa-sha2-192s=%d B%n",
            sha, edSig.length, mlSig.length, slhSig.length
        );
    }

    static void appendSignature(StringBuilder sb, String alg, String keyId, byte[] sig, boolean comma) {
        sb.append("    {\n");
        sb.append("      \"alg\": \"").append(alg).append("\",\n");
        sb.append("      \"keyId\": \"").append(jsonEscape(keyId)).append("\",\n");
        sb.append("      \"sig\": \"").append(base64(sig)).append("\"\n");
        sb.append("    }").append(comma ? "," : "").append("\n");
    }

    static void verify(Map<String, String> options) throws Exception {
        Path anchorPath = Path.of(required(options, "anchor"));
        Path envelopePath = Path.of(required(options, "envelope"));
        byte[] raw = Files.readAllBytes(anchorPath);
        String envelope = Files.readString(envelopePath);
        String format = extractString(envelope, "format");
        if (!ENVELOPE_FORMAT.equals(format)) {
            throw new IllegalStateException("信封格式不是 " + ENVELOPE_FORMAT);
        }
        String domain = extractString(envelope, "domain");
        String file = extractString(envelope, "file");
        String sha = extractString(envelope, "sha256");
        if (!DOMAIN.equals(domain) || !FILE_NAME.equals(file)) {
            throw new IllegalStateException("信封域不匹配：" + domain + "/" + file);
        }
        String actualSha = sha256Hex(raw);
        if (!actualSha.equals(sha)) {
            throw new IllegalStateException("信封摘要与锚点原文不匹配");
        }
        Map<String, SigEntry> sigs = parseSignatures(envelope);
        if (sigs.size() != 3) {
            throw new IllegalStateException("信封必须恰好包含三种算法签名");
        }
        byte[] message = canonicalMessage(DOMAIN, FILE_NAME, actualSha);

        SigEntry edEntry = sigs.get(ALG_ED25519);
        if (edEntry == null || !edEntry.keyId.equals(option(options, "ed-key-id", DEFAULT_ED_KEY_ID))) {
            throw new IllegalStateException("Ed25519 keyId 不匹配");
        }
        String edSig = edEntry.sig;
        byte[] edPub = readPublicBase64(option(options, "ed-pub", "keys/manifest_ed25519.pub"));
        Ed25519Signer edVerifier = new Ed25519Signer();
        edVerifier.init(false, new org.bouncycastle.crypto.params.Ed25519PublicKeyParameters(edPub, 0));
        edVerifier.update(message, 0, message.length);
        if (edSig == null || !edVerifier.verifySignature(Base64.getDecoder().decode(edSig))) {
            throw new IllegalStateException("Ed25519 验签失败");
        }

        SigEntry mlEntry = sigs.get(ALG_ML_DSA_44);
        if (mlEntry == null || !mlEntry.keyId.equals(option(options, "ml-key-id", DEFAULT_ML_KEY_ID))) {
            throw new IllegalStateException("ML-DSA-44 keyId 不匹配");
        }
        String mlSig = mlEntry.sig;
        byte[] mlPub = readPublicBase64(option(options, "ml-pub", "keys/manifest_mldsa44.pub"));
        MLDSASigner mlVerifier = new MLDSASigner();
        mlVerifier.init(false, new MLDSAPublicKeyParameters(MLDSAParameters.ml_dsa_44, mlPub));
        mlVerifier.update(message, 0, message.length);
        if (mlSig == null || !mlVerifier.verifySignature(Base64.getDecoder().decode(mlSig))) {
            throw new IllegalStateException("ML-DSA-44 验签失败");
        }

        SigEntry slhEntry = sigs.get(ALG_SLH_DSA_192S);
        if (slhEntry == null || !slhEntry.keyId.equals(option(options, "slh-key-id", DEFAULT_SLH_KEY_ID))) {
            throw new IllegalStateException("SLH-DSA-SHA2-192s keyId 不匹配");
        }
        String slhSig = slhEntry.sig;
        byte[] slhPub = readPublicBase64(option(options, "slh-pub", "keys/archive_slhdsa192s.pub"));
        SLHDSASigner slhVerifier = new SLHDSASigner();
        slhVerifier.init(false, new SLHDSAPublicKeyParameters(SLHDSAParameters.sha2_192s, slhPub));
        if (slhSig == null || !slhVerifier.verifySignature(message, Base64.getDecoder().decode(slhSig))) {
            throw new IllegalStateException("SLH-DSA-SHA2-192s 验签失败");
        }
        System.out.println("归档锚点三签验签通过：" + anchorPath);
        System.out.println("  domain=" + domain + " file=" + file + " sha256=" + actualSha);
    }

    static String extractString(String json, String key) {
        Matcher matcher = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        if (!matcher.find()) {
            return "";
        }
        return matcher.group(1);
    }

    static final class SigEntry {
        final String keyId;
        final String sig;

        SigEntry(String keyId, String sig) {
            this.keyId = keyId;
            this.sig = sig;
        }
    }

    static Map<String, SigEntry> parseSignatures(String json) {
        int start = json.indexOf("\"signatures\"");
        if (start < 0) {
            return Map.of();
        }
        String body = json.substring(start);
        Matcher item = Pattern.compile("\\{([^{}]*)\\}").matcher(body);
        Map<String, SigEntry> out = new HashMap<>();
        while (item.find()) {
            String chunk = item.group(1);
            String alg = extractString(chunk, "alg");
            String keyId = extractString(chunk, "keyId");
            String sig = extractString(chunk, "sig");
            if (!alg.isEmpty()) {
                if (out.put(alg, new SigEntry(keyId, sig)) != null) {
                    throw new IllegalStateException("信封重复声明算法：" + alg);
                }
            }
        }
        return out;
    }
}