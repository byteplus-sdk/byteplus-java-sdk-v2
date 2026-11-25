# 普通流式高级模式端到端验证

在 Java SDK 根目录运行（需要 Maven 和 JDK 8 或以上）：

```bash
bash byteplus-java-sdk-v2-llmshield/tests/stream/run.sh
```

配置、测试长文本和历史消息参照 Python SDK 的 `byteplussdkllmshield/tests/test.py`，直接使用 BP Test 的 Host、AK、SK、AppID 和 Region。

每片 12 个 Unicode 码点，间隔 3ms，固定送检窗口为 12；最后一片设置 `UseStream=2`。不使用旧 response cache window。

`run.sh` 使用当前 SDK 源码和原始 Maven 配置在临时目录中编译，运行 `StreamE2E.java`，结束后自动清理构建目录。

脚本打印每片请求、Replacement 增量、完整 MultiPart、降级信息和完整响应 JSON。最终检查累计 Replacement 增量与 EOS 完整快照一致，并至少产生两次非空增量。失败时返回非零退出码。

Java SDK 原有送检长度使用 UTF-16 长度，测试脚本不改变 SDK 的长度语义。
