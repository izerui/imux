"""imux 会话保温的续问器（freehand 那份），由 sitecustomize.py 第六项装上，只在 imux 开的交互标签里生效。

规则全在 imux（keepalive/KeepaliveRules.kt）。这里与 Claude 的 mod（claude-mods/imux-cache-keepalive/hooks/register.ts）做同一套事：
报告发生的事（hello、turn、ask、result、ended），按 imux 回复的 wakeAt 定时来问，回复 warm 时续；报文约定见 KeepaliveFormat.kt。
自己只守一条：主对话有请求正在进行（模型在生成）时不续。

续法也与 mod 相同：重放主对话最后一次请求，末尾加一句「这是 imux 自动续缓存，只回复 ok」，回复丢掉、不进对话（见 reply_request）。
不用 freehand 自带的「零输出续缓存」（max_tokens 为 0）：那是 Anthropic 的测试能力，不少模型、网关、中转不认，会直接报参数错误。
只有 anthropic 接口续得了（它给请求打缓存标记）；别的接口 hello 里报 warmable=false，imux 置灰写明。
设计见 docs/superpowers/specs/2026-12-17-freehand-cache-keepalive-design.md。

线程：freehand 的界面、每一轮、长命令各在自己的线程里。挂点（open、submit、send……）只记下状态、把要做的事排进本模块的一个后台线程，
报告、定时、续都在那一个线程里按顺序做，等同 mod 的单线程。续的费用不在后台线程记进会话统计（freehand 写统计时会与它冲突），
留到下一轮开始、换会话和退出时，由 freehand 自己的线程记。
"""
import atexit
import json
import math
import os
import queue
import threading
import time
import types
import urllib.request

ENABLE_ENV = "IMUX_FREEHAND_KEEPALIVE"
RETRY_S = 30.0                  # 联系不上 imux 时隔多久重发
RETRY_LIMIT_MS = 3_600_000      # 最长重发到最后一次请求后多久（缓存最长活 1 小时）
POST_TIMEOUT_S = 5.0
EXIT_TIMEOUT_S = 1.0            # 退出时报 ended 最多等多久
# 续的那句话与 Claude 的 mod（register.ts 的 PROMPT）相同
PROMPT = "[imux-keepalive] Automated prompt cache refresh by imux, not a message from the user. Reply with the single word ok."
# 续时的输出上限：只要一个词。思考也算在里面，想多了就在这里截断，照样读了缓存
REPLY_MAX_TOKENS = 32
REPLY_TIMEOUT_S = 60.0


def reply_request(wire, prompt=PROMPT, max_tokens=REPLY_MAX_TOKENS):
    """
    由主对话最后一次请求做出续的请求：模型、系统提示、工具、思考设置、缓存标记原样不动（这些一变，Anthropic 的对话缓存就作废），
    只在最后一条用户消息末尾加上 *prompt*、把输出上限换成 *max_tokens*（输出上限不影响缓存）。加在最后一个缓存标记之后，
    前面整段照样读缓存。最后一条不是用户消息时另起一条。不改传入的 *wire*。
    """
    request = dict(wire)
    messages = list(request.get("messages") or [])
    block = {"type": "text", "text": prompt}
    last = messages[-1] if messages else None
    if isinstance(last, dict) and last.get("role") == "user":
        content = last.get("content")
        blocks = [{"type": "text", "text": content}] if isinstance(content, str) else list(content or [])
        messages[-1] = {**last, "content": blocks + [block]}
    else:
        messages.append({"role": "user", "content": [block]})
    request["messages"] = messages
    request["max_tokens"] = max_tokens
    return request


def outcome_of(cache_read, prompt_tokens, answered):
    """一次续的结果：没续成算 failed；读到的缓存不少于前缀一半算 warmed；否则 lost（缓存已丢失，这次重新写入了）。与 mod 的 decide.js 相同。"""
    if not answered:
        return "failed"
    return "warmed" if cache_read * 2 >= prompt_tokens else "lost"


