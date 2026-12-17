# 会话摘要与上下文

摘要只用于当前会话，原文仍保存在本地。清空摘要可让模型重新看到这段历史；窗口较小时，过长的原文可能超出模型上限。

## 什么时候压缩

普通发送前，应用先查看上一次摘要之后已经回答的消息。达到以下任一条件，就先整理历史：

- 估算占用达到当前上下文窗口的 70%。
- 用户发过 16 条消息。助手回复、工具调用和准备发送的新问题不计数。

例如，前 16 轮都很短，用户准备发送第 17 个问题时，摘要会整理前 16 轮，截止到第 16 个回答。组装请求前会等待摘要，失败时若原文估算已超窗则停止本轮。遇到超长请求，可先手动压缩，等摘要生成后再发送。

## 设置

在「设置 → 上下文压缩参数」里调整。由旧版升级时，已保存的窗口和触发参数继续生效。下表为没有旧设置时的默认值。

| 项目 | 默认值 | 作用 |
|---|---|---|
| 上下文窗口 | 64K | 1K 为 1024 tokens，按服务端实际容量填写。 |
| 最大上下文窗口 | 200K，默认不用 | 开启最大模式后改用此数值估算。不会改变模型容量。 |
| 自动压缩 | 开 | 关闭后仍能手动压缩。 |
| 触发阈值 | 70% | 可填大于 0、小于 100 的百分比，大窗口也不额外提高阈值。 |
| 按消息条数触发 | 开，16 条 | 可单独关闭，或改为任意正整数。 |
| 摘要结构 | 四节全部开启 | 可修改每节的标题、要求和开关，或单独恢复默认设置。另有整份摘要的补充规则。 |
| 对话回顾 | 开 | 在正文后附上近期对话摘录，可改标题。 |
| 长会话分段总结 | 开 | 按完整轮次分段，再合并为一份。 |
| 历史图片、历史音视频 | 2 轮、1 轮 | 按过去的用户轮次计数，不按附件数量。设为 0 可略过对应历史附件。 |

最后一项对所有配置生效。其他项目按接口配置保存，同一配置下切换模型共用。历史附件限制不影响本轮问题、普通文件或本地原件。音视频按文件的 MIME 类型判断。

## 摘要如何替换历史

- 新摘要继承上一份摘要。长对话先分别概括各段，再把上一份摘要和各段结果放在一起合并。任何一段失败、输出为空、用户取消或分支失效，都不会用半份结果覆盖旧摘要。
- 截止位置记在具体的助手回复上。切换到不含该条回复的分支，不会引用它的摘要。旧版若曾把截止位置放在未回答的问题上，也会回到原文。
- 为防止超出请求上限，应用预留输出空间，按轮次从最早的未覆盖消息开始，每段以约 9 万 tokens 为目标，单轮超长时继续拆分文本。按时间顺序每组最多合并 8 段，反复合并至一份。无法在预算内合并时保留原文和旧摘要。
- 自动生成摘要会调用当前接口，可能产生额外用量。文字附件按文本发送，图片与其他文件以名称标记。关闭自动压缩即可只在需要时手动调用。

## 向量记忆

在接口设置添加支持 OpenAI embeddings 的配置，可使用本地服务。回到聊天配置的「上下文压缩参数」，填写嵌入模型 ID 并打开目标服务。关闭该服务即可停用。应用复用该服务自己的密钥，请确认其地址可信。

生成摘要后，问句和当前分支已覆盖的历史消息正文会发送到所选服务。按余弦相似度取最多三段原文，仅随本轮摘要发送。向量缓存在内存中，首次索引可能较慢并产生费用。服务异常或超时会退回摘要。

## 和 Operit 的对照范围

对照版本为 [Operit a3613c8](https://github.com/AAswordman/Operit/tree/a3613c86176c555dce34e0274c997e3ffdc4ad3e)。
参考了[窗口和摘要默认值][defaults]、[触发条件][trigger]、[发送前的历史快照][before]、[摘要设置][settings]以及[媒体轮数][media]。

两边的实现仍有差异：

- DshAgent 用本地中英文加权估算，不等同于上游运行中的 token 统计，也不保证与服务端计费一致。窗口可填 4096 到 4,000,000 tokens。
- 摘要沿用当前接口和模型，作为后续用户消息的历史参考发送。每组合并上限和回顾正文约 24,000 字符的限制是本应用的处理方式；空间不足时可省略回顾。
- 这里解决的是单个会话内的摘要与历史裁剪，不包含 Operit 独立的[长期记忆库][memory]、跨会话语义检索、角色记忆空间、群聊和插件接管逻辑。

## 真机检查

1. 设条数阈值为 2，完成两轮后再问第三个问题。确认摘要只覆盖前两轮，第三个问题在后续请求中仍有原文。
2. 把窗口从 64K 改为 1M，确认条数设置不变。切换两个接口配置、重启，再确认各自的窗口和小节覆盖项仍在。
3. 在摘要生成中切换分支、停止或编辑已有摘要，确认旧请求不能覆盖手工结果。断网后重试，检查本地消息和原摘要。
4. 各发几轮含附件的消息，再把历史图片和音视频设为 0。确认本轮附件仍发送，本地旧图仍可打开，文字附件不因轮数被丢弃。
5. 用较小窗口触发分段，核对最初的约束、后来的修改和上一份摘要都进入了最终结果。

[defaults]: https://github.com/AAswordman/Operit/blob/a3613c86176c555dce34e0274c997e3ffdc4ad3e/app/src/main/java/com/ai/assistance/operit/data/model/ModelConfigData.kt#L60-L90
[trigger]: https://github.com/AAswordman/Operit/blob/a3613c86176c555dce34e0274c997e3ffdc4ad3e/app/src/main/java/com/ai/assistance/operit/core/chat/AIMessageManager.kt#L1286-L1326
[before]: https://github.com/AAswordman/Operit/blob/a3613c86176c555dce34e0274c997e3ffdc4ad3e/app/src/main/java/com/ai/assistance/operit/services/core/MessageCoordinationDelegate.kt#L670-L716
[settings]: https://github.com/AAswordman/Operit/blob/a3613c86176c555dce34e0274c997e3ffdc4ad3e/app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/ContextSummarySettingsScreen.kt
[media]: https://github.com/AAswordman/Operit/blob/a3613c86176c555dce34e0274c997e3ffdc4ad3e/app/src/main/java/com/ai/assistance/operit/data/preferences/ApiPreferences.kt#L171-L172
[memory]: https://github.com/AAswordman/Operit/blob/a3613c86176c555dce34e0274c997e3ffdc4ad3e/app/src/main/java/com/ai/assistance/operit/api/chat/library/MemoryLibrary.kt
