"""imux 给 freehand 的启动注入（只对 imux 开的标签生效，不写 freehand 的任何配置文件）。

imux 启动 freehand 时把本目录放进 PYTHONPATH，Python 启动时自动加载这个 sitecustomize。它在内存里改五处，每处单独 try，
失败只少这一项、freehand 照常运行：
1. 提示语：Agent.load_prompt 读完会话的系统提示后，接上 imux 的提示语（IMUX_FREEHAND_PROMPT）；
2. 普通显示模式：Interactive 没传 console 时给它一个普通 Console，走它自带的非全屏分支（不切备用画面、不抢鼠标）；
3. 工具服务：mcp.servers 在它从全局配置读出的结果上补进 imux 这个标签的服务（IMUX_FREEHAND_MCP）；告诉模型的调用命令
   （session.own_command）换成带着本目录的同一个 Python，模型调工具时起的子进程也能看到这些服务；
4. 环境变量过滤：shellenv.filter_env 无论用户怎么设置，都放行 IMUX_ 开头的变量（工具服务的地址与通行证），其余照用户的规则；
5. 自动压缩：用户没在配置里写 compaction 时打开它（只改这次进程内存里的配置）。

每项是否生效写进 IMUX_FREEHAND_STATUS_DIR/<IMUX_TAB>.json，imux 的会话信息里显示。只给注入用的变量（提示语、原 PYTHONPATH）
读完就从环境里拿掉，模型执行的命令看不到；工具服务列表与通行证留着，模型调工具时起的子进程要用。
本文件最后接着加载原来的同名 sitecustomize（若有），不挡掉用户环境里本来就有的那一份。
"""
import json
import os
import shlex
import sys

_DIR = os.path.dirname(os.path.abspath(__file__))
_STATUS = {}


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
_PROMPT = os.environ.pop("IMUX_FREEHAND_PROMPT", None)
_ORIGINAL_PYTHONPATH = os.environ.pop("IMUX_FREEHAND_ORIGINAL_PYTHONPATH", None)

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


def _wrap_prompt():
    from freehand.runtime import agent

    original = agent.Agent.load_prompt

    def load_prompt(self, *args, **kwargs):
        result = original(self, *args, **kwargs)
        if _PROMPT and isinstance(getattr(self, "prompt", None), str):
            self.prompt = self.prompt.rstrip("\n") + "\n\n" + _PROMPT + "\n"
        return result

    agent.Agent.load_prompt = load_prompt


def _wrap_plain_console():
    from freehand import ui
    from rich.console import Console

    original = ui.Interactive.__init__

    def __init__(self, *args, **kwargs):
        if kwargs.get("console") is None:
            kwargs["console"] = Console()
        original(self, *args, **kwargs)

    ui.Interactive.__init__ = __init__


def _wrap_mcp():
    from freehand import mcp, session

    extra = json.loads(os.environ.get("IMUX_FREEHAND_MCP") or "{}")
    if not isinstance(extra, dict):
        raise ValueError("IMUX_FREEHAND_MCP is not an object")
    original = mcp.servers

    def servers(settings):
        found = dict(original(settings))
        # imux 这个标签的服务以 imux 的为准（端口、通行证是这个标签的），用户自己配的同名服务这次不用
        found.update({str(k): v for k, v in extra.items() if isinstance(v, dict)})
        return found

    mcp.servers = servers
    command = "env PYTHONPATH={} {} -m freehand".format(shlex.quote(_DIR), shlex.quote(sys.executable))
    session.own_command = lambda: command


def _wrap_env_filter():
    from freehand.runtime import shellenv

    original = shellenv.filter_env

    def filter_env(env, env_policy=None):
        out = original(env, env_policy)
        for key, value in env.items():
            if key.startswith("IMUX_"):
                out[key] = value
        return out

    shellenv.filter_env = filter_env


def _wrap_compaction():
    from freehand.runtime import agent

    original = agent.Agent.load_config

    def load_config(self, *args, **kwargs):
        result = original(self, *args, **kwargs)
        compaction = self.cfg.get("compaction")
        from freehand.runtime import compaction as defaults

        if isinstance(compaction, dict) and compaction == dict(defaults.DEFAULTS):
            self.cfg["compaction"] = dict(compaction, enabled=True)
        return result

    agent.Agent.load_config = load_config


for _name, _step in (("prompt", _wrap_prompt), ("plain", _wrap_plain_console), ("mcp", _wrap_mcp),
                     ("env", _wrap_env_filter), ("compaction", _wrap_compaction)):
    try:
        _step()
        _mark(_name, True)
    except Exception:
        _mark(_name, False)


def _write_status():
    folder = os.environ.get("IMUX_FREEHAND_STATUS_DIR")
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
