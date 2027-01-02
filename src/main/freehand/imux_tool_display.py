"""Freehand 工具显示。每个交互 Renderer 独立安装，后台调用和用户自己的命令照原样。"""

import re
from types import MethodType

from imux_wrap import around


def _duration(seconds):
    if seconds < 1:
        return f"{round(seconds * 1000)}ms"
    if seconds < 10:
        return f"{seconds:.1f}s"
    total = int(seconds + 0.5)
    return f"{total}s" if total < 60 else f"{total // 60}m {total % 60}s"


def _status(code, seconds, killed, texts):
    took = _duration(seconds) if seconds is not None else ""
    if killed:
        reason = texts.get("timeout", "timed out")
    elif code == 0:
        return f"✓ {took}".rstrip()
    elif code is not None:
        reason = texts.get("exitCode", "exit {n}").replace("{n}", str(code))
    else:
        reason = texts.get("failed", "failed")
    return "✗ " + " · ".join(filter(None, (reason, took)))


def _live_status(ui, result, texts):
    if result is None:
        return "…"
    if result == ui.STOPPED:
        return texts.get("interrupted", "interrupted")
    # 现场只有 Freehand 追加的末行，命令正文可能也包含状态字样。
    tail = result.rpartition("\n")[2]
    timeout = re.fullmatch(r"\[killed after (\d+(?:\.\d+)?)s timeout\]", tail)
    if timeout:
        return _status(None, float(timeout[1]), True, texts)
    exit_status = re.fullmatch(r"\[exit (-?\d+)(?:, (\d+(?:\.\d+)?)s)?\]", tail)
    if exit_status:
        return _status(int(exit_status[1]), float(exit_status[2]) if exit_status[2] else None, False, texts)
    return _status(None, None, False, texts)


def _summary(ui, args, status):
    purpose = str(args.get("description") or "").strip()
    name = purpose or args.get("command") or "bash"
    label = ui.clean(re.sub(r"[\r\n\t]+", " ", str(name)).strip())
    return label, status


def _fit(ui, summary, width):
    label, status = summary
    room = width - ui.tui.get_cwidth(status) - 2
    return f"{ui.tui.fit(label, room)}  {status}" if room > 0 else status


def _activity(ui, summary, columns):
    # 原生活动行还要画圆点、整轮时钟和间距。正在执行时省略号由 Freehand 添加。
    width = min(int(columns * 0.95) - 3, columns - 16)
    if summary[1] == "…":
        return ui.tui.fit(summary[0], max(1, width - 1))
    return _fit(ui, summary, width)


def _parts(text, status):
    # Rich 与输入框使用同名的主题色。按已知状态切分，命令本身也可能含有 ✓ 或 ✗。
    tone = {"✓": "ok", "✗": "err", "…": "dim"}.get(status[:1], "warn")
    if not text.endswith(status):
        return tone, [("dim", text)]
    mark = status.partition(" · ")[0] if tone == "err" else status[:1] if tone == "ok" else status
    pieces = [("dim", text[:-len(status)]), (tone, mark), ("dim", status[len(mark):])]
    return tone, [(style, part) for style, part in pieces if part]


def _paint_activity(result, named, ctx):
    screen = named["self"]
    current = getattr(screen.renderer, "_imux_tool_summary", None)
    if not current or screen.stopping or not result:
        return result
    summary = current()
    if not summary:
        return result
    # 原生 activity 将 doing() 拆成逐字流光，后面还有时钟和排队消息。只替换匹配的工具段。
    text, status = summary
    shown = text if text.endswith("…") else text + "…"
    end = 1 + len(shown)
    if "".join(part for _, part in result[1:end]) != shown:
        return result
    tone, parts = _parts(shown if status == "…" else text, status)
    return [("class:" + tone, result[0][1]), *(("class:" + style, part) for style, part in parts), *result[end:]]


