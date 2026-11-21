package cn.jetool.jetdesk.discovery

/**
 * 组件自身的信息。
 *
 * 这个库被多个 App 依赖，出问题时「用的是哪一版组件」是最先要问的一件事，
 * 所以版本号同时出现在 User-Agent 和 [JetDeskDiscovery.diagnostics] 里。
 */
object JetDeskDiscoveryInfo {

    /** 组件版本，与 `build.gradle.kts` 里发布用的 version 保持一致。 */
    const val VERSION: String = "1.0.0"

    /** 默认 User-Agent：`jetdesk-discovery-android/1.0.0`。 */
    const val USER_AGENT: String = "jetdesk-discovery-android/$VERSION"

    /**
     * 本组件实现所遵循的社区接口版本（`docs/应用发现与配置传递.md` 的接口契约）。
     * 社区接口若做不兼容改动，这里跟着变，便于排查「客户端太旧」类问题。
     */
    const val PROTOCOL: String = "jetdesk-agent-apps/1"

    /**
     * 本组件实现所遵循的**容器**协议基线（契约 v1.6，2026-11-08 冻结）。
     *
     * 关键三件：`endpoints[]` 是端口事实唯一来源、用户级密钥头只有 `X-Access-Key`、
     * 发现接口分级（`/api/discover` 只给身份，地址与口令走 `/api/endpoints`）。
     */
    const val CONTAINER_PROTOCOL: String = "jetdesk-container/v1.6"
}
