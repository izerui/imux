"""对着本机真实的 freehand，逐项模拟「升级后变了样」，看注入后是否退回原样。每个场景单独起一个进程。"""
import json, os, subprocess, sys, tempfile, textwrap

INJECT = sys.argv[1]
PY = sys.argv[2]

PRELUDE = '''
import importlib.util, json, os, sys, types
STATUS = os.environ["IMUX_FREEHAND_STATUS_DIR"]
def load():
    sys.path.insert(0, {inject!r})
    spec = importlib.util.spec_from_file_location("imux_site", os.path.join({inject!r}, "sitecustomize.py"))
    m = importlib.util.module_from_spec(spec); spec.loader.exec_module(m); return m
def status():
    return json.load(open(os.path.join(STATUS, "t.json")))
'''

SCENARIOS = {
"提示语·用时变样（prompt 不是普通字符串）": ('''
from freehand.runtime import agent
class Odd(str):
    def rstrip(self, *a): raise RuntimeError("changed")
def load_prompt(self): self.prompt = Odd("ORIG")
agent.Agent.load_prompt = load_prompt
''', '''
a = object.__new__(agent.Agent); agent.Agent.load_prompt(a)
out = {"原样": str(a.prompt) == "ORIG", "标没生效": status()["prompt"] is False}
'''),
"显示模式·装时对不上（不再收 console）": ('''
from freehand import ui
def init(self, session_dir, cwd): self.got = "orig"
ui.Interactive.__init__ = init
''', '''
out = {"原函数没被换": ui.Interactive.__init__ is init, "标没生效": status()["plain"] is False}
'''),
"显示模式·用时出错（造 Console 失败）": ('''
import rich.console
class Bad:
    def __init__(self, *a, **k): raise RuntimeError("changed")
rich.console.Console = Bad
from freehand import ui
seen = []
def init(self, session_dir, cwd, *, console=None): seen.append(console)
ui.Interactive.__init__ = init
''', '''
ui.Interactive("d", "c")
out = {"原参数调到": seen == [None], "标没生效": status()["plain"] is False}
'''),
"工具服务·用时变样（返回列表）": ('''
from freehand import mcp
mcp.servers = lambda settings: ["a"]
''', '''
out = {"原样": mcp.servers({}) == ["a"], "标没生效": status()["mcp"] is False}
'''),
"环境变量·装时对不上（参数改名）": ('''
from freehand.runtime import shellenv
def filter_env(environ, env_policy=None): return {}
shellenv.filter_env = filter_env
''', '''
out = {"原函数没被换": shellenv.filter_env is filter_env, "标没生效": status()["env"] is False}
'''),
"环境变量·用时变样（返回 None）": ('''
from freehand.runtime import shellenv
shellenv.filter_env = lambda env, env_policy=None: None
''', '''
out = {"原样": shellenv.filter_env({"IMUX_X": "1"}) is None, "标没生效": status()["env"] is False}
'''),
"全局技能·用时变样（返回数字）": ('''
from freehand import session
session.skill_dirs = lambda cwd, project=True: 42
''', '''
out = {"原样": session.skill_dirs("/x") == 42, "标没生效": status()["skills"] is False}
'''),
"工具列表·用时变样（解析结果多一项）": ('''
from freehand.runtime import providers
cls = next(iter(set(providers.PROVIDERS.values())))
for c in set(providers.PROVIDERS.values()):
    if "digest" in c.__dict__: cls = c; break
cls.digest = lambda self, resp, keep_reasoning=True: (1, 2, 3, 4)
''', '''
out = {"原样": cls.digest(None, {}) == (1, 2, 3, 4), "标没生效": status()["tools"] is False}
'''),
"保温·装时对不上（sending 改了参数名）": ('''
from freehand.runtime import agent
def sending(self, payload, kind, cache_points=None): return None
agent.Agent.sending = sending
orig_submit = agent.Agent.submit
''', '''
out = {"sending 没被换": agent.Agent.sending is sending, "submit 也没被换（不换一半）": agent.Agent.submit is orig_submit,
       "标没生效": status()["keepalive"] is False}
'''),
"保温·用时记账出错（发请求时）": ('''
import imux_keepalive, types
imux_keepalive.Warmer.request_started = lambda self, model=None: (_ for _ in ()).throw(RuntimeError("changed"))
from freehand.runtime import providers
from freehand import ui
anth = providers.PROVIDERS[providers.ANTHROPIC]
owner = next(c for c in anth.__mro__ if "send" in c.__dict__)
owner.send = lambda self, agent, token, kind: {"reply": "orig"}
ui.Interactive.open = lambda self, session_dir: None
''', '''
# 只有主对话的请求交给续问器：先打开一个会话，用它的会话对象发请求
main = types.SimpleNamespace(h="/s/a")
shell = object.__new__(ui.Interactive); shell.agent = main
ui.Interactive.open(shell, "/s/a")
r = owner.send(object.__new__(anth), main, "t", "k")
out = {"请求照常返回原结果": r == {"reply": "orig"}, "标没生效": status()["keepalive"] is False}
'''),
"保温·freehand 自己出错照原样抛": ('''
from freehand.runtime import providers
anth = providers.PROVIDERS[providers.ANTHROPIC]
owner = next(c for c in anth.__mro__ if "send" in c.__dict__)
def send(self, agent, token, kind): raise ConnectionError("freehand's own")
owner.send = send
''', '''
try:
    owner.send(object.__new__(anth), object(), "t", "k"); raised = None
except ConnectionError as e:
    raised = str(e)
out = {"原样抛出": raised == "freehand's own", "不算 imux 的失败": status()["keepalive"] is True}
'''),
}

results = {}
for name, (patch, check) in SCENARIOS.items():
    status_dir = tempfile.mkdtemp()
    code = PRELUDE.format(inject=INJECT) + "sys.path.insert(0, %r)\n" % INJECT + textwrap.dedent(patch) + \
        "\n_m = load()\n" + textwrap.dedent(check) + "\nprint(json.dumps(out, ensure_ascii=False))\n"
    env = {k: v for k, v in os.environ.items() if not k.startswith("IMUX_") and k != "PYTHONPATH"}
    env.update(IMUX_TAB="t", IMUX_FREEHAND_STATUS_DIR=status_dir, IMUX_FREEHAND_PROMPT="P",
               IMUX_FREEHAND_MCP=json.dumps({"s": {"url": "http://127.0.0.1:1/mcp", "imux_direct": "*"}}),
               IMUX_FREEHAND_KEEPALIVE="1", IMUX_SESSION_URL="http://127.0.0.1:1", IMUX_SESSION_TOKEN="x")
    p = subprocess.run([PY, "-c", code], env=env, capture_output=True, text=True, timeout=60)
    try:
        results[name] = json.loads(p.stdout.strip().splitlines()[-1])
    except Exception:
        results[name] = {"ERROR": (p.stdout + p.stderr)[-800:]}
for name, r in results.items():
    ok = all(v is True for v in r.values())
    print(("通过 " if ok else "失败 ") + name + "  " + json.dumps(r, ensure_ascii=False))
