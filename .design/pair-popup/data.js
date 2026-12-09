const AGENT={claude:{name:'Claude Code',color:'#D97757',ink:'#fff',g:'linear-gradient(118deg,#E8916F 0%,#D97757 45%,#9C4A35 100%)'},
 codex:{name:'Codex',color:'#10A37F',ink:'#fff',g:'linear-gradient(118deg,#5BC7A6 0%,#10A37F 45%,#0B5E4B 100%)'},
 pi:{name:'Pi',color:'#B9BDC8',ink:'#1E1F22',g:'linear-gradient(118deg,#E9EBF0 0%,#B9BDC8 50%,#6F7480 100%)'}};
const ORDER=['claude','codex','pi'];
const STATES=[['idle','没开结对'],['paired','结对中'],['running','审查中'],['scheduled','已预约']];
const NEUTRAL='linear-gradient(118deg,#6E7380 0%,#4E5157 60%,#393B40 100%)';
