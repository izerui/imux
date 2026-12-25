// imux 收件 mod：由 imux 用 `--plugin-dir` 加载进它启动的 Claude Code 会话。
//
// imux 往这个会话送一条消息（结对审查意见、别的会话传来的话、手机发来的话、先聊再做的结论）时，不再粘贴进输入框再回车——
// 那样会把用户在输入框里写了一半、还没发出去的话一起提交。改由这里向 imux 取信，用 `$.prompt.submit` 作为一条独立的消息交给
// Claude Code：输入框里的草稿原样留着；空闲时开一轮，正忙时（`wait: false`）在这一轮的下一步并入，与用户正忙时按回车一样。
// `asUser: true`：模型读到的就是这段话本身，不加「某插件发来一条消息」的外框（结对意见、传话自带说明来源的开头）。
// 会话记录里这条署名 `{kind: plugin, name: imux-inbox}`，imux 的手机转发按输入处理（见 TranscriptDecoders.kt 的 humanOrigin）。
//
// 取信是长轮询：向 imux 的会话入口 POST `{"imux_inbox": {}}`，imux 有信马上回、没信最多等 20 秒回空（见 MessageDelivery.kt 的
// SessionInbox）。imux 只在这里正等着、或刚取过信时才把消息放进来，否则照旧粘贴；所以这个 mod 没加载（Claude Code 太旧）或
// 出了问题不来取，消息也照样送得到。联系不上时过几秒再来；imux 回 `stop`（这个标签不走收件箱、工程关了）就不再来。
//
// 地址和令牌复用 imux 给这个会话注入的 IMUX_SESSION_URL、IMUX_SESSION_TOKEN；mod 是沙箱，只能 `$.http.fetch`。
// 版本：只在实测过 `$.prompt.submit({asUser, wait})` 的 Claude Code（不低于 [MIN_ENGINE]）里取信，mod 自己问版本
// （`$.session.version()`，进程内的调用）；更旧的不取信，imux 见没人来取就照旧粘贴，不会把消息取走了却交不出去。
// mod 的规矩：`$` 只能写成 `$.名词.动作(...)` 或原样交给参数也叫 `$` 的函数，不能存进变量（存了整个 mod 加载不上）。
// 这个文件只用纯 JavaScript 语法（也是合法的 TypeScript），测试在 Node 里直接加载它（InboxModBehaviorTest）。

/** 实测过的最低版本（2.1.352：空闲、正忙两种情况下都单独送达，输入框里的草稿不动）。 */
export const MIN_ENGINE = "2.1.352";

/** [version]（如 "2.1.352"）是否不低于 [MIN_ENGINE]；看不懂的一律算不够。 */
export function engineSupported(version) {
  const parts = (v) => {
    const m = /^(\d+)\.(\d+)\.(\d+)/.exec(typeof v === "string" ? v.trim() : "");
    return m ? [Number(m[1]), Number(m[2]), Number(m[3])] : null;
  };
  const have = parts(version);
  const need = parts(MIN_ENGINE);
  if (!have || !need) return false;
  for (let i = 0; i < 3; i++) if (have[i] !== need[i]) return have[i] > need[i];
  return true;
}

/** 一次取信的请求超时：要比 imux 那边最多等的 20 秒长。 */
const POLL_TIMEOUT_MS = 60000;
/** 联系不上、回复坏掉时过多久再来。 */
const RETRY_MS = 3000;

/** 取信循环只开一个（换会话、/clear 时 session.start 会再来）。 */
let running = false;
/** 交给 Claude Code 的消息按收到的先后一条接一条提交，不等它们做完就接着取信。 */
let chain = Promise.resolve();

/** imux 回复里的消息；imux 叫停返回 "stop"，回复坏掉返回 null。 */
export function messagesOf(text) {
  try {
    const reply = JSON.parse(text);
    if (reply?.stop === true) return "stop";
    return Array.isArray(reply?.messages) ? reply.messages.filter((m) => typeof m === "string" && m.length > 0) : null;
  } catch {
    return null;
  }
}

/** 取一次信：返回消息数组；联系不上、回复坏掉返回 null；imux 叫停返回 "stop"。 */
async function poll($, url, token) {
  try {
    const response = await $.http.fetch(url, {
      method: "POST",
      // imux 的会话入口与 MCP 共用，要求同时接受这两种类型，否则回 406。
      headers: { Authorization: "Bearer " + token, "Content-Type": "application/json", Accept: "application/json, text/event-stream" },
      body: JSON.stringify({ imux_inbox: {} }),
      timeoutMs: POLL_TIMEOUT_MS,
    });
    return response.ok ? messagesOf(response.text) : null;
  } catch {
    return null;
  }
}

/** 一条消息交给 Claude Code；失败（被钩子拦下、会话正在退出）就算了，不重试。 */
function submit($, text) {
  chain = chain.then(() => $.prompt.submit({ text, asUser: true, wait: false })).catch(() => {});
}

async function receive($) {
  let version = null;
  try {
    version = (await $.session.version())?.version;
  } catch {
    version = null;
  }
  if (!engineSupported(version)) return;
  const url = await $.env.get("IMUX_SESSION_URL");
  const token = await $.env.get("IMUX_SESSION_TOKEN");
  if (!url || !token) return;
  for (;;) {
    const messages = await poll($, url, token);
    if (messages === "stop") return;
    if (messages === null) {
      await $.clock.sleep(RETRY_MS);
      continue;
    }
    for (const text of messages) submit($, text);
  }
}

export const register = (on) => {
  on("session.start", async ($, e, next) => {
    const answer = await next(e);
    if (!running) {
      running = true;
      void receive($).finally(() => {
        running = false;
      });
    }
    return answer;
  });
};
