"""imux 给 freehand 的启动注入（只对 imux 开的标签生效，不写 freehand 的任何配置文件）。

imux 启动 freehand 时把本目录放进 PYTHONPATH，Python 启动时自动加载这个 sitecustomize。它在内存里改八处，每处单独 try，
失败只少这一项、freehand 照常运行。包装 freehand 的函数一律经过同目录 imux_wrap.around：装的时候签名对不上就不装；
用的时候参数原样交给原函数，imux 加的部分出错只跳过这部分、交回原结果，并把这一项改记为没生效（保温那项在 imux_keepalive.py，
同样经过它）：
1. 提示语：Agent.load_prompt 读完会话的系统提示后，接上 imux 的提示语（IMUX_FREEHAND_PROMPT）；
2. 普通显示模式：Interactive 没传 console 时给它一个普通 Console，走它自带的非全屏分支（不切备用画面、不抢鼠标）；
3. 工具服务：mcp.servers 在它从全局配置读出的结果上补进 imux 这个标签的服务（IMUX_FREEHAND_MCP）；告诉模型的调用命令
   （session.own_command）换成带着本目录的同一个 Python，模型调工具时起的子进程也能看到这些服务；
4. 环境变量过滤：shellenv.filter_env 无论用户怎么设置，都放行 IMUX_ 开头的变量（工具服务的地址与通行证），其余照用户的规则；
5. 工具列表：freehand 只给模型一个 bash，MCP 工具要在 bash 里用命令调。服务上标了 `imux_direct` 的工具（imux 自己的服务全部，
   IDEA MCP 常用的几个）补进模型的工具列表，名为 `mcp__服务名__工具名`；模型调用它们时，在各家接口解析出调用之后换成一条
   等价的 bash 命令（本目录的 freehand.sh 跑 `mcp call`），于是显示、取消、超时、输出记录都照 freehand 的 bash 走，会话记录里
   仍是原来的工具名；命令照 freehand 教模型的 `… mcp call <服务> <工具>` 写，imux 统计工具调用时认得出。
   工具清单在第一次要工具列表时取（每个服务最多等几秒），取不到的服务不补，模型照旧在 bash 里用命令调。
6. 会话保温：imux 启动标签时带了 IMUX_FREEHAND_KEEPALIVE=1（保温接法给的）才装，挂上同目录 imux_keepalive.py 的续问器
   （与 Claude 的 mod 同一套报文，只有 anthropic 接口续得了）。没要求的（后台调用、模型调工具的子进程）不装，也不记这一项。
7. 全局技能：session.skill_dirs 在最前面补上 `~/.agents/skills`（freehand 个人的技能只认自己目录下的 skills），
   freehand 自己的、工程里的同名技能照旧优先。
8. 收件：imux 启动标签时带了 IMUX_FREEHAND_INBOX=1 才装，挂上同目录 imux_inbox.py：向 imux 取信，照 freehand 处理一次回车的流程交给它，
   不经输入框（粘贴再回车会把用户没发出去的草稿一起提交）。没要求的（后台调用、模型调工具的子进程）不装。
   这一项不记进生效结果：装不上时 imux 照旧粘贴，用户照样能用，不必提示。

不碰它的上下文压缩：它的开关默认关，但关着时上下文快满也会自动压缩（与 Pi 同一套，开关只在另设更早的阈值时才起作用），
与另外三家一样交给它自己。

每项是否生效写进 IMUX_FREEHAND_STATUS_DIR/<IMUX_TAB>.json，imux 的会话信息里显示。只给注入用的变量（提示语、原 PYTHONPATH、状态目录）
读完就从环境里拿掉，模型执行的命令看不到；工具服务列表与通行证留着，模型调工具时起的子进程要用。
本文件最后接着加载原来的同名 sitecustomize（若有），不挡掉用户环境里本来就有的那一份。
"""
import json
import os
import re
import shlex
import sys

