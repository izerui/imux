# 生成三个方向的初稿：每个方向一页，深色/浅色各一栏，每栏五种状态
import html
STATES = [  # (上下文占比, 缓存剩余比例, 读数, 档, 到期时刻, 标题)
    (0.09, 0.95, "4:45", "fresh", "18:32", "刚停下 · 充裕"),
    (0.45, 0.42, "2:06", "soon", "18:30", "过半 · 快到提醒"),
    (0.86, 0.14, "0:42", "expiring", "18:28", "上下文过 80% · 即将到期"),
    (0.09, 0.0, "已到期", "expired", "18:28", "估算已到期"),
]
THEMES = {
 "dark": dict(bg="#2B2D30", panel="#2B2D30", fg="#DFE1E5", mut="#868A91", dim="#6F737A", track="#393B40", track2="#323438", line="#43454A",
              brand1="#C96442", brand2="#E8956B", warn="#D6AE58", ok="#5FB86B", red="#E55765", gone="#6F737A", page="#1E1F22"),
 "light": dict(bg="#FFFFFF", panel="#FFFFFF", fg="#1F2023", mut="#6C707E", dim="#8C909A", track="#E4E6EB", track2="#EEF0F3", line="#D3D5DB",
              brand1="#C96442", brand2="#E8956B", warn="#C27D04", ok="#208A3C", red="#DB3B4B", gone="#A8ABB2", page="#F2F3F5"),
}
def col(t, lvl): return {"fresh": t["ok"], "soon": t["warn"], "expiring": t["red"], "expired": t["gone"]}[lvl]
CLOCK = '<svg width="13" height="13" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.4"><circle cx="8" cy="8" r="6.2"/><path d="M8 4.6V8l2.3 1.6" stroke-linecap="round"/></svg>'

def header(t, ctx):
    warn = ctx >= 0.8
    pc = t["warn"] if warn else t["fg"]
    return f'''<div class="hd"><div><span class="big" style="color:{pc}">{round(ctx*100)}%</span>
<span class="mut">上下文占用 · {int(ctx*1000000):,} / 1,000,000</span></div>
<div class="tot"><span class="mut sm">累计 Token</span><b>4,910,591</b></div></div>'''

# ---------- 方向 A：保险丝（一根胶囊里嵌一条导火线） ----------
def dir_a(t, s):
    ctx, rem, txt, lvl, at, _ = s
    c = col(t, lvl); warn = ctx >= 0.8
    fill = f"linear-gradient(90deg,{t['brand1']},{t['brand2']})" if not warn else t["warn"]
    fuse = "" if lvl == "expired" else f'<i class="fuse" style="width:{rem*100}%;background:{c};box-shadow:0 0 6px {c}66"></i><i class="spark" style="left:calc({rem*100}% - 3px);background:{c}"></i>'
    cap = f'<span style="color:{c}" class="cl">{CLOCK}<b class="mono">{txt}</b></span><span class="mut">{"按估算 "+at+" 左右到期，可能已失效" if lvl=="expired" else at+" 左右到期"}</span>'
    return f'''{header(t,ctx)}
<div class="a-cap" style="background:{t['track']}">
  <i class="a-fill" style="width:{ctx*100}%;background:{fill}"></i>
  <i class="a-notch" style="left:50%;background:{t['panel']}"></i><i class="a-notch" style="left:80%;background:{t['panel']}"></i>
  <div class="a-rail" style="background:{t['track2']}">{fuse}</div>
</div>
<div class="ticks mut"><span>0</span><span style="left:50%">50%</span><span style="left:80%">80% 建议压缩</span><span class="r">100%</span></div>
<div class="cap">{cap}</div>'''

