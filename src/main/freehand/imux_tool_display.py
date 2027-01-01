"""Freehand 工具显示。每个交互 Renderer 独立安装，后台调用和用户自己的命令照原样。"""

from types import MethodType

from imux_wrap import around


def install(ui, hide, failed):
    renderer = ui.Renderer

    def attach(result, args, ctx):
        main = args["self"]
        if not args["live"]:
            return result

        def finish_turn(named, state, error):
            # 中断时没有 tool_end。结束本轮的活动提示，保留 Ctrl+O 的最近一次输出。
            main.tool = None
            main.tool_file = None
            if commands is not None:
                commands.tool = None

        commands = None
        methods = {
            "close_turn": around(renderer.close_turn, needs=("self",), always=finish_turn, failed=failed),
        }
        if hide:
            from rich.console import Console

            # 由 Freehand 的非交互渲染器解析命令和回放结果。它不建交互命令组，
            # 不写屏幕，但照样为 Ctrl+O 生成带退出状态的标题和完整输出。
            commands = renderer(Console(quiet=True, width=main.c.width), draw_spinner=False, live=False)
            if not callable(ui.clean) or not callable(main.close_line) or not hasattr(commands, "last_output"):
                raise TypeError("unsupported Freehand command renderer")
            methods.update(_command_methods(ui, main, commands, failed))

        # 全部签名检查通过后才安装，不改其他实例的方法。
        vars(main).update({name: MethodType(method, main) for name, method in methods.items()})
        return result

    renderer.__init__ = around(renderer.__init__, needs=("self", "live"), after=attach, failed=failed)


def _command_methods(ui, main, commands, failed):
    def route(args, ctx):
        if args["name"] == "bash":
            main.close_line()
            main.tool_file = None
            commands.c.width = main.c.width
            args["self"] = commands

    def replay(args, ctx):
        if args["entry"]["kind"] in ("bash", "apply_patch", "view_image"):
            args["self"] = commands

    def remember(result, args, ctx):
        if args["self"] is commands and commands.last_output is not None:
            main.last_output = commands.last_output
            commands.last_output = None
        return result

    def doing(result, args, ctx):
        tool = commands.tool
        if not tool:
            return result
        command = tool[1]
        label = command.get("description") or command.get("command") or tool[0]
        return ui.clean(" ".join(str(label).split()))

    renderer = ui.Renderer
    return {
        "tool_start": around(renderer.tool_start, needs=("self", "name"), before=route, failed=failed),
        "tool_end": around(renderer.tool_end, needs=("self", "name"), before=route, after=remember, failed=failed),
        "replay": around(renderer.replay, needs=("self", "entry"), before=replay, after=remember, failed=failed),
        "doing": around(renderer.doing, after=doing, failed=failed),
    }
