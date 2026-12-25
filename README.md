# QingChat Android

QingChat 是一个非官方 Android 聊天客户端，安装后显示为 **GPT**。它支持 ChatGPT 账号授权、流式回复、模型和思考档位切换，也可以发图片、管理本地对话和查看每周用量。项目采用 [MIT 许可证](LICENSE)，与 OpenAI 无隶属关系。

## 构建与安装

需要 Python 3、JDK 21、Android SDK Platform 35 和 Build Tools 35。使用本地工具链时，设置 `JAVA_HOME` 和 `ANDROID_HOME`，然后在仓库根目录运行以下命令。

```bash
python build.py
```

构建脚本直接调用 Android 工具链，无需 Gradle。默认输出 `dist/GPT-1.4.3.apk` 和对应的 SHA-256 校验文件。首次签名会在 `.signing/` 生成本地签名文件，请妥善备份整个目录。更新已安装的应用需要沿用原签名。

仅验证编译和打包时，可运行 `python build.py --unsigned`。生成的未签名 APK 无法直接安装。

## 登录与用量

1. 在手机上打开 GPT，按页面提示完成 ChatGPT 授权。可用模型和功能取决于账号、套餐和服务所在地区。应用使用 Android 默认网络。
2. 点开侧栏的圆环，选择「管理用量 → 打开官方用量」。如果弹出登录页，请用同一个账号登录，并确认当前工作区。
3. 回到「管理用量」点「刷新用量」。应用从手机上的 [ChatGPT 用量页](https://chatgpt.com/settings/usage) 读取套餐每周剩余比例、重置时间和额外额度。已用比例按 `100% − 剩余比例` 计算。

用量页有独立的网页登录状态。页面改版、登录过期或账号切换时，读数可能无法更新。请查看更新时间，必要时以官方页面为准。套餐周限和单个应用上限可分别设置，详见 [OpenAI 用量说明](https://help.openai.com/en/articles/20001542)。

## 数据与隐私

聊天请求会将当前会话上下文和选中的图片发送给 OpenAI。聊天记录、草稿和图片保留在应用私有目录。应用使用 Android Keystore 保护授权凭据，网页会话由系统 WebView 管理。切换账号时请分别核对应用和网页的登录状态。

提交问题时请隐去邮箱、授权回调地址、会话信息和聊天内容。请勿上传 `.signing/`、安装包或原始设备日志。