# ---------- 方向 B：双轨同框（一个框，两条轨，80% 门槛线贯穿） ----------
def dir_b(t, s):
    ctx, rem, txt, lvl, at, _ = s
    c = col(t, lvl); warn = ctx >= 0.8
    fill = f"linear-gradient(90deg,{t['brand1']},{t['brand2']})" if not warn else t["warn"]
    cache = "" if lvl == "expired" else f'<i style="width:{rem*100}%;background:{c}"></i>'
    right = (f'<span class="cl" style="color:{c}">{CLOCK}<b class="mono">{txt}</b></span>' if lvl != "expired"
             else f'<span class="cl" style="color:{c}">{CLOCK}<b>已到期</b></span>')
    return f'''{header(t,ctx)}
<div class="b-frame" style="border-color:{t['line']};background:{t['page']}">
  <div class="b-row"><span class="b-k mut">上下文</span>
    <div class="b-rail thick" style="background:{t['track']}"><i style="width:{ctx*100}%;background:{fill}"></i></div>
    <span class="b-v mono" style="color:{t['warn'] if warn else t['fg']}">{round(ctx*100)}%</span></div>
  <div class="b-row"><span class="b-k mut">缓存</span>
    <div class="b-rail thin" style="background:{t['track']}">{cache}</div>
    <span class="b-v">{right}</span></div>
  <i class="b-gate" style="left:calc(52px + (100% - 52px - 74px) * .8);border-color:{t['warn']}"><em style="background:{t['page']};color:{t['warn']}">80%</em></i>
</div>
<div class="cap mut">{("按估算 "+at+" 左右到期，缓存可能已失效") if lvl=="expired" else ("缓存估计 "+at+" 左右到期 · 最后一次请求 + 5 分钟")}</div>'''

# ---------- 方向 C：分段电量（上下文是 20 格电量，缓存是格子底下的一道光） ----------
def dir_c(t, s):
    ctx, rem, txt, lvl, at, _ = s
    c = col(t, lvl); warn = ctx >= 0.8
    cells = []
    for i in range(20):
        on = (i + 1) / 20 <= ctx + 1e-9 or (i / 20 < ctx)
        if on:
            bg = t["warn"] if (warn and i >= 16) else (t["brand2"] if i/20 > ctx-0.05 else t["brand1"])
            if warn: bg = t["warn"]
        else:
            bg = t["track"]
        gap = ' style="margin-left:6px"' if i == 16 else ""
        cells.append(f'<i class="c-cell" style="background:{bg}"{gap.replace(" style=","") if False else ""}{" data-gate" if i==16 else ""}></i>')
    glow = "" if lvl == "expired" else f'<i class="c-glow" style="width:{rem*100}%;background:linear-gradient(90deg,{c},{c}cc)"></i>'
    return f'''{header(t,ctx)}
<div class="c-wrap">
  <div class="c-cells">{"".join(cells)}</div>
  <div class="c-under" style="background:{t['track2']}">{glow}</div>
</div>
<div class="ticks mut"><span>0</span><span style="left:50%">50%</span><span style="left:80%">80%</span><span class="r">100%</span></div>
<div class="cap"><span class="cl" style="color:{c}">{CLOCK}<b class="mono">{txt}</b></span><span class="mut">{("缓存按估算 "+at+" 左右到期，可能已失效") if lvl=="expired" else "缓存 · "+at+" 左右到期"}</span></div>'''

