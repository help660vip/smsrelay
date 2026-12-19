package dev.smsrelay;

import android.os.Build;

/** 只读的系统状态接口，不创建 Activity/服务或访问用户凭据数据。 */
final class BootEvents {
  static void exemptions() throws Exception {
    if (Build.VERSION.SDK_INT < 28) return;
    Class<?> vm = Class.forName("dalvik.system.VMRuntime");
    Object instance = PlatformBridge.call(vm, null, "getRuntime");
    PlatformBridge.call(vm, instance, "setHiddenApiExemptions", (Object)new String[]{"L"});
  }

  static boolean unlocked() throws Exception {
    return (Boolean)PlatformBridge.invoke(Device.service("user", "android.os.IUserManager"), "isUserUnlocked", 0);
  }
}
