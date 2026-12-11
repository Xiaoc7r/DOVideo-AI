# Infistar 模型接入

Infistar 是 DOVideo-AI 推理和文本 Embedding 的可选服务商。后端通过 OpenAI 兼容接口调用，语音转写仍使用项目原有的 SiliconFlow 配置。

1. 通过 [DOVideo-AI 专属链接](https://www.infistar.cc/register?aff=NQ47XGQE&ref_source=link)注册 Infistar，在令牌管理创建可调用推理和 Embedding 的 API Key。
2. 先完成 [项目基础配置](../README.md#1-准备配置)，再在仓库根目录的本地 `.env` 中追加以下配置。若已启用其他 Spring Profile，可把 `infistar` 追加到以逗号分隔的列表。

   ```dotenv
   SPRING_PROFILES_ACTIVE=infistar
   INFISTAR_API_KEY=
   INFISTAR_LLM_MODEL=deepseek-v4-flash
   INFISTAR_EMBEDDING_MODEL=baai-bge-m3
   ```

3. 填入自己的 Key，重新导出环境变量并重启后端。Key 只保存在本地后端环境中。项目使用 `https://infistar.cc/v1`，通过 `/chat/completions` 调用推理，通过 `/embeddings` 生成向量。模型 ID 以当前令牌可访问的模型列表为准。接口协议见 [Infistar API 文档](https://doc.infistar.cc/en/api-overview)。

## 验证与切换

用一段新视频执行一次解析并试一次追问。若 Infistar 返回 401，检查 Key 或有效期。若模型不可用，确认令牌分组包含配置中的两个模型。语音转写仍需要有效的 `SILICONFLOW_API_KEY`。

Infistar 默认使用独立的 Qdrant 集合 `video_chunks_infistar`。更换 Embedding 模型时，通过 `INFISTAR_QDRANT_COLLECTION` 指定新集合，并用新模型重建已有视频的索引及缓存片段向量，避免混用向量。试用时可先使用新视频，已有分析任务的主链路配置按部署计划切换。移除 `infistar` Profile 并重启后端即可恢复原网关。
