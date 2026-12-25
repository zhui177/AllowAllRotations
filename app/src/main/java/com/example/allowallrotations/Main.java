package com.example.allowallrotations;

import android.os.Build;

import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.util.concurrent.ConcurrentHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;

/**
 * AllowAllRotations：让声明为固定竖屏（PORTRAIT / NOSENSOR）的应用
 * （典型如 Bilibili、系统桌面 Launcher）也能在自动旋转时直接切到 180° 倒置竖屏，
 * 并且方向锁锁定在 180° 时保持 180°，不再需要"先用浏览器转 180° 再锁定"的繁琐操作。
 *
 * 整体分三层，按从上游到下游的顺序协同工作：
 *
 * 1. hookAllowAllRotations：强制 config_allowAllRotations=true，
 *    让框架在"用户竖屏"语义下接受传感器给出的 180°（默认只在平板等大屏设备上接受）。
 *
 * 2. hookOrientationPipeline：拦截 Activity/AMS/WindowContainer 各层的 setOrientation，
 *    把 PORTRAIT / SENSOR_PORTRAIT（以及桌面容器的 NOSENSOR）改写成 USER_PORTRAIT，
 *    从语义上让框架"愿意"在两个竖屏方向之间跟随传感器。
 *
 * 3. hookRotationDiagnostics：诊断 + 出口兜底。
 *    打印 DisplayRotation.rotationForOrientation 的输入输出与关键状态，
 *    并在出口处把"固定竖屏但期望 180°"的结果修正为 180° 或用户锁定角度，
 *    用于覆盖 OEM（如 MIUI）在方向请求链路上做的私有改动。
 *
 * 模块作用域为 "android" 包（见 AndroidManifest 的 xposedscope），
 * 即只在 system_server 进程中生效。
 */
public class Main implements IXposedHookLoadPackage {

    private static final String TAG = "AllowAllRotations: ";

    // WindowConfiguration.ACTIVITY_TYPE_HOME：桌面 Activity 的类型值。
    private static final int ACTIVITY_TYPE_HOME = 2;

    // ActivityInfo 方向常量（字面量抄自 android.content.pm.ActivityInfo，避免编译期依赖）。
    private static final int SCREEN_ORIENTATION_PORTRAIT = 1;          // 固定竖屏
    private static final int SCREEN_ORIENTATION_NOSENSOR = 5;          // 完全不跟随传感器（桌面常用）
    private static final int SCREEN_ORIENTATION_SENSOR_PORTRAIT = 7;   // 跟随传感器的竖屏
    private static final int SCREEN_ORIENTATION_USER_PORTRAIT = 12;    // 用户竖屏：允许 0°/180° 双向

    // Surface 旋转常量。
    private static final int ROTATION_0 = 0;
    private static final int ROTATION_180 = 2;

    // WindowManagerPolicy 用户旋转模式。
    private static final int USER_ROTATION_FREE = 0;     // 自动旋转开启
    private static final int USER_ROTATION_LOCKED = 1;   // 方向锁定

    // 诊断日志节流间隔：同一 key 在该时间内只打印一次，避免日志刷屏。
    private static final long LOG_INTERVAL_MS = 1500L;

    // config_allowAllRotations 的资源 id 缓存：-2 = 尚未解析，-1 = 未找到，>0 = 已缓存。
    private static volatile int sAllowAllRotationsId = -2;
    // 节流日志的上次打印时间，key 为日志名。
    private static final ConcurrentHashMap<String, Long> sLastLog = new ConcurrentHashMap<>();

    @Override
    public void handleLoadPackage(LoadPackageParam lpparam) throws Throwable {
        // 只处理系统进程（作用域已限定为 "android"，这里再兜底一次）。
        if (!lpparam.packageName.equals("android")) return;

        XposedBridge.log(TAG + "loaded in system_server"
                + " model=" + Build.MODEL
                + " release=" + Build.VERSION.RELEASE
                + " sdk=" + Build.VERSION.SDK_INT
                + " miui=" + readSystemProperty("ro.miui.ui.version.name"));

        hookAllowAllRotations(lpparam);
        hookOrientationPipeline(lpparam);
        hookRotationDiagnostics(lpparam);
    }

