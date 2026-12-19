package dev.smsrelay;

/** 无 Android 依赖的生命周期判定；时间流逝本身不会结束首次解锁等待。 */
final class Lifecycle {
  static String state(boolean disabled, boolean stopped, boolean boot, boolean unlocked) {
    if (disabled) return "module_disabled";
    if (stopped) return "user_stopped";
    if (!boot) return "waiting_boot";
    return unlocked ? "startup_initializing" : "startup_waiting_for_unlock";
  }

  static boolean terminal(String state) {
    return state.equals("module_disabled") || state.equals("user_stopped");
  }

  static boolean sameStop(String expected,String actual) {
    return expected==null?actual==null:expected.equals(actual);
  }

  static String offlineReason(boolean supervised,boolean daemonHeld,String lastReason) {
    if(daemonHeld)return "service_unresponsive";
    if(!supervised)return "stopped";
    return lastReason.isEmpty()?"startup_initializing":lastReason;
  }

  // 只在一次真实失败之后退避；正常等待解锁和空闲运行都不计入失败次数。
  static long backoff(int failure) {
    return failure >= 1 && failure <= 4 ? new long[]{2000,5000,15000,30000}[failure-1] : -1;
  }
}
