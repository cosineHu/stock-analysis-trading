// 会话同步合并（纯函数，node --test 可测）。
//
// 为什么必须有这一层：后端 `AssistantSessionStore.save` 是**整体覆盖**语义
// （`Files.move(tmp, file, REPLACE_EXISTING)`，不做增量合并）。如果客户端只
// 把自己这一条会话 PUT 上去，服务端上其他设备写的会话就被整批删掉了。
//
// 桌面 vendor 早就有 `sessionsMerge.ts` 处理同一件事（启动时双向合并）。移动端
// 原本是单会话模型 + 直接 PUT 单条——在 PUT 生效的那一刻就会变成「同步即清空
// 别人的会话」。所以移动端必须在 PUT 前先读远端、合并、再整体写回。

export interface SyncableSession {
  id: string
  createdAt: number
  messages: unknown[]
}

/** 后端 AssistantSessionStore 的容量上限（会话数）；超出部分由后端裁尾。 */
export const MAX_SESSIONS = 20

/**
 * 把「本次要写的会话」合并进「服务端已有的会话」。
 *
 * 规则：
 * - 同 id 以本次为准（本地正在编辑的那条是最新的）；
 * - 不同 id 一律保留（那是别的设备写的，不能因为本机没打开就删掉）；
 * - 按 createdAt 倒序，裁到 `maxSessions`——裁的是最老的，与后端一致。
 *
 * 不修改入参（返回新数组），方便在 React state 里安全使用。
 */
export function mergeForSync<T extends SyncableSession>(
  remote: readonly T[],
  local: readonly T[],
  maxSessions: number = MAX_SESSIONS,
): T[] {
  const byId = new Map<string, T>()
  // 先远端后本地：本地同 id 覆盖远端
  for (const s of remote) {
    if (s && typeof s.id === 'string' && s.id) byId.set(s.id, s)
  }
  for (const s of local) {
    if (s && typeof s.id === 'string' && s.id) byId.set(s.id, s)
  }
  return [...byId.values()]
    .sort((a, b) => (b.createdAt ?? 0) - (a.createdAt ?? 0))
    .slice(0, Math.max(1, maxSessions))
}

/**
 * 选活跃会话 id：本地有效优先，其次远端，兜底第一条。
 * 与 mergeForSync 配套——合并后原 activeId 可能已被裁掉。
 */
export function pickActiveId<T extends { id: string }>(
  merged: readonly T[],
  localActiveId: string,
  remoteActiveId: string,
): string {
  if (merged.some(s => s.id === localActiveId)) return localActiveId
  if (merged.some(s => s.id === remoteActiveId)) return remoteActiveId
  return merged[0]?.id ?? ''
}
