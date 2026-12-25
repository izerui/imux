"""imux 会话保温的续问器（freehand 那份），由 sitecustomize.py 第六项装上，只在 imux 开的交互标签里生效。

规则全在 imux（keepalive/KeepaliveRules.kt）。这里与 Claude 的 mod（claude-mods/imux-cache-keepalive/hooks/register.ts）做同一套事：
每次报眼下的完整状态（报状态 state、到点来问 ask，带编号），按 imux 回复的 wakeAt 定时来问，回复 warm 时续；报文约定见 KeepaliveFormat.kt。
自己只守一条：主对话有请求正在进行（模型在生成）时不续。

续法也与 mod 相同：重放主对话最后一次请求，末尾加一句「这是 imux 自动续缓存，只回复 ok」，回复丢掉、不进对话（见 reply_request）。
不用 freehand 自带的「零输出续缓存」（max_tokens 为 0）：那是 Anthropic 的测试能力，不少模型、网关、中转不认，会直接报参数错误。
只有 anthropic 接口续得了（它给请求打缓存标记）；别的接口报 warmable=false，imux 置灰写明。
设计见 docs/superpowers/specs/2026-12-17-freehand-cache-keepalive-design.md。

线程：freehand 的界面、每一轮、长命令各在自己的线程里。挂点（open、submit、send……）改好状态、取一份编好号的完整状态，排进本模块的一个后台线程，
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
import uuid

ENABLE_ENV = "IMUX_FREEHAND_KEEPALIVE"
RETRY_QUICK_S = 5.0             # 联系不上 imux 时头几次隔多久再报（偶尔丢一两份，赶在缓存过期前补上：到点来问时离过期只剩 30 秒）
RETRY_QUICK_TIMES = 3
RETRY_S = 30.0                  # 之后隔多久再报
RETRY_LIMIT_MS = 3_600_000      # 最长重发到最后一次请求后多久（缓存最长活 1 小时）
POST_TIMEOUT_S = 5.0
EXIT_TIMEOUT_S = 1.0            # 退出时报 ended 最多等多久
# 续的那句话与 Claude 的 mod（register.ts 的 PROMPT）相同
PROMPT = "[imux-keepalive] Automated prompt cache refresh by imux, not a message from the user. You have no tools here: do not call any and do not think it over; reply right away with the single word ok."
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


def outcome_of(cache_read, prompt_tokens, responded):
    """
    一次续的结果，按这次请求读到多少缓存判断，不看模型回了什么：请求没做完算 failed；读到的缓存不少于前缀一半算 warmed；
    否则 lost（缓存已丢失，这次重新写入了）。与 mod 的 decide.js 相同。
    """
    if not responded:
        return "failed"
    return "warmed" if cache_read * 2 >= prompt_tokens else "lost"


def parse_reply(text):
    """
    imux 的回复 `{"seq": 对应那份报告的编号或 null, "wakeAt": 毫秒数或 null, "warm": 真假, "compact": 真假}`；读不到、字段不对一律返回 None（算联系不上）。
    `compact` 只在 `warm` 为真时有意义：保温到期了，压缩对话、不续。与 decide.js 相同。
    """
    try:
        value = json.loads(text)
    except (TypeError, ValueError):
        return None
    if not isinstance(value, dict) or "wakeAt" not in value:
        return None
    wake = value["wakeAt"]
    if wake is not None and (isinstance(wake, bool) or not isinstance(wake, (int, float)) or not math.isfinite(wake)):
        return None
    seq = value.get("seq")
    seq = seq if isinstance(seq, (int, float)) and not isinstance(seq, bool) and math.isfinite(seq) else None
    warm = value.get("warm") is True
    return {"seq": seq, "wakeAt": wake, "warm": warm, "compact": warm and value.get("compact") is True}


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
    *now_ms*、*schedule(delay_s, fn)*（返回带 cancel 的对象）、*run(fn)*（排进后台线程）、*instance*（这次运行的标识）留给测试换成固定的。

    与 Claude 的 mod 同一套报法（报文见 CacheKeepaliveService.kt 的 parseKeepaliveReport）：每次报眼下的完整状态，在挂点上取好、编好号
    再排进后台线程发出，后台线程排着队时界面换了会话、发了新请求也不会串；imux 只认更新的报告，这边只认对最后一份报告的回复；
    联系不上时过一会儿再报一份当时的状态，不重发旧的。续的结果、一轮结束、缓存作废都是状态里的字段，丢了一份由下一份补上。

    缓存代次（_cache_gen）：换会话、压缩、换接口或模型都让旧缓存作废，代次加一。请求、续都记下开始时的代次，做完时变了就不算：
    旧会话的请求晚一步做完，不会记成新会话的最后一次请求；续到一半换了会话，结果也不记给新的。

    最后一次请求（anchor）：{"at": 发出时刻毫秒, "promptTokens": 前缀 token, "wire": 请求体 JSON, "model": 模型名,
    "agent": 发出它的会话对象}；报给 imux 的只有时刻与前缀。
    """

    def __init__(self, post, refresh, model=lambda: None, now_ms=None, schedule=None, run=None, instance=None):
        self._post_raw = post
        self._refresh = refresh
        self._model = model
        self._now = now_ms or (lambda: int(time.time() * 1000))
        self._schedule = schedule or _timer
        self._run = run or _Worker().submit
        self._instance = instance or ("freehand-" + uuid.uuid4().hex)
        self._lock = threading.Lock()
        # ---- 眼下的状态（每份报告都带全），都在 _lock 里改
        self._seq = 0
        self.session = None
        self._session_at = None         # 换到当前会话（或会话结束）的时刻
        self.warmable = True
        self.anchor = None              # 当前这份缓存里主对话最后做完的那次请求；压缩、换模型、换会话后为 None
        self._warm = None               # 当前这份缓存最近一次续的结果 {"at", "outcome", "lostStreak"}
        self._cache_gen = 0             # 缓存代次（见类说明）
        self._in_turn = False
        self._turn_end_at = None        # 这个会话最近一轮结束（含被打断）的时刻
        self._epoch = 0                 # 这次运行里缓存作废了几次（压缩、换接口或模型）
        self._epoch_reason = None       # 最近一次作废的原因：compact、model
        self._epoch_at = None           # 最近一次作废的时刻
        self._inflight = {}             # 正在进行的主对话请求（模型在生成）：记号 → (发出时刻, 代次)
        # ---- 定时（只在后台线程里动）
        self._gen = 0
        self._timer = None
        self._failing_since = None      # 从几点起一直联系不上 imux
        self._failures = 0              # 连续没联系上几次
        # ---- 到期压缩
        self.compactor = None           # 压缩当前会话、生效返回真（install 装上；没装时 imux 说压缩也只是不续）
        self._compacting_at_end = False # 正在做 imux 要的到期压缩：这期间的压缩报成 endCompact

    def _snapshot(self, kind):
        """取眼下的完整状态、编好号（调用方持有 _lock）。*kind* 是 state 或 ask。"""
        self._seq += 1
        anchor = self.anchor
        return {
            "instance": self._instance, "seq": self._seq, "kind": kind, "sessionId": self.session,
            "warmable": self.warmable, "inTurn": self._in_turn, "turnEndAt": self._turn_end_at,
            "epoch": self._epoch, "epochReason": self._epoch_reason, "epochAt": self._epoch_at,
            "sessionAt": self._session_at,
            "last": {"at": anchor["at"], "promptTokens": anchor["promptTokens"]} if anchor is not None else None,
            "busyAt": max(started[0] for started in self._inflight.values()) if self._inflight else None,
            "warm": dict(self._warm) if self._warm is not None else None,
        }

    def _changed(self, kind="state"):
        """状态改好了（挂点上调用）：取一份完整状态、编好号，排进后台线程发出。"""
        with self._lock:
            event = self._snapshot(kind)
        self._run(lambda: self._send(event))

    def _cache_reset(self):
        """缓存作废（调用方持有 _lock）：代次加一，最后一次请求和续的结果都不再算。"""
        self._cache_gen += 1
        self.anchor = None
        self._warm = None

    def _epoch_reset(self, reason):
        """压缩、换接口或模型（调用方持有 _lock）：缓存作废，记下次数、原因和时刻。"""
        self._cache_reset()
        self._epoch += 1
        self._epoch_reason = reason
        self._epoch_at = self._now()

    def _record_warm(self, at, outcome):
        """记下一次续的结果（调用方持有 _lock）：连续几次读到的缓存不足一半跟着算。"""
        streak = self._warm["lostStreak"] if self._warm is not None else 0
        self._warm = {"at": at, "outcome": outcome,
                      "lostStreak": streak + 1 if outcome == "lost" else 0 if outcome == "warmed" else streak}

    def _enter_session(self, session_id):
        """
        会话变了（调用方持有 _lock）：打开了会话 *session_id*，或会话结束（None）。打开和退出都走这里，记法与 mod 的 enterSession 相同：
        离开一个会话时，旧会话的缓存、续的结果、轮次都不再算，记下换会话的时刻。
        """
        if session_id is not None and session_id == self.session:
            return
        self._cache_reset()
        self._in_turn = False
        self._turn_end_at = None
        self._session_at = self._now()
        self.session = session_id

    def _model_changed(self, model):
        """
        当前模型 *model* 和最后一次请求的不同（调用方持有 _lock）：换了模型（同一种接口），旧缓存作废。
        freehand 换同一种接口的模型没有挂点，所以在下一次请求开始和到点来问时各看一次，都走这里。
        """
        anchor = self.anchor
        if anchor is None or model is None or anchor.get("model") is None or anchor["model"] == model:
            return False
        self._epoch_reset("model")
        return True

    # ---- 挂点调用（任意线程）：改状态、排事 ----

    def opened(self, session_id, warmable):
        """界面打开了一个会话（启动、/new、/resume、/fork）：换成这个会话，旧会话的缓存不再算。"""
        with self._lock:
            self._enter_session(session_id)
            self.warmable = bool(warmable)
        self._changed()

    def turn_started(self):
        """一轮开始（主对话提交了一句话）：之后做完的请求都在这一轮里，报告随它们一起发。"""
        with self._lock:
            self._in_turn = True

    def request_started(self, model=None):
        """
        主对话的一次请求开始，返回的记号交给 request_finished。只记主对话的：写摘要等别的请求读不到这份缓存，不交给这里
        （与 mod 不记子代理的请求相同）。*model* 是主对话当前的模型：和最后一次请求的不同就是换了模型。
        """
        token = object()
        with self._lock:
            changed = self._model_changed(model)
            self._inflight[token] = (self._now(), self._cache_gen)
        if changed:
            self._changed()
        return token

    def request_finished(self, token, anchor=None):
        """
        一次请求做完（或没做完就停了）；*anchor* 是主对话那次请求（写摘要等不给）。请求期间缓存作废了（换会话、压缩、换模型）就不算它。
        状态变了，报一份。
        """
        with self._lock:
            self._retire(token, anchor)
        self._changed()

    def _retire(self, token, anchor=None):
        """
        一次请求收尾、不再算「在生成」（调用方持有 _lock）：自己做完（或没做完就停了）时，或一轮结束时还没收尾，两条路记法一样。
        做完的主对话请求成为最后一次请求；请求期间缓存作废了（换会话、压缩、换模型）就不算它。
        """
        started = self._inflight.pop(token, None)
        if started is None or started[1] != self._cache_gen:
            return
        if anchor is not None:
            self.anchor = anchor
        elif self.anchor is not None and started[0] > self.anchor["at"]:
            # 主对话的请求发出去了却没做完（被打断）：照样读写了缓存，也算这份缓存最后被用到、也算一次活动；
            # 重放的仍是上一次做完的那份请求（它的前缀刚被这次请求读过）。其实没到服务时最多多续一次、如实报「已丢失」。
            self.anchor = dict(self.anchor, at=started[0])

    def _retire_all(self):
        """还没收尾的请求一并收尾（一轮结束、退出；调用方持有 _lock）。"""
        for token in list(self._inflight):
            self._retire(token)

    def turn_ended(self):
        """一轮结束（含被打断）：主对话没有请求在进行了，还没收尾的一并收尾。"""
        with self._lock:
            self._retire_all()
            self._in_turn = False
            self._turn_end_at = self._now()
        self._changed()

    def compacted(self):
        """对话压缩了：缓存作废。imux 要的到期压缩报 endCompact，freehand 自己按上下文快满压缩的报 compact。"""
        with self._lock:
            self._epoch_reset("endCompact" if self._compacting_at_end else "compact")
        self._changed()

    def switched(self, warmable):
        """换了接口（/model 选了另一种接口的模型）：旧缓存作废，按新接口报续不续得了。"""
        with self._lock:
            self.warmable = bool(warmable)
            self._epoch_reset("model")
        self._changed()

    def builtin_refreshed(self, at, outcome):
        """freehand 自带保温（长命令期间）续了一次：记进续的结果报给 imux，它据此顺延，不会两边各续一次。"""
        with self._lock:
            if self.anchor is not None:
                self._record_warm(at, outcome)
        self._changed()

    def exiting(self):
        """进程退出：会话结束，直接报（后台线程可能来不及），最多等一秒。"""
        with self._lock:
            if self.session is None:
                return
            self._enter_session(None)
            self._retire_all()
            event = self._snapshot("state")
        self._post_raw(event, timeout=EXIT_TIMEOUT_S)

    # ---- 后台线程 ----

    def _latest(self, event):
        with self._lock:
            return event["seq"] == self._seq

    def _send(self, event):
        """发一份报告；它还是最后一份时按回复安排下一次（期间又报了新的，新的那份会重新安排）。"""
        reply = self._post_raw(event)
        if self._latest(event):
            self._arm(reply)

    def _cancel(self):
        self._gen += 1
        if self._timer is not None:
            self._timer.cancel()
            self._timer = None

    def _arm(self, reply):
        """
        按最后一份报告的回复安排下一次：联系不上（None）时过一会儿再报一份当时的状态（头 3 次每 5 秒，之后每 30 秒），连续联系不上 1 小时就不报了；
        回复说几点再来问就排到那时；模型正在生成、回的时刻已经到了，不空转，这次请求做完会再报一份。
        """
        self._cancel()
        mine = self._gen
        now = self._now()
        if reply is None:
            if self._failing_since is None:
                self._failing_since = now
            self._failures += 1
            delay = RETRY_QUICK_S if self._failures <= RETRY_QUICK_TIMES else RETRY_S
            if now + delay * 1000 - self._failing_since > RETRY_LIMIT_MS:
                return
            self._timer = self._schedule(delay, lambda: self._run(lambda: self._retry(mine)))
            return
        self._failing_since = None
        self._failures = 0
        if reply["wakeAt"] is None:
            return
        with self._lock:
            busy = bool(self._inflight)
        if busy and reply["wakeAt"] <= now:
            return
        delay = max(0, reply["wakeAt"] - now) / 1000.0
        self._timer = self._schedule(delay, lambda: self._run(lambda: self._wake(mine)))

    def _retry(self, mine):
        if mine != self._gen:
            return
        self._timer = None
        with self._lock:
            event = self._snapshot("state")
        self._send(event)

    def _wake(self, mine):
        """到了 imux 说的时刻来问：它说续、模型没在生成，就重放最后一次请求，把结果记进状态报回去。"""
        if mine != self._gen:
            return
        self._timer = None
        model = self._model()
        with self._lock:
            # 两轮之间换了模型：旧请求续了也白续，报缓存作废。
            stale = self._model_changed(model)
            event = self._snapshot("state" if stale else "ask")
            anchor, gen = self.anchor, self._cache_gen
        if stale:
            return self._send(event)
        reply = self._post_raw(event)
        if not self._latest(event):
            return
        with self._lock:
            busy = bool(self._inflight)
        if reply is None or not reply["warm"] or busy or anchor is None:
            return self._arm(reply)
        if reply.get("compact"):
            # 保温到期、imux 说压缩：压缩对话，回来只需重建摘要；不续。压缩生效时 compacted() 报状态、重新安排；
            # 一轮已开始、会话被占着、压缩失败都算了：保温已到期，不再续，等下一份状态再由 imux 安排。
            with self._lock:
                in_turn = self._in_turn
            if not in_turn and self.compactor is not None:
                self._compacting_at_end = True
                try:
                    self.compactor()
                except Exception:
                    pass
                finally:
                    self._compacting_at_end = False
            return
        sent_at = self._now()
        try:
            usage = self._refresh(anchor) or {}
            cached = int(((usage.get("input_tokens_details") or {}).get("cached_tokens")) or 0)
            outcome = outcome_of(cached, anchor["promptTokens"], True)
        except Exception:
            # 与 mod 相同：续失败如实报，imux 停下并写明「请求失败」，这一轮结束再按规则开始。
            outcome = "failed"
        with self._lock:
            # 续的过程中换了会话、压缩、换了接口或模型：这次续的是旧缓存，结果不算。
            if gen == self._cache_gen:
                self._record_warm(sent_at, outcome)
            event = self._snapshot("state")
        self._send(event)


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

    def compact():
        """
        到期压缩当前会话，和 freehand 上下文快满时自己压缩是同一个函数（compact_context），强制压缩、不看阈值。
        先拿 freehand 的会话锁（和一轮开始时同一把，拿不到立刻返回）：一轮正在进行就不压，压缩期间也不会有一轮插进来改对话。
        压缩会照常经过上面包好的 compact_context，由 compacted() 报给 imux。缺这几样（freehand 改了写法）就不压。
        """
        agent = current["agent"]
        lock = getattr(agent, "_session_lock", None)
        if agent is None or not callable(lock) or not callable(getattr(agent, "compact_context", None)):
            return False
        try:
            with lock():
                # 上一轮被打断留下的取消标记会让压缩一开始就停下；一轮开始时 freehand 也是先清掉它。
                reset = getattr(agent, "reset_cancel", None)
                if callable(reset):
                    reset()
                return bool(agent.compact_context(force=True))
        except Exception:
            return False

    warmer.compactor = compact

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
        # 只认正式会话：压缩写摘要用的替身对象不是它，那次请求用另一套系统提示、读不到这份缓存，不交给续问器。
        self, agent = args["self"], args["agent"]
        main = agent is current["agent"] and agent is not None
        model = (getattr(agent, "cfg", None) or {}).get("model") if main else None
        if main:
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
            warmer.turn_started()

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