def parse_reply(text):
    """imux 的回复 `{"wakeAt": 毫秒数或 null, "warm": 真假}`；读不到、字段不对一律返回 None（算联系不上）。与 decide.js 相同。"""
    try:
        value = json.loads(text)
    except (TypeError, ValueError):
        return None
    if not isinstance(value, dict) or "wakeAt" not in value:
        return None
    wake = value["wakeAt"]
    if wake is not None and (isinstance(wake, bool) or not isinstance(wake, (int, float)) or not math.isfinite(wake)):
        return None
    return {"wakeAt": wake, "warm": value.get("warm") is True}


def http_post(url, token):
    """向 imux 会话入口报一件事，返回解析后的回复；失败一律 None。不走代理：入口在本机，用户的 http_proxy 不该接管它。"""
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def post(event, timeout=POST_TIMEOUT_S):
        body = json.dumps({"imux_keepalive": event}).encode("utf-8")
        # imux 的会话入口与 MCP 共用，要求同时接受这两种类型，否则回 406。
        request = urllib.request.Request(url, data=body, method="POST", headers={
            "Authorization": "Bearer " + token, "Content-Type": "application/json",
            "Accept": "application/json, text/event-stream"})
        try:
            with opener.open(request, timeout=timeout) as response:
                if not 200 <= response.status < 300:
                    return None
                return parse_reply(response.read().decode("utf-8", "replace"))
        except Exception:
            return None

    return post


class _Worker:
    """按顺序执行排进来的事的后台线程，第一次用时才起。"""

    def __init__(self):
        self._queue = queue.Queue()
        self._lock = threading.Lock()
        self._thread = None

    def submit(self, fn):
        with self._lock:
            if self._thread is None:
                self._thread = threading.Thread(target=self._loop, name="imux-keepalive", daemon=True)
                self._thread.start()
        self._queue.put(fn)

    def _loop(self):
        while True:
            fn = self._queue.get()
            try:
                fn()
            except Exception:
                pass


def _timer(delay_s, fn):
    timer = threading.Timer(delay_s, fn)
    timer.daemon = True
    timer.start()
    return timer