_DIR = os.path.dirname(os.path.abspath(__file__))
_STATUS = {}
try:
    import imux_wrap as _imux_wrap      # 同目录：所有包装都经过它（出了问题照 freehand 原样走）
except Exception:
    _imux_wrap = None                   # 取不到时每一项装的时候就失败，记为没生效，freehand 一处不动


def _mark(name, ok):
    _STATUS[name] = bool(ok)


def _is_mcp_child():
    """模型调工具时起的 `… -m freehand mcp …` 子进程（及它再起的常驻进程）：要保留注入，才能读到 imux 的服务列表。"""
    argv = list(getattr(sys, "orig_argv", sys.argv))
    try:
        start = argv.index("-m") + 2 if "-m" in argv else 2
    except ValueError:
        return False
    rest = [a for a in argv[start:] if not a.startswith("-")]
    return bool(rest) and rest[0] == "mcp"


_MCP_CHILD = _is_mcp_child()
_DIRECT_KEY = "imux_direct"      # 服务上的这一项：要直接列给模型的工具，"*" 是全部
_FETCH_TIMEOUT_S = 5.0
_CALL_TIMEOUT_S = 600            # 等服务回答的上限（编译、跑运行配置会久一些）；bash 的超时再多留一点
_PROMPT = os.environ.pop("IMUX_FREEHAND_PROMPT", None)
# 只有 freehand 主进程写注入结果：读完就从环境里拿掉，它起的子进程（bash 命令、调工具的 `mcp` 子进程、子进程再起的 Python 写的
# MCP 服务——它们继承了带本目录的 PYTHONPATH，也会加载本文件）都看不到，不会把主进程记下的结果盖掉
_STATUS_DIR = os.environ.pop("IMUX_FREEHAND_STATUS_DIR", None)
_ORIGINAL_PYTHONPATH = os.environ.pop("IMUX_FREEHAND_ORIGINAL_PYTHONPATH", None)
# 要不要装保温，读完就拿掉：模型执行的命令、调工具的子进程看不到，不会再装一次
try:
    import imux_keepalive as _keepalive
    _KEEPALIVE = _keepalive.requested() and not _MCP_CHILD
except Exception:
    _keepalive, _KEEPALIVE = None, os.environ.pop("IMUX_FREEHAND_KEEPALIVE", None) == "1" and not _MCP_CHILD

# 要不要装收件，同样读完就拿掉
try:
    import imux_inbox as _inbox
    _INBOX = _inbox.requested() and not _MCP_CHILD
except Exception:
    _inbox, _INBOX = None, os.environ.pop("IMUX_FREEHAND_INBOX", None) == "1" and not _MCP_CHILD

# 用户原来的 PYTHONPATH：启动命令只放了本目录，原来的条目补到 sys.path 末尾；子进程（模型执行的命令）还给它原来的值
if _ORIGINAL_PYTHONPATH:
    for entry in _ORIGINAL_PYTHONPATH.split(os.pathsep):
        if entry and entry not in sys.path:
            sys.path.append(entry)
if not _MCP_CHILD:
    if _ORIGINAL_PYTHONPATH:
        os.environ["PYTHONPATH"] = _ORIGINAL_PYTHONPATH
    else:
        os.environ.pop("PYTHONPATH", None)


def _lost(step):
    """用的时候 imux 加的部分出错了（freehand 改了写法）：这一项改记为没生效，会话信息里显示出来（只写一次）。
    给 imux_wrap.around 的 failed 用；freehand 自己照原样继续。"""
    def failed(where=None, error=None):
        if _STATUS.get(step) is not False:
            _mark(step, False)
            _write_status()
    return failed


def _around(original, step, **hooks):
    """所有包装都走 imux_wrap.around：装不上当场抛出（这一项没生效、原函数不动），用的时候出错退回 freehand 原样。"""
    return _imux_wrap.around(original, failed=_lost(step), **hooks)