    /**
     * 第一层：强制 config_allowAllRotations 返回 true。
     *
     * 框架在"用户竖屏/传感器竖屏"语义下，只有当 config_allowAllRotations 为 true 时
     * 才会把传感器的 180° 视为合法旋转；否则只会回到最近的竖屏方向（通常是 0°）。
     * 通过替换 Resources.getBoolean，对该资源 id 的读取一律返回 true。
     *
     * 资源 id 在首次命中时通过 getIdentifier 解析并缓存，避免每次读资源都走反射。
     */
    private void hookAllowAllRotations(LoadPackageParam lpparam) {
        try {
            XposedHelpers.findAndHookMethod(
                    "android.content.res.Resources",
                    lpparam.classLoader,
                    "getBoolean",
                    int.class,
                    new XC_MethodReplacement() {
                        @Override
                        protected Object replaceHookedMethod(MethodHookParam param) throws Throwable {
                            if (param.args == null || param.args.length == 0 || param.args[0] == null) {
                                return XposedBridge.invokeOriginalMethod(
                                        param.method, param.thisObject, param.args);
                            }

                            int resId;
                            try {
                                resId = (int) param.args[0];
                            } catch (ClassCastException e) {
                                return XposedBridge.invokeOriginalMethod(
                                        param.method, param.thisObject, param.args);
                            }

                            // 懒解析并缓存 config_allowAllRotations 的资源 id。
                            if (sAllowAllRotationsId == -2) {
                                synchronized (Main.class) {
                                    if (sAllowAllRotationsId == -2) {
                                        sAllowAllRotationsId = -1;
                                        try {
                                            Object resources = param.thisObject;
                                            if (resources != null) {
                                                int id = (int) XposedHelpers.callMethod(
                                                        resources,
                                                        "getIdentifier",
                                                        "config_allowAllRotations",
                                                        "bool",
                                                        "android"
                                                );
                                                if (id != 0) {
                                                    sAllowAllRotationsId = id;
                                                    XposedBridge.log(TAG
                                                            + "config_allowAllRotations id=0x"
                                                            + Integer.toHexString(id));
                                                }
                                            }
                                        } catch (Throwable t) {
                                            XposedBridge.log(TAG
                                                    + "getIdentifier failed: " + t);
                                            sAllowAllRotationsId = -1;
                                        }
                                    }
                                }
                            }

                            // 命中目标资源则强制返回 true，其余资源走原逻辑。
                            if (sAllowAllRotationsId > 0 && resId == sAllowAllRotationsId) {
                                return true;
                            }

                            return XposedBridge.invokeOriginalMethod(
                                    param.method, param.thisObject, param.args);
                        }
                    }
            );
            XposedBridge.log(TAG + "hooked Resources.getBoolean(int)");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook Resources.getBoolean failed: " + t);
        }
    }

    /**
     * 第二层：方向请求改写。
     *
     * 把 PORTRAIT / SENSOR_PORTRAIT 改写成 USER_PORTRAIT；
     * 对桌面（HOME）容器的 NOSENSOR 也改写，因为 NOSENSOR 会同时忽略传感器和方向锁，
     * 导致桌面永远无法反向。
     *
     * 覆盖多个入口是为了兼容不同 Android 版本与 OEM 对签名/调用链的改动：
     * - AMS.setRequestedOrientation：App 调 Activity.setRequestedOrientation 时最先到达的 Binder 入口；
     * - ActivityRecord.setRequestedOrientation / setOrientation：Activity 在 WMS 侧的登记点；
     * - WindowContainer / AppWindowContainerController / AppWindowToken / TaskStack / Task：
     *   方向沿容器树向上传递的各层节点。
     */
    private void hookOrientationPipeline(LoadPackageParam lpparam) {
        hookIntFirstMethod(
                "com.android.server.am.ActivityManagerService",
                lpparam,
                "setRequestedOrientation"
        );
        hookIntFirstMethod(
                "com.android.server.wm.ActivityRecord",
                lpparam,
                "setRequestedOrientation"
        );
        hookIntFirstMethod(
                "com.android.server.wm.ActivityRecord",
                lpparam,
                "setOrientation"
        );
        hookIntFirstMethod(
                "com.android.server.wm.WindowContainer",
                lpparam,
                "setOrientation"
        );
        hookIntFirstMethod(
                "com.android.server.wm.AppWindowContainerController",
                lpparam,
                "setOrientation"
        );
        hookIntFirstMethod(
                "com.android.server.wm.AppWindowToken",
                lpparam,
                "setOrientation"
        );
        hookIntFirstMethod(
                "com.android.server.wm.TaskStack",
                lpparam,
                "setOrientation"
        );
        hookIntFirstMethod(
                "com.android.server.wm.Task",
                lpparam,
                "setOrientation"
        );
    }

