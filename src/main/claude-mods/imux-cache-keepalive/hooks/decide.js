// imux 会话保温 mod 的几个纯函数：不碰 `$`，在 Node 里也能直接测试（KeepaliveDecideBehaviorTest）。
// 什么时候续、续不续，全由 imux 判断（keepalive/KeepaliveRules.kt）；mod 只照回复做。

/** 一次请求的前缀 Token：未缓存的输入 + 读缓存 + 写缓存。 */
export function promptTokensOf(usage) {
  if (!usage) return 0;
  return (usage.input_tokens ?? 0) + (usage.cache_read_input_tokens ?? 0) + (usage.cache_creation_input_tokens ?? 0);
}

/**
 * 一次保温的结果，按这次请求读到多少缓存判断，不看模型回了什么：一轮进行中续时模型常想接着干活、回复是空的，但请求照样读了缓存、续上了。
 * 请求没做完（出错、被打断、没有可重放的）算 failed；读到的缓存不少于前缀一半算 warmed；否则 lost（缓存已丢失，这次请求重新写入了）。
 */
export function outcomeOf({ cacheRead, promptTokens, responded }) {
  if (!responded) return "failed";
  return cacheRead * 2 >= promptTokens ? "warmed" : "lost";
}

/**
 * 一条子代理的缓存能留多久（毫秒），以它最后一次请求实际拿到的为准（`$.agent.list()` 里的一条）；没说的按最短的 5 分钟。
 */
export function agentTtl(info) {
  return info?.lastRequest?.cacheTtl === "1h" ? 3600000 : 300000;
}

/** 缓存用到之后多久该续：时长的 90%（5 分钟档 4 分 30 秒，1 小时档 54 分钟），与 imux 给主对话算的相同。 */
export function warmDelay(ttl) {
  return ttl * 0.9;
}

/** 这个子代理还没跑完：在跑，或自己这一轮停了、在等它派出去的子代理（之后会接着跑）。 */
export function isAgentRunning(info) {
  return info?.status === "running" || info?.status === "waiting";
}

/**
 * imux 的回复：`{"seq": 对应那份报告的编号或 null, "wakeAt": 毫秒数或 null, "warm": true/false, "compact": true/false, "agents": true/false}`。
 * `agents`：现在可以续在跑的子代理的缓存（没有或不是 true 按不可以算）。
 * `compact` 只在 `warm` 为真时有意义：保温到期了，压缩对话、不续（没有或不是 true 按不压缩算）。
 * 读不到、不是 JSON、字段不对，一律返回 null（算联系不上，过一会儿再报）。
 */
export function parseReply(text) {
  if (typeof text !== "string") return null;
  let value;
  try {
    value = JSON.parse(text);
  } catch {
    return null;
  }
  if (value === null || typeof value !== "object") return null;
  const wakeAt = typeof value.wakeAt === "number" && Number.isFinite(value.wakeAt) ? value.wakeAt : null;
  if (value.wakeAt !== null && wakeAt === null) return null;
  const seq = typeof value.seq === "number" && Number.isFinite(value.seq) ? value.seq : null;
  const warm = value.warm === true;
  return { seq, wakeAt, warm, compact: warm && value.compact === true, agents: value.agents === true };
}

/**
 * 一次工具调用的认法：工具名加参数（键名递归排序后的 JSON）。确认弹出时（PermissionRequest）没有调用 id，
 * 按它把「这次确认」和「那次工具做完」对上：并行的别的工具做完，不会被当成作答了。
 */
export function toolKey(name, input) {
  const canonical = (value) => {
    if (Array.isArray(value)) return value.map(canonical);
    if (value === null || typeof value !== "object") return value;
    const out = {};
    for (const key of Object.keys(value).sort()) out[key] = canonical(value[key]);
    return out;
  };
  return String(name) + " " + JSON.stringify(canonical(input ?? null));
}