def _wrap_prompt():
    from freehand.runtime import agent

    def after(result, args, ctx):
        self = args["self"]
        if _PROMPT and isinstance(getattr(self, "prompt", None), str):
            self.prompt = self.prompt.rstrip("\n") + "\n\n" + _PROMPT + "\n"
        return result

    agent.Agent.load_prompt = _around(agent.Agent.load_prompt, "prompt", needs=("self",), after=after)


def _wrap_plain_console():
    from freehand import ui
    from rich.console import Console

    def before(args, ctx):
        if args["console"] is None:
            args["console"] = Console()

    # 它要是不再收 console 这个参数，装的时候就查出来、这一项不装，不会让界面起不来
    ui.Interactive.__init__ = _around(ui.Interactive.__init__, "plain", needs=("console",), before=before)


def _wrap_mcp():
    from freehand import mcp, session

    extra = json.loads(os.environ.get("IMUX_FREEHAND_MCP") or "{}")
    if not isinstance(extra, dict):
        raise ValueError("IMUX_FREEHAND_MCP is not an object")

    def servers(found, args, ctx):
        found = dict(found)
        # imux 这个标签的服务以 imux 的为准（端口、通行证是这个标签的），用户自己配的同名服务这次不用；
        # imux_direct 只给本脚本看，不交给 freehand
        found.update({str(k): {kk: vv for kk, vv in v.items() if kk != _DIRECT_KEY}
                      for k, v in extra.items() if isinstance(v, dict)})
        return found

    command = "env PYTHONPATH={} {} -m freehand".format(shlex.quote(_DIR), shlex.quote(sys.executable))
    # 两处都先查好再换，免得换了一半
    wrapped_servers = _around(mcp.servers, "mcp", after=servers)
    wrapped_command = _around(session.own_command, "mcp", after=lambda result, args, ctx: command)
    mcp.servers = wrapped_servers
    session.own_command = wrapped_command


def _wrap_env_filter():
    from freehand.runtime import shellenv

    def after(out, args, ctx):
        out = dict(out)
        for key, value in args["env"].items():
            if key.startswith("IMUX_"):
                out[key] = value
        return out

    shellenv.filter_env = _around(shellenv.filter_env, "env", needs=("env",), after=after)


def _wrap_skill_dirs(session=None):
    """
    全局技能：freehand 个人的技能只认 `<FREEHAND_HOME>/skills`，用户家目录下通用的 `~/.agents/skills`（Agent Skills 约定的位置，
    Codex、Pi 也读）它不看，只在工程里看 `.agents/skills`。这里把 `~/.agents/skills` 排在最前面：freehand 同名技能后者覆盖前者，
    于是 freehand 自己的、工程里的照旧优先。`freehand skills` 列出的位置、模型看到的技能清单都走 skill_dirs，一处改全都跟上。
    *session* 是 freehand 的这个模块，测试换成假的。
    """
    from pathlib import Path
    if session is None:
        from freehand import session

    def after(found, args, ctx):
        dirs = list(found)
        shared = Path.home() / ".agents" / "skills"
        if shared not in dirs:
            dirs.insert(0, shared)
        return dirs

    session.skill_dirs = _around(session.skill_dirs, "skills", after=after)


def _imux_servers():
    extra = json.loads(os.environ.get("IMUX_FREEHAND_MCP") or "{}")
    return extra if isinstance(extra, dict) else {}


def _tool_name(server, tool):
    """各家接口都认的工具名：字母、数字、_、-，最长 64；不合规的返回 None（这个工具就不列，仍可用命令调）。"""
    name = "mcp__{}__{}".format(server, tool)
    return name if re.fullmatch(r"[A-Za-z0-9_-]{1,64}", name) else None


def _tool_spec(name, server, tool):
    schema = tool.get("inputSchema") if isinstance(tool.get("inputSchema"), dict) else {}
    schema = {k: v for k, v in schema.items() if k != "$schema"}
    schema["type"] = "object"
    schema.setdefault("properties", {})
    description = str(tool.get("description") or "").strip() or "{} from the {} MCP server".format(tool["name"], server)
    return {"type": "function", "name": name, "description": description, "parameters": schema}


