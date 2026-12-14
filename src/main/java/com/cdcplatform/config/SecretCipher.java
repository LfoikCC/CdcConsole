package com.cdcplatform.config;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 凭证加密：数据源口令、SMTP 密码、模型 API Key 在库里只存密文。
 *
 * <p>用 JDK 自带的 AES-256-GCM，不引第三方依赖。存储格式固定为
 * {@code enc:v1:<base64(iv || ciphertext || tag)>}，其中 IV 12 字节、tag 128 位。
 *
 * <p>前缀有两个作用：一是标识算法版本，将来换算法可以并存；二是让「历史明文」
 * 能被原样读出——{@link #decrypt} 遇到不带前缀的值直接返回，迁移期间不会炸。
 *
 * <p>密钥来自环境变量 {@code CDC_SECRET_KEY}（base64 编码的 32 字节）。
 * 密钥丢失等于所有凭证不可恢复，所以启动时会强校验，缺失就不让应用起来。
 */
public final class SecretCipher {
    private static final String PREFIX = "enc:v1:";
    private static final String ENV_KEY = "CDC_SECRET_KEY";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private static volatile SecretKeySpec key;

    private SecretCipher() {}

    /** 启动时调用一次；密钥不合法直接抛错，避免「跑起来了但密文读不出」。 */
    public static synchronized void initialize() {
        key = loadKey();
    }

    /** 迁移类里用：不依赖 Spring，直接从环境变量取。 */
    public static SecretKeySpec key() {
        SecretKeySpec current = key;
        if (current != null) return current;
        synchronized (SecretCipher.class) {
            if (key == null) key = loadKey();
            return key;
        }
    }

    public static boolean isEncrypted(String value) {
        return value != null && value.startsWith(PREFIX);
    }

    /** 加密；空值原样返回（空口令没有加密的必要，也避免写出无意义的密文）。 */
    public static String encrypt(String plain) {
        if (plain == null || plain.isEmpty()) return plain;
        if (isEncrypted(plain)) return plain;
        try {
            byte[] iv = new byte[IV_BYTES];
            RANDOM.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key(), new GCMParameterSpec(TAG_BITS, iv));
            byte[] encrypted = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(encrypted, 0, out, iv.length, encrypted.length);
            return PREFIX + Base64.getEncoder().encodeToString(out);
        } catch (Exception e) {
            throw new IllegalStateException("凭证加密失败", e);
        }
    }

    /**
     * 解密；不带前缀的视为历史明文，原样返回。
     *
     * <p>这样迁移前写入的数据在迁移完成前后都能正常使用，不会出现「迁移一半服务不可用」。
     */
    public static String decrypt(String stored) {
        if (stored == null || stored.isEmpty() || !isEncrypted(stored)) return stored;
        try {
            byte[] raw = Base64.getDecoder().decode(stored.substring(PREFIX.length()));
            if (raw.length <= IV_BYTES) throw new IllegalStateException("密文长度不合法");
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(TAG_BITS, raw, 0, IV_BYTES));
            byte[] plain = cipher.doFinal(raw, IV_BYTES, raw.length - IV_BYTES);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Exception e) {
            // 密钥换过 / 数据被改过都会到这里；抛出明确文案，便于运维判断是密钥问题而不是数据坏了
            throw new IllegalStateException("凭证解密失败，请确认 CDC_SECRET_KEY 与加密时一致", e);
        }
    }

    private static SecretKeySpec loadKey() {
        // 先看系统属性再看环境变量：单元测试通过 surefire 注入系统属性，
        // 生产环境用环境变量（不会出现在进程参数里）。
        String raw = System.getProperty(ENV_KEY);
        if (raw == null || raw.isBlank()) raw = System.getenv(ENV_KEY);
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException(
                    "缺少环境变量 " + ENV_KEY + "：数据源口令与 API Key 需要它来加解密。"
                            + "生成方式：openssl rand -base64 32");
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(raw.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(ENV_KEY + " 不是合法的 base64，请用 openssl rand -base64 32 重新生成", e);
        }
        if (bytes.length != 32) {
            throw new IllegalStateException(ENV_KEY + " 必须是 32 字节（AES-256），当前为 " + bytes.length + " 字节");
        }
        return new SecretKeySpec(bytes, "AES");
    }
}
