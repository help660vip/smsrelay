package dev.smsrelay;

/** 不改设备时钟：虚拟等待长度只影响用例名称，不影响状态机输入。 */
public final class LifecycleTest {
  public static void main(String[] args) {
    int checks=0;
    for(long delay:new long[]{0,178,182,600,3600,86400}) {
      if(!Lifecycle.state(false,false,true,false).equals("startup_waiting_for_unlock"))throw new AssertionError("等待超时 "+delay);
      if(!Lifecycle.state(false,false,true,true).equals("startup_initializing"))throw new AssertionError("正常解锁 "+delay);
      checks+=2;
    }
    if(!Lifecycle.state(false,false,false,true).equals("waiting_boot"))throw new AssertionError("开机未就绪");
    if(!Lifecycle.state(false,true,true,true).equals("user_stopped"))throw new AssertionError("主动停止");
    if(!Lifecycle.state(true,true,true,true).equals("module_disabled"))throw new AssertionError("模块停用");
    for(int n=1;n<=4;n++)if(Lifecycle.backoff(n)<=0)throw new AssertionError("有限退避");
    if(Lifecycle.backoff(5)!=-1)throw new AssertionError("重试无上限");
    if(!Lifecycle.sameStop(null,null)||!Lifecycle.sameStop("old","old"))throw new AssertionError("同代停止可清除");
    if(Lifecycle.sameStop(null,"new")||Lifecycle.sameStop("old","new")||Lifecycle.sameStop("old",null))
      throw new AssertionError("不能清除并发更新的停止标记");
    if(Lifecycle.backoff(0)!=-1||Lifecycle.backoff(Integer.MAX_VALUE)!=-1)throw new AssertionError("非法重试计数");
    if(!Lifecycle.offlineReason(false,false,"waiting_boot").equals("stopped"))throw new AssertionError("旧错误不是当前健康");
    if(!Lifecycle.offlineReason(true,false,"").equals("startup_initializing"))throw new AssertionError("监督者已启动但无旧错误");
    if(!Lifecycle.offlineReason(false,true,"").equals("service_unresponsive"))throw new AssertionError("无监督者的daemon不能报已停止");
    if(!Lifecycle.offlineReason(true,true,"retry_wait").equals("service_unresponsive"))throw new AssertionError("真实daemon锁优先于旧错误");
    System.out.println("LIFECYCLE_POLICY_OK checks="+(checks+15)+"; not an Android event test");
  }
}