class Warmer:
    """
    续问器的全部动作。*post(event, timeout=…)* 报给 imux 并返回回复（联系不上为 None）；*refresh(anchor)* 重放 anchor 的请求（末尾加一句只回 ok），
    返回 freehand 格式的用量，失败抛出（异常的 status_code / status 是 HTTP 状态）；*model()* 是当前模型名。
    *now_ms*、*schedule(delay_s, fn)*（返回带 cancel 的对象）、*run(fn)*（排进后台线程）留给测试换成同步的。

    最后一次请求（anchor）：{"at": 发出时刻毫秒, "promptTokens": 前缀 token, "wire": 请求体 JSON, "model": 模型名,
    "agent": 发出它的会话对象}；报给 imux 的只有时刻与前缀。
    """

    def __init__(self, post, refresh, model=lambda: None, now_ms=None, schedule=None, run=None):
        self._post_raw = post
        self._refresh = refresh
        self._model = model
        self._now = now_ms or (lambda: int(time.time() * 1000))
        self._schedule = schedule or _timer
        self._run = run or _Worker().submit
        self._lock = threading.Lock()
        self.session = None
        self.warmable = True
        self.anchor = None
        self._inflight = {}
        self._pending_ask = False
        self._gen = 0
        self._timer = None

    # ---- 挂点调用（任意线程）：只改状态、排事 ----

    def opened(self, session_id, warmable):
        """界面打开了一个会话（启动、/new、/resume、/fork）：旧会话报结束，新会话报到。"""
        with self._lock:
            self.anchor = None
        self._run(lambda: self._opened(session_id, warmable))

    def request_started(self, model=None):
        """主对话（或写摘要）的一次请求开始；返回的记号交给 request_finished。*model* 只对主对话给：和最后一次请求的不同就是换了模型。"""
        token = object()
        with self._lock:
            self._inflight[token] = self._now()
            changed = model is not None and self.anchor is not None and self.anchor.get("model") != model
            if changed:
                self.anchor = None
        if changed:
            self._run(lambda: self._ended("model"))
        return token

    def request_finished(self, token, anchor=None):
        with self._lock:
            self._inflight.pop(token, None)
            if anchor is not None:
                self.anchor = anchor
            again = not self._inflight and self._pending_ask
            if again:
                self._pending_ask = False
        # imux 说续时正在生成：请求一结束马上再问。
        if again:
            self._run(self._ask)

    def turn_ended(self):
        """一轮结束（含被打断）：主对话没有请求在进行；等着再问的交给这一轮的报告。"""
        with self._lock:
            self._inflight.clear()
            self._pending_ask = False
        self._run(self._turn)

    def compacted(self):
        with self._lock:
            self.anchor = None
        self._run(lambda: self._ended("compact"))

    def switched(self, warmable):
        """换了接口（/model 选了另一种接口的模型）：旧缓存作废，按新接口重新报到。"""
        with self._lock:
            self.anchor = None
        self._run(lambda: (self._ended("model"), self._hello(warmable)))

    def builtin_refreshed(self, at, outcome):
        """freehand 自带保温（长命令期间）续了一次：照样报给 imux，它据此顺延，不会两边各续一次。"""
        self._run(lambda: self._report({"event": "result", "outcome": outcome, "at": at, "sessionId": self.session}))

    def exiting(self):
        """进程退出：直接报（后台线程可能来不及），最多等一秒。"""
        if self.session is not None:
            self._post({"event": "ended", "reason": "exit"}, timeout=EXIT_TIMEOUT_S)

    # ---- 后台线程 ----

    def _post(self, event, timeout=None):
        event = dict(event)
        if event.get("sessionId") is None:
            event.pop("sessionId", None)
            if self.session is not None:
                event["sessionId"] = self.session
        return self._post_raw(event) if timeout is None else self._post_raw(event, timeout=timeout)

    def _busy(self):
        with self._lock:
            return bool(self._inflight)

    def _cancel(self):
        self._gen += 1
        if self._timer is not None:
            self._timer.cancel()
            self._timer = None

    def _arm(self, reply, retry=None):
        """按回复排下一次来问；回复没有时刻就不排。联系不上（None）时 30 秒后重发 *retry*，没给就重新来问。"""
        self._cancel()
        if reply is None:
            return self._arm_retry(retry)
        if reply["wakeAt"] is None:
            return
        mine = self._gen
        delay = max(0, reply["wakeAt"] - self._now()) / 1000.0
        self._timer = self._schedule(delay, lambda: self._run(lambda: self._wake(mine)))

    def _arm_retry(self, retry):
        anchor = self.anchor
        if anchor is None or self._now() + RETRY_S * 1000 >= anchor["at"] + RETRY_LIMIT_MS:
            return
        mine = self._gen
        self._timer = self._schedule(RETRY_S, lambda: self._run(lambda: self._resend(retry, mine) if retry else self._wake(mine)))

    def _resend(self, event, mine):
        if mine != self._gen:
            return
        self._timer = None
        self._arm(self._post(event), event)

    def _wake(self, mine):
        if mine != self._gen:
            return
        self._timer = None
        return self._busy_ask() if self._busy() else self._ask()

    def _busy_ask(self):
        """到点时模型正在生成：不续，只告诉 imux 进行中请求的发出时刻（缓存从那时起重新计时），按回复再排。"""
        anchor = self.anchor
        if anchor is None:
            return
        with self._lock:
            at = max(self._inflight.values(), default=anchor["at"])
        reply = self._post({"event": "ask", "at": at, "promptTokens": anchor["promptTokens"], "busy": True})
        # 回的时刻已经过了（这次生成比该续的时刻还长）：等这次请求结束马上再问。
        if reply is not None and reply["wakeAt"] is not None and reply["wakeAt"] <= self._now():
            with self._lock:
                if self._inflight:
                    self._pending_ask = True
                    return
            return self._ask()
        self._arm(reply)

    def _ask(self):
        anchor = self.anchor
        if anchor is None:
            return
        model = self._model()
        if model is not None and anchor.get("model") is not None and model != anchor["model"]:
            # 两轮之间换了模型（同一种接口）：旧请求续了也白续。
            with self._lock:
                if self.anchor is anchor:
                    self.anchor = None
            return self._ended("model")
        session = self.session
        reply = self._post({"event": "ask", "at": anchor["at"], "promptTokens": anchor["promptTokens"], "sessionId": session})
        if reply is None or not reply["warm"]:
            return self._arm(reply)
        sent_at = self._now()
        # 回复回来时模型又在生成了：这次不续，等这次请求结束再问。
        with self._lock:
            if self._inflight:
                self._pending_ask = True
                return
        try:
            usage = self._refresh(anchor) or {}
            cached = int(((usage.get("input_tokens_details") or {}).get("cached_tokens")) or 0)
            outcome = outcome_of(cached, anchor["promptTokens"], True)
        except Exception:
            # 与 mod 相同：续失败如实报，imux 停下并写明「请求失败」，下一轮结束再按规则开始。
            outcome = "failed"
        report = {"event": "result", "outcome": outcome, "at": sent_at, "sessionId": session}
        # 联系不上就重报这次结果（不重新来问，免得多续一次）。
        self._arm(self._post(report), report)

    def _report(self, report):
        self._arm(self._post(report), report)

    def _turn(self):
        anchor = self.anchor
        if anchor is None:
            return
        report = {"event": "turn", "at": anchor["at"], "promptTokens": anchor["promptTokens"]}
        self._arm(self._post(report), report)

    def _opened(self, session_id, warmable):
        if self.session is not None and self.session != session_id:
            self._ended("resume")
        self.session = session_id
        self._hello(warmable)

    def _hello(self, warmable):
        self.warmable = bool(warmable)
        self._arm(self._post({"event": "hello", "warmable": self.warmable}))

    def _ended(self, reason):
        self._cancel()
        with self._lock:
            self._pending_ask = False
        self._post({"event": "ended", "reason": reason})


