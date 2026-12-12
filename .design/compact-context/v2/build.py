import base64,sys,pathlib
d=pathlib.Path(__file__).parent; root=d.parent.parent/'session-info'
def b64(f,mime='image/png'): return f'data:{mime};base64,'+base64.b64encode((root/'assets'/f).read_bytes()).decode()
img={'claude':b64('claude@2x.png'),'codex':b64('codex@2x_dark.png'),'pi':b64('pi@2x_dark.png'),
     'pair':b64('pair_dark.svg','image/svg+xml'),'review':b64('review_dark.svg','image/svg+xml'),'phone':b64('phone_dark.svg','image/svg+xml')}
back=(root/'backdrop.html').read_text().replace('PAIR',img['pair']).replace('REVIEW',img['review']).replace('PHONE',img['phone'])
back=back.replace('● 方向 2 的布局配上方向 3 的品牌色，合成稿已经出好。\n  左边列表，右边预览，选中项用智能体自己的颜色。','● 会话信息页的三个方向已经出好，压缩上下文放在油表里。').replace('● 接下来改插件代码，再重写测试。','● 等你选定方向后再改插件代码。')
css=(root/'style.css').read_text()+'''
#states{left:340px;bottom:18px;flex-wrap:wrap;max-width:1080px}
#states img{width:13px;height:13px;vertical-align:-2px;margin-right:4px}
mark{background:color-mix(in srgb,var(--c) 38%,transparent);color:#fff;border-radius:2px}
'''
for n in sys.argv[1:]:
    src=(d/(f'{n}.src.html' if not n.isdigit() else f'dir-{n}.src.html')).read_text()
    js=(d/'data.js').read_text()+'\nconst IMG='+repr(img).replace("'",'"')+';\n'+(d/'common.js').read_text()
    s=src.replace('{{CSS}}',css).replace('{{BACKDROP}}',back).replace('{{JS}}',js)
    (d/(f'{n}.html' if not n.isdigit() else f'dir-{n}.html')).write_text(s); print('built',n)
