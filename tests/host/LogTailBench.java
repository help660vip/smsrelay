package dev.smsrelay;

import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** 使用相同的合成日志取最近 50 行、最近 50 条告警。仅计主机读取和脱敏，不计 WebView。 */
public final class LogTailBench {
  public static void main(String[] args) throws Exception {
    Path dir=Files.createTempDirectory(Paths.get("build"),"tail-bench-");
    Path f=Files.createDirectory(dir.resolve("logs")).resolve("service.log");
    String pad=String.join("",Collections.nCopies(24,"中文日志🍵"));
    try(BufferedWriter w=Files.newBufferedWriter(f,StandardCharsets.UTF_8)) {
      for(int i=0;i<4500;i++)w.write("1797661396000|date|"+(i%10==0?"WARN":"INFO")+"|"+pad+"行"+i+"\n");
    }
    long[] samples=new long[9];
    for(int i=-3;i<samples.length;i++){
      long start=System.nanoTime();
      String normal=Control.tail(dir.toFile(),false), warnings=Control.tail(dir.toFile(),true);
      long elapsed=System.nanoTime()-start;
      if(!normal.endsWith("行4499\n")||!warnings.endsWith("行4490\n")||normal.split("\n").length!=50
          ||warnings.split("\n").length!=50)throw new AssertionError("尾读结果错误");
      if(i>=0)samples[i]=elapsed;
    }
    Arrays.sort(samples);
    System.out.printf(Locale.ROOT,"bytes=%d n=%d median_ms=%.2f min_ms=%.2f max_ms=%.2f%n",
        Files.size(f),samples.length,samples[4]/1e6,samples[0]/1e6,samples[8]/1e6);
  }
}
