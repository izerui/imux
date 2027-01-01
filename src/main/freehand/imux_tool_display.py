"""Freehand 工具显示。每个交互 Renderer 独立安装，后台调用和用户自己的命令照原样。"""

from types import MethodType

from imux_wrap import around


def install(ui, hide, failed):
    renderer = ui.Renderer

    def attach(result, args, ctx):
        main = args["self"]
        if not args["live"]:
            return result

        commands = None
        if hide:
            from rich.console import Console

            # 由 Freehand 的非交互渲染器解析命令和回放结果。它不建交互命令组，
            # 不写屏幕，但照样为 Ctrl+O 生成带退出状态的标题和完整输出。
            commands = renderer(Console(quiet=True, width=main.c.width), draw_spinner=False, live=False)
            if not callable(ui.clean) or not callable(ui.bash_parts) or not callable(main.close_line) or not hasattr(commands, "last_output"):
                raise TypeError("unsupported Freehand command renderer")

        # 全部签名检查通过后才安装，不改其他实例的方法。
        methods = _command_methods(ui, main, commands, failed)
        vars(main).update({name: MethodType(method, main) for name, method in methods.items()})
        return result

    renderer.__init__ = around(renderer.__init__, needs=("self", "live"), after=attach, failed=failed)


def _command_methods(ui, main, commands, failed):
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
            command = args["args"]
            label = command.get("description") or command.get("command") or "bash"
            latest = ui.clean(" ".join(str(label).split()))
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
            _, ok, status = ui.bash_parts(args["result"])
            latest = f"{'✓' if ok else '✗'} {status} {latest}"
        return remember(result, args, ctx)

    def doing(result, args, ctx):
        if not latest or main.tool or main.retrying:
            return result
        return latest

    methods.update({
        "tool_start": around(renderer.tool_start, needs=("self", "name", "args"), before=route, after=started, failed=failed),
        "tool_end": around(renderer.tool_end, needs=("self", "name", "result"), before=route, after=ended, failed=failed),
        "replay": around(renderer.replay, needs=("self", "entry"), before=replay, after=remember, failed=failed),
        "doing": around(renderer.doing, after=doing, failed=failed),
    })
    return methods
