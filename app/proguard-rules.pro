-dontwarn okhttp3.**

# Gson 通过反射读取字段和泛型，保留泛型签名、内部类信息与注解
-keepattributes Signature, InnerClasses, EnclosingMethod, *Annotation*
-keep class * extends com.google.gson.reflect.TypeToken
-keepclassmembers,allowobfuscation class * {
    @com.google.gson.annotations.SerializedName <fields>;
}
-keepclassmembers enum * { *; }

# 仅保留 Gson 序列化/反序列化实际使用的数据模型类字段与构造方法，其余 data.** 放开混淆与裁剪
-keep class com.yuanyuan.movie.data.Source { <fields>; <init>(...); }
-keep class com.yuanyuan.movie.data.Movie { <fields>; <init>(...); }
-keep class com.yuanyuan.movie.data.MovieGroup { <fields>; <init>(...); }
-keep class com.yuanyuan.movie.data.Episode { <fields>; <init>(...); }
-keep class com.yuanyuan.movie.data.PlayLine { <fields>; <init>(...); }
-keep class com.yuanyuan.movie.data.MovieDetail { <fields>; <init>(...); }
-keep class com.yuanyuan.movie.data.Rail { <fields>; <init>(...); }
-keep class com.yuanyuan.movie.data.HomeFeed { <fields>; <init>(...); }
-keep class com.yuanyuan.movie.data.CoverFingerprint { <fields>; <init>(...); }
-keep class com.yuanyuan.movie.data.PlatformRankStore$Entry { <fields>; <init>(...); }
-keep class com.yuanyuan.movie.data.SourceCache$Entry { <fields>; <init>(...); }
-keep class com.yuanyuan.movie.data.PremiereCatalog$Snapshot { <fields>; <init>(...); }
-keep class com.yuanyuan.movie.data.OfflineDownloads$Label { <fields>; <init>(...); }
-keep class com.yuanyuan.movie.data.OfflinePreparations$Entry { <fields>; <init>(...); }
-keep class com.yuanyuan.movie.data.OfflinePreparations$Batch { <fields>; <init>(...); }
-keep enum com.yuanyuan.movie.data.OfflinePreparations$Phase { *; }
-keep enum com.yuanyuan.movie.data.CatalogOrder { *; }
