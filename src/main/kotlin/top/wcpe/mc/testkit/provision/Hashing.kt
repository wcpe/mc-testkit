package top.wcpe.mc.testkit.provision

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest

/**
 * 计算文件 SHA-256（小写十六进制）。
 *
 * 用于下载缓存的 hash 校验复用：命中缓存时重算本地文件 hash 与记录值比对，
 * 不一致则失效重下（防本地损坏）。
 *
 * **对外公开（ADR-0017）**：消费方下载制品后可用它校验完整性。签名变更按 SemVer 升 major。
 */
fun File.sha256(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().use { input ->
        val buffer = ByteArray(HASH_BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return toHexString(digest.digest())
}

/** 字节数组转小写十六进制字符串。 */
internal fun toHexString(bytes: ByteArray): String {
    val builder = StringBuilder(bytes.size * 2)
    for (byte in bytes) {
        val value = byte.toInt() and 0xff
        if (value < 0x10) builder.append('0')
        builder.append(Integer.toHexString(value))
    }
    return builder.toString()
}

/** 临时文件由调用方创建。只读一遍源文件，摘要绑定实际写入的字节，发布仍由调用方原子完成。 */
internal fun File.copyWithDigest(target: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(toPath(), NOFOLLOW_LINKS).use { input ->
        Files.newOutputStream(target.toPath(), NOFOLLOW_LINKS).use { output ->
            val buffer = ByteArray(HASH_BUFFER_SIZE)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                output.write(buffer, 0, n)
                digest.update(buffer, 0, n)
            }
        }
    }
    return toHexString(digest.digest())
}

private const val HASH_BUFFER_SIZE = 64 * 1024
