# R8 rules for the release build.
#
# Everything below exists because some class, field or method in it is reached
# by *name* at runtime rather than by a call R8 can see. R8 in full mode
# (AGP's default) removes and renames anything it cannot trace, and every rule
# here marks a trace it cannot follow.

# ---------------------------------------------------------------------------
# Wire-contract models
# ---------------------------------------------------------------------------
# Gson maps JSON to fields by field *name*. Most fields in this package carry
# no @SerializedName — `name`, `url`, `country`, `votes`, `apiKey`, `valid`,
# `timestamp` and the rest are matched by their Kotlin name alone. Gson ships
# its own keep rules, but they only cover fields that *are* annotated, so
# without this rule R8 renames the others to `a`, `b`, `c` and every response
# deserializes to nulls and zeroes: stations with no URL, an auth response with
# no key. Nothing crashes, which is what makes it dangerous.
#
# It also covers two on-device stores. RadioViewModel caches the station and
# playlist lists and the track history as Gson JSON in DataStore, so a rename
# would strand the cache written by the previous version as well.
-keep class com.radiopit.data.model.** { *; }

# Gson reads generic types out of the bytecode signature — List<Station> in a
# TypeToken is only distinguishable from a bare List there. InnerClasses and
# EnclosingMethod keep the anonymous `object : TypeToken<List<Station>>() {}`
# subclasses resolvable; Exceptions is what Retrofit's Proxy needs to redeclare
# checked exceptions.
-keepattributes Signature, InnerClasses, EnclosingMethod, Exceptions
-keepattributes RuntimeVisibleAnnotations, RuntimeVisibleParameterAnnotations

# ---------------------------------------------------------------------------
# Retrofit
# ---------------------------------------------------------------------------
# Retrofit 2.9.0 predates the R8-full-mode rules that later versions bundle, so
# they are spelled out here. Every method on our service interfaces is a
# suspend function returning Response<T>: R8 must not erase the generic
# signature of either type, or the converter has nothing to build a Station
# from, and Continuation is how the suspend return type is carried.
-keep,allowobfuscation,allowshrinking interface retrofit2.Call
-keep,allowobfuscation,allowshrinking class retrofit2.Response
-keep,allowobfuscation,allowshrinking class kotlin.coroutines.Continuation

# The interfaces themselves are only ever reached through
# Retrofit.create(ApiService::class.java) and a dynamic Proxy — R8 sees the
# class literal but not the calls made through the proxy.
-if interface * { @retrofit2.http.* <methods>; }
-keep,allowobfuscation interface <1>
-keep,allowobfuscation interface * extends <1>

# ---------------------------------------------------------------------------
# Cast
# ---------------------------------------------------------------------------
# AndroidManifest.xml names this class in a meta-data *string*
# (com.google.android.gms.cast.framework.OPTIONS_PROVIDER_CLASS_NAME) and the
# Cast framework loads it with Class.forName. AGP generates keep rules from the
# manifest for activities, services and receivers, but not for meta-data
# values, so this one has to be kept by hand. Renaming it means Cast fails to
# initialise on first use.
-keep class com.radiopit.cast.CastOptionsProvider { *; }

# ---------------------------------------------------------------------------
# Deliberately not here
# ---------------------------------------------------------------------------
# MainActivity, RadioApplication, RadioPlayerService, PlaybackTileService and
# RadioAppWidget need no rules: AGP writes keep rules for every class the
# manifest names in an android:name attribute. OkHttp, Media3, Compose,
# DataStore and the Cast framework all ship consumer rules inside their AARs.
# Add nothing speculatively — a keep rule that is not needed is optimisation
# turned off for no reason, which is the state this file was written to fix.

# Gson reads a generic type through an anonymous TypeToken subclass (the remote-control device
# list, the reorder events). R8 strips the type argument of such a subclass unless it is kept,
# the parse then fails and the list silently comes back empty -- in release builds only.
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken
