// 用合成响应运行模块本身的渲染逻辑，不调用 KsuWebUI 或 Android 服务。
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const html = fs.readFileSync(path.join(__dirname,'../module/webroot/index.html'),'utf8');
const script = html.match(/<script>([\s\S]*?)<\/script>/)[1];
new vm.Script(script);
const nodes = {'#sample-confirm':{
  open:false, addEventListener(event,handler){this[event+'Handler']=handler;},
  showModal(){this.open=true;},close(){this.open=false;this.closeHandler();}
}};
const ctx = {document:{querySelector(s){return nodes[s] ||= {};},addEventListener(){}}};
const beforeInit = script.lastIndexOf('\noverview();');
assert.ok(beforeInit > 0);
vm.runInNewContext(script.slice(0,beforeInit)+`
globalThis.intro=detailIntro;
globalThis.show=(state,guard)=>{status=state;externalGuard=guard;renderHeader();overview();};
globalThis.controls=sampleControls;
globalThis.runAction=action;
globalThis.transport=call;
globalThis.setBridge=fn=>{bridge=fn;};
call=payload=>globalThis.mockCall(payload);
}());`,ctx);
const record={kind:'sms',source:'106900003028',body:'图书已到店 <img> & 🍵',occurred:1797661396000,
  receiver:{slot:2,carrier:'虚构运营商',number:'虚构号码'},steps:[
    {state:'queued',at:1797661397000},{channel:'wecom',state:'sending',at:1797661398000},
    {channel:'smtp',state:'sending',at:1797661902000},{channel:'smtp',state:'sending',at:1797661903000}]};
const view=ctx.intro(record);
assert.ok(view.indexOf(record.source)<view.indexOf('图书') && view.indexOf('图书')<view.indexOf('手机接收'));
assert.ok(view.includes('&lt;img&gt; &amp; 🍵')&&!view.includes('<img>'));
assert.ok(view.includes('企业微信首次开始发送')&&view.includes('邮箱首次开始发送'));
assert.equal(view.match(/邮箱首次开始发送/g).length,1);
assert.ok(view.includes('虚构运营商'));
const test=ctx.intro({...record,synthetic:true,steps:[]});
assert.ok(test.includes('模拟接收')&&!test.includes('虚构号码')&&!test.includes('开始发送'));
assert.ok(ctx.intro({kind:'call',title:'来电提醒',source:'来电方'}).includes('响铃事件'));
assert.ok(ctx.controls().includes('不读取本机号码'));
for (const [reason,label] of [['waiting_boot','等待系统开机'],['startup_wait_timeout','超时'],['startup_waiting_for_unlock','等待首次解锁'],
  ['startup_initializing','初始化'],['retry_wait','等待自动重试'],['user_stopped','手动停止'],['module_disabled','模块已停用'],
  ['startup_failed','初始化失败'],['crash_limit_reached','重试'],['stopped','未连接'],['future_unknown','未连接']]) {
  ctx.show({running:false,reason,last_error:'old_private_failure',queue:{PENDING:7,FAILED:8,HELD:9}},{state:'disabled'});
  assert.ok(nodes['#summary'].textContent.includes(label));
  assert.equal(nodes['#pending'].textContent,'—');
  assert.equal(nodes['#failed'].textContent,'—');
  assert.ok(!nodes['#summary'].textContent.includes('项暂缓'));
  assert.ok(!nodes['#view'].innerHTML.includes('old_private_failure'));
  assert.equal(nodes['#view'].innerHTML.includes('data-action="start"'),reason!=='module_disabled');
  assert.ok(nodes['#view'].innerHTML.includes('不能证明守护进程'));
}
ctx.show({running:false,reason:'stopped',last_reason:'startup_failed'});
assert.equal(nodes['#summary'].textContent,'未连接到后台');
assert.ok(nodes['#view'].innerHTML.includes('最近记录：后台初始化失败')&&nodes['#view'].innerHTML.includes('不代表当前健康'));
ctx.show({running:true,online:true,reason:'startup_failed',last_error:'old_private_failure',queue:{PENDING:2,SENDING:1,FAILED:0}});
assert.ok(nodes['#summary'].textContent.includes('后台正在运行')&&!nodes['#summary'].textContent.includes('失败'));
assert.equal(nodes['#pending'].textContent,3);
assert.equal(nodes['#failed'].textContent,0);
async function confirmation(){
  ctx.TextEncoder=TextEncoder;ctx.btoa=value=>Buffer.from(value,'binary').toString('base64');
  const commands=[];ctx.setBridge(async (cmd,timeout)=>{commands.push({cmd,timeout});return '{}';});
  for(const op of ['dashboard','status','settings','history','detail','logs','apps']){
    await ctx.transport({op});assert.ok(commands.at(-1).cmd.endsWith('webctl read'),op);assert.equal(commands.at(-1).timeout,42000);
  }
  for(const op of ['save','start','stop','listeners','preview','test','retry','share','export','unknown']){
    await ctx.transport({op});assert.ok(commands.at(-1).cmd.endsWith('webctl'),op);assert.equal(commands.at(-1).timeout,op==='stop'?90000:42000);
  }
  const calls=[];
  ctx.mockCall=async req=>{
    calls.push(req);
    return {id:req.confirmed?12:null,decision:'queued',channels:['smtp'],title:'测试',body:req.body};
  };
  for(const k of ['kind','source','slot','pkg','category','title','body'])nodes['#sample-'+k]={value:''};
  nodes['#sample-kind'].value='sms';nodes['#sample-body'].value='虚构图书到店通知';
  await ctx.runAction('preview');
  assert.ok(!calls[0].confirmed && nodes['#preview-result'].textContent.includes('仅预览'));
  await ctx.runAction('test');
  assert.ok(nodes['#sample-confirm'].open);assert.equal(calls.length,1);
  await ctx.runAction('cancel-sample');await ctx.runAction('submit-sample');
  assert.equal(calls.length,1);
  await ctx.runAction('test');nodes['#sample-body'].value='确认之后的变更';
  await ctx.runAction('submit-sample');await ctx.runAction('submit-sample');
  assert.equal(calls.length,2);assert.equal(calls[1].body,'虚构图书到店通知');assert.ok(calls[1].confirmed);
  assert.ok(nodes['#preview-result'].textContent.includes('已入队，记录 #12'));
  assert.equal(nodes['#sample-copy'].textContent,'');
  ctx.mockCall=async req=>{calls.push(req);throw new Error('超时');};
  await ctx.runAction('test');await assert.rejects(ctx.runAction('submit-sample'),/超时/);
  assert.ok(nodes['#preview-result'].textContent.includes('未确认是否入队'));
  await ctx.runAction('submit-sample');assert.equal(calls.length,3);
  console.log('WEB_UI_OK: 详情、时间线、测试隐私、八类生命周期及旧版/未知状态、离线不展示旧队列、运行中忽略旧错误、取消、确认快照、防重复、超时');
}
confirmation().catch(e=>{console.error(e);process.exitCode=1;});
