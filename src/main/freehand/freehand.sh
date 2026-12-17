#!/bin/sh
# imux：带着本目录（注入脚本）运行同一个 freehand。模型调用工具列表里的 MCP 工具时，sitecustomize.py 的 _wrap_listed_tools
# 把这次调用换成 `sh "$IMUX_FREEHAND_CLI" mcp call <服务> <工具> '<参数>'` 交给 bash，显示、取消、超时、输出记录都照 freehand 的 bash 走；
# 写法与 freehand 教模型的 `… mcp call <服务> <工具>` 一致，imux 统计工具调用时照样认得出（FreehandRecordFormats.freehandMcpCalls）。
# 本目录放进 PYTHONPATH，子进程才读得到 imux 这个标签的服务。
dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
exec env PYTHONPATH="$dir" "$IMUX_FREEHAND_PYTHON" -m freehand "$@"
