package com.elfmcys.ysm.expression.aot;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
public final class CompileAdmission {
 public static synchronized <K,V> V submit(ConcurrentHashMap<K,V> pending,K key,Function<K,V> start){
  V current=pending.get(key);
  if(current!=null)return current;
  Runtime rt=Runtime.getRuntime();
  long used=rt.totalMemory()-rt.freeMemory();
  if(pending.size()>=2 || used>rt.maxMemory()*7/10)return null;
  return pending.computeIfAbsent(key,start);
 }
}