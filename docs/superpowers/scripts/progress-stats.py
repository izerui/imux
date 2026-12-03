#!/usr/bin/env python3
"""统计 Claude Code 会话里进度上报的频率、空档与跳变，供「进度告知」上线前后对比。

只读本机会话记录，不改任何文件。用法（-I 隔离运行，不加载当前目录的模块）：
    python3 -I docs/superpowers/scripts/progress-stats.py [起始日期 YYYY-MM-DD] [会话目录]
默认起始日期 2026-11-28（提示词改为按时刻上报之后），默认会话目录为本工程的 Claude 会话记录。
只统计至少调用过一次 report_progress 的会话（即挂着 imux_session 的会话），只看主会话，不看子代理。
"""
import datetime
import glob
import json
import os
import sys
from typing import Any, Optional

since = sys.argv[1] if len(sys.argv) > 1 else "2026-11-28"
root = sys.argv[2] if len(sys.argv) > 2 else os.path.expanduser("~/.claude/projects/-Users-liuyuhua-github-imux")
cut = datetime.datetime.fromisoformat(since).replace(tzinfo=datetime.timezone.utc).timestamp()
NUDGE_MARKS = ("[imux] 上报一下当前工作进度", "[imux] Report your current work progress")


def ts(text):
    return datetime.datetime.fromisoformat(text.replace("Z", "+00:00")).timestamp()


def quantile(values, p):
    values = sorted(values)
    return round(values[int(len(values) * p)], 1) if values else 0


files = []
for path in glob.glob(os.path.join(root, "*.jsonl")):
    if os.path.getmtime(path) <= cut:
        continue
    with open(path, encoding="utf-8", errors="replace") as f:
        if "report_progress" in f.read():
            files.append(path)

turns = no_report = bg_missed = mentions = 0
steps, minutes, jumps = [], [], []


def close(cur: Optional[dict[str, Any]]) -> None:
    global turns, no_report, bg_missed
    if cur and cur["tools"] >= 5:
        turns += 1
        no_report += cur["reports"] == 0
        steps.append(cur["max_steps"])
        minutes.append(cur["max_gap"] / 60)
        bg_missed += cur["bg_missed"]


for path in files:
    cur: Optional[dict[str, Any]] = None
    with open(path, encoding="utf-8", errors="replace") as f:
        for line in f:
            try:
                e = json.loads(line)
            except ValueError:
                continue
            if e.get("isSidechain") or not e.get("timestamp"):
                continue
            t = ts(e["timestamp"])
            if t < cut:
                continue
            content = (e.get("message") or {}).get("content")
            if e.get("type") == "user" and isinstance(content, str):
                if "<task-notification>" in content:
                    if cur:
                        cur["bg_pending"] = True
                    continue
                if not content.startswith("<"):
                    close(cur)
                    cur = dict(tools=0, reports=0, since=0, max_steps=0, last=t, max_gap=0, bg_pending=False, bg_missed=0, pct=None)
                continue
            if cur is None or e.get("type") != "assistant" or not isinstance(content, list):
                continue
            for block in content:
                if block.get("type") == "text" and any(m in block.get("text", "") for m in NUDGE_MARKS):
                    mentions += 1
                if block.get("type") != "tool_use":
                    continue
                cur["tools"] += 1
                if "report_progress" in block.get("name", ""):
                    pct = (block.get("input") or {}).get("percent")
                    if isinstance(pct, int):
                        if cur["pct"] is not None:
                            jumps.append(pct - cur["pct"])
                        cur["pct"] = pct
                    cur["reports"] += 1
                    cur["since"] = 0
                    cur["max_gap"] = max(cur["max_gap"], t - cur["last"])
                    cur["last"] = t
                    cur["bg_pending"] = False
                else:
                    cur["since"] += 1
                    cur["max_steps"] = max(cur["max_steps"], cur["since"])
                    if cur["bg_pending"] and cur["since"] >= 3:
                        cur["bg_missed"] += 1
                        cur["bg_pending"] = False
            cur["max_gap"] = max(cur["max_gap"], t - cur["last"])
    close(cur)

print(f"会话 {len(files)} 个；工具调用 ≥5 次的轮次 {turns}；整轮未报 {no_report}（{round(100 * no_report / max(turns, 1))}%）")
print(f"最长连续未报：工具调用 中位/80%/95% = {quantile(steps, .5)}/{quantile(steps, .8)}/{quantile(steps, .95)}")
print(f"最长连续未报：分钟     中位/80%/95% = {quantile(minutes, .5)}/{quantile(minutes, .8)}/{quantile(minutes, .95)}")
print(f"相邻上报涨幅 中位/80% = {quantile(jumps, .5)}/{quantile(jumps, .8)}；共 {len(jumps)} 次，其中 ≥40 的 {sum(1 for j in jumps if j >= 40)} 次")
print(f"后台结果返回后又干了 ≥3 步仍未报：{bg_missed} 次")
print(f"助手回复里复述进度提醒：{mentions} 次（应为 0）")