    /**
     * 通用 Hook：按方法名枚举所有"首个参数是 int"的同名重载并逐个挂钩。
     *
     * 之所以不直接写死参数签名，是因为 MIUI 等 OEM 会增删/改动这些重载；
     * 逐个反射匹配能自动适配，同时在某个重载缺失时只跳过该重载而不影响其它入口。
     * 未改写时也会打印一次（节流），便于确认请求到底来自哪条链路。
     */
    private void hookIntFirstMethod(String className, LoadPackageParam lpparam,
                                    String methodName) {
        Class<?> clazz;
        try {
            clazz = XposedHelpers.findClass(className, lpparam.classLoader);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "class missing: " + className + " (" + t + ")");
            return;
        }

        Method[] methods;
        try {
            methods = clazz.getDeclaredMethods();
        } catch (Throwable t) {
            XposedBridge.log(TAG + "getDeclaredMethods failed: " + className + " (" + t + ")");
            return;
        }

        int hooked = 0;
        for (final Method method : methods) {
            if (!method.getName().equals(methodName)) continue;
            Class<?>[] params = method.getParameterTypes();
            if (params.length == 0 || params[0] != int.class) continue;

            try {
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        rewriteOrientation(param);
                    }
                });
                hooked++;
                XposedBridge.log(TAG + "hooked " + describeMethod(method));
            } catch (Throwable t) {
                XposedBridge.log(TAG + "hookMethod failed: "
                        + describeMethod(method) + " (" + t + ")");
            }
        }

        if (hooked == 0) {
            XposedBridge.log(TAG + "no int-first overload for "
                    + className + "." + methodName);
        }
    }

    /**
     * 改写单个方向请求：命中映射则替换参数，否则记录一次"放行"日志用于诊断。
     */
    private void rewriteOrientation(XC_MethodHook.MethodHookParam param) {
        if (param.args == null || param.args.length == 0
                || !(param.args[0] instanceof Integer)) {
            return;
        }

        int original = (Integer) param.args[0];
        int mapped = mapOrientation(param.thisObject, original);
        if (mapped == original) {
            logThrottled("pass:" + describeMethod(param.method),
                    "pass " + describeMethod(param.method)
                            + " orientation=" + original
                            + " target=" + describeTarget(param.thisObject));
            return;
        }

        param.args[0] = mapped;
        logThrottled("rewrite:" + describeMethod(param.method),
                "rewrite " + describeMethod(param.method)
                        + " " + original + " -> " + mapped
                        + " target=" + describeTarget(param.thisObject));
    }

    /**
     * 方向映射规则：
     * - PORTRAIT / SENSOR_PORTRAIT -> USER_PORTRAIT；
     * - NOSENSOR 且目标是桌面（HOME）-> USER_PORTRAIT；
     * - 其它方向原样返回（不影响横屏、跟随传感器等应用）。
     */
    private static int mapOrientation(Object target, int orientation) {
        if (orientation == SCREEN_ORIENTATION_PORTRAIT
                || orientation == SCREEN_ORIENTATION_SENSOR_PORTRAIT) {
            return SCREEN_ORIENTATION_USER_PORTRAIT;
        }

        if (orientation == SCREEN_ORIENTATION_NOSENSOR && isHomeContainer(target)) {
            return SCREEN_ORIENTATION_USER_PORTRAIT;
        }

        return orientation;
    }

    /**
     * 判断目标容器是否为桌面（HOME）。
     * 优先用 getActivityType()（新版本），失败再退回 isActivityTypeHome()（旧版本）。
     */
    private static boolean isHomeContainer(Object target) {
        if (target == null) return false;
        try {
            Object type = XposedHelpers.callMethod(target, "getActivityType");
            return type instanceof Integer && ((Integer) type) == ACTIVITY_TYPE_HOME;
        } catch (Throwable ignored) {
            // 老版本接口不存在，继续尝试布尔接口。
        }
        try {
            Object result = XposedHelpers.callMethod(target, "isActivityTypeHome");
            return result instanceof Boolean && (Boolean) result;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 第三层：方向决策诊断 + 出口兜底。
     *
     * - 打印 rotationForOrientation 的输入（请求方向、上次旋转）与关键状态；
     * - 在出口处，当请求是 PORTRAIT / SENSOR_PORTRAIT 时，
     *   根据自动旋转或方向锁把结果修正为 0°/180°，覆盖 OEM 在方向请求链路上的私有改动。
     *
     * 诊断覆盖 DisplayRotation、WindowManagerService、PhoneWindowManager 三个类，
     * 以兼容不同版本把方向决策放在不同类中的情况。
     */
    private void hookRotationDiagnostics(LoadPackageParam lpparam) {
        hookDiagnosticMethod("com.android.server.wm.DisplayRotation",
                lpparam, "rotationForOrientation");
        hookDiagnosticMethod("com.android.server.wm.WindowManagerService",
                lpparam, "rotationForOrientationLw");
        hookDiagnosticMethod("com.android.server.policy.PhoneWindowManager",
                lpparam, "rotationForOrientationLw");
    }

    /**
     * 对指定类的所有 "int rotationForOrientation(int, int)" 重载挂钩诊断与兜底。
     * 只处理首两参都是 int 的方法，避免误伤其它同名方法。
     */
    private void hookDiagnosticMethod(String className, LoadPackageParam lpparam,
                                      String methodName) {
        Class<?> clazz;
        try {
            clazz = XposedHelpers.findClass(className, lpparam.classLoader);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "diagnostic class missing: " + className);
            return;
        }

        Method[] methods;
        try {
            methods = clazz.getDeclaredMethods();
        } catch (Throwable t) {
            return;
        }

        int hooked = 0;
        for (final Method method : methods) {
            if (!method.getName().equals(methodName)) continue;
            Class<?>[] params = method.getParameterTypes();
            if (params.length < 2 || params[0] != int.class || params[1] != int.class) {
                continue;
            }

            try {
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        logThrottled("rotation-in:" + describeMethod(method),
                                "rotationForOrientation in"
                                        + " orientation=" + param.args[0]
                                        + " last=" + param.args[1]
                                        + " state=" + describeRotationState(param.thisObject));
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        int orientation = param.args[0] instanceof Integer
                                ? (Integer) param.args[0] : -1;
                        Object resultObj = param.getResult();
                        int result = resultObj instanceof Integer
                                ? (Integer) resultObj : -1;
                        logThrottled("rotation-out:" + describeMethod(method),
                                "rotationForOrientation out"
                                        + " orientation=" + orientation
                                        + " last=" + param.args[1]
                                        + " result=" + result);

                        if (param.thisObject == null) return;
                        // 只干预竖屏类请求，横屏/跟随传感器等方向保持系统原结果。
                        if (orientation != SCREEN_ORIENTATION_PORTRAIT
                                && orientation != SCREEN_ORIENTATION_SENSOR_PORTRAIT) {
                            return;
                        }

                        try {
                            int corrected = correctPortraitResult(param.thisObject, orientation, result);
                            if (corrected != result && corrected != -1) {
                                param.setResult(corrected);
                                logThrottled("fallback:" + describeMethod(method),
                                        "rotationForOrientation fallback "
                                                + orientation + " -> " + corrected
                                                + " (old " + result + ")"
                                                + " state=" + describeRotationState(param.thisObject));
                            }
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + "fallback failed: " + t);
                        }
                    }
                });
                hooked++;
                XposedBridge.log(TAG + "hooked diagnostic " + describeMethod(method));
            } catch (Throwable t) {
                XposedBridge.log(TAG + "diagnostic hook failed: "
                        + describeMethod(method) + " (" + t + ")");
            }
        }

        if (hooked == 0) {
            XposedBridge.log(TAG + "diagnostic method missing: "
                    + className + "." + methodName);
        }
    }

    /**
     * 计算竖屏情况下的期望旋转角度：
     * - 自动旋转开（USER_ROTATION_FREE）：跟随传感器，0°/180° 二选一；
     * - 方向锁定（USER_ROTATION_LOCKED）：跟随用户锁定角度 mUserRotation
     *   （锁定在 180° 就保持 180°，否则回 0°）。
     * 只有 mAllowAllRotations 允许（==1）时才返回 180°，否则一律 0°。
     * 返回 -1 表示"不干预"，调用方会保留系统原结果。
     */
    private static int correctPortraitResult(Object target, int orientation, int oldResult) {
        int mode = intField(target, "mUserRotationMode", -99);
        int userRotation = intField(target, "mUserRotation", -99);
        boolean supportAuto = boolField(target, "mSupportAutoRotation", true);
        int allowAll = intField(target, "mAllowAllRotations", 0);

        if (supportAuto) {
            int sensor = -1;
            try {
                // mOrientationListener 提供传感器建议的旋转角（可能是 -1）。
                Object listener = getField(target, "mOrientationListener");
                if (listener != null) {
                    Object proposed = XposedHelpers.callMethod(listener, "getProposedRotation");
                    if (proposed instanceof Integer) sensor = (Integer) proposed;
                }
            } catch (Throwable ignored) {
            }

            if (mode == USER_ROTATION_FREE) {
                if (sensor == ROTATION_180 && allowAll == 1) return ROTATION_180;
                if (sensor == ROTATION_0) return ROTATION_0;
                // 传感器未知时保持原结果。
                return oldResult >= 0 ? oldResult : ROTATION_0;
            }

            if (mode == USER_ROTATION_LOCKED) {
                if (userRotation == ROTATION_180 && allowAll == 1) return ROTATION_180;
                if (userRotation == ROTATION_0) return ROTATION_0;
                return ROTATION_0;
            }
        }
        return -1;
    }

    /** 打印方向决策相关的关键字段，便于诊断。 */
    private static String describeRotationState(Object target) {
        if (target == null) return "n/a";
        StringBuilder sb = new StringBuilder();
        sb.append("mUserRotation=").append(intField(target, "mUserRotation", -99));
        sb.append(" mUserRotationMode=").append(intField(target, "mUserRotationMode", -99));
        sb.append(" mAllowAllRotations=").append(intField(target, "mAllowAllRotations", -99));
        sb.append(" mSupportAutoRotation=").append(boolField(target, "mSupportAutoRotation", true));
        sb.append(" mRotation=").append(intField(target, "mRotation", -99));
        return sb.toString();
    }

    /** 读取系统属性（如 ro.miui.ui.version.name），失败返回 "unknown"。 */
    private static String readSystemProperty(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class);
            return String.valueOf(get.invoke(null, key));
        } catch (Throwable t) {
            return "unknown";
        }
    }

    /** 反射读取字段（自动向父类查找），失败返回 null。 */
    private static Object getField(Object target, String name) {
        if (target == null) return null;
        try {
            Field field = findField(target.getClass(), name);
            if (field == null) return null;
            field.setAccessible(true);
            return field.get(target);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 反射读取 int 字段，失败返回 fallback。 */
    private static int intField(Object target, String name, int fallback) {
        Object value = getField(target, name);
        return value instanceof Integer ? (Integer) value : fallback;
    }

    /** 反射读取 boolean 字段，失败返回 fallback。 */
    private static boolean boolField(Object target, String name, boolean fallback) {
        Object value = getField(target, name);
        return value instanceof Boolean ? (Boolean) value : fallback;
    }

    /** 在类及其父类链中查找字段。 */
    private static Field findField(Class<?> clazz, String name) {
        Class<?> current = clazz;
        while (current != null && current != Object.class) {
            try {
                return current.getDeclaredField(name);
            } catch (Throwable ignored) {
                current = current.getSuperclass();
            }
        }
        return null;
    }

    /** 把方法/构造器描述成 "Class.method(ParamTypes)"，用于日志。 */
    private static String describeMethod(Member member) {
        if (member == null) return "unknown";
        StringBuilder sb = new StringBuilder();
        sb.append(member.getDeclaringClass().getSimpleName())
                .append('.').append(member.getName()).append('(');
        if (member instanceof Method) {
            Class<?>[] params = ((Method) member).getParameterTypes();
            for (int i = 0; i < params.length; i++) {
                if (i > 0) sb.append(',');
                sb.append(params[i].getSimpleName());
            }
        }
        sb.append(')');
        return sb.toString();
    }

    /** 描述方向请求的目标对象（类型/包名/Activity/类型），用于定位请求来源。 */
    private static String describeTarget(Object target) {
        if (target == null) return "null";

        StringBuilder sb = new StringBuilder(target.getClass().getSimpleName());
        Object pkg = getField(target, "packageName");
        if (pkg instanceof String) {
            sb.append(' ').append(pkg);
        }

        Object component = getField(target, "mActivityComponent");
        if (component != null) {
            sb.append(' ').append(component);
        }

        Object type = getField(target, "mActivityType");
        if (type instanceof Integer) {
            sb.append(" activityType=").append(type);
        }
        return sb.toString();
    }

    /** 节流日志：同一 key 在 LOG_INTERVAL_MS 内只打印一次，避免刷屏。 */
    private static void logThrottled(String key, String message) {
        long now = android.os.SystemClock.elapsedRealtime();
        Long last = sLastLog.get(key);
        if (last != null && now - last < LOG_INTERVAL_MS) return;
        sLastLog.put(key, now);
        XposedBridge.log(TAG + message);
    }
}

