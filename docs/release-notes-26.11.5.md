# DLA 26.11.5

本版修 4 个问题，并把上一轮完成的 P2/P3 内置工具带进正式版本。

## 朗读（Qwen3-TTS）

- 百炼返回的音频地址是 `http://…aliyuncs.com`，Android 9+ 默认禁止明文 HTTP，导致「试听 / 朗读」直接失败；现在统一升级到 https 再下载。
- 接口本身（`POST /api/v1/services/aigc/multimodal-generation/generation`、`model=qwen3-tts-flash`、`input.text/voice/language_type`）确认无误；该模型按输入字符计费，不属于免费模型（开通后有 90 天免费额度，以百炼控制台为准）。

## 开源版相机

- 开源树 `res/xml/file_paths.xml` 少了 `cache/camera/` 这一条，FileProvider 找不到拍照目标目录，报 "Failed to find configured root"。已补齐，真机拍照可正常拉起相机。

## DeepSeek 标签与思考强度

- LLM 区不再给 DeepSeek 下发 `safety_check` 字段；该字段会把 `<ds_safety>…</ds_safety>` 判定直接混进正文。
- 联网搜索 / 读网页这两类 DeepSeek 服务端工具只在「DeepSeek + Anthropic 协议」下下发，避免 OpenAI 方言下模型把调用语法当正文吐出来（`<arg name="query">…`）。
- 新增最终文本清理：`<ds_safety>` 块与残留标签在保存/朗读前统一去掉。
- DeepSeek 官方端点不受「思考强度」档位影响：Anthropic 方言只传开关、不传 budget；OpenAI 方言不再下发 thinking 参数。其它供应商的 `reasoning_effort` 改为按 低/中/高 真实映射（之前固定 medium）。

## 思考强度显示

- `thinkingLevel` 之前只是 SharedPreferences 的普通读写，Compose 读不到变化，切换低/中后胶囊仍显示「高」。改为状态承载后，切换立即同步（真机验证：高 → 低 → 中 均即时更新）。

## 同时带上

- 内置命令行：curl 8.11.1（mbedTLS，HTTPS 用 `--capath /system/etc/security/cacerts`）、GNU make 4.4.1、ffmpeg/ffprobe 7.1（最小 LGPL 构建：mp4/mkv/mp3/wav、h264/hevc/aac/mp3 解码、mjpeg/aac/pcm 编码、scale/crop/trim；无 x264、无 zlib）。
- 系统动画守卫：`phone_shell` 也走 `Hardline`，禁止把三项动画缩放改成 0；`phone_setting_put` 写后读回校验。
- `phone_git` HTTPS clone、`phone_ssh` exec/上传/下载/列目录已在真机验证。

> 本版只在本地出包，未推送 GitHub。