_LISTED = None     # [freehand 格式的工具定义]，第一次要工具列表时取，此后整个进程不变（工具列表变了提示缓存就断）
_TARGETS = {}      # 工具名 → (服务, 服务上的工具名)


def _listed_tools():
    global _LISTED
    if _LISTED is not None:
        return _LISTED
    from freehand import mcp

    listed, ok = [], True
    for server, spec in _imux_servers().items():
        if not isinstance(spec, dict) or _DIRECT_KEY not in spec:
            continue
        wanted = spec[_DIRECT_KEY]
        clean = {k: v for k, v in spec.items() if k != _DIRECT_KEY}
        try:
            with mcp.open_client(str(server), clean, timeout=_FETCH_TIMEOUT_S) as client:
                tools = client.tools()
        except Exception:
            ok = False          # 这个服务这次不补，模型照旧在 bash 里用命令调
            continue
        for tool in tools:
            if not isinstance(tool, dict) or not tool.get("name"):
                continue
            if wanted != "*" and tool["name"] not in (wanted or []):
                continue
            name = _tool_name(server, tool["name"])
            if name is None or name in _TARGETS:
                continue
            _TARGETS[name] = (str(server), str(tool["name"]))
            listed.append(_tool_spec(name, server, tool))
    _LISTED = listed
    if not ok:
        _not_in_effect()
    return _LISTED


def _as_bash(call):
    """列出来的 MCP 工具调用换成等价的 bash 调用（复制一份，不改会话记录里那条）；不是它们、参数坏了的原样返回。"""
    target = _TARGETS.get(call.get("name")) if isinstance(call, dict) else None
    if target is None or call.get("invalid"):
        return call
    try:
        arguments = json.loads(call.get("arguments") or "{}")
    except ValueError:
        return call             # freehand 自己会回「参数不是合法 JSON」
    if not isinstance(arguments, dict):
        return call
    server, tool = target
    command = 'sh "$IMUX_FREEHAND_CLI" mcp call {} {} {} --timeout {}'.format(
        shlex.quote(server), shlex.quote(tool), shlex.quote(json.dumps(arguments, ensure_ascii=False)), _CALL_TIMEOUT_S)
    out = dict(call)
    out["name"] = "bash"
    out["arguments"] = json.dumps({"command": command, "timeout_s": _CALL_TIMEOUT_S + 30,
                                   "description": "{} · {}".format(server, tool)}, ensure_ascii=False)
    return out


_not_in_effect = _lost("tools")     # 直接列出这一项这次没能生效（服务没连上、接管不了调用）


