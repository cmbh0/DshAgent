package com.simplechat.app.agent

/**
 * 工作区的选择与一次请求的快照。云端按会话绑定；只有尚未落库的草稿才读 pending。
 * 先确认本机目录能用，再解除本会话的云端绑定。选择失败不改变正在使用的环境。
 */
class WorkspaceSelection private constructor(
    val conversationId: String?,
    val local: WorkspaceInfo,
    val cloud: CloudEnv?,
) {
    val scope: String = when {
        cloud != null -> "cloud:${cloud.id}"
        local.kind == WorkspaceKind.NONE -> "none"
        else -> "local:${local.path}"
    }

    /** 用户在生成或审批期间换了工作区，不把旧请求交给另一个目录或另一台机器。 */
    fun isCurrent(): Boolean = activeCloud(conversationId)?.id == cloud?.id &&
        (cloud != null || Workspace.current.value == local)

    fun checkCurrent() = check(isCurrent()) { Changed }

    companion object {
        const val Changed = "工作区已切换，本轮后续操作已停止。请确认当前工作区后重试。"

        fun activeCloud(id: String?): CloudEnv? =
            if (id == null) CloudEnvs.pendingEnv() else CloudEnvs.envOf(id)

        fun capture(id: String?): WorkspaceSelection =
            WorkspaceSelection(id, Workspace.current.value, activeCloud(id))

        fun clearCloud(id: String?) {
            if (id == null) CloudEnvs.setPending(null) else CloudEnvs.unbind(id)
        }

        fun bind(id: String?, path: String, kind: WorkspaceKind, label: String? = null) =
            Workspace.bind(path, kind, label).onSuccess { clearCloud(id) }

        fun bindInternal(id: String?, name: String?) =
            Workspace.bindInternal(name).onSuccess { clearCloud(id) }

        fun unbind(id: String?) {
            Workspace.unbind()
            clearCloud(id)
        }
    }
}
