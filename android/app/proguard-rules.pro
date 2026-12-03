# =============================================================================
# ETScaper · release 混淆 / 裁剪规则
#
# 基线是 AGP 自带的 proguard-android-optimize.txt（里面已经有 *Annotation* 属性保留、
# enum 的 values()/valueOf()、native 方法、Activity 的 onClick 签名、R$ 字段等）。
# 这里只补「R8 优化会把运行期依赖的结构削掉」的部分，每条都写了为什么。
#
# 几个依赖本身也带规则，会一起参与合并，但不完全覆盖我们的用法：
#   okhttp-4.12.0.jar          META-INF/proguard/okhttp3.pro
#   kotlinx-serialization-core META-INF/com.android.tools/r8/kotlinx-serialization-r8.pro
#   kotlinx-coroutines-android META-INF/com.android.tools/r8/coroutines.pro
# 下面把关键项显式重写一遍：依赖升级后规则万一没了，release 不会静默跑坏。
# =============================================================================


# -----------------------------------------------------------------------------
# 0. 注解与内部类
# -----------------------------------------------------------------------------
# kotlinx.serialization 官方的 keep 规则是 `-if @Serializable class **` 形式，
# 条件规则要能读到注解，前提是注解属性还在类文件里；R8 full mode 默认会把它们剥掉，
# 顺序上必须先声明属性保留，后面的 -if 才生效。
# InnerClasses 给生成器的 $Companion / 嵌套类描述用。
-keepattributes *Annotation*,InnerClasses


# -----------------------------------------------------------------------------
# 1. kotlinx.serialization
# -----------------------------------------------------------------------------
# R8 full mode 会把 @Serializable 注解剥掉，导致 serializer<T>() 分不清
# “sealed 用 SealedClassSerializer、普通的用 PolymorphicSerializer”，
# 这里只保留类和它的注解，类体照样允许收缩/优化/改名。
-if @kotlinx.serialization.Serializable class **
-keep,allowshrinking,allowoptimization,allowobfuscation,allowaccessmodification class <1>

# serializer() 是走 <Class>$Companion 字段取的，字段名被优化掉就 NullPointerException。
-keepclassmembers @kotlinx.serialization.Serializable class ** {
    static ** Companion;
}

# 具名 companion 的查找依赖名字，保留它的 serializer() 入口。
-if @kotlinx.serialization.Serializable class ** {
    static **$* *;
}
-keepclassmembers class <2>$<3> {
    kotlinx.serialization.KSerializer serializer(...);
}

# @Serializable object（附带 INSTANCE 单例）同理：抽掉 INSTANCE 就取不到序列化器。
-if @kotlinx.serialization.Serializable class ** {
    public static ** INSTANCE;
}
-keepclassmembers class <1> {
    public static <1> INSTANCE;
    kotlinx.serialization.KSerializer serializer(...);
}

# 编译器生成的 Xxx$$serializer：整个类保留（含 descriptor 静态字段）。
# descriptor 里存着元素名和类型，是 Json 编解码的元数据表，被优化/合并后会抛
# SerializationException；includedescriptorclasses 顺带保住字段/参数类型。
-keep,includedescriptorclasses class **$$serializer { *; }

# ProGuard 某些版本优化 descriptor 字段会生成校验失败的字节码（kotlinx#2719），
# R8 的 rule 文件里也单独写了这一条，这里对齐。
-keepclassmembers public class **$$serializer {
    private ** descriptor;
}

# 序列化库内部有平台相关的可选引用，Android 上没有不会出错，只是刷屏 note/warning。
-dontnote kotlinx.serialization.**
-dontnote kotlinx.serialization.internal.**
-dontwarn kotlinx.serialization.internal.ClassValueReferences


# -----------------------------------------------------------------------------
# 2. OkHttp 4.12 / Okio
# -----------------------------------------------------------------------------
# OkHttp 的 Platform 探测会在类路径上找 Conscrypt / BouncyCastle / OpenJSSE 实现，
# 这些依赖我们没有打进包，R8 会报“引用了不存在的类”，属于预期的可选路径。
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
# JSR-305 / Animal Sniffer 是编译期注解与校验工具，运行期不需要。
-dontwarn javax.annotation.**
-dontwarn org.codehaus.mojo.animal_sniffer.*

# PublicSuffixDatabase 是按相对路径读 jar 内资源（publicsuffixes.gz）的，
# 类名一改就和资源目录对不上，Cookie 域名匹配会静默失效。
-keepnames class okhttp3.internal.publicsuffix.PublicSuffixDatabase


# -----------------------------------------------------------------------------
# 3. zip4j 2.11.6
# -----------------------------------------------------------------------------
# 2.11.6 内部没有反射、没有桌面端依赖（已核对 jar 的字节码引用），
# 真正用到的类（ZipFile / ZipParameters / ProgressMonitor）会被静态调用链保住，
# 不需要整包 keep。这里只兜住“可选依赖缺失”与异常类名不稳定带来的告警。
-dontwarn net.lingala.zip4j.**
-keepnames class net.lingala.zip4j.exception.** { *; }


# -----------------------------------------------------------------------------
# 4. AppAuth 0.11.1
# -----------------------------------------------------------------------------
# AppAuth 只走普通 API + manifest 里声明的 Activity，没有反射；
# 但它的回跳 Activity/Receiver 是按类名从 Intent 里拉起来的，
# 一旦被改名，OIDC 回跳就落到 ClassNotFoundException。
-keep class net.openid.appauth.AuthorizationManagementActivity { *; }
-keep class net.openid.appauth.RedirectUriReceiverActivity { *; }
-dontwarn net.openid.appauth.**


# -----------------------------------------------------------------------------
# 5. 项目自己的模型与 BuildConfig
# -----------------------------------------------------------------------------
# cn.xlumi.etscaper.core.model.** 里的 @Serializable 类同时是本地 JSON 的落盘契约
# （profiles.json / tasks/*.json / parsed_papers/**）。上面的通用规则已经覆盖
# serializer() 与 $$serializer，这里再点名一次这个包，是为了规则顺序与可读性：
# 模型包的东西永远不参与“改名后靠字符串找回来”的游戏。
-keepclassmembers class cn.xlumi.etscaper.core.model.** {
    static ** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keep class cn.xlumi.etscaper.core.model.**$$serializer { *; }

# 模型里的枚举（AppMode / TaskKind / TaskState / HomeworkStatus）按“常量名”写进 JSON，
# 常量名被混淆后，debug 期落盘的数据在 release 里就读不回来了。
# 只保字段名，不保整个枚举类。
-keepclassmembers enum cn.xlumi.etscaper.core.model.** {
    <fields>;
}

# BuildConfig.ETS100_SECRET_KEY 是 public static final String，javac 会把它内联到
# AppContainer / MainViewModel 里，正常不用管；但字段一旦被彻底移除，
# 任何走 Class.getField 或跨模块再编译的路径都会拿不到值，这里显式钉住。
-keepclassmembers class cn.xlumi.etscaper.BuildConfig {
    public static <fields>;
}


# -----------------------------------------------------------------------------
# 6. 异常类名
# -----------------------------------------------------------------------------
# EtsClient 与 MainViewModel 用 `::class.java.simpleName` / `.name` 拼错误文案，
# 类名被混淆后用户看到的是 “a: xxx”。只保名字（-keepnames），不影响裁剪与优化。
-keepnames class cn.xlumi.etscaper.** extends java.lang.Exception
