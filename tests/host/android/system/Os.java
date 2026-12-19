package android.system;

// 仅供主机测试：在替换文件前模拟手机文件系统拒绝 chmod。
public final class Os {
  public static boolean reject;
  public static void chmod(String path, int mode) throws java.io.IOException {
    if (reject) throw new java.io.IOException("synthetic chmod failure");
    if (mode != 0600 && mode != 0700) throw new AssertionError("unexpected mode");
  }
}
