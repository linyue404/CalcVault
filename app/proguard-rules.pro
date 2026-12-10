# ══════════ 1. 抹除所有 Log（仅 release 生效：isMinifyEnabled=true） ══════════
# 注意：-assumenosideeffects 只有在“返回值未被使用”时才真正删除调用；
# 所以业务代码里禁止写 val n = Log.d(...) 这类用法，统一用 LogX 包装类（Step 2 提供）。
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static int w(...);
    public static int e(...);
    public static int wtf(...);
    public static int println(...);
}

# ══════════ 2. 抹除异常堆栈里的行号与源文件名 ══════════
-renamesourcefileattribute SourceFile

# ══════════ 3. 不保留任何调试信息 ══════════
# 注意：ProGuard / R8 里没有 -dontkeepattributes 这个指令，
# 写了会让 R8 直接解析失败（"Compilation failed to complete, position: ... proguard-rules.pro"）。
# 正确写法是"只写否定项"：过滤器里全是 ! 时表示"除这些之外全保留"。
-keepattributes !LineNumberTable,!SourceFile

# ══════════ 4. 加密相关类：保留（但混淆名字），避免 R8 优化掉 JNI/反射入口 ══════════
# 本项目不用 JNI，也不需要 keep；这里只保留一个占位，方便后续按需添加。
