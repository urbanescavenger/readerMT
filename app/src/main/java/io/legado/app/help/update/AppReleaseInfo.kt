package io.legado.app.help.update

/**
 * 安装包变体(供设置页「检查更新查找版本」等既有 UI 使用)。
 * 在线更新的实际来源只认本项目 GitHub Releases(见 [AppUpdateGitHub])。
 */
enum class AppVariant {
    OFFICIAL,
    BETA_RELEASEA,
    BETA_RELEASES,
    BETA_RELEASE,
    UNKNOWN;

    fun isBeta(): Boolean {
        return this == BETA_RELEASE || this == BETA_RELEASEA
    }

}
