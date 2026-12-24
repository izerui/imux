"""保温随机模拟的 Freehand 一头（KeepaliveFuzzTest 调用）：真的续问器（imux_keepalive.Warmer）挂在假的 freehand 挂点上，
报告经真的 HTTP 发给测试里的模拟 imux（真的规则）。模拟器随机走一串操作，另记一份「实情」，每次真的续缓存时检查硬性条件，
网络正常、只偶尔丢一份报告时另查「该保温时缓存不过期」「按钮与实情一致」。与 claude-fuzz.mjs 同一套查法。

Freehand 的报告在一个后台线程里一份接一份地发，不会乱序；faulty 模式改为丢报告、处理了却丢回复、后台线程排队一阵再发（挂点上的状态先变了），
续偶尔失败，只查硬性条件。另外模拟 freehand 自带的长命令保温（自己续一次，结果记进状态）。

环境变量：FUZZ_PORT、FUZZ_MODE（calm / lossy / faulty）、FUZZ_SEEDS、FUZZ_STEPS。最后一行打印 {"violations": [...], "seen": {...}}。
"""
import http.client
import json
import os
import random
import types

import imux_keepalive as k

PORT = int(os.environ["FUZZ_PORT"])
MODE = os.environ.get("FUZZ_MODE", "calm")
SEEDS = int(os.environ.get("FUZZ_SEEDS", "20"))
STEPS = int(os.environ.get("FUZZ_STEPS", "300"))
CALM = MODE == "calm"
LIVE = MODE in ("calm", "lossy")
TTL = 300_000
MIN = 60_000
INF = float("inf")

violations = []
seen = {}


def count(key):
    seen[key] = seen.get(key, 0) + 1


_connection = [None]


def call(path, body, now=None, tab=None):
    """向模拟 imux 发一份，复用同一条连接（每次新开连接太慢）。"""
    headers = {"Content-Type": "application/json"}
    if now is not None:
        headers["X-Now"] = str(now)
        headers["X-Tab"] = tab
    for attempt in range(2):
        if _connection[0] is None:
            _connection[0] = http.client.HTTPConnection("127.0.0.1", PORT, timeout=10)
        try:
            _connection[0].request("POST", path, body=json.dumps(body), headers=headers)
            return json.loads(_connection[0].getresponse().read().decode())
        except (http.client.HTTPException, OSError):
            _connection[0].close()
            _connection[0] = None
            if attempt:
                raise