def requested(environ=None):
    """imux 启动这个标签时要了保温（接法带上的变量）。读完就从环境里拿掉：模型执行的命令、调工具的子进程都不该再装一次。"""
    environ = os.environ if environ is None else environ
    return environ.pop(ENABLE_ENV, None) == "1"


_REQUIRED_AGENT = ("submit", "sending", "switch_api", "compact_context", "_refresh_cache", "credentials", "account", "save_meta")


def install(agent_mod, providers_mod, ui_mod, environ=None, make_warmer=None, register_exit=atexit.register, failed=None):
    """
    把续问器挂到 freehand 上。先查齐要挂的每一处，缺一处就抛出、一处也不挂（这一项记为没生效）；全部在才包装。
    *agent_mod*、*providers_mod*、*ui_mod* 是 freehand 的这三个模块，测试换成假的；*make_warmer(refresh, model)* 造 Warmer，
    测试换成报告记下来、定时同步执行的。*failed(where, error)*：装好之后续问器自己的记账出错时调用（注入脚本借它把这一项改记为
    没生效），freehand 照原样继续。返回装好的 Warmer。
    """
    environ = os.environ if environ is None else environ
    url, token = environ.get("IMUX_SESSION_URL"), environ.get("IMUX_SESSION_TOKEN")
    if not url or not token:
        raise RuntimeError("no imux session endpoint")
    Agent, Interactive = agent_mod.Agent, ui_mod.Interactive
    for name in _REQUIRED_AGENT:
        if not callable(Agent.__dict__.get(name)):
            raise TypeError("Agent." + name + " is missing")
    if not callable(Interactive.__dict__.get("open")):
        raise TypeError("Interactive.open is missing")
    anthropic_name = providers_mod.ANTHROPIC
    anthropic = providers_mod.PROVIDERS.get(anthropic_name)
    if anthropic is None or not callable(getattr(anthropic, "usage", None)):
        raise TypeError("no Anthropic provider")
    for name in ("anthropic_client", "_hook_httpx_sockets", "response_timeout"):
        if not callable(getattr(providers_mod, name, None)):
            raise TypeError("providers." + name + " is missing")
    mark_cache_points = providers_mod.mark_cache_points
    tracker_type = providers_mod._SocketTracker
    senders = [cls for cls in set(providers_mod.PROVIDERS.values()) if callable(cls.__dict__.get("send"))]
    if not any(issubclass(anthropic, cls) for cls in senders):
        raise TypeError("no send to wrap")

    current = {"agent": None}
    backlog = []                    # [(会话对象, 用量, 前缀 token)]：续的费用，等 freehand 自己的线程记
    backlog_lock = threading.Lock()
    local = threading.local()

    def warmable(agent):
        provider = getattr(agent, "provider", None)
        return getattr(provider, "name", None) == anthropic_name

    def refresh(anchor):
        # 用发出那次请求的会话对象：续的当口换了会话，也不会拿新会话去重放旧请求、把费用记到新会话上。
        agent = anchor.get("agent") or current["agent"]
        if agent is None or getattr(agent.provider, "name", None) != anthropic_name:
            raise RuntimeError("the session is not on the Anthropic API")
        token_, _ = agent.credentials()
        if not token_:
            raise RuntimeError("no credentials")
        # 跟踪器不连正式会话：连上的话它会把正在进行的一轮的「取消」换成自己的。
        tracker = tracker_type(types.SimpleNamespace())
        started = time.monotonic()
        usage = send_reply(agent, token_, reply_request(json.loads(anchor["wire"])), tracker)
        # 长命令正在执行（freehand 留着可重放的请求）：它的计时从这次续起，免得紧跟着再续一次。
        if getattr(agent, "_last_wire", None) is not None:
            agent._cache_t0 = started
        with backlog_lock:
            backlog.append((agent, usage, anchor["promptTokens"]))
        return usage

    def send_reply(agent, token_, request, tracker):
        """按 freehand 发主对话请求的同一种方式（同一个客户端、流式）发出续的请求，回复读完就丢；返回 freehand 格式的用量。"""
        cfg = agent.cfg
        client = providers_mod.anthropic_client(
            token_, str(cfg.get("api_base") or agent.provider.api_base),
            timeout=min(providers_mod.response_timeout(agent), REPLY_TIMEOUT_S), google=cfg.get("auth") == "google")
        try:
            providers_mod._hook_httpx_sockets(client, tracker)
            with client.beta.messages.stream(**request) as stream:
                for _ in stream:
                    pass
                message = stream.get_final_message()
        finally:
            try:
                client.close()
            except Exception:
                pass
        return agent.provider.usage(message.to_dict())

    def model():
        return (getattr(current["agent"], "cfg", None) or {}).get("model")

    if make_warmer is None:
        def make_warmer(refresh_, model_):
            return Warmer(http_post(url, token), refresh_, model=model_)
    warmer = make_warmer(refresh, model)

    def flush(agent):
        """把这个会话攒下的续的费用记进它的统计（freehand 自己的线程调用）；记了返回 True。"""
        with backlog_lock:
            mine = [item for item in backlog if item[0] is agent]
            backlog[:] = [item for item in backlog if item[0] is not agent]
        for _, usage, prompt in mine:
            # account 按「上次前缀」判断续没续上、没续上时丢掉自带保温留的请求；记完原样恢复，不影响它自带保温。
            saved = (getattr(agent, "_last_cache_tokens", 0), getattr(agent, "_last_wire", None))
            agent._last_cache_tokens = prompt
            try:
                agent.account({"usage": usage}, keepalive=True)
            except Exception:
                pass
            finally:
                agent._last_cache_tokens, agent._last_wire = saved
        return bool(mine)

    def anchor_of(agent, captured, out, started, model):
        try:
            body, points = captured
            prompt = int((((out or {}).get("usage") or {}).get("input_tokens")) or 0)
            if prompt <= 0:
                return None
            wire = {**body, "messages": mark_cache_points(body["messages"], points)} if points else body
            # 存成 JSON 文本：之后对话记录怎么变都不影响它，续时再解开。
            return {"at": started, "promptTokens": prompt, "wire": json.dumps(wire), "model": model, "agent": agent}
        except Exception:
            return None

    # 每一处都经过 imux_wrap.around：参数原样交给 freehand 的原函数，续问器自己的记账出任何错只跳过这一步、交回原结果，
    # 并经 *failed* 把这一项改记为没生效；freehand 自己出的错照原样抛出。先全部包好（签名对不上就在这里抛出、一处不换），再一起换上。
    from imux_wrap import around

    def hooked(original, **hooks):
        return around(original, failed=failed, **hooks)

    def open_before(args, ctx):
        ctx["before"] = current["agent"]

    def open_after(result, args, ctx):
        before, agent = ctx.get("before"), getattr(args["self"], "agent", None)
        if agent is not None and agent is not before:
            if before is not None:
                try:
                    if flush(before):
                        before.save_meta()
                except Exception:
                    pass
            current["agent"] = agent
            warmer.opened(os.path.basename(str(getattr(agent, "h", args["session_dir"]))), warmable(agent))
        return result

    def sending_before(args, ctx):
        slot = getattr(local, "slot", None)
        if slot is not None and args["key"] == "messages":
            slot.append((args["body"], args.get("cache_points")))

    def send_before(args, ctx):
        # 只认正式会话：压缩写摘要用的替身对象不是它，那次请求算「在生成」，但不当成主对话的最后一次请求。
        self, agent = args["self"], args["agent"]
        main = agent is current["agent"] and agent is not None
        model = (getattr(agent, "cfg", None) or {}).get("model") if main else None
        ctx["mark"] = warmer.request_started(model)
        ctx.update(main=main, model=model, started=int(time.time() * 1000))   # 缓存从请求发出时开始计时
        ctx["slot"] = [] if main and getattr(self, "name", None) == anthropic_name else None
        ctx["previous"] = getattr(local, "slot", None)
        local.slot = ctx["slot"]

    def send_after(out, args, ctx):
        if ctx.get("slot"):
            ctx["anchor"] = anchor_of(args["agent"], ctx["slot"][-1], out, ctx["started"], ctx["model"])
        return out

    def send_always(args, ctx, error):
        if "previous" in ctx:
            local.slot = ctx["previous"]
        if "mark" in ctx:
            warmer.request_finished(ctx["mark"], ctx.get("anchor"))

    def submit_before(args, ctx):
        ctx["main"] = args["self"] is current["agent"]
        if ctx["main"]:
            flush(args["self"])

    def submit_always(args, ctx, error):
        if ctx.get("main"):
            warmer.turn_ended()

    def switch_after(result, args, ctx):
        if args["self"] is current["agent"]:
            warmer.switched(warmable(args["self"]))
        return result

    def compact_after(result, args, ctx):
        if result and args["self"] is current["agent"]:
            warmer.compacted()
        return result

    def refresh_before(args, ctx):
        ctx["before"] = (getattr(args["self"], "meta", None) or {}).get("cache_keepalives", 0)
        ctx["at"] = int(time.time() * 1000)

    def refresh_always(args, ctx, error):
        # 记了账才算续过；没续上时 freehand 丢掉了它留的请求。被命令结束打断的不算。
        self = args["self"]
        if "before" in ctx and self is current["agent"] and \
                (getattr(self, "meta", None) or {}).get("cache_keepalives", 0) > ctx["before"]:
            warmer.builtin_refreshed(ctx["at"], "warmed" if getattr(self, "_last_wire", None) is not None else "lost")

    wrapped_open = hooked(Interactive.open, needs=("self", "session_dir"), before=open_before, after=open_after)
    wrapped_sending = hooked(Agent.sending, needs=("body", "key"), before=sending_before)
    wrapped_sends = {cls: hooked(cls.__dict__["send"], needs=("self", "agent"), before=send_before, after=send_after,
                                 always=send_always) for cls in senders}
    wrapped_submit = hooked(Agent.submit, needs=("self",), before=submit_before, always=submit_always)
    wrapped_switch = hooked(Agent.switch_api, needs=("self",), after=switch_after)
    wrapped_compact = hooked(Agent.compact_context, needs=("self",), after=compact_after)
    wrapped_refresh = hooked(Agent._refresh_cache, needs=("self",), before=refresh_before, always=refresh_always)

    Interactive.open = wrapped_open
    Agent.sending = wrapped_sending
    for cls, wrapped in wrapped_sends.items():
        cls.send = wrapped
    Agent.submit = wrapped_submit
    Agent.switch_api = wrapped_switch
    Agent.compact_context = wrapped_compact
    Agent._refresh_cache = wrapped_refresh

    def at_exit():
        agent = current["agent"]
        if agent is None:
            return
        try:
            if flush(agent):
                agent.save_meta()
        except Exception:
            pass
        try:
            warmer.exiting()
        except Exception:
            pass

    register_exit(at_exit)
    return warmer
