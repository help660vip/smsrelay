// 只在 jsdom 内使用虚构的状态和配置，不接入设备桥接。
const {JSDOM}=require('jsdom');
const fs=require('node:fs'),path=require('node:path');
const source=fs.readFileSync(process.argv[2]||path.join(__dirname,'../module/webroot/index.html'),'utf8');
const failures=[];let checks=0;
function check(value,name){checks++;if(!value)failures.push(name);}
function dashboard(version='fresh'){
  const rule={enabled:false,smtp:false,wecom:false};
  return {status:{running:true,online:true,version,queue:{}},settings:{revision:version,
    routing:{sms:{...rule},call:{...rule},notification:{...rule,apps:[],exclude_channels:[]}},
    filters:{sim_slots:[],numbers:[],keywords:[]},history_days:7,
    smtp:{enabled:false,configured:true,port:465,host:'example.invalid',tls:'implicit',username:'test',from:'a@example.invalid',to:['b@example.invalid']},
    wecom:{enabled:false,configured:true}}};
}
const tick=()=>new Promise(resolve=>setImmediate(resolve));
function deferred(){let resolve,reject;const promise=new Promise((r,j)=>{resolve=r;reject=j;});return {promise,resolve,reject};}
function open(){
  const dom=new JSDOM(source,{runScripts:'outside-only'}),w=dom.window,requests=[];
  const $=s=>w.document.querySelector(s);
  w.confirm=()=>true;
  w.HTMLDialogElement.prototype.showModal=function(){this.open=true;};
  w.HTMLDialogElement.prototype.close=function(){this.open=false;this.dispatchEvent(new w.Event('close'));};
  w.mock=p=>{const d=deferred();requests.push({...p,...d});return d.promise;};
  const code=$('script').textContent.replace('\noverview();\nload()',`\ncall=p=>window.mock(p);\noverview();\nload()`);
  if(!code.includes('window.mock(p)'))throw Error('test injection failed');
  w.eval(code);
  return {dom,w,requests,$,click:s=>$(s).click(),page:p=>$('button[data-page="'+p+'"]').click()};
}
async function run(){
  {
    const {dom,requests,$,click}=open();
    click('#refresh');await tick();
    check(requests.length===1,'首屏读取未结束时刷新重复发起请求');
    if(requests[1]){requests[1].resolve(dashboard('fresh'));await tick();}
    requests[0].resolve(dashboard(requests.length===1?'fresh':'stale'));await tick();
    check($('#version').textContent==='vfresh','旧请求覆盖新状态');dom.window.close();
  }
  {
    const {dom,requests,$,page,click}=open();requests[0].resolve(dashboard());await tick();
    page('rules');$('#sms-keywords').value='未保存的虚构草稿';page('overview');
    click('#refresh');requests.at(-1).reject(Error('合成连接失败'));await tick();
    page('rules');check($('#sms-keywords').value==='未保存的虚构草稿','刷新失败丢失草稿');
    $('#sim-slots').value='1.5';const count=requests.length;click('[data-action=save]');await tick();
    check(requests.length===count,'非法卡槽进入保存请求');
    check(dom.window.document.activeElement.id==='sim-slots','非法卡槽没有定位到输入框');
    if(requests.length>count){requests.at(-1).reject(Error('模拟校验错误'));await tick();}
    $('#sim-slots').value='1, 2';click('[data-action=save]');await tick();
    const req=requests.at(-1);
    check(req.op==='save'&&!('smtp.password' in req.changes)&&!('wecom.webhook' in req.changes),'空密钥没有保留');
    req.reject(Error('合成校验失败'));await tick();
    check($('#sim-slots').value==='1, 2','保存失败清空表单');
    $('#history-days').value='31';const afterFailure=requests.length;
    click('[data-action=save]');await tick();
    check(requests.length===afterFailure&&dom.window.document.activeElement.id==='history-days','历史保留天数越界');
    $('#history-days').value='7';$('#smtp-port').value='65536';click('[data-action=save]');await tick();
    check(requests.length===afterFailure&&$('#smtp-port').closest('details').open&&
      dom.window.document.activeElement.id==='smtp-port','未展开并定位端口错误');dom.window.close();
  }
  {
    const {dom,requests,$,page}=open();requests[0].resolve(dashboard());await tick();
    for(const p of ['logs','overview','logs','overview','logs'])page(p);
    await tick();const logs=requests.filter(x=>x.op==='logs');
    console.log('三次进入日志页，后台读取次数：',logs.length);
    check(logs.length===1,'短时间重复切换日志页没有合并读取');
    for(const r of logs)r.resolve({text:'2026-12-18T12:00:00.000+08:00 WARN 虚构日志甲\n2026-12-19T12:00:00.000+08:00 WARN 模拟消息乙'});await tick();
    check($('#log').textContent.includes('虚构日志甲'),'切换丢失日志结果');
    if($('#log-search')){
      $('#log-search').value='模拟';$('#log-search').dispatchEvent(new dom.window.Event('input',{bubbles:true}));
      check($('#log').textContent.includes('模拟消息乙')&&!$('#log').textContent.includes('甲'),'搜索结果不正确');
      check(requests.length===1+logs.length,'本地搜索额外访问后台');
    }
    $('#log-date').value='2026-12-18';$('#log-date').dispatchEvent(new dom.window.Event('input',{bubbles:true}));
    check($('#log').textContent.includes('最近 50 行中没有匹配'),'日期未与搜索条件组合');
    $('#log-search').value='';$('#log-search').dispatchEvent(new dom.window.Event('input',{bubbles:true}));
    check($('#log').textContent.includes('甲')&&!$('#log').textContent.includes('乙'),'日期筛选越过已加载日志范围');
    check($('#view').textContent.includes('不查询完整历史'),'日期筛选缺少范围提示');
    $('button[data-action="log-reset"]').click();await tick();
    check(!$('#log-date').value&&!$('#log-search').value&&$('#log').textContent.includes('乙'),'清除日志日期及搜索失败');
    check($('#warnings').checked&&requests.length===1+logs.length,'清除本地筛选修改告警选择或请求后台');
    $('button[data-action="log-refresh"]').click();await tick();const refresh=requests.at(-1);
    check(refresh.op==='logs'&&refresh!==logs.at(-1),'手动刷新错误命中缓存');
    $('#log-search').value='甲';$('#log-search').dispatchEvent(new dom.window.Event('input',{bubbles:true}));
    check($('#log').textContent==='正在读取日志…','刷新途中搜索恢复旧缓存');
    refresh.reject(Error('主动刷新失败'));await tick();
    check($('#log').textContent.includes('读取失败'),'日志失败保留了旧内容');
    page('history');const first=requests.at(-1);page('overview');page('history');await tick();
    const history=requests.filter(x=>x.op==='history');check(history.length===1,'重复读取相同历史页');
    history.forEach(r=>r.reject(Error('虚构历史读取失败')));await tick();
    check(!$('#history-list').textContent.includes('正在读取'),'历史失败后仍显示加载中');
    check(first.op==='history','没有发起历史请求');
    $('#filter-search').value='虚构关键词';$('button[data-action="filter"]').click();await tick();
    check(requests.at(-1).search==='虚构关键词','关键词未提交');requests.at(-1).resolve({rows:[]});await tick();
    $('button[data-action="reset-filter"]').click();await tick();
    check(!requests.at(-1).search&&!$('#filter-search').value,'清除筛选未重置条件');
    requests.at(-1).resolve({rows:[]});await tick();dom.window.close();
  }
  {
    const {dom,w,requests,$,page,click}=open();requests[0].resolve(dashboard());await tick();
    page('rules');
    check($('#webhook').type==='password'&&$('#smtp-password').type==='password'&&!$('#webhook').value&&!$('#smtp-password').value,'渠道密钥未默认隐藏或回填');
    $('#sms-keywords').value='未保存';let confirmations=0;w.confirm=()=>{confirmations++;return false;};
    click('#refresh');await tick();
    check(confirmations===1&&requests.length===1&&$('#sms-keywords').value==='未保存','取消放弃草稿仍然刷新');
    click('[data-action=save]');click('[data-action=save]');await tick();
    check(requests.length===2&&$('[data-action=save]').disabled&&$('#refresh').disabled,'保存双击重复提交或忙碌按钮仍可点击');
    requests.at(-1).resolve({confirmation:'hold_pending',count:3});await tick();
    check(confirmations===2&&requests.length===2&&$('#sms-keywords').value==='未保存','取消待发影响确认仍然提交或丢失表单');
    check(!$('[data-action=save]').disabled&&!$('#refresh').disabled,'取消后按钮未恢复');
    w.confirm=()=>true;click('[data-action=save]');requests.at(-1).resolve({confirmation:'hold_pending',count:3});await tick();
    const confirmed=requests.at(-1);
    check(confirmed.confirm_hold===true&&confirmed.revision==='fresh'&&confirmed.changes['filters.keywords'][0]==='未保存','保存影响确认丢失快照或版本');
    click('[data-action=save]');check(requests.at(-1)===confirmed,'确认保存处理中允许重复操作');
    const saved=dashboard('saved');saved.settings.filters.keywords=['未保存'];
    confirmed.resolve({...saved.settings,status:saved.status,held:3});await tick();
    check($('#version').textContent==='vsaved'&&$('#banner').textContent.includes('3'),'确认保存结果没有应用');
    click('#refresh');requests.at(-1).reject(Error('合成刷新失败'));await tick();
    click('#refresh');check(requests.at(-1).op==='dashboard','错误后无法重新刷新');requests.at(-1).resolve(saved);await tick();
    check(!$('#banner').classList.contains('error'),'成功后错误提示未清除');dom.window.close();
  }
  for(const olderFails of [false,true]){
    const {dom,w,requests,$,page}=open();requests[0].resolve(dashboard());await tick();
    page('logs');const older=requests.at(-1);
    $('#warnings').checked=false;$('#warnings').dispatchEvent(new w.Event('change',{bubbles:true}));
    const newer=requests.at(-1);check(newer!==older&&newer.warnings===false,'告警切换未发起独立读取');
    newer.resolve({text:'2026-12-19T12:00:00 INFO 当前全部日志'});await tick();
    if(olderFails)older.reject(Error('过期告警读取失败'));else older.resolve({text:'过期告警结果'});
    await tick();
    check($('#log').textContent.includes('当前全部日志')&&!$('#banner').textContent.includes('过期'),'旧告警响应/失败覆盖新结果');
    dom.window.close();
  }
  {
    const {dom,w,requests,$,page,click}=open();requests[0].resolve(dashboard());await tick();
    page('logs');const older=requests.at(-1);
    click('[data-action=log-refresh]');const refresh=requests.at(-1);
    $('#warnings').checked=false;$('#warnings').dispatchEvent(new w.Event('change',{bubbles:true}));const other=requests.at(-1);
    $('#warnings').checked=true;$('#warnings').dispatchEvent(new w.Event('change',{bubbles:true}));
    check(requests.at(-1)===other,'返回告警条件未复用最新的刷新请求');
    refresh.resolve({text:'最新告警读取'});await tick();older.resolve({text:'刷新前的过期告警'});other.reject(Error('过期全部日志失败'));await tick();
    check($('#log').textContent==='最新告警读取'&&!$('#banner').textContent.includes('过期'),'告警往返切换重新采纳手动刷新前的旧请求');
    dom.window.close();
  }
  {
    const {dom,requests,$,page,click}=open();requests[0].resolve(dashboard());await tick();
    page('history');const older=requests.at(-1);
    $('#filter-search').value='新筛选';click('[data-action=filter]');const newer=requests.at(-1);
    const rows=Array.from({length:40},(_,i)=>({id:100-i,kind:'sms',source:'虚构来源 '+i,captured:1797661396000,states:'FAILED'}));
    newer.resolve({rows});await tick();older.resolve({rows:[{id:900,kind:'sms',source:'过期来源'}]});await tick();
    check(!$('#history-list').textContent.includes('过期来源')&&$('#history-list').children.length===40,'旧历史响应覆盖筛选结果');
    click('[data-action=older]');const next=requests.at(-1);click('[data-action=older]');
    check(next.before===61&&next.search==='新筛选'&&requests.at(-1)===next,'历史分段游标/筛选或重复请求异常');
    next.resolve({rows:[{id:60,kind:'sms',source:'更早的虚构记录',states:'SUCCEEDED'}]});await tick();
    check($('#history-list').children.length===41&&!$('[data-action=older]'),'历史分段未追加或末页仍显示更多');
    click('[data-action=detail-60]');const detail=requests.at(-1);
    check(detail.op==='detail'&&detail.id===60,'详情未请求正确记录');
    detail.resolve({id:60,kind:'sms',source:'私有来源',body:'私有正文',steps:[],tasks:[{id:70,channel:'smtp',state:'FAILED',parts:2,part:1}]});await tick();
    check($('#detail').open&&$('#detail-content').textContent.includes('（1/2）'),'详情未显示分段任务');
    click('[data-action=share-60]');const share=requests.at(-1);click('[data-action=share-60]');
    check(share.op==='share'&&share.id===60&&requests.at(-1)===share,'分享未走脱敏接口或重复请求');
    share.resolve({text:'{"id":60,"steps":[]}'});await tick();
    check($('#share-text').readOnly&&$('#share-text').value==='{"id":60,"steps":[]}'&&!$('#detail-content').textContent.includes('私有'),'分享保留私有详情或未展示后端脱敏响应');
    click('[data-action=close-detail]');await tick();check(!$('#detail').open,'分享后无法关闭详情');dom.window.close();
  }
  console.log('checks='+checks+' failures='+failures.length);failures.forEach(f=>console.log('FAIL',f));
  if(failures.length)process.exitCode=1;
}
run().catch(e=>{console.error(e);process.exitCode=1;});
