# JetBrains Marketplace 预览图

上传到插件页 Media 区的 7 张预览图，16:10，2560×1600。仓库 README 引用的是 `readme/` 下的压缩版（1520×950，pngquant 压缩，每张约 200 KB），只用于 README，不用于上传 Marketplace。风格沿用宣传片的暮色外景（方向记录见 `direction-approved.md`，规格核验见 `product-facts.md`）。

| 文件 | 功能 |
|---|---|
| `01-sessions.png` | 会话面板：按智能体分组、运行与未读状态、双击接着聊 |
| `02-session-trail.png` | 会话轨迹：需求变更、回滚、旁支、报错、进行中 |
| `03-clarify.png` | 先聊再做：品牌色进度、左栏题目与已确认回答、推荐选项 |
| `04-ide-mcp.png` | IDEA MCP：语义重命名、断点调试、数据库、IDE 检查、运行配置 |
| `05-phone-bridge.png` | 手机桥接：手机发消息进终端、截图与文件发到手机、署名 |
| `06-pair-programming.png` | 结对编程：审查进度、审查意见自动发回 |
| `07-session-handoff.png` | 会话转移：右键交给 Codex 或 Pi |

## 会话信息改动核对（2026-12-12）

本次统一 Claude Code、Codex、Pi 会话信息中的「MCP」「技能」「其他工具」，不涉及现有截图说明和配图更新。已核对七张图的说明及 `slides.html` 的画面定义：第 1 张展示会话列表，第 4 张展示 MCP 工具调用示例，均未展示会话信息弹窗或宣称展示完整工具清单。第 7 张的「复制会话信息」是复制会话标识的菜单项，与本次弹窗无关。本次未重新渲染或逐张复核已有 PNG。

## 重新生成

图由 `slides.html?s=1…7` 渲染。第 3 张直接使用 `docs/images/clarify.png`：运行 `./gradlew test --tests '*ClarificationViewPreviewTest'` 后，从 `build/ui-preview/default-asking-batch-830x520.png` 更新该图，它由真实 Swing 组件渲染。其余界面复用 `docs/promo-video/assets/ui/` 的重建组件；界面或文案变了，先改对应来源，再重新导出。按 1.6 倍渲染 2560×1600 的原图（上传 Marketplace 用），再缩到 1520×950 并压缩成 `readme/` 下的 README 版：

```bash
cd docs/marketplace
CH="/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
for pair in 1:01-sessions 2:02-session-trail 3:03-clarify 4:04-ide-mcp 5:05-phone-bridge 6:06-pair-programming 7:07-session-handoff; do
  "$CH" --headless=new --disable-gpu --hide-scrollbars --allow-file-access-from-files \
    --force-device-scale-factor=1.6 --window-size=1600,1000 --virtual-time-budget=4000 \
    --screenshot="$PWD/${pair#*:}.png" "file://$PWD/slides.html?s=${pair%%:*}"
  ffmpeg -y -loglevel error -i "${pair#*:}.png" -vf scale=1520:950:flags=lanczos "/tmp/${pair#*:}-1520.png"
  pngquant --quality=80-95 --speed 1 --force --output "readme/${pair#*:}.png" "/tmp/${pair#*:}-1520.png"
done
```

功能标注由脚本按目标元素的实际位置自动画箭头，改界面后不用手调坐标；标签控制在 9 个字以内，否则会超出两侧留白。
