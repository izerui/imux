"""imux 收件（freehand 那份），由 sitecustomize.py 第八项装上，只在 imux 开的交互标签里生效。

传话和结对意见按纯文本提交。Freehand 的 send_answer 在空闲时开一轮，忙时调用 queue_message。
它不会操作输入框、回答选择框或把正文当作命令和本地附件。
"""
import json
import os
import threading
import urllib.error
import urllib.request

POLL_TIMEOUT_S = 60          # 一次取信的请求超时：要比 imux 那边最多等的 20 秒长
RETRY_S = 3                  # 联系不上、回复坏掉时过多久再来


def poll_once(url, token, ack, timeout=POLL_TIMEOUT_S):
    request = urllib.request.Request(
        url,
        data=json.dumps({"imux_inbox": ack}).encode("utf-8"),
        headers={"Authorization": "Bearer " + token, "Content-Type": "application/json",
                 "Accept": "application/json, text/event-stream"},
        method="POST",
    )
    with urllib.request.urlopen(request, timeout=timeout) as response:
        return json.loads(response.read().decode("utf-8"))


def hand_over(interactive, text):
    with interactive.queue_lock:
        interactive.send_answer(text)


def install(ui_mod, environ=None, start=None, failed=None):
    """
    挂到 freehand 上：包装 Interactive.run，界面起来时开一个后台线程取信，界面结束时停。先查齐要用的每一处，缺一处就抛出
    *start(target)* 开线程，测试换成同步的。
    """
    from imux_wrap import around

    environ = os.environ if environ is None else environ
    url, token = environ.get("IMUX_SESSION_URL"), environ.get("IMUX_SESSION_TOKEN")
    if not url or not token:
        raise RuntimeError("no imux session endpoint")
    Interactive = ui_mod.Interactive
    for name in ("run", "send_answer"):
        if not callable(Interactive.__dict__.get(name)):
            raise TypeError("Interactive." + name + " is missing")
    start = start or (lambda target: threading.Thread(target=target, name="imux-inbox", daemon=True).start())

    def receive(interactive, stopped):
        ack = {}
        while not stopped.is_set():
            try:
                reply = poll_once(url, token, ack)
            except urllib.error.HTTPError as exc:
                if exc.code == 403:
                    return
                stopped.wait(RETRY_S)
                continue
            except Exception:
                stopped.wait(RETRY_S)
                continue
            if stopped.is_set() or reply.get("stop"):
                return
            ack = {}
            if reply.get("id") and reply.get("text"):
                try:
                    hand_over(interactive, reply["text"])
                    status = "accepted"
                except Exception:
                    status = "unknown"
                ack = {"id": reply["id"], "status": status}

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
