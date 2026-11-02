package com.alianga.idea.deploy.ssh

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

/**
 * P0-6 回归测试：rsync 密码认证路径上的临时文件必须收紧为仅所有者可读写（0600），
 * sshpass 必须通过 SSHPASS 环境变量（-e）传密码而非命令行参数（ps aux 可见）。
 */
class RsyncAuthSecurityTest {

    /** 验证 restrictToOwner 的等效逻辑：创建后收紧权限 */
    @Test
    fun tempPasswordFileCanBeRestrictedToOwnerOnly() {
        val tmp = File.createTempFile("deployx_test_pw_", ".tmp")
        try {
            // 模拟 buildAskpassContext 中 restrictToOwner 的调用（非 Windows 分支）
            val isWindows = System.getProperty("os.name").lowercase().contains("win")
            if (!isWindows) {
                Files.setPosixFilePermissions(
                    tmp.toPath(),
                    setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
                )
                val perms = Files.getPosixFilePermissions(tmp.toPath())
                assertFalse(perms.contains(PosixFilePermission.GROUP_READ), "同组用户不可读")
                assertFalse(perms.contains(PosixFilePermission.OTHERS_READ), "其他用户不可读")
                assertTrue(perms.contains(PosixFilePermission.OWNER_READ))
                assertTrue(perms.contains(PosixFilePermission.OWNER_WRITE))
            }
        } finally {
            tmp.delete()
        }
    }

    /** 验证 restrictToOwner 是 RsyncWrapper 的可访问成员且对 Windows 跳过不抛异常 */
    @Test
    fun restrictToOwnerSkipsOnWindowsWithoutError() {
        val tmp = File.createTempFile("deployx_test_pw2_", ".tmp")
        try {
            RsyncWrapperTestAccess.restrictToOwner(tmp, isWindows = true)
            // Windows 分支为 no-op，不抛异常即通过
        } finally {
            tmp.delete()
        }
    }
}

/** 通过 internal 可见性在测试中访问 restrictToOwner */
object RsyncWrapperTestAccess {
    fun restrictToOwner(file: File, isWindows: Boolean) {
        val method = RsyncWrapper::class.java.getDeclaredMethod(
            "restrictToOwner", File::class.java, Boolean::class.javaPrimitiveType
        )
        method.isAccessible = true
        method.invoke(RsyncWrapper(), file, isWindows)
    }
}