def _wrap_listed_tools(agent=None, providers=None):
    """
    三步，顺序要紧：先接管调用（各家接口的 digest 与兜底的参数检查），全部接上了才把工具放进列表。反过来的话，
    freehand 升级后接管失败时工具已经在列表里了，模型一调就是「unknown tool」。任何一步不成就抛出，这一项记为没生效、一个工具都不列。
    *agent*、*providers* 是 freehand 的这两个模块，测试换成假的。
    """
    if not any(isinstance(v, dict) and _DIRECT_KEY in v for v in _imux_servers().values()):
        return
    if agent is None or providers is None:
        from freehand.runtime import agent, providers

    cli = os.path.join(_DIR, "freehand.sh")
    if not os.path.isfile(cli):
        raise FileNotFoundError("freehand.sh")
    original_tools = agent.Agent.__dict__.get("tools")
    if not isinstance(original_tools, property):
        raise TypeError("Agent.tools is not a property")
    original_check = getattr(agent, "invalid_arguments", None)
    if not callable(original_check):
        raise TypeError("no invalid_arguments to wrap")
    # 各家接口各有一个 digest（解析回复、拆出工具调用）；只包自己定义了它的类，继承来的不重复包
    digests = [cls for cls in set(getattr(providers, "PROVIDERS", {}).values()) if callable(cls.__dict__.get("digest"))]
    if not digests:
        raise TypeError("no provider digest to wrap")

    def digest(result, args, ctx):
        # 返回的样子变了就换不了：around 交回原结果并记为没生效，调用走下面的兜底
        items, calls, reply = result
        return items, [_as_bash(c) for c in calls], reply

    def invalid_arguments(problem, args, ctx):
        """兜底：列出的工具调用没被换成 bash（freehand 改了写法）时，它会落到「unknown tool」。在那之前给模型一条能用的命令。"""
        name = next(iter(args.values()), None)          # 第一个参数是工具名
        target = _TARGETS.get(name) if isinstance(name, str) else None
        if problem or target is None:
            return problem
        _not_in_effect()
        given = list(args.values())[1] if len(args) > 1 else {}
        return ("{}: this tool could not be called directly this time; nothing was run. Run it from bash instead: "
                "sh \"$IMUX_FREEHAND_CLI\" mcp call {} {} {}").format(
            name, shlex.quote(target[0]), shlex.quote(target[1]),
            shlex.quote(json.dumps(given if isinstance(given, dict) else {}, ensure_ascii=False)))

    def tools(base, args, ctx):
        return list(base) + _listed_tools()

    # 全部先包好（签名查不过就在这里抛出、一处不换），再一起换上
    wrapped_digests = {cls: _around(cls.__dict__["digest"], "tools", after=digest) for cls in digests}
    wrapped_check = _around(original_check, "tools", after=invalid_arguments)
    wrapped_tools = property(_around(original_tools.fget, "tools", after=tools))
    for cls, wrapped in wrapped_digests.items():
        cls.digest = wrapped
    agent.invalid_arguments = wrapped_check
    os.environ["IMUX_FREEHAND_CLI"] = cli
    os.environ["IMUX_FREEHAND_PYTHON"] = sys.executable
    agent.Agent.tools = wrapped_tools


for _name, _step in (("prompt", _wrap_prompt), ("plain", _wrap_plain_console), ("mcp", _wrap_mcp),
                     ("env", _wrap_env_filter), ("tools", _wrap_listed_tools), ("skills", _wrap_skill_dirs)):
    try:
        _step()
        _mark(_name, True)
    except Exception:
        _mark(_name, False)


def _install_keepalive():
    if _keepalive is None:
        raise ImportError("imux_keepalive")
    from freehand import ui
    from freehand.runtime import agent, providers

    _keepalive.install(agent, providers, ui, failed=_lost("keepalive"))


if _KEEPALIVE:
    try:
        _install_keepalive()
        _mark("keepalive", True)
    except Exception:
        _mark("keepalive", False)


def _install_inbox():
    if _inbox is None:
        raise ImportError("imux_inbox")
    from freehand import ui

    _inbox.install(ui)


if _INBOX:
    try:
        _install_inbox()
    except Exception:
        pass


def _write_status():
    folder = _STATUS_DIR
    tab = os.environ.get("IMUX_TAB")
    if not folder or not tab or _MCP_CHILD:
        return
    try:
        os.makedirs(folder, exist_ok=True)
        target = os.path.join(folder, tab + ".json")
        temp = target + ".tmp"
        with open(temp, "w", encoding="utf-8") as f:
            json.dump(_STATUS, f)
        os.replace(temp, target)
    except Exception:
        pass


_write_status()


def _chain_original():
    """接着加载原来的同名 sitecustomize：本文件占了这个名字，不接上的话用户环境里本来就有的那一份就不跑了。"""
    import importlib.util

    for entry in sys.path:
        if not entry or os.path.abspath(entry) == _DIR:
            continue
        candidate = os.path.join(entry, "sitecustomize.py")
        if os.path.isfile(candidate):
            spec = importlib.util.spec_from_file_location("_imux_original_sitecustomize", candidate)
            if spec and spec.loader:
                spec.loader.exec_module(importlib.util.module_from_spec(spec))
            return


try:
    _chain_original()
except Exception:
    pass
