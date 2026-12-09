const AGENT={claude:{name:'Claude Code',color:'#D97757',g:'linear-gradient(118deg,#E8916F 0%,#D97757 45%,#9C4A35 100%)'},
 codex:{name:'Codex',color:'#10A37F',g:'linear-gradient(118deg,#5BC7A6 0%,#10A37F 45%,#0B5E4B 100%)'},
 pi:{name:'Pi',color:'#B9BDC8',g:'linear-gradient(118deg,#E9EBF0 0%,#B9BDC8 50%,#6F7480 100%)'}};
// 本会话连着的机器人（未连接时为 null）
const CUR={id:'fs',name:'我的飞书',ch:'飞书'};
// 其余机器人：state idle / other(连着别的会话) / offline / unpaired
const ROBOTS=[
 {id:'wc',name:'团队企微',ch:'企微',state:'other',session:['codex','菜单栏面板改为自定义状态栏']},
 {id:'dt',name:'钉钉助手',ch:'钉钉',state:'idle'},
 {id:'wx',name:'微信小号',ch:'微信',state:'unpaired'},
 {id:'fs2',name:'飞书测试',ch:'飞书',state:'offline',session:['claude','设置页新增桌面监视器分组']}];
const ST={online:{t:'在线',c:'ok'},connecting:{t:'连接中…',c:'info'},problem:{t:'连接失败，正在重试：网络不可达',c:'warn'}};
const RS={idle:['空闲','idle'],other:['已连接','ok'],offline:['离线','off'],unpaired:['未配对','idle']};
const HINT='手机消息会直接提交到这个终端，回复同步到手机。';
const HELP=[['发任务',[['文字','直接提交到终端，相当于在电脑上输入后回车'],['图片 · 文件','先存进项目，再把路径交给会话']]],
 ['停止',[['停止 · 停 · stop · esc','中断这一轮，后台任务一起停']]],
 ['回答确认',[['允许 · 拒绝','回答这一步权限'],['选项编号','选中提问的选项，多选用空格隔开']]]];