def install(ui, mode, failed, texts):
    renderer = ui.Renderer

    def attach(result, args, ctx):
        main = args["self"]
        if not args["live"]:
            return result

        commands = None
        if mode == "hide":
            from rich.console import Console

            # 由 Freehand 的非交互渲染器解析命令和回放结果。它不建交互命令组，
            # 不写屏幕，但照样为 Ctrl+O 生成带退出状态的标题和完整输出。
            commands = renderer(Console(quiet=True, width=main.c.width), draw_spinner=False, live=False)
            if not callable(ui.clean) or not callable(ui.bash_parts) or not callable(main.close_line) or not hasattr(commands, "last_output"):
                raise TypeError("unsupported Freehand command renderer")

        # 全部签名检查通过后才安装，不改其他实例的方法。
        methods = _command_methods(ui, main, commands, failed, texts)
        if mode == "fold":
            def grouped(result, args, ctx):
                # 命令组已经保存完整输入。原生 tool 还会在活动行下面重复画命令和输出。
                if args["name"] == "bash" and main.group and not main.expanded:
                    main.tool = None
                return result

            def current():
                group = main.group
                if main.tool or main.retrying or not group or not group.calls or group.calls[-1]["result"] is not None:
                    return None
                if main.live_blocks:
                    return "Running", "…"
                summary = _summary(ui, group.calls[-1]["args"], "…")
                return _activity(ui, summary, main.c.width), "…"

            def doing(result, args, ctx):
                visible = current()
                return visible[0] if visible else result

            def replayed(result, named, ctx):
                # 回放时原生渲染器把缺失的 duration_s 写成 0.0s，摘要直接使用记录中的字段。
                entry = named["entry"]
                saved = entry.get("result")
                group = main.group
                if entry["kind"] == "bash" and saved and group and group.calls:
                    call = group.calls[-1]
                    if call["args"] is entry["args"]:
                        call["imux_status"] = _status(saved.get("exit_code"), saved.get("duration_s"),
                                                       saved.get("killed"), texts)
                        group.block.changed()
                return result

            # Freehand 的新命令和历史回放都生成同一种命令组，展开仍用原生详情。
            def folded(original, named, context):
                if main.expanded:
                    return original
                calls = named["g"].calls
                block = ui.Text()
                for index, call in enumerate(calls):
                    if index:
                        block.append("\n")
                    lead = "• " if not index else "└ " if index == len(calls) - 1 else "├ "
                    status = call.get("imux_status") or _live_status(ui, call["result"], texts)
                    summary = _summary(ui, call["args"], status)
                    tone, parts = _parts(_fit(ui, summary, int(main.c.width * 0.95) - 2), status)
                    block.append(lead, style="dim" if index else tone)
                    for style, part in parts:
                        block.append(part, style=style)
                return block
            methods["group_text"] = around(renderer.group_text, needs=("self", "g"), after=folded, failed=failed)
            methods["replay"] = around(renderer.replay, needs=("self", "entry"), after=replayed, failed=failed)
            methods["tool_start"] = around(renderer.tool_start, needs=("self", "name"), after=grouped, failed=failed)
            methods["doing"] = around(renderer.doing, after=doing, failed=failed)
            main._imux_tool_summary = current
        vars(main).update({name: MethodType(method, main) for name, method in methods.items()})
        return result

    init = around(renderer.__init__, needs=("self", "live"), after=attach, failed=failed)
    ui.Interactive.activity = around(ui.Interactive.activity, needs=("self",), after=_paint_activity, failed=failed)
    renderer.__init__ = init


def _command_methods(ui, main, commands, failed, texts):
    latest = None

    def finish_turn(named, state, error):
        # 中断时没有 tool_end。只清本轮活动行，保留 Ctrl+O 的最近一次输出。
        nonlocal latest
        latest = None
        main.tool = None
        main.tool_file = None
        if commands is not None:
            commands.tool = None

    renderer = ui.Renderer
    methods = {"close_turn": around(renderer.close_turn, needs=("self",), always=finish_turn, failed=failed)}
    if commands is None:
        return methods

    def route(args, ctx):
        if args["name"] == "bash":
            main.close_line()
            main.tool_file = None
            commands.c.width = main.c.width
            args["self"] = commands

    def started(result, args, ctx):
        # 只记录现场开始的调用，历史回放不会占用下一轮的活动行。
        nonlocal latest
        if args["self"] is commands:
            latest = _summary(ui, args["args"], "…")
        return result

    def replay(args, ctx):
        if args["entry"]["kind"] in ("bash", "apply_patch", "view_image"):
            args["self"] = commands

    def remember(result, args, ctx):
        if args["self"] is commands and commands.last_output is not None:
            main.last_output = commands.last_output
            commands.last_output = None
        return result

    def ended(result, args, ctx):
        nonlocal latest
        if args["self"] is commands and latest:
            latest = _summary(ui, args["args"], _live_status(ui, args["result"], texts))
        return remember(result, args, ctx)

    def current():
        if not latest or main.tool or main.retrying:
            return None
        return _activity(ui, latest, main.c.width), latest[1]

    def doing(result, args, ctx):
        visible = current()
        return visible[0] if visible else result

    def writing(args, ctx):
        nonlocal latest
        if args["kind"] == "text" and args["text"]:
            latest = None

    methods.update({
        "write": around(renderer.write, needs=("self", "text", "kind"), before=writing, failed=failed),
        "tool_start": around(renderer.tool_start, needs=("self", "name", "args"), before=route, after=started, failed=failed),
        "tool_end": around(renderer.tool_end, needs=("self", "name", "args", "result"), before=route, after=ended, failed=failed),
        "replay": around(renderer.replay, needs=("self", "entry"), before=replay, after=remember, failed=failed),
        "doing": around(renderer.doing, after=doing, failed=failed),
    })
    main._imux_tool_summary = current
    return methods