CSS = '''*{box-sizing:border-box;margin:0;padding:0}
body{font-family:Inter,-apple-system,"SF Pro Text","PingFang SC",sans-serif;-webkit-font-smoothing:antialiased;font-size:13px;width:1140px;padding:28px;background:#141517;color:#DFE1E5}
h1{font-size:18px;font-weight:600;margin-bottom:4px}
.lead{color:#9DA0A8;margin-bottom:22px;max-width:900px;line-height:1.6}
.cols{display:flex;gap:28px}.col{flex:1}
.col>h2{font-size:12px;color:#868A91;font-weight:500;margin-bottom:10px}
.card{border-radius:10px;padding:16px 18px 14px;margin-bottom:14px;border:1px solid}
.st{font-size:12px;margin-bottom:10px}
.mono{font-family:"JetBrains Mono",Menlo,monospace}
.sm{font-size:12px}
.hd{display:flex;justify-content:space-between;align-items:flex-end;margin-bottom:12px}
.big{font-size:24px;font-weight:700;margin-right:8px;letter-spacing:-.5px}
.tot{display:flex;flex-direction:column;align-items:flex-end;gap:2px}.tot b{font-size:14px}
.ticks{position:relative;height:16px;font-size:11px;margin-top:5px}.ticks span{position:absolute;transform:translateX(-50%)}
.ticks span:first-child{transform:none;left:0}.ticks .r{right:0;transform:none}
.cap{display:flex;gap:10px;align-items:center;margin-top:8px;font-size:12px}
.cl{display:inline-flex;gap:5px;align-items:center;font-size:12px}.cl b{font-weight:600}
/* A */
.a-cap{position:relative;height:14px;border-radius:7px;overflow:hidden}
.a-fill{position:absolute;left:0;top:0;height:9px;border-radius:7px 7px 0 7px}
.a-notch{position:absolute;top:0;width:2px;height:9px;transform:translateX(-1px)}
.a-rail{position:absolute;left:0;right:0;bottom:0;height:4px}
.fuse{position:absolute;left:0;top:1px;height:2px;border-radius:2px}
.spark{position:absolute;top:0;width:4px;height:4px;border-radius:50%;filter:blur(.3px)}
/* B */
.b-frame{position:relative;border:1px solid;border-radius:8px;padding:9px 10px 8px}
.b-row{display:flex;align-items:center;gap:10px;height:16px}.b-row+.b-row{margin-top:5px}
.b-k{width:42px;font-size:11px}.b-v{width:64px;text-align:right;font-size:12px;display:flex;justify-content:flex-end}
.b-rail{flex:1;border-radius:4px;overflow:hidden;position:relative}.b-rail.thick{height:8px}.b-rail.thin{height:3px}
.b-rail i{position:absolute;left:0;top:0;bottom:0;border-radius:4px}
.b-gate{position:absolute;top:5px;bottom:5px;border-left:1px dashed;opacity:.85}
.b-gate em{position:absolute;top:-11px;left:-12px;font-style:normal;font-size:10px;padding:0 3px;border-radius:3px}
/* C */
.c-wrap{position:relative}
.c-cells{display:flex;gap:3px}
.c-cell{flex:1;height:12px;border-radius:2px}
.c-cell[data-gate]{margin-left:5px}
.c-under{position:relative;height:3px;border-radius:2px;margin-top:4px;overflow:hidden}
.c-glow{position:absolute;left:0;top:0;bottom:0;border-radius:2px}
'''
def page(name, title, lead, fn):
    cols = []
    for tn, t in THEMES.items():
        cards = "".join(f'<div class="card" style="background:{t["panel"]};border-color:{t["line"]};color:{t["fg"]}"><div class="st" style="color:{t["dim"]}">{s[5]}</div>{fn(t,s)}</div>'
                        for s in STATES)
        cols.append(f'<div class="col"><h2>{"深色主题（Darcula / New UI Dark）" if tn=="dark" else "浅色主题（New UI Light）"}</h2>{cards}</div>')
    css = CSS.replace(".mut{", ".mut{")
    body = f'<h1>{html.escape(title)}</h1><p class="lead">{lead}</p><div class="cols">{"".join(cols)}</div>'
    extra = ".mut{color:var(--mut)}"
    out = f'<!doctype html><html><head><meta charset="utf-8"><style>{CSS}</style></head><body>{body}</body></html>'
    # mut 颜色按主题：在每张卡里用内联变量
    out = out.replace('<div class="card" style="background:#2B2D30', '<div class="card" style="--mut:#868A91;background:#2B2D30').replace('<div class="card" style="background:#FFFFFF', '<div class="card" style="--mut:#6C707E;background:#FFFFFF')
    out = out.replace("</style>", ".mut{color:var(--mut)}</style>")
    open(f"design-demos/{name}.html", "w").write(out)

page("dir-A", "方向 A · 保险丝：一根胶囊，底边嵌一条导火线",
     "上下文条和缓存线是同一根胶囊：上 2/3 是上下文占用（品牌色），底边 1/3 凹进去一道槽，缓存倒计时像导火线一样在槽里往左烧，烧到的位置有一个亮点；到期后槽空着。50% / 80% 是切在胶囊上沿的缺口，不再是压在条上的竖线。参照：Apple 健身圆环的「一个物件承载两个量」、真实保险丝。",
     dir_a)
page("dir-B", "方向 B · 双轨同框：一个框里两条轨，80% 门槛贯穿两条",
     "把两条线装进同一个浅底圆角框，左边写名字、右边写读数，上粗下细，像一块仪表的两行读数。80% 门槛是一条贯穿两条轨的虚线，顶上标「80%」。名字和读数都写明，不靠颜色猜。参照：GitHub / Vercel 账单页的用量条（名字＋条＋读数三栏），把它们压成一个组件。",
     dir_b)
page("dir-C", "方向 C · 分段电量：上下文是 20 格电量，缓存是格子底下的一道光",
     "上下文改成 20 个格子（每格 5%），80% 之后的 4 格和前面隔开一点，表示「进了建议压缩区」；过 80% 整排变橙。格子下面一道细光是缓存倒计时，从满往左退。格子让「用了多少」可以数，细光让「还剩多久」连续流动，两种节奏一眼分开。参照：音频电平表、电池格。",
     dir_c)
print("ok")
