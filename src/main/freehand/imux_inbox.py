"""imux 收件（freehand 那份），由 sitecustomize.py 第八项装上，只在 imux 开的交互标签里生效。

imux 往这个会话送一条消息（结对审查意见、别的会话传来的话、手机发来的话、先聊再做的结论）时，不再粘贴进输入框再回车——那样会把
用户在输入框里写了一半、还没发出去的话一起提交。改由这里向 imux 取信（POST `{"imux_inbox": {}}`，imux 有信马上回、没信最多等
20 秒回空，见 MessageDelivery.kt 的 SessionInbox），照 freehand 处理一次回车的流程（Interactive.handle）交给它：空闲时开一轮，
正忙时排进它的队列（与用户正忙时按回车一样），输入框里的草稿不动。

freehand 没有给扩展用的提交接口，handle 是它自己的函数：只在它的输入框正在等输入（prompt_toolkit 的界面在跑）时，排到界面那个线程上调，
与用户按回车后主循环调 handle 不会同时发生。界面这一刻没在跑（正在处理用户刚按的回车、开着选择框）就稍等再交。
imux 只在这里正等着、或刚取过信时才把消息放进来，否则照旧粘贴；freehand 改了写法、这里装不上时不来取，消息也照样送得到。
"""
import json
import os
import threading
import time
import urllib.request

ENABLE_ENV = "IMUX_FREEHAND_INBOX"
POLL_TIMEOUT_S = 60          # 一次取信的请求超时：要比 imux 那边最多等的 20 秒长
RETRY_S = 3                  # 联系不上、回复坏掉时过多久再来
HAND_OVER_WAIT_S = 0.2       # 界面没在等输入时，隔多久再看
HAND_OVER_LIMIT_S = 600      # 一直交不进去（一直开着选择框）就算了


def requested(environ=None):
    """imux 启动这个标签时要了收件（接法带上的变量）。读完就从环境里拿掉：模型执行的命令、调工具的子进程都不该再装一次。"""
    environ = os.environ if environ is None else environ
    return environ.pop(ENABLE_ENV, None) == "1"


def poll_once(url, token, timeout=POLL_TIMEOUT_S):
    """取一次信：返回消息列表；imux 叫停返回 None；联系不上、回复坏掉抛出。"""
    request = urllib.request.Request(
        url,
        data=json.dumps({"imux_inbox": {}}).encode("utf-8"),
        headers={"Authorization": "Bearer " + token, "Content-Type": "application/json",
                 "Accept": "application/json, text/event-stream"},
        method="POST",
    )
    with urllib.request.urlopen(request, timeout=timeout) as response:
        reply = json.loads(response.read().decode("utf-8"))
    if reply.get("stop") is True:
        return None
    messages = reply.get("messages")
    if not isinstance(messages, list):
        raise ValueError("bad reply")
    return [m for m in messages if isinstance(m, str) and m]


def hand_over(interactive, text, sleep=time.sleep, now=time.monotonic):
    """等 freehand 的输入框在等输入时，排到界面线程上调 handle(text)；交进去返回 True。"""
    deadline = now() + HAND_OVER_LIMIT_S
    while now() < deadline:
        app = getattr(getattr(interactive, "prompt", None), "app", None)
        loop = getattr(app, "loop", None)
        if app is not None and getattr(app, "is_running", False) and loop is not None:
            done = threading.Event()
            result = {}

            def run():
                try:
                    interactive.handle(text)
                    result["ok"] = True
                except Exception as error:      # freehand 自己出错：这一条就算了，与用户那一刻按回车出错一样
                    result["error"] = error
                finally:
                    done.set()

            try:
                loop.call_soon_threadsafe(run)
            except RuntimeError:                # 界面刚好收工、循环已关
                sleep(HAND_OVER_WAIT_S)
                continue
            done.wait(30)
            return bool(result.get("ok"))
        sleep(HAND_OVER_WAIT_S)
    return False


def install(ui_mod, environ=None, start=None, failed=None):
    """
    挂到 freehand 上：包装 Interactive.run，界面起来时开一个后台线程取信，界面结束时停。先查齐要用的每一处，缺一处就抛出
    （这一项记为没生效、照旧粘贴）。*start(target)* 开线程，测试换成同步的；*failed(where, error)* 给 sitecustomize 记账用。
    """
    from imux_wrap import around

    environ = os.environ if environ is None else environ
    url, token = environ.get("IMUX_SESSION_URL"), environ.get("IMUX_SESSION_TOKEN")
    if not url or not token:
        raise RuntimeError("no imux session endpoint")
    Interactive = ui_mod.Interactive
    for name in ("run", "handle"):
        if not callable(Interactive.__dict__.get(name)):
            raise TypeError("Interactive." + name + " is missing")
    start = start or (lambda target: threading.Thread(target=target, name="imux-inbox", daemon=True).start())

    def receive(interactive, stopped):
        while not stopped.is_set():
            try:
                messages = poll_once(url, token)
            except Exception:
                stopped.wait(RETRY_S)
                continue
            if messages is None:
                return
            for text in messages:
                if stopped.is_set():
                    return
                hand_over(interactive, text)

    def run_before(args, ctx):
        stopped = threading.Event()
        ctx["stopped"] = stopped
        start(lambda: receive(args["self"], stopped))

    def run_always(args, ctx, error):
        stopped = ctx.get("stopped")
        if stopped is not None:
            stopped.set()

    Interactive.run = around(Interactive.__dict__["run"], needs=("self",), before=run_before, always=run_always,
                             failed=failed)