def run_seed(seed):
    rnd = random.Random(seed * 7919 + (0 if CALM else 100000) + (50000 if MODE == "lossy" else 0))
    tab = f"freehand-{MODE}-{seed}"
    t0 = 1_800_000_000_000
    state = {"now": t0}
    trace = []

    def now():
        return state["now"]

    def note(text):
        trace.append(f"{round((now() - t0) / 1000)}s {text}")
        del trace[:-40]

    def fail(what):
        violations.append(f"种子 {seed}（{MODE}）：{what}\n最后几步：\n  " + "\n  ".join(trace))

    # ---- 网络与后台线程
    faults = {"calm": (0, 0), "lossy": (0.1, 0), "faulty": (0.08, 0.08)}[MODE]
    drops = []
    queue = []
    timers = []

    def post(event, timeout=None):
        if rnd.random() < faults[0]:
            count("dropped"); drops.append(now())
            return None
        reply = call("/mcp", {"imux_keepalive": event}, now(), tab)
        if rnd.random() < faults[1]:
            count("replyLost")
            return None
        return k.parse_reply(json.dumps(reply))

    def schedule(delay, fn):
        timer = types.SimpleNamespace(at=now() + int(delay * 1000), fn=fn, cancelled=False, fired=False)
        timer.cancel = lambda: setattr(timer, "cancelled", True)
        timers.append(timer)
        return timer

    def pump():
        while queue:
            queue.pop(0)()

    def settle():
        # faulty 模式下后台线程有时排着队，过一阵才发
        if MODE == "faulty" and rnd.random() < 0.3:
            count("lagged")
            return
        pump()

    # ---- 实情
    truth = dict(gen=0, session=None, last=None, prompt=None, touched=None, inflight=None, turnEndAt=None,
                 pickedAt=None, chosen=None, closed=False, activityAt=None, until=None,
                 auto=30, min=0, spanChangedAt=-INF, stop=None, failed=False, picked=None)

    def span():
        return None if truth["closed"] else (truth["chosen"] if truth["chosen"] is not None else truth["auto"])

    # 保安：一轮进行中（人在楼里）一直保温，按钮按缓存最后被用到的时刻（请求、续）倒数、到点也不停；一轮结束或选时长后倒计时，到点停。
    def recompute():
        times = [t for t in (truth["turnEndAt"], truth["pickedAt"], truth["touched"] if truth.get("inTurn") else None) if t is not None]
        if times:
            activity = max(times)
            if truth["activityAt"] is None or activity > truth["activityAt"]:
                truth["activityAt"] = activity
                s = span()
                truth["until"] = None if s is None else activity + s * MIN
        used = [t for t in (truth["turnEndAt"], truth["pickedAt"], truth["last"]) if t is not None]
        if truth["stop"] is not None and used and max(used) > truth["stop"]:
            truth["stop"] = None

    def covers(at):
        return span() is not None and (truth.get("inTurn") or (truth["until"] is not None and at < truth["until"]))

    def session_reset():
        truth.update(pickedAt=None, chosen=None, closed=False, activityAt=None, until=None, stop=None, failed=False, picked=None)

    def cache_reset():
        truth["gen"] += 1
        truth.update(last=None, prompt=None, touched=None)

    # ---- 续：检查硬性条件
    def refresh(anchor):
        count("fork")
        s = span()
        if truth["inflight"] is not None:
            fail("模型正在生成时续了缓存")
        if truth["last"] is None:
            fail("续了已经作废、还没有新请求的缓存（换会话、压缩、换模型之后）")
        if truth["closed"]:
            fail("用户已经点了关，还在续")
        if s is None and not (MODE == "faulty" and truth["picked"] is not None):
            fail("没有保温时长（设置里关了默认值、会话也没选），还在续")
        elif not covers(now()):
            picked_until = truth["activityAt"] + truth["picked"] * MIN if truth["picked"] is not None and truth["activityAt"] is not None else None
            excused = MODE == "faulty" and picked_until is not None and now() <= picked_until
            if not excused and (CALM or truth["spanChangedAt"] < (truth["activityAt"] if truth["activityAt"] is not None else -INF)):
                fail("过了保温截止还在续")
        if truth["prompt"] is not None and truth["prompt"] < truth["min"]:
            fail(f"上下文 {truth['prompt']} 不到起步值 {truth['min']} 还在续")
        if truth["touched"] is None or now() >= truth["touched"] + TTL:
            fail("续了已经过期的缓存")
        note("续")
        if MODE == "faulty" and rnd.random() < 0.05:
            count("forkFailed")
            raise RuntimeError("gateway 529")
        alive = truth["touched"] is not None and now() < truth["touched"] + TTL
        truth["touched"] = now()  # 续的请求发出去了：缓存读到了或重新写了一遍，都算这一刻被用到
        recompute()
        return {"input_tokens": 10, "input_tokens_details": {"cached_tokens": (truth["prompt"] or 0) if alive else 0}}

    warmer = k.Warmer(post, refresh, model=lambda: "m", now_ms=now, schedule=schedule, run=queue.append, instance=f"fh-{seed}")

    # ---- 网络正常时的检查
    keep_since = [None]

    def should_keep():
        s = span()
        return (s is not None and covers(now()) and truth["last"] is not None
                and truth["stop"] is None and not truth["failed"] and (truth["prompt"] is None or truth["prompt"] >= truth["min"]))

    def check():
        if not LIVE:
            return
        if not CALM and truth["spanChangedAt"] >= (truth["activityAt"] if truth["activityAt"] is not None else INF):
            keep_since[0] = None
            return
        recent = len([t for t in drops if now() - t < 60_000])
        keep = should_keep()
        if keep and keep_since[0] is None:
            keep_since[0] = now()
        if not keep:
            keep_since[0] = None
        if (keep and truth["touched"] is not None and now() >= truth["touched"] + TTL - 5000
                and keep_since[0] <= truth["touched"] + TTL - 45000 and truth["inflight"] is None):
            if recent < 3:
                fail("该保温时缓存过期了")
            truth["failed"] = True
        if any(now() - t < 40_000 for t in drops):
            return
        view = call("/control", {"op": "view", "tab": tab, "now": now()})
        alive = truth["touched"] is not None and now() < truth["touched"] + TTL - 10_000
        if keep and alive and truth["inflight"] is None:
            if view.get("kind") != "On":
                fail(f"该保温时按钮显示 {view.get('kind')}（{view.get('stop') or ''}）")
            else:
                # 一轮进行中也倒数：截止随每次请求、每次续往后挪
                until = (max(truth["touched"], truth["pickedAt"] if truth["pickedAt"] is not None else -INF) + span() * MIN
                         if truth.get("inTurn") else truth["until"])
                if view.get("until") != until:
                    fail(f"按钮截止 {(view['until'] - t0) / 1000}s，实情 {(until - t0) / 1000}s")
        off = (not covers(now()) or truth["last"] is None
               or (truth["prompt"] is not None and truth["prompt"] < truth["min"]))
        if off and view.get("kind") == "On":
            fail("不该保温时按钮显示保温中")

    # ---- 操作
    step = {}
    sessions = [0]

    def start_request():
        if not truth.get("inTurn"):
            warmer.turn_started(); truth["inTurn"] = True
        step["token"] = warmer.request_started("m")
        step["start"] = now(); step["gen"] = truth["gen"]
        truth["inflight"] = step["start"]; truth["touched"] = now(); recompute()
        note("请求开始"); settle()

    def finish_request(prompt):
        anchor = {"at": step["start"], "promptTokens": prompt, "wire": "{}", "model": "m", "agent": None} if prompt is not None else None
        warmer.request_finished(step.pop("token"), anchor)
        start, gen = step.pop("start"), step.pop("gen")
        truth["inflight"] = None
        if gen == truth["gen"] and prompt is not None:
            truth.update(last=start, prompt=prompt, failed=False); recompute()
        elif gen == truth["gen"] and prompt is None and truth["last"] is not None and start > truth["last"]:
            truth["last"] = start; recompute()
        note("请求没做完就停了" if prompt is None else f"请求做完 {prompt}"); settle()

    def turn_end():
        if "token" in step:
            finish_request(None)
        warmer.turn_ended()
        truth["inTurn"] = False; truth["turnEndAt"] = now(); truth["failed"] = False; recompute()
        count("turnEnd"); note("一轮结束"); settle()

    def switch_session(mid_request=False):
        if "token" in step and not mid_request:
            turn_end()
        sessions[0] += 1
        warmer.opened(f"F{seed}-{sessions[0]}", True)
        cache_reset(); session_reset()
        truth.update(session=f"F{seed}-{sessions[0]}", turnEndAt=None, inTurn=False)
        count("sessionEnd"); note("换会话"); settle()

    def compact(mid_request=False):
        if "token" in step and not mid_request:
            turn_end()
        warmer.compacted()
        cache_reset(); truth["stop"] = now()
        count("compact"); note("压缩"); settle()

    def switch_api():
        if "token" in step:
            turn_end()
        warmer.switched(True)
        cache_reset(); session_reset(); truth["stop"] = now(); truth["spanChangedAt"] = now(); recompute()
        count("model"); note("换接口"); settle()

    def builtin():
        # freehand 自带的长命令保温：自己续一次（缓存还活着才续得上），结果记进状态
        if truth["last"] is None:
            return
        alive = truth["touched"] is not None and now() < truth["touched"] + TTL
        warmer.builtin_refreshed(now(), "warmed" if alive else "lost")
        truth["touched"] = now()  # 读到了或重新写了一遍，都算这一刻被用到
        recompute()
        count("builtin"); note("自带保温续了一次"); settle()

    def enable():
        minutes = rnd.choice([15, 30, 60])
        call("/control", {"op": "enable", "tab": tab, "now": now(), "minutes": minutes})
        truth["chosen"] = None if truth["chosen"] is None and minutes == truth["auto"] else minutes
        truth.update(closed=False, stop=None, failed=False, pickedAt=now(), activityAt=now(), until=now() + minutes * MIN,
                     spanChangedAt=now(), picked=minutes)
        count("enable"); note(f"选 {minutes} 分钟")

    def disable():
        call("/control", {"op": "disable", "tab": tab, "now": now()})
        truth.update(chosen=None, closed=True, until=None, stop=None, spanChangedAt=now(), picked=None)
        count("disable"); note("点关")

    def settings():
        auto = rnd.choice([None, 15, 30, 60]); minimum = rnd.choice([0, 0, 100_000])
        call("/control", {"op": "settings", "auto": auto, "minTokens": minimum})
        if auto != truth["auto"]:
            truth["spanChangedAt"] = now()
        truth.update(auto=auto, min=minimum)
        count("settings"); note(f"设置：默认 {auto or '关'}，起步 {minimum}")

    def advance(ms):
        target = now() + ms
        while now() < target:
            stop = min(target, now() + 15_000)
            while True:
                due = sorted((t for t in timers if not t.cancelled and not t.fired and t.at <= stop), key=lambda t: t.at)
                if not due:
                    break
                timer = due[0]
                state["now"] = max(now(), timer.at); timer.fired = True; timer.fn(); settle()
            state["now"] = stop
            pump() if MODE != "faulty" or rnd.random() < 0.7 else None
            check()

    call("/control", {"op": "launch", "tab": tab, "agent": "FREEHAND", "now": now()})
    call("/control", {"op": "settings", "auto": 30, "minTokens": 0})
    warmer.opened(f"F{seed}-0", True)
    truth["session"] = f"F{seed}-0"
    settle()

    for _ in range(STEPS):
        advance(1)
        r = rnd.random()
        if "token" in step:
            if now() - step["start"] > 50_000 or r < 0.5:
                finish_request(rnd.choice([20_000, 60_000, 120_000, 150_000]))
            elif r < 0.55:
                finish_request(None)
            elif r < 0.6:
                turn_end()
            elif r < 0.63:
                switch_session(mid_request=True)  # 请求还没做完就换了会话：它做完时属于旧会话
            elif r < 0.64:
                compact(mid_request=True)         # 请求还没做完就压缩了：它做完时属于压缩前的缓存
            else:
                advance(int(rnd.random() * 20_000))
        elif r < 0.22:
            start_request()
        elif r < 0.34:
            turn_end() if truth["turnEndAt"] is None or rnd.random() < 0.6 else advance(30_000)
        elif r < 0.64:
            advance(int(rnd.random() * 330_000) if rnd.random() < 0.85 else int(rnd.random() * 4_200_000))
        elif r < 0.66:
            switch_session()
        elif r < 0.68:
            compact()
        elif r < 0.69:
            switch_api()
        elif r < 0.73:
            enable()
        elif r < 0.75:
            disable()
        elif r < 0.78:
            settings()
        elif r < 0.81:
            builtin()
        else:
            advance(int(rnd.random() * 60_000))
    pump()


for seed in range(1, SEEDS + 1):
    try:
        run_seed(seed)
    except Exception as error:  # noqa: BLE001 模拟器自己出错也如实报
        import traceback
        violations.append(f"种子 {seed}（{MODE}）：模拟器出错 {traceback.format_exc()}")
    if len(violations) > 5:
        break
print(json.dumps({"violations": violations, "seen": seen}, ensure_ascii=False))
